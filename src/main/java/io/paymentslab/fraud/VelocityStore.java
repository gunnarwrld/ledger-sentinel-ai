package io.paymentslab.fraud;

import java.util.Optional;
import java.util.UUID;

/**
 * Advisory attempt counters. Empty means the store could not be read or written; the caller applies
 * the outage policy and does not invent a count of zero.
 */
public interface VelocityStore extends AutoCloseable {

    Optional<VelocitySnapshot> record(UUID sourceAccountId, UUID callerId, String idempotencyKey, long amountMinor);

    @Override
    void close();
}
