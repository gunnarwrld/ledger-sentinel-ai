package io.paymentslab.outbox;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * In-process handoff (ADR 0011). A message stays in flight from {@link #poll} until {@link #ack}.
 * {@link #requeueInFlight} puts those messages back, which is what an in-process crash before ack
 * does while the process is still alive. A killed process loses this queue; the outbox row is what
 * survives, and the relay publishes it again.
 */
public final class InProcessOutboxQueue implements OutboxTransport {

    public record Delivery(UUID leaseId, OutboxMessage message) {}

    private final BlockingQueue<OutboxMessage> ready = new LinkedBlockingQueue<>();
    private final ConcurrentHashMap<UUID, Delivery> inFlight = new ConcurrentHashMap<>();

    @Override
    public void publish(OutboxMessage message) {
        ready.add(message);
    }

    /** Takes the next message, or null when none arrives in time. The caller must ack or requeue it. */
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

    public int requeueInFlight() {
        int moved = 0;
        for (Delivery delivery : List.copyOf(inFlight.values())) {
            if (inFlight.remove(delivery.leaseId(), delivery)) {
                ready.add(delivery.message());
                moved++;
            }
        }
        return moved;
    }

    public int inFlight() {
        return inFlight.size();
    }
}
