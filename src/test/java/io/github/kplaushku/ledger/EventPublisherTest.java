package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.TransfersTest.postings;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class EventPublisherTest {

    private static final int CUSTOMERS = 4;

    @AutoClose
    final TestLedger ledger = new TestLedger();
    @AutoClose
    final RecordingEndpoint endpoint;
    @AutoClose
    final ExecutorService threads = Executors.newCachedThreadPool();
    final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    final EventPublisher publisher;

    EventPublisherTest() throws Exception {
        endpoint = new RecordingEndpoint();
        publisher = publisher(endpoint.uri());
    }

    @BeforeEach
    void accounts() {
        ledger.accounts.open("bank", "EUR", null);
        ledger.accounts.open("fees", "EUR", null);
        for (int i = 0; i < CUSTOMERS; i++) {
            ledger.accounts.open("c" + i, "EUR", 0L);
        }
    }

    @Test
    void publishesATransferAsACloudEventAndThenForgetsIt() {
        Transfer transfer = ledger.transfers.post("k", postings("bank", -100, "c0", 99, "fees", 1));
        assertThatThrownBy(() -> ledger.transfers.post("refused", postings("c0", -100, "c1", 100)));
        assertThat(metrics.get("ledger.outbox.age").gauge().value()).isPositive();

        publisher.publishPending();
        publisher.publishPending();

        assertThat(endpoint.contentTypes).containsExactly("application/cloudevents-batch+json");
        assertThat(endpoint.events).singleElement().hasToString("""
                {"specversion":"1.0","type":"io.github.kplaushku.ledger.transfer.posted","source":"/test","id":"%1$d",\
                "time":"%2$s","data":{"id":%1$d,"createdAt":"%2$s","postings":[{"account":"bank","amount":-100},\
                {"account":"c0","amount":99},{"account":"fees","amount":1}]}}""".formatted(
                transfer.id(), transfer.createdAt()));
        assertThat(metrics.get("ledger.outbox.age").gauge().value()).isZero();
    }

    @Test
    void publishesATransferThatCommitsAfterOneWithAHigherId() {
        List<Long> ids = ledger.transaction.execute(stillOpen -> {
            long slow = ledger.transfers.post("slow", postings("bank", -1, "c0", 1)).id();
            long fast = join(threads.submit(() -> ledger.transfers.post("fast", postings("bank", -1, "c1", 1)))).id();
            join(threads.submit(publisher::publishPending));
            assertThat(endpoint.firstDeliveries()).containsExactly(fast);
            return List.of(slow, fast);
        });
        publisher.publishPending();

        assertThat(ids.get(0)).isLessThan(ids.get(1));
        assertThat(endpoint.firstDeliveries()).containsExactly(ids.get(1), ids.get(0));
    }

    @Test
    void sendsTheSameEventAgainAfterACrashBetweenPublishAndAcknowledge() {
        ledger.transfers.post("k", postings("bank", -1, "c0", 1));
        AtomicInteger requests = new AtomicInteger();
        endpoint.status = () -> {
            if (requests.incrementAndGet() == 1) {
                assertThat(killActivePublisher()).isEqualTo(1);
            }
            return 204;
        };
        publisher.publishPending();
        publisher.publishPending();
        publisher.publishPending();

        assertThat(endpoint.events).hasSize(2);
        assertThat(endpoint.events.get(1)).isEqualTo(endpoint.events.get(0));
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 400, 500})
    void keepsEventsAndTheirOrderWhileTheEndpointFails(int failure) {
        endpoint.status = () -> failure;
        List<Long> ids = IntStream.range(0, 3)
                .mapToObj(i -> ledger.transfers.post("k" + i, postings("bank", -1, "c0", 1)).id()).toList();
        publisher.publishPending();
        endpoint.events.clear();

        endpoint.status = () -> 204;
        publisher.publishPending();
        assertThat(endpoint.firstDeliveries()).isEqualTo(ids);
        assertThat(endpoint.events).hasSize(3);
    }

    @Test
    void aSecondPublisherWaitsForItsTurnAndTakesOver() throws Exception {
        ledger.transfers.post("k", postings("bank", -1, "c0", 1));
        CountDownLatch sending = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        endpoint.status = () -> {
            sending.countDown();
            join(threads.submit(() -> answer.await(5, TimeUnit.SECONDS)));
            return 204;
        };
        Future<?> first = threads.submit(publisher::publishPending);
        assertThat(sending.await(5, TimeUnit.SECONDS)).isTrue();

        EventPublisher second = publisher(endpoint.uri());
        assertThat(second.publishBatch()).isZero();
        answer.countDown();
        join(first);
        ledger.transfers.post("k2", postings("bank", -1, "c0", 1));
        assertThat(second.publishBatch()).isEqualTo(1);
        assertThat(endpoint.events).hasSize(2);
    }

    @Test
    void losesNothingAndKeepsTheOrderOfEveryAccountWithAFloor() {
        long seed = System.nanoTime();
        for (int i = 0; i < CUSTOMERS; i++) {
            ledger.transfers.post("open-" + i, postings("bank", -100_000, "c" + i, 100_000));
        }
        AtomicBoolean done = new AtomicBoolean();
        List<Future<?>> background = new ArrayList<>();
        background.add(threads.submit(() -> {
            while (!done.get()) {
                killActivePublisher();
                TimeUnit.MILLISECONDS.sleep(20);
            }
            return null;
        }));
        for (int i = 0; i < 2; i++) {
            EventPublisher own = publisher(endpoint.uri());
            background.add(threads.submit(() -> {
                while (!done.get()) {
                    own.publishPending();
                    TimeUnit.MILLISECONDS.sleep(5);
                }
                return null;
            }));
        }
        try {
            IntStream.range(0, 8).mapToObj(client -> threads.submit(() -> {
                Random random = new Random(seed + client);
                for (int i = 0; i < 50; i++) {
                    int from = random.nextInt(CUSTOMERS);
                    ledger.postUntilAnswered(client + "-" + i,
                            postings("c" + from, -11, "c" + (from + 1) % CUSTOMERS, 10, "fees", 1));
                }
            })).toList().forEach(EventPublisherTest::join);
        } finally {
            done.set(true);
        }
        background.forEach(EventPublisherTest::join);
        publisher.publishPending();

        List<Long> delivered = endpoint.firstDeliveries();
        assertThat(delivered).containsExactlyInAnyOrderElementsOf(
                ledger.jdbc.sql("select id from transfer").query(Long.class).list());
        for (int i = 0; i < CUSTOMERS; i++) {
            List<Long> committed = ledger.jdbc.sql("select transfer_id from posting where account_id = ? order by id")
                    .param("c" + i).query(Long.class).list();
            assertThat(delivered.stream().filter(new HashSet<>(committed)::contains)).as("c%d, seed %d", i, seed)
                    .containsExactlyElementsOf(committed);
        }
        Map<String, Long> versions = endpoint.events.stream().distinct()
                .collect(Collectors.groupingBy(event -> event.at("/id").asString(), Collectors.counting()));
        assertThat(versions.values()).as("versions of one event").containsOnly(1L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "events", "//example.com/events", "ftp://example.com/events", "http:///events"})
    void rejectsAnEndpointThatIsNotHttp(String url) {
        assertThatThrownBy(() -> publisher(URI.create(url))).hasMessageContaining("absolute http or https URL");
    }

    private EventPublisher publisher(URI uri) {
        return new EventPublisher(ledger.jdbc, ledger.transaction, JsonMapper.shared(), metrics, uri, "/test");
    }

    private int killActivePublisher() {
        return ledger.killer.sql("""
                select pg_terminate_backend(l.pid) from pg_locks l join pg_database d on d.oid = l.database
                 where l.locktype = 'advisory' and l.granted and d.datname = current_database()
                """).query(Boolean.class).list().size();
    }

    private static <T> T join(Future<T> future) {
        try {
            return future.get(60, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
