package io.paymentslab.platform;

import static io.paymentslab.db.Tables.OUTBOX_EVENTS;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Process metrics for {@code GET /metrics}. Labels stay low-cardinality: route templates, statuses
 * and SQLSTATEs, never account ids, caller ids or free text. A metrics failure is logged and
 * swallowed so it cannot fail a payment.
 */
public final class Metrics implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Metrics.class);

    /** Drops every recording. Specs that construct services without a registry use this. */
    public static final Metrics NOOP = new Metrics(false);

    /** Methods that get their own label. A client may send any word as the method. */
    private static final Set<String> METHODS =
            Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE");

    private final PrometheusMeterRegistry registry;
    private final JvmGcMetrics gcMetrics;
    private final boolean enabled;

    public Metrics() {
        this(true);
    }

    private Metrics(boolean enabled) {
        this.enabled = enabled;
        if (!enabled) {
            this.registry = null;
            this.gcMetrics = null;
            return;
        }
        this.registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        this.gcMetrics = new JvmGcMetrics();
        try {
            new ClassLoaderMetrics().bindTo(registry);
            new JvmMemoryMetrics().bindTo(registry);
            gcMetrics.bindTo(registry);
            new JvmThreadMetrics().bindTo(registry);
            new ProcessorMetrics().bindTo(registry);
            // Register the names the scrape is expected to contain, even before the first event.
            for (String sqlState : TxRunner.TRANSIENT) {
                registry.counter("payments.tx.retries", "sqlstate", sqlState);
            }
            registry.counter("payments.tx.contention.exhausted");
            for (String outcome : new String[] {"fresh", "replayed", "conflict", "in_progress"}) {
                registry.counter("payments.idempotency", "outcome", outcome);
            }
            registry.counter("payments.transfers", "status", "POSTED", "decline_reason", "none");
        } catch (RuntimeException e) {
            log.warn("metrics binders failed to start", e);
        }
    }

    public MeterRegistry registry() {
        return registry;
    }

    public String scrape() {
        if (!enabled) {
            return "";
        }
        return registry.scrape();
    }

    /** {@code mayQuery} is the runtime user gate: no scrape reaches the database before it opens (ADR 0011). */
    public void bindOutbox(DSLContext db, BooleanSupplier mayQuery) {
        bindOutbox(db, mayQuery, System::nanoTime);
    }

    /** {@code nanoTime} is the clock; specs move it instead of waiting. */
    void bindOutbox(DSLContext db, BooleanSupplier mayQuery, LongSupplier nanoTime) {
        if (!enabled) {
            return;
        }
        try {
            OutboxCounts counts = new OutboxCounts(db, mayQuery, nanoTime);
            for (String status : new String[] {"PENDING", "PUBLISHED", "DEAD"}) {
                Gauge.builder("payments.outbox.events", counts, c -> c.of(status))
                        .tag("status", status)
                        .strongReference(true)
                        .register(registry);
            }
        } catch (RuntimeException e) {
            log.warn("outbox metrics failed to bind", e);
        }
    }

    public void http(String method, String route, int status, long nanos) {
        if (!enabled) {
            return;
        }
        try {
            Timer.builder("http.server.requests")
                    .tag("method", METHODS.contains(safe(method)) ? method : "OTHER")
                    .tag("route", safe(route))
                    .tag("status", Integer.toString(status))
                    .register(registry)
                    .record(nanos, TimeUnit.NANOSECONDS);
        } catch (RuntimeException e) {
            log.warn("http metrics failed", e);
        }
    }

    public void transfer(String status, String declineReason) {
        increment("payments.transfers", "status", safe(status), "decline_reason",
                declineReason == null || declineReason.isBlank() ? "none" : declineReason);
    }

    public void idempotency(String outcome) {
        increment("payments.idempotency", "outcome", safe(outcome));
    }

    public void txRetry(String sqlState) {
        increment("payments.tx.retries", "sqlstate", safe(sqlState));
    }

    public void contentionExhausted() {
        increment("payments.tx.contention.exhausted");
    }

    private void increment(String name, String... tags) {
        if (!enabled) {
            return;
        }
        try {
            Counter.builder(name).tags(tags).register(registry).increment();
        } catch (RuntimeException e) {
            log.warn("metrics counter failed", e);
        }
    }

    /**
     * Outbox rows per status. {@code /metrics} needs no key, so a scrape must not buy a count of
     * the table each time: one query covers all three gauges and its answer, or its failure, is
     * kept for ten seconds. Unknown is NaN, never zero.
     */
    private static final class OutboxCounts {

        private static final long KEEP_NANOS = TimeUnit.SECONDS.toNanos(10);

        private final DSLContext db;
        private final BooleanSupplier mayQuery;
        private final LongSupplier nanoTime;
        private final ReentrantLock reading = new ReentrantLock();
        private volatile Reading last;

        private record Reading(Map<String, Long> counts, long at) {
        }

        OutboxCounts(DSLContext db, BooleanSupplier mayQuery, LongSupplier nanoTime) {
            this.db = db;
            this.mayQuery = mayQuery;
            this.nanoTime = nanoTime;
        }

        double of(String status) {
            if (isStale() && mayQuery.getAsBoolean() && reading.tryLock()) {
                try {
                    if (isStale()) {
                        last = new Reading(read(), nanoTime.getAsLong());
                    }
                } finally {
                    reading.unlock();
                }
            }
            Reading known = last;
            return known == null || known.counts() == null
                    ? Double.NaN : known.counts().getOrDefault(status, 0L).doubleValue();
        }

        private boolean isStale() {
            Reading known = last;
            return known == null || nanoTime.getAsLong() - known.at() >= KEEP_NANOS;
        }

        private Map<String, Long> read() {
            try {
                return db.select(OUTBOX_EVENTS.STATUS, DSL.count().cast(Long.class))
                        .from(OUTBOX_EVENTS)
                        .groupBy(OUTBOX_EVENTS.STATUS)
                        .fetchMap(r -> r.value1(), r -> r.value2());
            } catch (RuntimeException e) {
                log.warn("outbox counts are unknown: {}", e.getClass().getSimpleName());
                return null;
            }
        }
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "unknown" : value;
    }

    @Override
    public void close() {
        if (gcMetrics != null) {
            gcMetrics.close();
        }
        if (registry != null) {
            registry.close();
        }
    }
}
