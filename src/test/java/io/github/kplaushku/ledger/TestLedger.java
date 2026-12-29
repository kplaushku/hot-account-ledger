package io.github.kplaushku.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

final class TestLedger implements AutoCloseable {

    final HikariDataSource pool = TestDatabase.create();
    final JdbcClient jdbc = JdbcClient.create(pool);
    final TransactionTemplate transaction = new TransactionTemplate(new JdbcTransactionManager(pool));
    final Accounts accounts = new Accounts(jdbc);
    final Transfers transfers = new Transfers(jdbc, transaction);
    final Reconciliation reconciliation = new Reconciliation(jdbc);

    private final SingleConnectionDataSource outsideThePool = new SingleConnectionDataSource(
            pool.getJdbcUrl(), pool.getUsername(), pool.getPassword(), true);
    final JdbcClient killer = JdbcClient.create(outsideThePool);

    final AtomicInteger unanswered = new AtomicInteger();

    Transfer postUntilAnswered(String key, List<Posting> postings) {
        while (true) {
            try {
                return transfers.post(key, postings);
            } catch (DataAccessResourceFailureException | TransactionException e) {
                if (Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                unanswered.incrementAndGet();
            }
        }
    }

    long balance(String account) {
        return accounts.find(account).balance();
    }

    void assertInvariants() {
        assertThat(jdbc.sql("select coalesce(sum(amount), 0) from posting").query(Long.class).single())
                .as("sum of all postings").isZero();
        assertThat(jdbc.sql("select id from account where balance < min_balance").query(String.class).list())
                .as("accounts below their floor").isEmpty();
        assertThat(reconciliation.findDrift()).as("balances that are not the sum of their postings").isEmpty();
    }

    @Override
    public void close() {
        outsideThePool.destroy();
        pool.close();
    }
}
