package io.paymentslab.platform;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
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
            registry.counter("payments.tx.retries", "sqlstate", "none");
            registry.counter("payments.tx.contention.exhausted");
            registry.counter("payments.idempotency", "outcome", "fresh");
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

    public void bindOutbox(DSLContext db) {
        if (!enabled || db == null) {
            return;
        }
        try {
            for (String status : new String[] {"PENDING", "PUBLISHED", "DEAD"}) {
                registry.gauge("payments.outbox.events", io.micrometer.core.instrument.Tags.of("status", status), db,
                        d -> countOutbox(d, status));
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
                    .tag("method", safe(method))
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

    private static double countOutbox(DSLContext db, String status) {
        try {
            Long count = db.fetchOne("SELECT count(*) FROM outbox_events WHERE status = ?", status)
                    .get(0, Long.class);
            return count == null ? 0d : count.doubleValue();
        } catch (RuntimeException e) {
            return Double.NaN;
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
