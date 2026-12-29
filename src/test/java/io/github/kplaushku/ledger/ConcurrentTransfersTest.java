package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.TransfersTest.postings;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ConcurrentTransfersTest {

    private static final int THREADS = 16;
    private static final int CUSTOMERS = 8;
    private static final int KEYS = 300;
    private static final int CALLS = 1500;

    @AutoClose
    final TestLedger ledger = new TestLedger();
    @AutoClose
    final ExecutorService threads = Executors.newFixedThreadPool(THREADS + 1);

    @BeforeEach
    void accounts() {
        ledger.accounts.open("bank", "EUR", null);
        ledger.accounts.open("fees", "EUR", null);
        ledger.accounts.open("fees-with-floor", "EUR", 0L);
        for (int i = 0; i < CUSTOMERS; i++) {
            ledger.accounts.open("c" + i, "EUR", 0L);
            ledger.transfers.post("open-" + i, postings("bank", -500, "c" + i, 500));
        }
    }

    @Test
    void transfersThatPayTheSameOpenAccountDoNotWaitForEachOther() {
        ledger.transaction.execute(stillOpen -> {
            ledger.transfers.post("first", postings("c0", -10, "c1", 9, "fees", 1));

            Future<Transfer> other = threads.submit(
                    () -> ledger.transfers.post("second", postings("c2", -10, "c3", 9, "fees", 1)));
            assertThat(other).succeedsWithin(5, TimeUnit.SECONDS);
            return null;
        });
        assertThat(ledger.balance("fees")).isEqualTo(2);
    }

    @Test
    void transfersThatPayTheSameAccountWithAFloorDoWait() {
        Future<Transfer> other = ledger.transaction.execute(stillOpen -> {
            ledger.transfers.post("first", postings("c0", -10, "c1", 9, "fees-with-floor", 1));

            Future<Transfer> waiting = threads.submit(
                    () -> ledger.transfers.post("second", postings("c2", -10, "c3", 9, "fees-with-floor", 1)));
            assertThatThrownBy(() -> waiting.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            return waiting;
        });
        assertThat(other).succeedsWithin(5, TimeUnit.SECONDS);
        assertThat(ledger.balance("fees-with-floor")).isEqualTo(2);
    }

    @Test
    void aRepeatedKeyGetsOneAnswerFromManyThreads() throws Exception {
        postRandomTransfers();
        assertThat(ledger.unanswered).hasValue(0);
    }

    @Test
    void aRepeatedKeyGetsOneAnswerWhileConnectionsAreKilled() throws Exception {
        AtomicBoolean done = new AtomicBoolean();
        Future<?> killing = threads.submit(() -> {
            while (!done.get()) {
                ledger.killer.sql("""
                        with sessions as (
                            select pid from pg_stat_activity
                             where datname = current_database() and pid <> pg_backend_pid()
                        ), victim as (
                            select pid from sessions
                             where (select count(*) from sessions) > 8
                             order by random() limit 1
                        )
                        select pg_terminate_backend(pid) from victim
                        """).query(Boolean.class).optional();
                TimeUnit.MILLISECONDS.sleep(5);
            }
            return null;
        });
        try {
            postRandomTransfers();
        } finally {
            done.set(true);
        }
        assertThat(killing).succeedsWithin(5, TimeUnit.SECONDS);
        assertThat(ledger.unanswered).as("calls that lost their connection").hasPositiveValue();
    }

    private void postRandomTransfers() throws Exception {
        long seed = System.nanoTime();
        List<List<Posting>> transfers = new Random(seed).ints(KEYS, 0, Integer.MAX_VALUE)
                .mapToObj(n -> randomTransfer(new Random(n))).toList();
        Map<Integer, Set<Object>> answers = new ConcurrentHashMap<>();

        List<Callable<Void>> clients = IntStream.range(0, THREADS).<Callable<Void>>mapToObj(client -> () -> {
            Random random = new Random(seed + client);
            for (int i = 0; i < CALLS / THREADS; i++) {
                int key = random.nextInt(KEYS);
                Object answer = answer("key-" + key, transfers.get(key));
                answers.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet()).add(answer);
            }
            return null;
        }).toList();
        assertThat(threads.invokeAll(clients, 60, TimeUnit.SECONDS)).as("clients, seed %d", seed)
                .allSatisfy(client -> assertThat(client).succeedsWithin(Duration.ZERO));

        assertThat(answers.values()).as("answers per key, seed %d", seed).allSatisfy(set -> assertThat(set).hasSize(1));
        assertThat(answers.values()).as("both outcomes")
                .anySatisfy(set -> assertThat(set).hasOnlyElementsOfType(Transfer.class))
                .anySatisfy(set -> assertThat(set).hasOnlyElementsOfType(String.class));
        assertThat(ledger.jdbc.sql("select count(*) from transfer").query(Integer.class).single())
                .isEqualTo(CUSTOMERS + answers.size());
        ledger.assertInvariants();
    }

    private Object answer(String key, List<Posting> postings) {
        try {
            return ledger.postUntilAnswered(key, postings);
        } catch (LedgerException e) {
            assertThat(e.reason).isEqualTo(LedgerException.Reason.INSUFFICIENT_FUNDS);
            return e.getMessage();
        }
    }

    private static List<Posting> randomTransfer(Random random) {
        int from = random.nextInt(CUSTOMERS);
        int to = (from + 1 + random.nextInt(CUSTOMERS - 1)) % CUSTOMERS;
        int amount = 1 + random.nextInt(300);
        return postings("c" + from, -amount - 1, "c" + to, amount, "fees", 1);
    }
}
