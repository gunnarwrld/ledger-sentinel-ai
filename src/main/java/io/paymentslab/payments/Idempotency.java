package io.paymentslab.payments;

import static io.paymentslab.db.Tables.IDEMPOTENCY_KEYS;

import io.paymentslab.db.tables.records.IdempotencyKeysRecord;
import io.paymentslab.platform.FaultInjector;
import io.paymentslab.platform.Metrics;
import io.paymentslab.platform.TxRunner;
import java.security.MessageDigest;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;

/**
 * Runs a POST at most once per (caller, operation, idempotency key), with ADR 0007's
 * single-transaction protocol. The key row is the transaction's first write, so a concurrent
 * duplicate waits on it (risk R3, proven by {@code IdempotencyProtocolSpec}). The response is stored
 * in the same commit as the work, so a response lost after commit is recovered by retrying.
 */
public final class Idempotency {

    public record Request(UUID callerId, String operation, String key, byte[] fingerprint) {}

    /** What the work produced: the exact status and body for the client, and the resource it made. */
    public record Completed(int status, String body, UUID resourceId) {}

    public record Result(int status, String body, boolean replayed) {}

    /** Fault point between a conflicting claim and the read of the stored snapshot (specs only). */
    public static final String AFTER_CONFLICT = "idempotency.after-conflict";

    /** Claim attempts when the snapshot keeps disappearing between conflict and read (purge). */
    private static final int MAX_CLAIMS = 3;

    private final TxRunner tx;
    private final FaultInjector faults;
    private final Metrics metrics;

    public Idempotency(TxRunner tx) {
        this(tx, FaultInjector.NONE);
    }

    public Idempotency(TxRunner tx, FaultInjector faults) {
        this(tx, faults, Metrics.NOOP);
    }

    public Idempotency(TxRunner tx, FaultInjector faults, Metrics metrics) {
        this.tx = tx;
        this.faults = faults;
        this.metrics = metrics == null ? Metrics.NOOP : metrics;
    }

    /**
     * An exception from {@code work} rolls back everything, key included: refusals are never stored,
     * and a retry with the same key runs again.
     */
    public Result execute(Request request, Function<DSLContext, Completed> work) {
        Result result = tx.inTransaction(t -> {
            for (int attempt = 1; !claim(t, request); attempt++) {
                faults.at(AFTER_CONFLICT);
                Optional<Result> stored = replay(t, request);
                if (stored.isPresent()) {
                    return stored.get();
                }
                // The snapshot was purged between the conflict and the read. Claim again: the work
                // then meets the permanent backstop and answers 409 IDEMPOTENCY_KEY_EXPIRED.
                if (attempt == MAX_CLAIMS) {
                    throw new IllegalStateException("idempotency snapshot vanished " + MAX_CLAIMS + " times in a row");
                }
            }
            Completed done = work.apply(t);
            t.update(IDEMPOTENCY_KEYS)
                    .set(IDEMPOTENCY_KEYS.RESPONSE_STATUS, done.status())
                    .set(IDEMPOTENCY_KEYS.RESPONSE_BODY, done.body())
                    .set(IDEMPOTENCY_KEYS.RESOURCE_ID, done.resourceId())
                    .where(key(request))
                    .execute();
            return new Result(done.status(), done.body(), false);
        });
        // Counted after the commit: an attempt that rolled back and ran again is not an outcome.
        metrics.idempotency(result.replayed() ? "replayed" : "fresh");
        return result;
    }

    /** True if this transaction now holds the key; false if a committed row already had it. */
    private boolean claim(DSLContext t, Request request) {
        try {
            return t.insertInto(IDEMPOTENCY_KEYS)
                    .set(IDEMPOTENCY_KEYS.CALLER_ID, request.callerId())
                    .set(IDEMPOTENCY_KEYS.OPERATION, request.operation())
                    .set(IDEMPOTENCY_KEYS.IDEMPOTENCY_KEY, request.key())
                    .set(IDEMPOTENCY_KEYS.REQUEST_HASH, request.fingerprint())
                    .onConflict(IDEMPOTENCY_KEYS.CALLER_ID, IDEMPOTENCY_KEYS.OPERATION, IDEMPOTENCY_KEYS.IDEMPOTENCY_KEY)
                    .doNothing()
                    .execute() == 1;
        } catch (DataAccessException e) {
            // Waiting out lock_timeout here means a duplicate is still running: answer 409, don't retry.
            if ("55P03".equals(TxRunner.sqlState(e))) {
                metrics.idempotency("in_progress");
                throw new RequestInProgressException();
            }
            throw e;
        }
    }

    /**
     * READ COMMITTED gives this statement a fresh snapshot, so it sees the row the wait was for.
     * Empty when {@code purge-idempotency} deleted the row after the conflict.
     */
    private Optional<Result> replay(DSLContext t, Request request) {
        IdempotencyKeysRecord stored = t.selectFrom(IDEMPOTENCY_KEYS).where(key(request)).fetchOne();
        if (stored == null) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(stored.getRequestHash(), request.fingerprint())) {
            metrics.idempotency("conflict");
            throw new IdempotencyKeyReusedException();
        }
        return Optional.of(new Result(stored.getResponseStatus(), stored.getResponseBody(), true));
    }

    private static Condition key(Request request) {
        return IDEMPOTENCY_KEYS.CALLER_ID.eq(request.callerId())
                .and(IDEMPOTENCY_KEYS.OPERATION.eq(request.operation()))
                .and(IDEMPOTENCY_KEYS.IDEMPOTENCY_KEY.eq(request.key()));
    }
}
