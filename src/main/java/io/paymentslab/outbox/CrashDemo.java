package io.paymentslab.outbox;

import io.paymentslab.platform.AppConfig;
import io.paymentslab.platform.Database;
import io.paymentslab.platform.FaultInjector;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;

/**
 * Stops at one crash point and waits to be killed. The caller sends {@code kill -9}: an in-process
 * exception would still run {@code finally} blocks and return the connection (DESIGN R6).
 *
 * <p>Env: {@code CRASH_POINT} (C1–C6), {@code CRASH_EVENT_ID}, {@code CRASH_AGGREGATE_ID},
 * {@code CRASH_READY_FILE}, and the usual {@code DB_URL} / {@code DB_USER} / {@code DB_PASSWORD}.
 * The ready file is written when the point is reached, and it contains the process id.
 *
 * <p>C1 inserts an outbox row and stops before commit. C2 commits that row and stops before any
 * response is written. C3 stops before publish. C4 publishes and lets the consumer apply the event,
 * then stops before the row is marked. C5 stops after the effect commits and before ack. C6 hands
 * the message to the queue, commits PUBLISHED, and stops before the consumer polls: the queue was
 * the only copy. Recovery is the caller's job: {@link OutboxRelay#recoverUnconsumed}, publish
 * whatever is PENDING, and consume it ({@link OutboxWorker} does all three). The end state is
 * at-least-once delivery and one effect, not exactly-once.
 */
public final class CrashDemo {

    private CrashDemo() {}

    public static void main(String[] args) throws Exception {
        String point = required("CRASH_POINT");
        UUID eventId = UUID.fromString(required("CRASH_EVENT_ID"));
        UUID aggregateId = UUID.fromString(required("CRASH_AGGREGATE_ID"));
        Path ready = Path.of(required("CRASH_READY_FILE"));
        AppConfig config = AppConfig.fromEnv(System.getenv());
        try (Database database = new Database(config)) {
            run(database, point, eventId, aggregateId, ready);
        }
    }

    static void run(Database database, String point, UUID eventId, UUID aggregateId, Path ready) throws Exception {
        DSLContext db = database.dsl();
        switch (point) {
            case "C1" -> db.transaction(configuration -> {
                configuration.dsl().execute("""
                        INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, event_type, payload)
                        VALUES (?::uuid, 'transfer', ?::uuid, 'transfer.posted', '{}'::jsonb)""",
                        eventId, aggregateId);
                park(ready);
            });
            case "C2" -> {
                db.transaction(configuration -> configuration.dsl().execute("""
                        INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, event_type, payload)
                        VALUES (?::uuid, 'transfer', ?::uuid, 'transfer.posted', '{}'::jsonb)""",
                        eventId, aggregateId));
                park(ready);
            }
            case "C3", "C4", "C5" -> relayUntilCrash(database, point, ready);
            case "C6" -> {
                // Asynchronous handoff, as in OutboxWorker: nothing consumes before the relay commits.
                new OutboxRelay(db, new InProcessOutboxQueue(), FaultInjector.NONE, OutboxBackoff.Jitter.NONE)
                        .publishAvailable();
                park(ready);
            }
            default -> throw new IllegalArgumentException("unknown crash point " + point);
        }
    }

    private static void relayUntilCrash(Database database, String point, Path ready) {
        String armed = switch (point) {
            case "C3" -> OutboxRelay.BEFORE_PUBLISH;
            case "C4" -> OutboxRelay.AFTER_PUBLISH;
            case "C5" -> OutboxConsumer.BEFORE_ACK;
            default -> throw new IllegalArgumentException(point);
        };
        FaultInjector faults = name -> {
            if (armed.equals(name)) {
                park(ready);
            }
        };
        // A second DSLContext borrows its own connection, so the consumer's commit is real while
        // the relay's transaction is still open. One context would nest a savepoint and the kill
        // would roll the effect back with the relay.
        DSLContext relayDb = DSL.using(database.dataSource(), SQLDialect.POSTGRES);
        DSLContext consumerDb = DSL.using(database.dataSource(), SQLDialect.POSTGRES);
        InProcessOutboxQueue queue = new InProcessOutboxQueue();
        OutboxConsumer consumer = new OutboxConsumer(consumerDb, queue, faults);
        OutboxTransport transport = message -> {
            queue.publish(message);
            if ("C4".equals(point) || "C5".equals(point)) {
                try {
                    consumer.consumeOne(5_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while consuming", e);
                }
            }
        };
        new OutboxRelay(relayDb, transport, faults, OutboxBackoff.Jitter.NONE).publishAvailable();
    }

    private static void park(Path ready) {
        try {
            Files.writeString(ready, Long.toString(ProcessHandle.current().pid()));
            Thread.sleep(Long.MAX_VALUE);
        } catch (Exception e) {
            throw new IllegalStateException("failed to park at crash point", e);
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }
}
