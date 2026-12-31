package com.flashbook.booking;

import com.flashbook.booking.BenchmarkInventory.Claim;
import com.flashbook.booking.SeatClaims.Strategy;
import com.flashbook.identity.Tokens;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"spring.datasource.url=${FLASHBOOK_BENCH_DB_URL}", "server.address=127.0.0.1",
                "DEMO_ADMIN_PASSWORD=admin-integration", "DEMO_CUSTOMER_PASSWORD=customer-integration",
                "spring.datasource.hikari.maximum-pool-size=10", "flashbook.billing.automatic=false",
                "flashbook.booking.sweep-ms=3600000"})
@ActiveProfiles("demo")
@EnabledIfEnvironmentVariable(named = "FLASHBOOK_BENCH_DB_URL",
        matches = "jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/flashbook_bench")
class BookingBenchmark {
    private static final int CLIENTS = 100, WARMUPS = 2, ROUNDS = 8;
    @Autowired JdbcTemplate db;
    @Autowired Tokens tokens;
    @Autowired ObjectMapper json;
    @Autowired Selector selector;
    @Value("${local.server.port}") int port;

    // Test-only routing keeps the same server, client and pool warm across both strategies.
    @TestConfiguration(proxyBeanMethods = false)
    static class Wiring {
        @Bean @Primary Selector selector(JdbcClient db) { return new Selector(db); }
    }

    static class Selector extends SeatClaims {
        private final JdbcClient jdbc;
        private volatile SeatClaims selected;
        private final AtomicInteger calls = new AtomicInteger();

        Selector(JdbcClient db) {
            super(db, Strategy.PESSIMISTIC);
            jdbc = db;
        }

        void select(Strategy mode) {
            calls.set(0);
            selected = new SeatClaims(jdbc, mode);
        }

        @Override List<Price> acquire(long event, long hall, List<Long> ids) {
            calls.incrementAndGet();
            return selected.acquire(event, hall, ids);
        }

        int calls() { return calls.get(); }
    }

    record Sample(int client, long seat, int status, String body, long end) {}
    record Wave(int round, int seats, int position, Strategy mode, long elapsed, long[] times, int held) {
        double percentile(int percent) {
            return times[(percent * times.length + 99) / 100 - 1] / 1e6;
        }

        String csv() {
            return String.format(Locale.ROOT, "%d,%d,%d,%s,%d,%d,%d,%.3f,%.3f,%.3f,%.3f",
                    round, seats, position, mode, held, CLIENTS - held, held,
                    elapsed / 1e6, percentile(50), percentile(95), percentile(99));
        }
    }

    @Test
    void compare() throws Exception {
        var samples = new StringBuilder("round,seats,position,mode,client,status,elapsed_ns\n");
        var waves = new ArrayList<Wave>();
        try (var inventory = new BenchmarkInventory(db);
             var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            inventory.create(CLIENTS);
            var auth = inventory.customers.stream().map(id -> "Bearer " + tokens.issue(id, "CUSTOMER").accessToken()).toList();
            var scenarios = new ArrayList<>(List.of(1, 10, CLIENTS));
            for (int round = 1 - WARMUPS; round <= ROUNDS; round++) {
                Collections.rotate(scenarios, 1);
                for (int seats : scenarios) {
                    for (int position = 1; position <= 2; position++) {
                        var mode = (round + position) % 2 == 0 ? Strategy.PESSIMISTIC : Strategy.OPTIMISTIC;
                        var wave = measure(inventory, auth, http, pool, round, seats, position, mode, samples);
                        if (round > 0) waves.add(wave);
                        inventory.reset();
                    }
                }
            }
        }
        report(waves, samples);
    }

