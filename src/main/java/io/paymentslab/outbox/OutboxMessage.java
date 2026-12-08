package io.paymentslab.outbox;

import java.util.UUID;

/** One outbox row handed to the transport. The payload is the stored JSON text. */
public record OutboxMessage(
        long id,
        UUID eventId,
        String aggregateType,
        UUID aggregateId,
        String eventType,
        String payload) {}
