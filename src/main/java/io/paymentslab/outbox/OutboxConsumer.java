package io.paymentslab.outbox;

import io.paymentslab.platform.FaultInjector;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;

/**
 * Applies each delivered event once. The delivery row commits on its own, so a redelivery is
 * visible. {@code processed_events} and {@code consumer_effects} commit together:
 * {@code INSERT ... ON CONFLICT DO NOTHING} claims the event, and the effect is written only when
 * that insert wins. A second delivery of the same {@code event_id} changes nothing.
 *
 * <p>Crash point C5 is after that transaction commits and before the transport is acked. The
 * message comes back; the effect does not. A failure before that commit (PostgreSQL down, a
 * timeout) releases the lease instead; the relay's recovery redelivers the event.
 */
public final class OutboxConsumer {

    public static final String BEFORE_ACK = "consumer.before-ack";

    private final DSLContext db;
    private final InProcessOutboxQueue queue;
    private final FaultInjector faults;

    public OutboxConsumer(DSLContext db, InProcessOutboxQueue queue, FaultInjector faults) {
        this.db = db;
        this.queue = queue;
        this.faults = faults;
    }

    /** Handles one message. Returns false when the queue stays empty for {@code waitMillis}. */
    public boolean consumeOne(long waitMillis) throws InterruptedException {
        InProcessOutboxQueue.Delivery delivery = queue.poll(waitMillis);
        if (delivery == null) {
            return false;
        }
        try {
            recordDelivery(delivery.message());
            applyOnce(delivery.message());
        } catch (RuntimeException e) {
            // Nothing committed for this event: drop the lease, and let the relay's recovery redeliver
            // the PUBLISHED row from PostgreSQL. Keeping it would leak one lease per failure.
            queue.release(delivery);
            throw e;
        }
        faults.at(BEFORE_ACK);
        queue.ack(delivery);
        return true;
    }

    private void recordDelivery(OutboxMessage message) {
        db.transaction(configuration -> DSL.using(configuration).execute(
                "INSERT INTO event_deliveries (event_id) VALUES (?::uuid)", message.eventId()));
    }

    private void applyOnce(OutboxMessage message) {
        db.transaction(configuration -> {
            DSLContext tx = DSL.using(configuration);
            Record claimed = tx.fetchOne("""
                    INSERT INTO processed_events (event_id)
                    VALUES (?::uuid)
                    ON CONFLICT DO NOTHING
                    RETURNING event_id""", message.eventId());
            if (claimed != null) {
                tx.execute("""
                        INSERT INTO consumer_effects (event_id, aggregate_id, event_type)
                        VALUES (?::uuid, ?::uuid, ?)""",
                        message.eventId(), message.aggregateId(), message.eventType());
            }
        });
    }
}
