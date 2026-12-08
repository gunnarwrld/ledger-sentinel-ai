package io.paymentslab.outbox;

/**
 * The handoff between the relay and whatever carries the message (ADR 0011). Publishing here does
 * not by itself mean the row is {@code PUBLISHED}: the relay marks the row only after this returns.
 */
public interface OutboxTransport {

    void publish(OutboxMessage message);
}
