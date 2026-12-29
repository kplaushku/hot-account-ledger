package io.github.kplaushku.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.hikari.connection-init-sql=set lock_timeout = '200ms'")
@AutoConfigureRestTestClient
class HttpApiTest {

    @Autowired
    RestTestClient http;
    @Autowired
    JdbcTemplate sql;
    @Autowired
    TransactionTemplate transaction;

    final String test = UUID.randomUUID().toString();
    final String key = "key:" + test;
    final String bank = "bank:" + test;
    final String fees = "fees:" + test;
    final String alice = "alice:" + test;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestDatabase.configure(registry);
    }

    @BeforeEach
    void accounts() {
        assertThat(open(bank, "{'currency': 'EUR', 'minBalance': null}").status()).isEqualTo(201);
        assertThat(open(fees, "{'currency': 'EUR', 'minBalance': null}").status()).isEqualTo(201);
        assertThat(open(alice, "{'currency': 'EUR', 'minBalance': 0}").status()).isEqualTo(201);
    }

    @Test
    void anAccountCanBeOpenedTwiceButNotRedefined() {
        Reply again = open(alice, "{'currency': 'EUR', 'minBalance': 0}");
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.body().toString())
                .isEqualTo(json("{'id':'%s','currency':'EUR','minBalance':0,'balance':0}".formatted(alice)));

        assertProblem(open(alice, "{'currency': 'EUR', 'minBalance': null}"), 409, "account-defined-differently",
                "is open with currency EUR and minBalance 0, which never change. Use another id.");
        assertProblem(open(alice, "{'currency': 'USD', 'minBalance': 0}"), 409, "account-defined-differently", "EUR");
    }

    @Test
    void aRepeatedTransferGetsTheSameAnswer() {
        Reply first = transfer(key, bank, -1000, alice, 990, fees, 10);
        Reply again = transfer(key, bank, -1000, alice, 990, fees, 10);

        assertThat(first.status()).isEqualTo(201);
        assertThat(first.body().at("/postings/1").toString())
                .isEqualTo(json("{'account':'%s','amount':990}".formatted(alice)));
        assertThat(again).isEqualTo(first);
        assertThat(get("/accounts/" + alice).body().at("/balance").asInt()).isEqualTo(990);
        assertThat(get("/accounts/" + fees).body().at("/balance").asInt()).isEqualTo(10);
    }

    @Test
    void refusalsAreProblemDetails() {
        transfer(key, bank, -5, alice, 5);
        open("dora:" + test, "{'currency': 'USD', 'minBalance': 0}");

        assertProblem(transfer(key, bank, -6, alice, 6), 409, "key-reused", "Use a new key");
        assertProblem(transfer("1:" + test, alice, -6, bank, 6), 422, "insufficient-funds",
                "Account " + alice + " has 5 and a floor of 0, so it cannot pay 6.");
        assertProblem(transfer("2:" + test, alice, -1, "nobody", 1), 422, "unknown-account", "Account nobody");
        assertProblem(transfer("3:" + test, alice, -1, "dora:" + test, 1), 422, "mixed-currencies", "EUR and USD");
        assertProblem(get("/accounts/nobody"), 404, "account-not-found", "Account nobody");
        assertProblem(get("/accounts/nobody/postings"), 404, "account-not-found", "Account nobody");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {'postings': [{'account': 'a', 'amount': -10.5}, {'account': 'b', 'amount': 10.5}]} | postings[0].amount
            {'postings': [{'account': 'a', 'amount': '-10'}, {'account': 'b', 'amount': 10}]}   | postings[0].amount
            {'postings': [{'account': 'a', 'amount': -10}, {'account': 'b'}]}                   | postings[1].amount
            {'postings': [{'account': 'a', 'amount': -10}, {'account': 'b', 'amount': null}]}   | postings[1].amount
            {'postings': [{'account': 'a', 'amount': -10, 'note': ''}]}                         | postings[0].note
            {'postings': [{'account': 'a', 'amount': -1, 'amount': -2}]}                        | Duplicate
            {'postings': [{'account': 'a', 'amount': 99999999999999999999}]}                    | out of range
            {'postings': [{'account': 'a', 'amount': -10}, {'account': 'b', 'amount': 9}]}      | must sum to 0
            {'postings': null}                                                                  | 2 to 100 postings
            {'postings': [                                                                      | end-of-input
            """)
    void rejectsBodiesThatAreNotATransfer(String body, String detail) {
        assertProblem(post(key, body), 400, "invalid-request", detail);
    }

    @Test
    void anAccountWithoutAFloorHasToBeAskedFor() {
        String id = "x:" + test;
        assertProblem(open(id, "{'currency': 'EUR', 'minBalanc': 0}"), 400, "invalid-request", "minBalance: missing");
        assertProblem(open(id, "{'currency': 'EUR'}"), 400, "invalid-request", "minBalance: missing");
        assertProblem(open(id, "{'currency': 'EUR', 'minBalance': 1}"), 400, "invalid-request", "opens empty");
        assertProblem(open(id, "{'currency': 'eur', 'minBalance': 0}"), 400, "invalid-request", "capital letters");
        assertProblem(open("X", "{'currency': 'EUR', 'minBalance': 0}"), 400, "invalid-request", "lower case letters");
    }

    @Test
    void rejectsAMissingKeyAndABodyThatIsTooLong() {
        String body = "{'postings': [{'account': 'a', 'amount': -10}, {'account': 'b', 'amount': 10}]}";
        assertProblem(send(http.post().uri("/transfers"), body), 400, "invalid-request", "The Idempotency-Key is 1 to");
        assertProblem(post(key, body + " ".repeat(70_000)), 400, "invalid-request", "65536");
    }

    @Test
    void listsPostingsNewestFirstWithACursor() {
        for (int amount = 1; amount <= 5; amount++) {
            transfer(amount + ":" + test, bank, -amount, alice, amount);
        }
        Reply all = get("/accounts/" + alice + "/postings");
        assertThat(amounts(all)).containsExactly(5, 4, 3, 2, 1);
        assertThat(all.body().at("/postings/0/createdAt").asString()).endsWith("Z");

        Reply first = get("/accounts/" + alice + "/postings?limit=2");
        Reply second = get(first.body().at("/next").asString());
        Reply third = get(second.body().at("/next").asString());
        assertThat(List.of(amounts(first), amounts(second), amounts(third)))
                .containsExactly(List.of(5, 4), List.of(3, 2), List.of(1));
        assertThat(third.body().at("/next").isNull()).isTrue();
        assertProblem(get("/accounts/" + alice + "/postings?limit=0"), 400, "invalid-request", "from 1 to 500");
    }

    @Test
    void aTransferThatWaitsTooLongIsUnavailableAndItsRetrySucceeds() {
        transaction.executeWithoutResult(stillOpen -> {
            sql.queryForList("select from account where id = ? for no key update", alice);
            assertProblem(transfer(key, bank, -1, alice, 1), 503, "unavailable", "with the same Idempotency-Key");
        });
        assertThat(transfer(key, bank, -1, alice, 1).status()).isEqualTo(201);
    }

    @Test
    void aBalanceFailsRatherThanWrapAround() {
        sql.update("update account set balance = ? where id = ?", Long.MAX_VALUE, alice);

        assertProblem(transfer(key, bank, -1, alice, 1), 500, "unexpected", "The log of the service");
        assertThat(get("/accounts/" + alice).body().at("/balance").asLong()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void reportsHealthAndMetrics() {
        assertThat(get("/actuator/health").body().at("/status").asString()).isEqualTo("UP");
        assertThat(http.get().uri("/actuator/prometheus").exchange().expectBody(String.class).returnResult()
                .getResponseBody()).contains("hikaricp_connections_active");
    }

    record Reply(int status, MediaType type, JsonNode body) {
    }

    private Reply open(String id, String body) {
        return send(http.put().uri("/accounts/" + id), body);
    }

    private Reply transfer(String key, Object... accountsAndAmounts) {
        List<String> postings = TransfersTest.postings(accountsAndAmounts).stream()
                .map(p -> "{'account': '%s', 'amount': %d}".formatted(p.account(), p.amount())).toList();
        return post(key, "{'postings': [%s]}".formatted(String.join(", ", postings)));
    }

    private Reply post(String key, String body) {
        return send(http.post().uri("/transfers").header("Idempotency-Key", key), body);
    }

    private Reply get(String uri) {
        return reply(http.get().uri(uri));
    }

    private static Reply send(RestTestClient.RequestBodySpec request, String body) {
        return reply(request.contentType(MediaType.APPLICATION_JSON).body(json(body)));
    }

    private static Reply reply(RestTestClient.RequestHeadersSpec<?> request) {
        var result = request.exchange().expectBody(JsonNode.class).returnResult();
        MediaType type = result.getResponseHeaders().getContentType();
        return new Reply(result.getStatus().value(), type, result.getResponseBody());
    }

    private static void assertProblem(Reply reply, int status, String type, String detail) {
        assertThat(reply.body().at("/type").asString()).endsWith("/docs/problems.md#" + type);
        assertThat(reply.body().at("/detail").asString()).contains(detail);
        assertThat(reply.status()).isEqualTo(status).isEqualTo(reply.body().at("/status").asInt());
        assertThat(reply.type()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }

    private static List<Integer> amounts(Reply page) {
        return StreamSupport.stream(page.body().at("/postings").spliterator(), false)
                .map(posting -> posting.at("/amount").asInt()).toList();
    }

    private static String json(String singleQuoted) {
        return singleQuoted.replace('\'', '"');
    }
}
