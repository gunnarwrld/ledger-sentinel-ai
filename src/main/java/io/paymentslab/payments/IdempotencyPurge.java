package io.paymentslab.payments;

import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deletes expired idempotency snapshots in batches. The permanent backstops ({@code payments},
 * {@code fundings}, {@code accounts.opening_idempotency_key}) are left in place, so a retry after
 * purge is {@code 409 IDEMPOTENCY_KEY_EXPIRED} rather than a second movement of money.
 *
 * <p>Run with {@code ./gradlew run --args=purge-idempotency}. Schedule it outside the request path.
 */
public final class IdempotencyPurge {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyPurge.class);

    private IdempotencyPurge() {}

    /**
     * Deletes every snapshot with {@code expires_at < now()} and a stored response. Rows still in
     * flight (no response) and unexpired rows stay. Safe to run twice: the second run deletes nothing.
     *
     * @return how many snapshots were deleted
     */
    public static int run(DSLContext db, int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be at least 1");
        }
        int total = 0;
        int deleted;
        do {
            deleted = db.execute("""
                    DELETE FROM idempotency_keys WHERE ctid IN (
                      SELECT ctid FROM idempotency_keys
                       WHERE expires_at < now() AND response_status IS NOT NULL
                       ORDER BY expires_at
                       LIMIT ?
                       FOR UPDATE SKIP LOCKED)""", batchSize);
            total += deleted;
        } while (deleted > 0);
        log.info("purged {} expired idempotency snapshot(s)", total);
        return total;
    }
}
