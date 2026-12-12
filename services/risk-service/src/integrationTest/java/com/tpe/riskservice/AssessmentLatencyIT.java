package com.tpe.riskservice;

import static org.assertj.core.api.Assertions.assertThat;

import com.tpe.observability.test.PrometheusScrape;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.lang.management.CompilationMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Assessment p99 ≤ 50 ms service-side with 1 M rows in {@code assessments} (specs/14-risk-service.md §9, RSK-AC-04):
 * every outgoing assessment reads the payer's history for the velocity and new-payee rules. Component level on the CI
 * Testcontainers setup, an open load of 200 assessments/s.
 *
 * <p>The criterion is evaluated as SLO-RSK-02 is in production and in the performance run (specs/20-testing-strategy.md
 * §6): from the service's own {@code tpe.risk.assessment.duration}, the share of the window's assessments in the
 * {@code le="0.05"} bucket of {@code /actuator/prometheus}, at least 99 %. The load generator shares the JVM and the
 * runner's CPUs with the service, Postgres and Kafka, so a single stall of 100 ms or more (a GC pause, the runner
 * taking a CPU away) delays every assessment the load scheduled during it; measured from the scheduled start, that
 * backlog alone exceeded 1 % of a 10 s window on CI while the service answered within the target. The client-side view
 * from the scheduled start is still reported in the failure message, with the window's GCs, JIT and longest stall.
 *
 * <p>The criterion is about a service in steady state with a table of that size, so the measured window starts only
 * once both have settled. The bulk load is vacuumed and checkpointed, so no autovacuum or WAL-triggered checkpoint of
 * it runs during the window. The service is warmed up first by {@link #WARM_UP_ASSESSMENTS} assessments as fast as it
 * answers, so the JIT sees its compile thresholds early, then by rounds of {@link #WARM_UP} of the open load until
 * {@link #QUIET_ROUNDS} rounds in a row meet the target while the JIT is quiet (compiling for at most
 * {@link #JIT_QUIET} of the round), at most {@link #WARM_UP_ROUNDS} rounds. One fixed round was not enough on a
 * shared CI runner: C2 compile bursts of up to a second, still running well after the first rounds met the target,
 * took a core from the service and the open load queued behind them. The measured window is a fresh one after the
 * warm-up, every assessment of it counts, and the target is unchanged.
 */
class AssessmentLatencyIT extends RiskStack {

    private static final int ROWS = 1_000_000;
    private static final int PAYERS = 50;
    private static final int RATE = 200;
    private static final Duration RUN = Duration.ofSeconds(10);
    private static final Duration WARM_UP = Duration.ofSeconds(3);
    private static final int WARM_UP_ASSESSMENTS = 20_000;
    private static final int WARM_UP_CONCURRENCY = 16;
    private static final int WARM_UP_ROUNDS = 20;
    private static final int QUIET_ROUNDS = 2;
    private static final double JIT_QUIET = 0.05;
    private static final Duration TARGET = Duration.ofMillis(50);
    private static final double OBJECTIVE = 0.99;
    private static final String TIMER = "tpe_risk_assessment_duration_seconds";

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PrometheusMeterRegistry prometheus;

    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient client = HttpClient.newBuilder()
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    @Test
    void RSK_AC_04_assessmentP99IsWithin50msWith1MRowsInAssessments() throws Exception {
        List<String> payers = new ArrayList<>();
        for (int i = 0; i < PAYERS; i++) {
            payers.add(Ibans.fresh());
        }
        seed(payers);
        saturate(payers);
        CompilationMXBean jit = ManagementFactory.getCompilationMXBean();
        int rounds = 0;
        int quiet = 0;
        Sli warmUp;
        long warmUpJitMillis;
        do {
            long compiled = jit.getTotalCompilationTime();
            Sli before = sli();
            run(payers, WARM_UP);
            warmUp = sli().since(before);
            warmUpJitMillis = jit.getTotalCompilationTime() - compiled;
            rounds++;
            boolean settled = warmUp.ratio() >= OBJECTIVE && warmUpJitMillis <= WARM_UP.toMillis() * JIT_QUIET;
            quiet = settled ? quiet + 1 : 0;
        } while (quiet < QUIET_ROUNDS && rounds < WARM_UP_ROUNDS);

        long gcCount = gcCount();
        long gcMillis = gcMillis();
        long compiled = jit.getTotalCompilationTime();
        Sli before = sli();
        StallMeter stalls = StallMeter.start();
        long[] latencies = run(payers, RUN);
        long longestStall = stalls.stop();
        Sli window = sli().since(before);

        assertThat(window.total()).as("assessments the service timed in the window").isEqualTo(latencies.length);
        assertThat(window.ratio())
                .as("share of %d assessments within %s service-side, after %d warm-up rounds of %s, the last with "
                                + "%.2f %% within and %d ms of JIT compilation; client-side from the scheduled start "
                                + "p99 %d ms, max %d ms; in the window %d GCs of %d ms in all, %d ms of JIT "
                                + "compilation, the JVM's longest stall %d ms", latencies.length, TARGET, rounds,
                        WARM_UP, warmUp.ratio() * 100, warmUpJitMillis,
                        TimeUnit.NANOSECONDS.toMillis(p99(latencies)),
                        TimeUnit.NANOSECONDS.toMillis(Arrays.stream(latencies).max().orElseThrow()),
                        gcCount() - gcCount, gcMillis() - gcMillis, jit.getTotalCompilationTime() - compiled,
                        TimeUnit.NANOSECONDS.toMillis(longestStall))
                .isGreaterThanOrEqualTo(OBJECTIVE);
    }

    /** The SLO-RSK-02 SLI's counts since the service started: all assessments, and those within {@link #TARGET}. */
    private record Sli(long total, long within) {

        Sli since(Sli earlier) {
            return new Sli(total - earlier.total, within - earlier.within);
        }

        double ratio() {
            return total == 0 ? 0 : (double) within / total;
        }
    }

    /** Summed over every {@code direction} and {@code decision}, as the SLI query of SLO-RSK-02 does. */
    private Sli sli() {
        String threshold = Double.toString(TARGET.toNanos() / 1e9);
        double total = 0;
        double within = 0;
        for (PrometheusScrape.Series series : PrometheusScrape.parse(prometheus.scrape()).series()) {
            if (series.name().equals(TIMER + "_count")) {
                total += series.value();
            } else if (series.name().equals(TIMER + "_bucket") && threshold.equals(series.labels().get("le"))) {
                within += series.value();
            }
        }
        return new Sli(Math.round(total), Math.round(within));
    }

    private static long gcCount() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
    }

    private static long gcMillis() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();
    }

    /**
     * How long the JVM stopped running a thread that only sleeps 1 ms at a time, at most, while it ran: a GC pause, a
     * safepoint or a CPU the runner took away stops the service and the load alike, and shows here as well.
     */
    private static final class StallMeter {

        private final Thread thread;
        private volatile boolean running = true;
        private volatile long longest;

        private StallMeter() {
            thread = Thread.ofPlatform().daemon().name("stall-meter").unstarted(this::measure);
        }

        static StallMeter start() {
            var meter = new StallMeter();
            meter.thread.start();
            return meter;
        }

        private void measure() {
            long sleep = TimeUnit.MILLISECONDS.toNanos(1);
            while (running) {
                long before = System.nanoTime();
                try {
                    Thread.sleep(Duration.ofNanos(sleep));
                } catch (InterruptedException e) {
                    return;
                }
                longest = Math.max(longest, System.nanoTime() - before - sleep);
            }
        }

        /** The longest stall in nanoseconds. */
        long stop() throws InterruptedException {
            running = false;
            thread.join();
            return longest;
        }
    }

    private static long p99(long[] latencies) {
        long[] sorted = latencies.clone();
        Arrays.sort(sorted);
        return sorted[(int) Math.ceil(sorted.length * 0.99) - 1];
    }

    /**
     * {@link #ROWS} assessments of 100 000 other payers over the last 30 days, and for each payer of the load 15 allowed
     * payments in the last 24 h, 5 of them in the last hour.
     */
    private void seed(List<String> payers) {
        Instant now = CLOCK.instant();
        jdbc.sql("""
                        INSERT INTO assessments (assessment_id, payment_id, direction, debtor_iban, creditor_iban,
                                                 amount_minor, decision, reason_code, rule_hits, assessed_at)
                        SELECT 'seed-' || n || ':OUTGOING', gen_random_uuid(), 'OUTGOING',
                               'XX00SEED' || lpad((n % 100000)::text, 10, '0'),
                               'XX00PAYEE' || lpad((n % 7919)::text, 10, '0'),
                               1000 + n % 500000,
                               CASE WHEN n % 20 = 0 THEN 'DENY' ELSE 'ALLOW' END,
                               CASE WHEN n % 20 = 0 THEN 'FR01' END,
                               '[]'::jsonb,
                               ?::timestamptz - (n % 2592000) * interval '1 second'
                        FROM generate_series(1, ?) AS n""")
                .param(Timestamp.from(now)).param(ROWS).update();
        for (String payer : payers) {
            for (int i = 0; i < 15; i++) {
                Duration age = i < 5 ? Duration.ofMinutes(10L * i + 1) : Duration.ofHours(i);
                jdbc.sql("""
                                INSERT INTO assessments (assessment_id, payment_id, direction, debtor_iban,
                                                         creditor_iban, amount_minor, decision, rule_hits, assessed_at)
                                VALUES (?, ?, 'OUTGOING', ?, ?, 100000, 'ALLOW', '[]'::jsonb, ?)""")
                        .param(UUID.randomUUID() + ":OUTGOING").param(UUID.randomUUID()).param(payer)
                        .param(Ibans.fresh()).param(Timestamp.from(now.minus(age))).update();
            }
        }
        // what autovacuum would otherwise do to the load at a random moment of the measured window
        jdbc.sql("VACUUM (ANALYZE) assessments").update();
        jdbc.sql("CHECKPOINT").update();
    }

    /** {@link #WARM_UP_ASSESSMENTS} assessments, {@link #WARM_UP_CONCURRENCY} at a time; latencies are not kept. */
    private void saturate(List<String> payers) throws Exception {
        var permits = new Semaphore(WARM_UP_CONCURRENCY);
        var futures = new ArrayList<CompletableFuture<?>>(WARM_UP_ASSESSMENTS);
        for (int i = 0; i < WARM_UP_ASSESSMENTS; i++) {
            permits.acquire();
            futures.add(client.sendAsync(request(payers, i), HttpResponse.BodyHandlers.ofString())
                    .whenComplete((response, failure) -> permits.release()));
        }
        CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(5, TimeUnit.MINUTES);
    }

    /**
     * Latencies in nanoseconds of {@code RATE × duration} outgoing assessments; every one must answer {@code 200}. A
     * third goes to a new payee above 5 000.00 EUR without a VoP match.
     */
    private long[] run(List<String> payers, Duration duration) throws Exception {
        int total = RATE * (int) duration.toSeconds();
        long intervalNanos = TimeUnit.SECONDS.toNanos(1) / RATE;
        var futures = new ArrayList<CompletableFuture<Long>>(total);
        long start = System.nanoTime();
        for (int i = 0; i < total; i++) {
            long scheduled = start + i * intervalNanos;
            long wait = scheduled - System.nanoTime();
            if (wait > 0) {
                TimeUnit.NANOSECONDS.sleep(wait);
            }
            var sent = client.sendAsync(request(payers, i), HttpResponse.BodyHandlers.ofString());
            futures.add(sent.thenApply(response -> {
                long latency = System.nanoTime() - scheduled;
                if (response.statusCode() != 200) {
                    throw new IllegalStateException(response.statusCode() + " " + response.body());
                }
                return latency;
            }));
        }
        long[] latencies = new long[total];
        for (int i = 0; i < total; i++) {
            latencies[i] = futures.get(i).get(30, TimeUnit.SECONDS);
        }
        return latencies;
    }

    /** The {@code i}-th outgoing assessment of the load: a third goes to a new payee without a VoP match. */
    private HttpRequest request(List<String> payers, int i) {
        Map<String, Object> body = AssessmentIT.request(UUID.randomUUID(), "OUTGOING", 600_000);
        body.put("debtor", Map.of("name", "Anna Schmidt", "iban", payers.get(i % payers.size())));
        body.put("vopResult", i % 3 == 0 ? "NO_MATCH" : "MATCH");
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/risk/assessments"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
    }
}
