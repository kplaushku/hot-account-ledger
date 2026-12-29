package io.github.kplaushku.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

class SchemaTest {

    @AutoClose
    static final HikariDataSource pool = TestDatabase.create();
    static final JdbcTemplate sql = new JdbcTemplate(pool);
    static long transfer;

    @BeforeAll
    static void oneValidTransfer() {
        sql.execute("""
                insert into account (id, currency, min_balance, balance)
                values ('alice', 'EUR', 0, 100), ('bob', 'EUR', 0, 0), ('dora', 'USD', 0, 0);
                insert into account (id, currency) values ('fees', 'EUR');
                """);
        transfer = insertTransfer(2, "('alice', -10), ('fees', 10)");
    }

    @Test
    void acceptsPostingsThatSumToZero() {
        assertThat(insertTransfer(3, "('alice', -10), ('bob', 9), ('fees', 1)")).isPositive();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "('alice', -10), ('bob', 9)",
        "('alice', -10), ('bob', 9), ('fees', 1)",
        "('alice', -10), ('dora', 10)",
    })
    void rejectsATransferOfTwoPostingsThatDoesNotBalance(String postings) {
        assertThatThrownBy(() -> insertTransfer(2, postings)).hasMessageContaining("does not balance");
    }

    @Test
    void rejectsATransferWithoutPostings() {
        assertThatThrownBy(() -> sql.execute("""
                insert into transfer (idempotency_key, request_hash, posting_count) values ('empty', '', 2)
                """)).hasMessageContaining("does not balance");
    }

    @Test
    void rejectsPostingsAddedToATransferThatExists() {
        assertThatThrownBy(() -> sql.execute("""
                insert into posting (transfer_id, account_id, amount) values (%d, 'alice', -5), (%d, 'fees', 5)
                """.formatted(transfer, transfer))).hasMessageContaining("does not balance");
    }

    @Test
    void rejectsAPostingToAnUnknownAccount() {
        assertThatThrownBy(() -> insertTransfer(2, "('alice', -10), ('nobody', 10)"))
                .hasMessageContaining("posting_account_id_fkey");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "update posting set amount = 1",
        "delete from posting",
        "truncate posting",
        "update transfer set posting_count = 3",
        "delete from transfer",
        "truncate transfer cascade",
        "update account set currency = 'USD' where id = 'alice'",
        "update account set min_balance = -100 where id = 'alice'",
        "delete from account where id = 'bob'",
        "truncate account cascade",
    })
    void rejectsRewritingHistory(String statement) {
        assertThatThrownBy(() -> sql.execute(statement)).hasMessageContaining("is not allowed");
    }

    @Test
    void rejectsABalanceBelowTheFloor() {
        assertThatThrownBy(() -> sql.execute("update account set balance = -1 where id = 'bob'"))
                .hasMessageContaining("balance_not_below_floor");
    }

    private static long insertTransfer(int postingCount, String postings) {
        return sql.queryForObject("""
                with t as (insert into transfer (idempotency_key, request_hash, posting_count)
                           values (gen_random_uuid(), '', %d) returning id),
                     p as (insert into posting (transfer_id, account_id, amount)
                           select t.id, x.* from t, (values %s) as x)
                select id from t
                """.formatted(postingCount, postings), Long.class);
    }
}
