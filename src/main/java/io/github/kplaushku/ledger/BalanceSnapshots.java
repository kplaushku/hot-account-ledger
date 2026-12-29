package io.github.kplaushku.ledger;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Balance snapshots for accounts without a floor, see docs/decisions/0002. */
@Component
class BalanceSnapshots {

    private final JdbcClient jdbc;
    private Boundary pending;

    BalanceSnapshots(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private record Boundary(long postingId, String transactionId) {
    }

    @Scheduled(fixedDelay = 1000)
    void advance() {
        if (pending == null) {
            pending = pick();
        } else if (isFinal(pending)) {
            store(pending.postingId());
            pending = pick();
        }
    }

    /** The new transaction id is higher than any that can still commit a lower posting id. */
    private Boundary pick() {
        return jdbc.sql("""
                select coalesce(max(id), 0) as posting_id, pg_current_xact_id()::text as transaction_id from posting
                """).query(Boundary.class).single();
    }

    private boolean isFinal(Boundary boundary) {
        return jdbc.sql("select pg_snapshot_xmin(pg_current_snapshot()) >= cast(? as xid8)")
                .param(boundary.transactionId()).query(Boolean.class).single();
    }

    /** Writes absolute sums, so concurrent runs are harmless. */
    private void store(long postingId) {
        jdbc.sql("""
                insert into balance_snapshot as stored (account_id, posting_id, balance)
                select a.id, :postingId, coalesce(s.balance, 0) + recent.amount
                  from account a
                  left join balance_snapshot s on s.account_id = a.id
                 cross join lateral (
                       select sum(amount) as amount from posting
                        where account_id = a.id and id > coalesce(s.posting_id, 0) and id <= :postingId) recent
                 where a.min_balance is null and recent.amount is not null
                 order by a.id
                on conflict (account_id) do update set posting_id = excluded.posting_id, balance = excluded.balance
                 where stored.posting_id < excluded.posting_id
                """).param("postingId", postingId).update();
    }
}
