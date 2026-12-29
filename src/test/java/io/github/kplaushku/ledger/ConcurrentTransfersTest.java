package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.TransfersTest.postings;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ConcurrentTransfersTest {

    private static final int THREADS = 16;
    private static final int CUSTOMERS = 8;

    @AutoClose
    final TestLedger ledger = new TestLedger();
    @AutoClose
    final ExecutorService threads = Executors.newFixedThreadPool(THREADS);

    @BeforeEach
    void accounts() {
        ledger.accounts.open("bank", "EUR", null);
        ledger.accounts.open("fees", "EUR", null);
        ledger.accounts.open("fees-with-floor", "EUR", 0L);
        for (int i = 0; i < CUSTOMERS; i++) {
            ledger.accounts.open("c" + i, "EUR", 0L);
            ledger.transfers.post(postings("bank", -500, "c" + i, 500));
        }
    }

    @Test
    void transfersThatPayTheSameOpenAccountDoNotWaitForEachOther() throws Exception {
        ledger.transaction.execute(stillOpen -> {
            ledger.transfers.post(postings("c0", -10, "c1", 9, "fees", 1));

            Future<Transfer> other = threads.submit(() -> ledger.transfers.post(postings("c2", -10, "c3", 9, "fees", 1)));
            assertThat(other).succeedsWithin(5, TimeUnit.SECONDS);
            return null;
        });
        assertThat(ledger.balance("fees")).isEqualTo(2);
    }

    @Test
    void transfersThatPayTheSameAccountWithAFloorDoWait() throws Exception {
        Future<Transfer> other = ledger.transaction.execute(stillOpen -> {
            ledger.transfers.post(postings("c0", -10, "c1", 9, "fees-with-floor", 1));

            Future<Transfer> waiting =
                    threads.submit(() -> ledger.transfers.post(postings("c2", -10, "c3", 9, "fees-with-floor", 1)));
            assertThatThrownBy(() -> waiting.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            return waiting;
        });
        assertThat(other).succeedsWithin(5, TimeUnit.SECONDS);
        assertThat(ledger.balance("fees-with-floor")).isEqualTo(2);
    }

    @Test
    void randomTransfersKeepTheInvariants() {
        long seed = System.nanoTime();
        AtomicInteger posted = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        List<Future<?>> workers = new ArrayList<>();
        for (int worker = 0; worker < THREADS; worker++) {
            Random random = new Random(seed + worker);
            workers.add(threads.submit(() -> {
                for (int i = 0; i < 200; i++) {
                    try {
                        ledger.transfers.post(randomTransfer(random));
                        posted.incrementAndGet();
                    } catch (LedgerException e) {
                        assertThat(e.reason).isEqualTo(LedgerException.Reason.INSUFFICIENT_FUNDS);
                        refused.incrementAndGet();
                    }
                }
            }));
        }
        assertThat(workers).as("seed %d", seed).allSatisfy(worker -> assertThat(worker).succeedsWithin(60, TimeUnit.SECONDS));

        assertThat(posted).as("posted").hasPositiveValue();
        assertThat(refused).as("refused").hasPositiveValue();
        assertThat(ledger.jdbc.sql("select count(*) from transfer").query(Integer.class).single())
                .isEqualTo(CUSTOMERS + posted.get());
        ledger.assertInvariants();
    }

    private static List<Posting> randomTransfer(Random random) {
        int from = random.nextInt(CUSTOMERS);
        int to = (from + 1 + random.nextInt(CUSTOMERS - 1)) % CUSTOMERS;
        int amount = 1 + random.nextInt(300);
        return postings("c" + from, -amount - 2, "c" + to, amount, "fees", 1, "fees-with-floor", 1);
    }
}
