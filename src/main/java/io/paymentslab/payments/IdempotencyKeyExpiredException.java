package io.paymentslab.payments;

import java.util.UUID;

/**
 * The snapshot for this key has been purged, and the permanent backstop shows the key was already
 * used. The client gets {@code 409 IDEMPOTENCY_KEY_EXPIRED}; nothing is written.
 */
public final class IdempotencyKeyExpiredException extends RuntimeException {

    private final String location;

    private IdempotencyKeyExpiredException(String where, String location) {
        super("This key was used for a request whose stored response has expired; the original resource is at "
                + where, null, false, false);
        this.location = location;
    }

    public static IdempotencyKeyExpiredException transfer(UUID transferId) {
        String path = "/v1/transfers/" + transferId;
        return new IdempotencyKeyExpiredException(path, path);
    }

    public static IdempotencyKeyExpiredException account(UUID accountId) {
        String path = "/v1/accounts/" + accountId;
        return new IdempotencyKeyExpiredException(path, path);
    }

    /** Fundings have no GET route, so the journal entry id is named in the detail and there is no Location. */
    public static IdempotencyKeyExpiredException funding(UUID journalEntryId) {
        return new IdempotencyKeyExpiredException("journal entry " + journalEntryId, null);
    }

    /** {@code Location} header value, or null when the resource has no URL. */
    public String location() {
        return location;
    }
}
