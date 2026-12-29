package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.LedgerException.Reason.INSUFFICIENT_FUNDS;
import static io.github.kplaushku.ledger.LedgerException.Reason.INVALID_REQUEST;
import static io.github.kplaushku.ledger.LedgerException.Reason.MIXED_CURRENCIES;
import static io.github.kplaushku.ledger.LedgerException.Reason.UNKNOWN_ACCOUNT;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class Transfers {

    static final int MAX_POSTINGS = 100;
    /** 2^53 - 1, the largest integer every JSON parser reads exactly. */
    static final long MAX_AMOUNT = (1L << 53) - 1;

    /** Locks accounts with a floor in id order to avoid deadlocks. The others are only read. */
    private static final String LOCK_AND_READ = """
            with floored as materialized (
                select id, currency, min_balance, balance from account
                 where id = any (:ids) and min_balance is not null
                 order by id
                   for no key update
            )
            select id, currency, min_balance, balance from floored
            union all
            select id, currency, null, 0 from account
             where id = any (:ids) and min_balance is null
            """;

    private static final String WRITE = """
            with t as (
                insert into transfer (posting_count) values (:postingCount) returning id, created_at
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
            )
            select id, created_at from t
            """;

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    Transfers(JdbcClient jdbc, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    Transfer post(List<Posting> postings) {
        validate(postings);
        return transaction.execute(status -> {
            requireAllowed(postings, lockAndRead(postings));
            return write(postings);
        });
    }

    private static void validate(List<Posting> postings) {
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

    private Map<String, Account> lockAndRead(List<Posting> postings) {
        String[] ids = postings.stream().map(Posting::account).distinct().toArray(String[]::new);
        return jdbc.sql(LOCK_AND_READ).param("ids", ids).query(Account.class).stream()
                .collect(Collectors.toMap(Account::id, Function.identity()));
    }

    private static void requireAllowed(List<Posting> postings, Map<String, Account> accounts) {
        Map<String, Long> changes = new LinkedHashMap<>();
        postings.forEach(posting -> changes.merge(posting.account(), posting.amount(), Long::sum));
        for (String id : changes.keySet()) {
            if (!accounts.containsKey(id)) {
                throw new LedgerException(UNKNOWN_ACCOUNT, "Account %s does not exist.".formatted(id));
            }
        }
        List<String> currencies = accounts.values().stream().map(Account::currency).distinct().sorted().toList();
        if (currencies.size() > 1) {
            throw new LedgerException(MIXED_CURRENCIES, "A transfer has one currency, these accounts have %s."
                    .formatted(String.join(" and ", currencies)));
        }
        changes.forEach((id, change) -> {
            Account account = accounts.get(id);
            if (account.minBalance() != null && change < 0 && account.balance() + change < account.minBalance()) {
                throw new LedgerException(INSUFFICIENT_FUNDS, "Account %s has %d and a floor of %d, so it cannot pay %d."
                        .formatted(id, account.balance(), account.minBalance(), -change));
            }
        });
    }

    private Transfer write(List<Posting> postings) {
        return jdbc.sql(WRITE)
                .param("postingCount", postings.size())
                .param("accounts", postings.stream().map(Posting::account).toArray(String[]::new))
                .param("amounts", postings.stream().map(Posting::amount).toArray(Long[]::new))
                .query((row, n) -> new Transfer(row.getLong("id"),
                        row.getObject("created_at", OffsetDateTime.class).toInstant(), postings))
                .single();
    }
}
