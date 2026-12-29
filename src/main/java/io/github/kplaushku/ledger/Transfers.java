package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.LedgerException.Reason.INSUFFICIENT_FUNDS;
import static io.github.kplaushku.ledger.LedgerException.Reason.INVALID_REQUEST;
import static io.github.kplaushku.ledger.LedgerException.Reason.KEY_REUSED;
import static io.github.kplaushku.ledger.LedgerException.Reason.MIXED_CURRENCIES;
import static io.github.kplaushku.ledger.LedgerException.Reason.UNKNOWN_ACCOUNT;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class Transfers {

    static final int MAX_POSTINGS = 100;
    /** 2^53 - 1, the largest integer every JSON parser reads exactly. */
    static final long MAX_AMOUNT = (1L << 53) - 1;
    private static final Pattern KEY = Pattern.compile("[!-~]{1,255}");

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    Transfers(JdbcClient jdbc, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    /** Moves the money at most once per key. Retries get the first outcome, refusals included. */
    Transfer post(String key, List<Posting> postings) {
        validate(key, postings);
        byte[] hash = hash(postings);
        Outcome outcome = transaction.execute(status -> {
            Optional<LedgerException> refusal = refusal(postings, lockAndRead(postings));
            Optional<Outcome> first = refusal.isPresent()
                    ? writeRefusal(key, hash, refusal.get())
                    : write(key, hash, postings);
            return first.orElseGet(() -> replay(key, hash, postings));
        });
        if (outcome.refusal() != null) {
            throw outcome.refusal();
        }
        return outcome.transfer();
    }

    private record Outcome(Transfer transfer, LedgerException refusal) {
    }

    private static void validate(String key, List<Posting> postings) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new LedgerException(INVALID_REQUEST,
                    "The Idempotency-Key is 1 to 255 visible ASCII characters without spaces, for example a UUID.");
        }
        if (postings == null || postings.size() < 2 || postings.size() > MAX_POSTINGS) {
            throw new LedgerException(INVALID_REQUEST, "A transfer has 2 to %d postings.".formatted(MAX_POSTINGS));
        }
        for (Posting posting : postings) {
            if (posting == null) {
                throw new LedgerException(INVALID_REQUEST, "A posting is an account and an amount, not null.");
            }
            Accounts.requireId(posting.account());
            if (posting.amount() == 0 || posting.amount() > MAX_AMOUNT || posting.amount() < -MAX_AMOUNT) {
                throw new LedgerException(INVALID_REQUEST,
                        "An amount is a whole number of minor units, not 0, between -%1$d and %1$d.".formatted(MAX_AMOUNT));
            }
        }
        long sum = postings.stream().mapToLong(Posting::amount).sum();
        if (sum != 0) {
            throw new LedgerException(INVALID_REQUEST, "The postings must sum to 0, these sum to %d.".formatted(sum));
        }
    }

    /** Locks accounts with a floor in id order to avoid deadlocks. The others are only read. */
    private Map<String, Account> lockAndRead(List<Posting> postings) {
        return jdbc.sql("""
                with locked as materialized (
                    select id, currency, min_balance, balance from account
                     where id = any (:ids) and min_balance is not null
                     order by id
                       for no key update
                )
                select id, currency, min_balance, balance from locked
                union all
                select id, currency, null, 0 from account
                 where id = any (:ids) and min_balance is null
                """)
                .param("ids", postings.stream().map(Posting::account).distinct().toArray(String[]::new))
                .query(Account.class).stream()
                .collect(Collectors.toMap(Account::id, Function.identity()));
    }

    private static Optional<LedgerException> refusal(List<Posting> postings, Map<String, Account> accounts) {
        Map<String, Long> changes = new LinkedHashMap<>();
        postings.forEach(posting -> changes.merge(posting.account(), posting.amount(), Long::sum));
        for (String id : changes.keySet()) {
            if (!accounts.containsKey(id)) {
                return Optional.of(new LedgerException(UNKNOWN_ACCOUNT, "Account %s does not exist.".formatted(id)));
            }
        }
        List<String> currencies = accounts.values().stream().map(Account::currency).distinct().sorted().toList();
        if (currencies.size() > 1) {
            return Optional.of(new LedgerException(MIXED_CURRENCIES,
                    "A transfer has one currency, these accounts have %s.".formatted(String.join(" and ", currencies))));
        }
        for (var entry : changes.entrySet()) {
            Account account = accounts.get(entry.getKey());
            long change = entry.getValue();
            if (account.minBalance() != null && change < 0 && account.balance() + change < account.minBalance()) {
                return Optional.of(new LedgerException(INSUFFICIENT_FUNDS,
                        "Account %s has %d and a floor of %d, so it cannot pay %d."
                                .formatted(account.id(), account.balance(), account.minBalance(), -change)));
            }
        }
        return Optional.empty();
    }

    /** Writes everything in one statement, or nothing if the key is taken. */
    private Optional<Outcome> write(String key, byte[] hash, List<Posting> postings) {
        return jdbc.sql("""
                with t as (
                    insert into transfer (idempotency_key, request_hash, posting_count)
                    values (:key, :hash, :postingCount)
                    on conflict (idempotency_key) do nothing
                    returning id, created_at
                ), p as (
                    insert into posting (transfer_id, account_id, amount)
                    select t.id, line.account_id, line.amount
                      from t, unnest(cast(:accounts as text[]), cast(:amounts as bigint[]))
                              with ordinality as line (account_id, amount, position)
                     order by line.position
                    returning account_id, amount
                ), b as (
                    update account a set balance = a.balance + change.amount
                      from (select account_id, sum(amount)::bigint as amount from p group by account_id) change
                     where a.id = change.account_id and a.min_balance is not null
                ), o as (
                    insert into outbox (transfer_id) select id from t
                )
                select id, created_at from t
                """)
                .param("key", key)
                .param("hash", hash)
                .param("postingCount", postings.size())
                .param("accounts", postings.stream().map(Posting::account).toArray(String[]::new))
                .param("amounts", postings.stream().map(Posting::amount).toArray(Long[]::new))
                .query((row, n) -> new Outcome(transfer(row, postings), null))
                .optional();
    }

    private Optional<Outcome> writeRefusal(String key, byte[] hash, LedgerException refusal) {
        int inserted = jdbc.sql("""
                insert into transfer (idempotency_key, request_hash, posting_count, refusal_reason, refusal_message)
                values (:key, :hash, 0, :reason, :message)
                on conflict (idempotency_key) do nothing
                """)
                .param("key", key)
                .param("hash", hash)
                .param("reason", refusal.reason.name())
                .param("message", refusal.getMessage())
                .update();
        return inserted == 1 ? Optional.of(new Outcome(null, refusal)) : Optional.empty();
    }

    private Outcome replay(String key, byte[] hash, List<Posting> postings) {
        return jdbc.sql("""
                select id, created_at, request_hash, refusal_reason, refusal_message from transfer
                 where idempotency_key = :key
                """).param("key", key).query((row, n) -> {
                    if (!MessageDigest.isEqual(hash, row.getBytes("request_hash"))) {
                        throw new LedgerException(KEY_REUSED,
                                "This Idempotency-Key belongs to a different transfer. Use a new key for a new transfer.");
                    }
                    String reason = row.getString("refusal_reason");
                    return reason == null
                            ? new Outcome(transfer(row, postings), null)
                            : new Outcome(null, new LedgerException(
                                    LedgerException.Reason.valueOf(reason), row.getString("refusal_message")));
                }).single();
    }

    private static Transfer transfer(ResultSet row, List<Posting> postings) throws SQLException {
        return new Transfer(row.getLong("id"), row.getObject("created_at", OffsetDateTime.class).toInstant(), postings);
    }

    /** Stored with the key: a new format would break retries of older requests. */
    private static byte[] hash(List<Posting> postings) {
        String canonical = postings.stream().map(p -> p.account() + " " + p.amount()).collect(Collectors.joining("\n"));
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java platform has SHA-256", e);
        }
    }
}