    private Wave measure(BenchmarkInventory inventory, List<String> auth, HttpClient http, ExecutorService pool,
                         int round, int seats, int position, Strategy mode, StringBuilder samples) throws Exception {
        selector.select(mode);
        var requests = new ArrayList<HttpRequest>();
        for (int i = 0; i < CLIENTS; i++) {
            requests.add(request(auth.get(i), inventory.event, inventory.seats.get(i % seats)));
        }
        var ready = new CountDownLatch(CLIENTS);
        var start = new CountDownLatch(1);
        var futures = new ArrayList<Future<Sample>>();
        for (int i = 0; i < CLIENTS; i++) {
            int client = i;
            long seat = inventory.seats.get(i % seats);
            futures.add(pool.submit(() -> {
                ready.countDown();
                if (!start.await(20, TimeUnit.SECONDS)) throw new TimeoutException("Start gate timed out");
                return send(http, requests.get(client), client, seat);
            }));
        }
        assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
        long begin = System.nanoTime();
        start.countDown();
        var results = new ArrayList<Sample>();
        for (var future : futures) results.add(future.get(40, TimeUnit.SECONDS));
        var times = results.stream().mapToLong(s -> s.end - begin).sorted().toArray();
        var winners = verify(results, inventory, seats);
        var wave = new Wave(round, seats, position, mode, times[CLIENTS - 1], times, winners);
        if (round > 0) {
            for (var s : results) {
                samples.append(round + "," + seats + "," + position + "," + mode + "," +
                        s.client + "," + s.status + "," + (s.end - begin) + "\n");
            }
        }
        return wave;
    }

    private void report(List<Wave> waves, StringBuilder samples) throws IOException {
        var rows = new ArrayList<String>();
        rows.add("round,seats,position,mode,http_201,http_409,active_claims,wave_ms,p50_ms,p95_ms,p99_ms");
        waves.forEach(w -> rows.add(w.csv()));
        Files.write(Path.of("target/booking-waves.csv"), rows);
        Files.writeString(Path.of("target/booking-samples.csv"), samples);
        for (int seats : List.of(1, 10, CLIENTS)) {
            for (var mode : Strategy.values()) {
                var group = waves.stream().filter(w -> w.seats == seats && w.mode == mode).toList();
                long elapsed = group.stream().mapToLong(Wave::elapsed).sum();
                long[] times = group.stream().flatMapToLong(w -> Arrays.stream(w.times)).sorted().toArray();
                var total = new Wave(0, seats, 0, mode, elapsed, times, seats * ROUNDS);
                System.out.printf(Locale.ROOT,
                        "BENCH seats=%d %s responses/s=%.2f holds/s=%.2f p50=%.2f p95=%.2f p99=%.2f ms%n",
                        seats, mode, times.length * 1e9 / elapsed, total.held * 1e9 / elapsed,
                        total.percentile(50), total.percentile(95), total.percentile(99));
            }
        }
    }

    private HttpRequest request(String auth, long event, long seat) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/bookings"))
                .timeout(Duration.ofSeconds(30)).header("Authorization", auth)
                .header("Idempotency-Key", UUID.randomUUID().toString()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"eventId\":" + event + ",\"seatIds\":[" + seat + "]}"))
                .build();
    }

    private Sample send(HttpClient http, HttpRequest request, int client, long seat) throws InterruptedException {
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return new Sample(client, seat, response.statusCode(), response.body(), System.nanoTime());
        } catch (IOException ex) {
            return new Sample(client, seat, 0, ex.toString(), System.nanoTime());
        }
    }

    private int verify(List<Sample> results, BenchmarkInventory inventory, int seats) {
        var counts = new TreeMap<Integer, Integer>();
        results.forEach(s -> counts.merge(s.status, 1, Integer::sum));
        var expected = new TreeMap<>(Map.of(201, seats));
        if (seats < CLIENTS) expected.put(409, CLIENTS - seats);
        assertThat(counts).as("HTTP counts (0 = transport failure)").isEqualTo(expected);
        assertThat(selector.calls()).isEqualTo(CLIENTS);
        var winners = new ArrayList<Claim>();
        for (var s : results) {
            var body = json.readTree(s.body);
            if (s.status == 409) {
                assertThat(body.path("code").asString()).isEqualTo("SEAT_UNAVAILABLE");
            } else {
                assertThat(body.path("status").asString()).isEqualTo("HELD");
                winners.add(new Claim(body.path("bookingId").asLong(), inventory.customers.get(s.client), s.seat));
            }
        }
        inventory.verify(winners);
        return winners.size();
    }
}
