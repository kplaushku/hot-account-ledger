package io.github.kplaushku.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class TestLedger implements AutoCloseable {

    final HikariDataSource pool = TestDatabase.create();
    final JdbcClient jdbc = JdbcClient.create(pool);
    final TransactionTemplate transaction = new TransactionTemplate(new JdbcTransactionManager(pool));
    final Accounts accounts = new Accounts(jdbc);
    final Transfers transfers = new Transfers(jdbc, transaction);

    long balance(String account) {
        return accounts.find(account).balance();
    }

    void assertInvariants() {
        assertThat(jdbc.sql("select coalesce(sum(amount), 0) from posting").query(Long.class).single())
                .as("sum of all postings").isZero();
        assertThat(jdbc.sql("select id from account where balance < min_balance").query(String.class).list())
                .as("accounts below their floor").isEmpty();
        assertThat(jdbc.sql("""
                select id from account
                 where balance <> (select coalesce(sum(amount), 0) from posting where account_id = account.id)
                """).query(String.class).list()).as("accounts whose balance is not the sum of their postings").isEmpty();
    }

    @Override
    public void close() {
        pool.close();
    }
}
