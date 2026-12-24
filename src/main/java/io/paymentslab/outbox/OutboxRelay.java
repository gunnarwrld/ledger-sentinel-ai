package io.paymentslab.outbox;

import io.paymentslab.platform.FaultInjector;
import java.time.Duration;
import java.util.Random;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Publishes PENDING outbox rows and then marks them PUBLISHED. Several relays can run at once:
 * each batch is {@code FOR UPDATE SKIP LOCKED}. A publish that throws is retried later with
 * exponential backoff, and becomes DEAD after {@link #MAX_ATTEMPTS}.
 *
 * <p>Delivery is at-least-once. A crash after the transport accepts a message and before the row
 * is marked leaves it PENDING, so a later pass publishes it again. The in-process transport is not
 * durable either: a crash after the row is marked PUBLISHED and before the consumer commits loses
 * the only copy of the message, so {@link #recoverUnconsumed} puts such rows back to PENDING.
 * Consumers dedupe on {@code event_id}. This is not end-to-end exactly-once.
 */
public final class OutboxRelay {

    /** Crash point C3: the row is still PENDING and nothing has been handed to the transport. */
    public static final String BEFORE_PUBLISH = "relay.before-publish";
    /** Crash point C4: the transport has the message, the row is not marked yet. */
    public static final String AFTER_PUBLISH = "relay.after-publish";

    public static final int MAX_ATTEMPTS = 8;
    public static final int BATCH_LIMIT = 100;

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final DSLContext db;
    private final OutboxTransport transport;
    private final FaultInjector faults;
    private final OutboxBackoff.Jitter jitter;

    public OutboxRelay(DSLContext db, OutboxTransport transport, FaultInjector faults) {
        this(db, transport, faults, OutboxBackoff.randomJitter(new Random()));
    }

    public OutboxRelay(DSLContext db, OutboxTransport transport, FaultInjector faults, OutboxBackoff.Jitter jitter) {
        this.db = db;
        this.transport = transport;
        this.faults = faults;
        this.jitter = jitter;
    }

    /**
     * Publishes up to {@link #BATCH_LIMIT} due rows. Returns how many were marked PUBLISHED or
     * scheduled for retry (a fault that aborts the mark is not counted). Logs the backlog afterwards.
     */
    public int publishAvailable() {
        int handled = db.transactionResult(configuration -> handleBatch(DSL.using(configuration)));
        OutboxSnapshot snapshot = snapshot();
        // OutboxWorker calls this every poll interval; an idle outbox logs at debug only.
        if (handled > 0 || snapshot.backlog() > 0 || snapshot.dead() > 0) {
            log.info("outbox backlog={} oldestAgeMs={} dead={}",
                    snapshot.backlog(), snapshot.oldestAgeMillis(), snapshot.dead());
        } else {
            log.debug("outbox idle");
        }
        return handled;
    }

    /**
     * Puts back to PENDING every PUBLISHED row published more than {@code olderThan} ago whose event
     * the consumer has not committed ({@code processed_events}). The in-process queue dies with the
     * process, so those messages may be gone. A message that is merely slow is delivered twice, and
     * the consumer dedupes it. Returns how many rows were reset.
     */
    public int recoverUnconsumed(Duration olderThan) {
        int reset = db.execute("""
                UPDATE outbox_events o
                SET status = 'PENDING', available_at = clock_timestamp()
                WHERE o.status = 'PUBLISHED'
                  AND o.published_at < clock_timestamp() - (? * interval '1 millisecond')
                  AND NOT EXISTS (SELECT 1 FROM processed_events p WHERE p.event_id = o.event_id)""",
                olderThan.toMillis());
        if (reset > 0) {
            log.warn("outbox: {} published event(s) had no consumer effect; queued for redelivery", reset);
        }
        return reset;
    }

    public OutboxSnapshot snapshot() {
        Record row = db.fetchOne("""
                SELECT
                  count(*) FILTER (WHERE status = 'PENDING') AS backlog,
                  coalesce((extract(epoch FROM (clock_timestamp() - min(created_at)
                      FILTER (WHERE status = 'PENDING'))) * 1000)::bigint, 0) AS oldest_age_ms,
                  count(*) FILTER (WHERE status = 'DEAD') AS dead
                FROM outbox_events""");
        return new OutboxSnapshot(row.get("backlog", Long.class), row.get("oldest_age_ms", Long.class),
                row.get("dead", Long.class));
    }

    private int handleBatch(DSLContext tx) {
        var rows = tx.fetch("""
                SELECT id, event_id, aggregate_type, aggregate_id, event_type, payload::text AS payload, attempts
                FROM outbox_events
                WHERE status = 'PENDING' AND available_at <= clock_timestamp()
                ORDER BY id
                LIMIT ?
                FOR UPDATE SKIP LOCKED""", BATCH_LIMIT);
        int handled = 0;
        for (Record row : rows) {
            tx.execute("SAVEPOINT relay_event");
            try {
                at(BEFORE_PUBLISH);
                OutboxMessage message = message(row);
                try {
                    transport.publish(message);
                } catch (FaultAbort fault) {
                    throw fault;
                } catch (InProcessOutboxQueue.QueueFullException full) {
                    // Back-pressure, not a failed attempt: leave this row and the rest PENDING, untouched.
                    tx.execute("ROLLBACK TO SAVEPOINT relay_event");
                    log.debug("outbox transport full; {} row(s) wait for the next pass", rows.size() - handled);
                    break;
                } catch (RuntimeException failure) {
                    scheduleRetry(tx, row, failure);
                    tx.execute("RELEASE SAVEPOINT relay_event");
                    handled++;
                    continue;
                }
                at(AFTER_PUBLISH);
                tx.execute("""
                        UPDATE outbox_events
                        SET status = 'PUBLISHED', published_at = clock_timestamp(), last_error = NULL
                        WHERE id = ?""", row.get("id", Long.class));
                tx.execute("RELEASE SAVEPOINT relay_event");
                handled++;
            } catch (FaultAbort fault) {
                // The transport may already hold the message. Leave the row PENDING and keep any
                // earlier rows in this batch, which released their savepoints.
                tx.execute("ROLLBACK TO SAVEPOINT relay_event");
                break;
            }
        }
        return handled;
    }

    private void scheduleRetry(DSLContext tx, Record row, RuntimeException failure) {
        int attempts = row.get("attempts", Integer.class) + 1;
        String error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        if (error.length() > 500) {
            error = error.substring(0, 500);
        }
        long id = row.get("id", Long.class);
        if (attempts >= MAX_ATTEMPTS) {
            tx.execute("""
                    UPDATE outbox_events
                    SET status = 'DEAD', attempts = ?, last_error = ?
                    WHERE id = ?""", attempts, error, id);
            log.warn("outbox event {} marked DEAD after {} attempts", row.get("event_id", UUID.class), attempts);
            return;
        }
        long delay = OutboxBackoff.delayMillis(attempts, jitter);
        tx.execute("""
                UPDATE outbox_events
                SET attempts = ?, last_error = ?, available_at = clock_timestamp() + (? * interval '1 millisecond')
                WHERE id = ?""", attempts, error, delay, id);
    }

    private void at(String point) {
        try {
            faults.at(point);
        } catch (RuntimeException failure) {
            throw new FaultAbort(failure);
        }
    }

    private static OutboxMessage message(Record row) {
        return new OutboxMessage(
                row.get("id", Long.class),
                row.get("event_id", UUID.class),
                row.get("aggregate_type", String.class),
                row.get("aggregate_id", UUID.class),
                row.get("event_type", String.class),
                row.get("payload", String.class));
    }

    /** A fault at a crash point. Rolling the savepoint back must not look like a broker failure. */
    private static final class FaultAbort extends RuntimeException {
        FaultAbort(RuntimeException cause) {
            super(cause);
        }
    }
}
