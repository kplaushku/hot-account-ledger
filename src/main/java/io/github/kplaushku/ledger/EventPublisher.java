package io.github.kplaushku.ledger;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Publishes transfers from the outbox at least once, as CloudEvents batches. */
@Component
@ConditionalOnProperty("ledger.events.url")
class EventPublisher {

    private static final Logger log = LoggerFactory.getLogger(EventPublisher.class);
    private static final String TYPE = "io.github.kplaushku.ledger.transfer.posted";
    private static final int BATCH = 100;
    private static final long ADVISORY_LOCK = 4_242_001;

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final JsonMapper json;
    private final URI endpoint;
    private final String source;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    EventPublisher(JdbcClient jdbc, TransactionTemplate transaction, JsonMapper json, MeterRegistry metrics,
            @Value("${ledger.events.url}") URI endpoint, @Value("/${spring.application.name}") String source) {
        if (endpoint.getHost() == null || !String.valueOf(endpoint.getScheme()).matches("https?")) {
            throw new IllegalArgumentException("ledger.events.url must be an absolute http or https URL");
        }
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.json = json;
        this.endpoint = endpoint;
        this.source = source;
        Gauge.builder("ledger.outbox.age", this, EventPublisher::ageOfOldestEvent).baseUnit("seconds")
                .description("How long the oldest unpublished event has been waiting").register(metrics);
    }

    record Event(String specversion, String type, String source, String id, Instant time, Transfer data) {
    }

    @Scheduled(fixedDelay = 500)
    void publishPending() {
        try {
            while (publishBatch() > 0) {
                // until the outbox is empty
            }
        } catch (UncheckedIOException | DataAccessException | TransactionException e) {
            log.warn("Events are waiting, will try again: {}", e.getMessage());
        }
    }

    /** The advisory lock lives as long as the transaction, which stays open during the request. */
    int publishBatch() {
        return transaction.execute(status -> {
            // separate statement, the read must start after the lock is held
            boolean active = jdbc.sql("select pg_try_advisory_xact_lock(?)")
                    .param(ADVISORY_LOCK).query(Boolean.class).single();
            List<Transfer> batch = active ? nextBatch() : List.of();
            if (!batch.isEmpty()) {
                send(batch);
                jdbc.sql("delete from outbox where transfer_id = any (?)")
                        .param(batch.stream().map(Transfer::id).toArray(Long[]::new)).update();
            }
            return batch.size();
        });
    }

    private List<Transfer> nextBatch() {
        return jdbc.sql("""
                select t.id, t.created_at, array_agg(p.account_id order by p.id) as accounts,
                       array_agg(p.amount order by p.id) as amounts
                  from (select transfer_id from outbox order by transfer_id limit ?) o
                  join transfer t on t.id = o.transfer_id
                  join posting p on p.transfer_id = t.id
                 group by t.id
                 order by t.id
                """).param(BATCH).query((row, n) -> transfer(row)).list();
    }

    private static Transfer transfer(ResultSet row) throws SQLException {
        String[] accounts = (String[]) row.getArray("accounts").getArray();
        Long[] amounts = (Long[]) row.getArray("amounts").getArray();
        return new Transfer(row.getLong("id"), row.getObject("created_at", OffsetDateTime.class).toInstant(),
                IntStream.range(0, accounts.length).mapToObj(i -> new Posting(accounts[i], amounts[i])).toList());
    }

    private void send(List<Transfer> batch) {
        List<Event> events = batch.stream().map(t ->
                new Event("1.0", TYPE, source, Long.toString(t.id()), t.createdAt(), t)).toList();
        HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/cloudevents-batch+json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(events))).build();
        try {
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status / 100 != 2) {
                throw new IOException("the endpoint answered " + status);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("stopped while publishing, the events will be sent again", e);
        }
    }

    private double ageOfOldestEvent() {
        return jdbc.sql("""
                select extract(epoch from clock_timestamp() - t.created_at)
                  from outbox o join transfer t on t.id = o.transfer_id
                 order by o.transfer_id limit 1
                """).query(Double.class).optional().orElse(0.0);
    }
}
