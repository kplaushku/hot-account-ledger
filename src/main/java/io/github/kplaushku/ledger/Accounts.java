package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.LedgerException.Reason.ACCOUNT_DEFINED_DIFFERENTLY;
import static io.github.kplaushku.ledger.LedgerException.Reason.ACCOUNT_NOT_FOUND;
import static io.github.kplaushku.ledger.LedgerException.Reason.INVALID_REQUEST;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class Accounts {

    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9:._-]{0,63}");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    private final JdbcClient jdbc;

    Accounts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Returns false if the same account is already open. */
    boolean open(String id, String currency, Long minBalance) {
        requireId(id);
        if (currency == null || !CURRENCY.matcher(currency).matches()) {
            throw new LedgerException(INVALID_REQUEST, "currency must be three capital letters, for example EUR.");
        }
        if (minBalance != null && (minBalance > 0 || minBalance < -Transfers.MAX_AMOUNT)) {
            throw new LedgerException(INVALID_REQUEST, "minBalance must be null, or between -%d and 0: an account opens empty."
                    .formatted(Transfers.MAX_AMOUNT));
        }
        int inserted = jdbc.sql("""
                insert into account (id, currency, min_balance, balance)
                values (:id, :currency, :minBalance, case when cast(:minBalance as bigint) is not null then 0 end)
                on conflict (id) do nothing
                """).param("id", id).param("currency", currency).param("minBalance", minBalance).update();
        if (inserted == 0) {
            Account existing = find(id);
            if (!existing.currency().equals(currency) || !Objects.equals(existing.minBalance(), minBalance)) {
                throw new LedgerException(ACCOUNT_DEFINED_DIFFERENTLY,
                        "Account %s is open with currency %s and minBalance %s, which never change. Use another id."
                                .formatted(id, existing.currency(), existing.minBalance()));
            }
        }
        return inserted == 1;
    }

    /** Without a floor: last snapshot plus later postings. */
    Account find(String id) {
        return jdbc.sql("""
                select a.id, a.currency, a.min_balance,
                       coalesce(a.balance, coalesce(s.balance, 0) + (
                           select coalesce(sum(amount), 0) from posting
                            where account_id = a.id and id > coalesce(s.posting_id, 0))) as balance
                  from account a left join balance_snapshot s on s.account_id = a.id
                 where a.id = :id
                """).param("id", id).query(Account.class).optional()
                .orElseThrow(() -> new LedgerException(ACCOUNT_NOT_FOUND, "Account %s does not exist.".formatted(id)));
    }

    record Entry(long id, long transferId, long amount, Instant createdAt) {
    }

    List<Entry> entries(String id, long before, int limit) {
        List<Entry> entries = jdbc.sql("""
                select p.id, p.transfer_id, p.amount, t.created_at
                  from posting p join transfer t on t.id = p.transfer_id
                 where p.account_id = :id and p.id < :before
                 order by p.id desc
                 limit :limit
                """).param("id", id).param("before", before).param("limit", limit).query(Entry.class).list();
        if (entries.isEmpty()) {
            find(id);
        }
        return entries;
    }

    static void requireId(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            throw new LedgerException(INVALID_REQUEST, "An account id is 1 to 64 characters: lower case letters, digits "
                    + "and : . _ - after the first.");
        }
    }
}
