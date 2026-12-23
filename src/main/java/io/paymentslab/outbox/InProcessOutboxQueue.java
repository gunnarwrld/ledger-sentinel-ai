package io.paymentslab.outbox;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * In-process handoff (ADR 0012). A message stays in flight from {@link #poll} until {@link #ack} or
 * {@link #release}. {@link #requeueInFlight} puts those messages back, which is what an in-process
 * crash before ack does while the process is still alive. A killed process loses this queue; the
 * outbox row is what survives, and the relay publishes it again.
 *
 * <p>The queue holds at most {@code capacity} messages. When it is full, {@link #publish} throws
 * {@link QueueFullException} and the relay leaves the row PENDING for a later pass, so a slow
 * consumer backs work up in the outbox table, not in memory.
 */
public final class InProcessOutboxQueue implements OutboxTransport {

    public static final int DEFAULT_CAPACITY = 1_000;

    public record Delivery(UUID leaseId, OutboxMessage message) {}

    /** The queue is full; nothing was added. The outbox row stays PENDING. */
    public static final class QueueFullException extends RuntimeException {
        QueueFullException(int capacity) {
            super("in-process outbox queue is full (" + capacity + " messages)");
        }
    }

    private final int capacity;
    private final BlockingQueue<OutboxMessage> ready;
    private final ConcurrentHashMap<UUID, Delivery> inFlight = new ConcurrentHashMap<>();

    public InProcessOutboxQueue() {
        this(DEFAULT_CAPACITY);
    }

    public InProcessOutboxQueue(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be at least 1");
        }
        this.capacity = capacity;
        this.ready = new LinkedBlockingQueue<>(capacity);
    }

    @Override
    public void publish(OutboxMessage message) {
        if (!ready.offer(message)) {
            throw new QueueFullException(capacity);
        }
    }

    /** Takes the next message, or null when none arrives in time. The caller must ack, release or requeue it. */
    public Delivery poll(long waitMillis) throws InterruptedException {
        OutboxMessage message = ready.poll(waitMillis, TimeUnit.MILLISECONDS);
        if (message == null) {
            return null;
        }
        Delivery delivery = new Delivery(UUID.randomUUID(), message);
        inFlight.put(delivery.leaseId(), delivery);
        return delivery;
    }

    public void ack(Delivery delivery) {
        inFlight.remove(delivery.leaseId());
    }

    /**
     * Drops a lease whose handling failed before the consumer committed. The message is not put
     * back: its outbox row is still PUBLISHED without a consumer effect, so the relay's recovery
     * redelivers it from PostgreSQL.
     */
    public void release(Delivery delivery) {
        inFlight.remove(delivery.leaseId());
    }

    /** Puts in-flight messages back; a message that no longer fits is dropped and left to recovery. */
    public int requeueInFlight() {
        int moved = 0;
        for (Delivery delivery : List.copyOf(inFlight.values())) {
            if (inFlight.remove(delivery.leaseId(), delivery) && ready.offer(delivery.message())) {
                moved++;
            }
        }
        return moved;
    }

    public int inFlight() {
        return inFlight.size();
    }

    public int queued() {
        return ready.size();
    }
}
