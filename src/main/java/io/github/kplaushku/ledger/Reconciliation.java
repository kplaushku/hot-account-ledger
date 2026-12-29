package io.github.kplaushku.ledger;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Recomputes every stored balance from the postings. */
@Component
class Reconciliation {

    private final JdbcClient jdbc;

    Reconciliation(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Drift(String accountId, long stored, long recomputed) {
    }

    List<Drift> findDrift() {
        return jdbc.sql("""
                select a.id as account_id, coalesce(a.balance, s.balance) as stored,
                       coalesce(sum(p.amount), 0) as recomputed
                  from account a
                  left join balance_snapshot s on s.account_id = a.id
                  left join posting p on p.account_id = a.id and p.id <= coalesce(s.posting_id, p.id)
                 where a.balance is not null or s.balance is not null
                 group by a.id, s.balance
                having coalesce(a.balance, s.balance) <> coalesce(sum(p.amount), 0)
                 order by a.id
                """).query(Drift.class).list();
    }
}
