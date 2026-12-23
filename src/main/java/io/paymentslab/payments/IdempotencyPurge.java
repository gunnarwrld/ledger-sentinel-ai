package io.paymentslab.payments;

import io.paymentslab.platform.FaultInjector;
import java.util.List;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deletes expired idempotency snapshots in batches. The permanent backstops ({@code payments},
 * {@code fundings}, {@code accounts.opening_idempotency_key}) are left in place, so a retry after
 * purge is {@code 409 IDEMPOTENCY_KEY_EXPIRED} rather than a second movement of money.
 *
 * <p>Only the operations in {@link #PURGEABLE} are purged: those with a permanent backstop. Every
 * other snapshot (a reversal, any operation added later) is kept, because it is the only record that
 * its key was used: without it the same caller and key could act on a different resource.
 *
 * <p>Purge is off until {@link #enable} runs. Enable it once every server runs V8 or later. A server
 * older than V8 records a funding or an account opening only in its snapshot and answers a retry from
 * the snapshot alone. Each batch turns such a snapshot into its backstop in the statement that deletes
 * it, and V8's {@code idempotency_key_not_expired} check refuses, at commit, an older server's retry of
 * a key whose snapshot is gone. {@link #disable} waits for a running batch (each batch holds the gate
 * row {@code FOR SHARE}), and no batch starts after it returns.
 *
 * <p>Run as the migration user ({@code DB_MIGRATION_USER}): the API's role cannot delete snapshots
 * (ADR 0011). Commands: {@code enable-idempotency-purge}, {@code purge-idempotency},
 * {@code disable-idempotency-purge}. Schedule the purge outside the request path.
 */
public final class IdempotencyPurge {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyPurge.class);

    /** Fault point inside a batch's transaction, after the gate row is locked (specs only). */
    public static final String IN_BATCH = "idempotency-purge.in-batch";

    /** Fault point between two batches, after the first has committed (specs only). */
    public static final String BETWEEN_BATCHES = "idempotency-purge.between-batches";

    /** Fills missing backstops from the snapshots in {@code source} (a table or CTE of idempotency_keys rows). */
    private static String reconcileFundings(String source) {
        return """
                INSERT INTO fundings (journal_entry_id, operator_id, idempotency_key, account_id, amount_minor, created_at)
                SELECT k.resource_id, k.caller_id, k.idempotency_key, p.account_id, p.amount_minor, e.created_at
                FROM %s k
                JOIN journal_entries e ON e.id = k.resource_id
                JOIN postings p ON p.journal_entry_id = k.resource_id
                WHERE k.operation = 'funding.create'
                  AND k.response_status IS NOT NULL
                  AND p.amount_minor > 0
                  AND p.account_id <> '00000000-0000-0000-0000-000000000001'
                ON CONFLICT DO NOTHING""".formatted(source);
    }

    private static String reconcileOpenings(String source) {
        return """
                UPDATE accounts a
                SET opening_idempotency_key = k.idempotency_key
                FROM %s k
                WHERE k.operation = 'account.create'
                  AND k.response_status IS NOT NULL
                  AND k.resource_id = a.id
                  AND a.opening_idempotency_key IS NULL""".formatted(source);
    }

    /**
     * Operations whose effect stays unique without the snapshot. Reversals ({@code transfer.reverse})
     * have no such backstop yet, so their snapshots are never purged.
     */
    public static final List<String> PURGEABLE = List.of("account.create", "funding.create", "transfer.create");

    private static final String PURGEABLE_SQL = String.join(", ", PURGEABLE.stream().map(op -> "'" + op + "'").toList());

    private IdempotencyPurge() {}

    /**
     * Reconciles every backstop from the snapshots that exist now (catching writes older servers made
     * after V8's backfill), then enables purge. Safe to run twice.
     *
     * @return how many fundings rows the reconcile added
     */
    public static int enable(DSLContext db) {
        return db.transactionResult(c -> {
            DSLContext tx = DSL.using(c);
            int fundings = tx.execute(reconcileFundings("idempotency_keys"));
            int openings = tx.execute(reconcileOpenings("idempotency_keys"));
            tx.execute("INSERT INTO idempotency_purge_gate DEFAULT VALUES ON CONFLICT DO NOTHING");
            log.info("idempotency purge enabled; reconciled {} funding(s) and {} account opening(s)", fundings, openings);
            return fundings;
        });
    }

    /** Waits for a running batch to commit; no batch starts after this returns. */
    public static void disable(DSLContext db) {
        db.execute("DELETE FROM idempotency_purge_gate");
        log.info("idempotency purge disabled");
    }

    public static boolean enabled(DSLContext db) {
        return db.fetchExists(DSL.table("idempotency_purge_gate"));
    }

    /**
     * Deletes every snapshot of a {@link #PURGEABLE} operation with {@code expires_at < now()} and a
     * stored response. Rows still in flight (no response), unexpired rows and other operations stay.
     * Each batch first fills any missing backstop from the snapshots it is about to delete, in the
     * same statement. Each batch is its own transaction
     * and first locks the gate row {@code FOR SHARE}; if purge was disabled meanwhile, the run stops
     * there. Safe to run twice: the second run deletes nothing.
     *
     * @return how many snapshots were deleted
     * @throws IllegalStateException if purge has not been enabled
     */
    public static int run(DSLContext db, int batchSize) {
        return run(db, batchSize, FaultInjector.NONE);
    }

    public static int run(DSLContext db, int batchSize, FaultInjector faults) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be at least 1");
        }
        if (!enabled(db)) {
            throw new IllegalStateException("idempotency purge is disabled: run enable-idempotency-purge once"
                    + " every server is on schema version 8 or later");
        }
        int total = 0;
        int deleted;
        do {
            if (total > 0) {
                faults.at(BETWEEN_BATCHES);
            }
            deleted = db.transactionResult(c -> batch(DSL.using(c), batchSize, faults));
            if (deleted < 0) {
                log.info("idempotency purge was disabled while running; stopped after {} snapshot(s)", total);
                return total;
            }
            total += deleted;
        } while (deleted > 0);
        log.info("purged {} expired idempotency snapshot(s)", total);
        return total;
    }

    /** One batch in the caller's transaction; -1 when the gate is closed. */
    private static int batch(DSLContext tx, int batchSize, FaultInjector faults) {
        boolean open = tx.fetchOptional("SELECT 1 FROM idempotency_purge_gate FOR SHARE").isPresent();
        if (!open) {
            return -1;
        }
        faults.at(IN_BATCH);
        return tx.execute("""
                WITH batch AS (
                  SELECT ctid AS row_id, caller_id, operation, idempotency_key, response_status, resource_id
                  FROM idempotency_keys
                  WHERE expires_at < now() AND response_status IS NOT NULL
                    AND operation IN (%s)
                  ORDER BY expires_at
                  LIMIT ?
                  FOR UPDATE SKIP LOCKED),
                funded AS (%s RETURNING 1),
                opened AS (%s RETURNING 1)
                DELETE FROM idempotency_keys WHERE ctid IN (SELECT row_id FROM batch)"""
                .formatted(PURGEABLE_SQL, reconcileFundings("batch"), reconcileOpenings("batch")), batchSize);
    }
}
