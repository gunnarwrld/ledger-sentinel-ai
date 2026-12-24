package io.paymentslab.outbox;

/** Point-in-time view of the relay's backlog. Age is how long the oldest PENDING row has waited. */
public record OutboxSnapshot(long backlog, long oldestAgeMillis, long dead) {}
