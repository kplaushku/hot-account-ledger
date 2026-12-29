import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/** Closed-loop load test: the same transfers with a locked and an open fee account. */
public class Bench {

    static final int CUSTOMERS = 1000;
    static final int[] CLIENTS = {1, 8, 64};
    static final int ROUNDS = 5;
    static final int SECONDS = 2;
    static final String LOCKED = "fees-with-floor";
    static final String OPEN = "fees-without-floor";

    static final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
    static String ledger;

    record Run(int seconds, long[] latencies) {

        double throughput() {
            return (double) latencies.length / seconds;
        }

        double percentile(double p) {
            return latencies[(int) Math.min(latencies.length - 1, Math.floor(latencies.length * p))] / 1e6;
        }
    }

    public static void main(String[] args) throws Exception {
        ledger = args[0];
        openAccounts();
        long locked = balance(LOCKED);
        long open = balance(OPEN);

        System.out.println("warming up");
        locked += run(LOCKED, 32, 5).latencies().length;
        open += run(OPEN, 32, 5).latencies().length;

        System.out.printf("%n%d customers, one fee per transfer, median of %d rounds of %d s, latency in ms%n%n",
                CUSTOMERS, ROUNDS, SECONDS);
        System.out.printf("%7s | %-31s | %-31s |%n", "", "fee account with a floor", "fee account without a floor");
        System.out.printf("%7s | %11s %9s %9s | %11s %9s %9s | %5s%n",
                "clients", "transfers/s", "p50", "p99", "transfers/s", "p50", "p99", "ratio");
        for (int clients : CLIENTS) {
            List<Run> lockedRuns = new ArrayList<>();
            List<Run> openRuns = new ArrayList<>();
            for (int round = 0; round < ROUNDS; round++) {
                lockedRuns.add(run(LOCKED, clients, SECONDS));
                openRuns.add(run(OPEN, clients, SECONDS));
            }
            locked += count(lockedRuns);
            open += count(openRuns);
            Run a = median(lockedRuns);
            Run b = median(openRuns);
            System.out.printf("%7d | %11.0f %9.1f %9.1f | %11.0f %9.1f %9.1f | %4.1fx%n", clients,
                    a.throughput(), a.percentile(0.5), a.percentile(0.99),
                    b.throughput(), b.percentile(0.5), b.percentile(0.99), b.throughput() / a.throughput());
        }

        open += compareReads();
        check(LOCKED, locked);
        check(OPEN, open);
        System.out.println("both fee balances equal the number of acknowledged transfers");
    }

    static void openAccounts() throws Exception {
        send("PUT", "/accounts/bank", null, "{\"currency\":\"EUR\",\"minBalance\":null}");
        send("PUT", "/accounts/" + OPEN, null, "{\"currency\":\"EUR\",\"minBalance\":null}");
        send("PUT", "/accounts/" + LOCKED, null, "{\"currency\":\"EUR\",\"minBalance\":0}");
        for (int i = 0; i < CUSTOMERS; i++) {
            send("PUT", "/accounts/c" + i, null, "{\"currency\":\"EUR\",\"minBalance\":0}");
        }
        for (int from = 0; from < CUSTOMERS; from += 50) {
            int size = Math.min(50, CUSTOMERS - from);
            String credits = IntStream.range(from, from + size).mapToObj(i -> posting("c" + i, 1_000_000_000L))
                    .collect(Collectors.joining(","));
            transfer(posting("bank", -1_000_000_000L * size) + "," + credits);
        }
    }

    static Run run(String fees, int clients, int seconds) throws Exception {
        long end = System.nanoTime() + seconds * 1_000_000_000L;
        Callable<long[]> client = () -> {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            LongStream.Builder latencies = LongStream.builder();
            for (long start = System.nanoTime(); start < end; start = System.nanoTime()) {
                int from = random.nextInt(CUSTOMERS);
                int to = (from + 1 + random.nextInt(CUSTOMERS - 1)) % CUSTOMERS;
                transfer(posting("c" + from, -101) + "," + posting("c" + to, 100) + "," + posting(fees, 1));
                latencies.add(System.nanoTime() - start);
            }
            return latencies.build().toArray();
        };
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            LongStream.Builder all = LongStream.builder();
            for (Future<long[]> done : threads.invokeAll(IntStream.range(0, clients).mapToObj(i -> client).toList())) {
                Arrays.stream(done.get()).forEach(all);
            }
            return new Run(seconds, all.build().sorted().toArray());
        }
    }

    static int compareReads() throws Exception {
        try (var background = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Run> writers = background.submit(() -> run(OPEN, 8, 6));
            Thread.sleep(2000);
            List<String> accounts = List.of(LOCKED, OPEN);
            double[][] millis = new double[2][300];
            for (int i = 0; i < 300; i++) {
                for (int side = 0; side < 2; side++) {
                    long start = System.nanoTime();
                    balance(accounts.get(side));
                    millis[side][i] = (System.nanoTime() - start) / 1e6;
                }
            }
            Arrays.sort(millis[0]);
            Arrays.sort(millis[1]);
            System.out.printf("%nreading a fee balance while 8 clients write, median of 300: "
                    + "%.1f ms with a floor, %.1f ms without%n", millis[0][150], millis[1][150]);
            return writers.get().latencies().length;
        }
    }

    static void check(String account, long acknowledged) throws Exception {
        if (balance(account) != acknowledged) {
            throw new IllegalStateException("%s holds %d, but %d transfers were acknowledged"
                    .formatted(account, balance(account), acknowledged));
        }
    }

    static long balance(String account) throws Exception {
        String body = send("GET", "/accounts/" + account, null, null);
        return Long.parseLong(body.replaceAll(".*\"balance\":(-?\\d+).*", "$1"));
    }

    static void transfer(String postings) throws Exception {
        send("POST", "/transfers", UUID.randomUUID().toString(), "{\"postings\":[" + postings + "]}");
    }

    static String posting(String account, long amount) {
        return "{\"account\":\"" + account + "\",\"amount\":" + amount + "}";
    }

    static String send(String method, String path, String key, String body) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(ledger + path))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        HttpResponse<String> response = http.send(request.build(), BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IOException(method + " " + path + " answered " + response.statusCode() + ": " + response.body());
        }
        return response.body();
    }

    static long count(List<Run> runs) {
        return runs.stream().mapToLong(run -> run.latencies().length).sum();
    }

    static Run median(List<Run> runs) {
        return runs.stream().sorted(Comparator.comparingDouble(Run::throughput)).toList().get(runs.size() / 2);
    }
}
