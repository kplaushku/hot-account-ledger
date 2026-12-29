package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.TransfersTest.postings;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BalanceSnapshotsTest {

    @AutoClose
    final TestLedger ledger = new TestLedger();
    @AutoClose
    final ExecutorService threads = Executors.newCachedThreadPool();
    final BalanceSnapshots snapshots = new BalanceSnapshots(ledger.jdbc);

    @BeforeEach
    void accounts() {
        ledger.accounts.open("bank", "EUR", null);
        ledger.accounts.open("fees", "EUR", null);
        ledger.accounts.open("alice", "EUR", 0L);
    }

    @Test
    void aBalanceIsTheSnapshotPlusThePostingsAfterIt() {
        payFee("1", 5);
        payFee("2", 6);
        snapshots.advance();
        payFee("3", 7);
        snapshots.advance();

        assertThat(snapshot("fees")).isEqualTo(11);
        assertThat(ledger.balance("fees")).isEqualTo(18);
        assertThat(ledger.jdbc.sql("select account_id from balance_snapshot order by 1").query(String.class).list())
                .as("accounts with a snapshot").containsExactly("bank", "fees");

        snapshots.advance();
        assertThat(snapshot("fees")).isEqualTo(18);
        assertThat(ledger.balance("fees")).isEqualTo(18);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPostingThatCommitsLateUnderALowerIdIsNotLost(boolean slowBeginsFirst) throws Exception {
        CountDownLatch slowHasPosted = new CountDownLatch(1);
        CountDownLatch slowMayCommit = new CountDownLatch(1);
        Runnable slow = () -> ledger.transaction.executeWithoutResult(open -> {
            payFee("slow", 1);
            slowHasPosted.countDown();
            await(slowMayCommit);
        });
        Future<?> slowTransfer = ledger.transaction.execute(open -> {
            if (!slowBeginsFirst) {
                ledger.jdbc.sql("select pg_current_xact_id()::text").query(String.class).single();
            }
            Future<?> running = threads.submit(slow);
            await(slowHasPosted);
            payFee("fast", 10);
            return running;
        });
        for (int run = 0; run < 3; run++) {
            snapshots.advance();
            assertThat(ledger.balance("fees")).as("while the slow transfer is open").isEqualTo(10);
        }
        slowMayCommit.countDown();
        slowTransfer.get(10, TimeUnit.SECONDS);
        assertThat(ledger.balance("fees")).as("once it has committed").isEqualTo(11);

        snapshots.advance();
        assertThat(snapshot("fees")).isEqualTo(11);
        assertThat(ledger.balance("fees")).isEqualTo(11);
        ledger.assertInvariants();
    }

    @Test
    void readersNeverSeeAFeeDisappearWhileTwoInstancesTakeSnapshots() throws Exception {
        AtomicBoolean done = new AtomicBoolean();
        List<Future<?>> background = new ArrayList<>();
        for (BalanceSnapshots instance : List.of(snapshots, new BalanceSnapshots(ledger.jdbc))) {
            background.add(threads.submit(() -> {
                while (!done.get()) {
                    instance.advance();
                }
            }));
        }
        background.add(threads.submit(() -> {
            long before = 0;
            while (!done.get()) {
                long now = ledger.balance("fees");
                assertThat(now).isGreaterThanOrEqualTo(before);
                before = now;
                assertThat(ledger.reconciliation.findDrift()).isEmpty();
            }
        }));
        try {
            for (Future<?> client : IntStream.range(0, 8).mapToObj(client -> threads.submit(() -> {
                for (int i = 0; i < 100; i++) {
                    payFee(client + "-" + i, 1);
                }
            })).toList()) {
                client.get(60, TimeUnit.SECONDS);
            }
        } finally {
            done.set(true);
        }
        for (Future<?> loop : background) {
            loop.get(10, TimeUnit.SECONDS);
        }
        assertThat(ledger.balance("fees")).isEqualTo(800);
        assertThat(snapshot("fees")).as("snapshots kept up").isPositive();
        ledger.assertInvariants();
    }

    private void payFee(String key, int amount) {
        ledger.transfers.post(key, postings("bank", -amount, "fees", amount));
    }

    private long snapshot(String account) {
        return ledger.jdbc.sql("select balance from balance_snapshot where account_id = ?").param(account)
                .query(Long.class).single();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
