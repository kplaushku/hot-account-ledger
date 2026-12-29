package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.LedgerException.Reason.ACCOUNT_DEFINED_DIFFERENTLY;
import static io.github.kplaushku.ledger.LedgerException.Reason.ACCOUNT_NOT_FOUND;
import static io.github.kplaushku.ledger.LedgerException.Reason.INVALID_REQUEST;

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

    Account find(String id) {
        return jdbc.sql("""
                select id, currency, min_balance,
                       coalesce(balance, (select coalesce(sum(amount), 0) from posting where account_id = account.id))
                           as balance
                  from account
                 where id = :id
                """).param("id", id).query(Account.class).optional()
                .orElseThrow(() -> new LedgerException(ACCOUNT_NOT_FOUND, "Account %s does not exist.".formatted(id)));
    }

    static void requireId(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            throw new LedgerException(INVALID_REQUEST, "An account id is 1 to 64 characters: lower case letters, digits "
                    + "and : . _ - after the first.");
        }
    }
}
