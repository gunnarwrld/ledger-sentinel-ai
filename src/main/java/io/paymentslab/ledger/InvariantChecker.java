package io.paymentslab.ledger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;

/**
 * Re-checks the ledger invariants (DESIGN §5) with plain SQL, so the same queries can be pasted
 * into psql. Run after integration specs, property runs, load tests and crash demos. An empty
 * result means every check passed. I12 checks that a payment which moved money names an entry
 * that moves exactly its amount from its source to its destination.
 *
 * <p>I9b and I11 exempt only the entries their migrations recorded by id ({@code fundings_without_key},
 * V8; {@code journal_entries_without_actor}, V11), never by date. If such a table is missing they
 * exempt nothing and report it. {@code payments_app} cannot read those tables: run the checker as the
 * migration user (the table owner), as the specs and {@code check-invariants} do.
 */
public final class InvariantChecker {

    public record Violation(String invariant, String detail) {}

    public record TrialBalance(
            String currency,
            long customerBalanceSumMinor,
            long systemBalanceSumMinor,
            long netBalanceSumMinor,
            long accountCount,
            long journalEntryCount,
            long postingCount,
            Map<String, Long> paymentCountByStatus,
            long pendingOutboxCount,
            long deadOutboxCount) {}

    /**
     * {@code evidence} names a table a migration filled with the exact entries a check exempts. When
     * it is missing, the check runs {@code withoutEvidence} instead (no exemption) and says so.
     */
    private record Check(String invariant, String description, String sql, String evidence, String withoutEvidence) {
        Check(String invariant, String description, String sql) {
            this(invariant, description, sql, null, null);
        }
    }

    private static final List<Check> CHECKS = List.of(
            new Check("I5", "journal entry is not balanced", """
                    SELECT e.id::text
                    FROM journal_entries e LEFT JOIN postings p ON p.journal_entry_id = e.id
                    GROUP BY e.id
                    HAVING count(p.id) < 2 OR coalesce(sum(p.amount_minor), 0) <> 0"""),
            new Check("I5", "posting currency differs from its entry", """
                    SELECT p.id::text
                    FROM postings p JOIN journal_entries e ON e.id = p.journal_entry_id
                    WHERE p.currency <> e.currency"""),
            new Check("I5", "balance trigger missing or disabled",
                    missingTriggers("postings_entry_balanced", "journal_entries_balanced")),
            new Check("I6", "balances don't sum to zero", """
                    SELECT currency || ' total ' || sum(balance_minor)
                    FROM accounts
                    GROUP BY currency
                    HAVING sum(balance_minor) <> 0"""),
            new Check("I7", "balance differs from the sum of its postings", """
                    SELECT a.id::text || ' balance ' || a.balance_minor || ' postings ' || coalesce(sum(p.amount_minor), 0)
                    FROM accounts a LEFT JOIN postings p ON p.account_id = a.id
                    GROUP BY a.id
                    HAVING a.balance_minor <> coalesce(sum(p.amount_minor), 0)"""),
            new Check("I8", "account below zero without allow_negative", """
                    SELECT id::text || ' balance ' || balance_minor
                    FROM accounts
                    WHERE NOT allow_negative AND balance_minor < 0"""),
            new Check("I9", "append-only trigger missing or disabled", missingTriggers(
                    "journal_entries_append_only", "journal_entries_no_truncate",
                    "postings_append_only", "postings_no_truncate",
                    "fundings_append_only", "fundings_no_truncate",
                    "fundings_without_key_append_only", "fundings_without_key_no_truncate",
                    "journal_entries_without_actor_append_only", "journal_entries_without_actor_no_truncate",
                    "account_status_events_append_only", "account_status_events_no_truncate")),
            // Every funding has its fundings row (the key's permanent backstop): V8 built them from the
            // snapshots, V11 from any an older server wrote later. The only exemption is the list V8
            // recorded by id of FUNDING entries no snapshot named (written outside the API, never keyed).
            new Check("I11", "FUNDING entry without exactly one fundings row", """
                    SELECT e.id::text
                    FROM journal_entries e
                    WHERE e.kind = 'FUNDING'
                      AND (SELECT count(*) FROM fundings f WHERE f.journal_entry_id = e.id) <> 1
                      AND NOT (
                        NOT EXISTS (SELECT 1 FROM fundings f WHERE f.journal_entry_id = e.id)
                        AND EXISTS (SELECT 1 FROM fundings_without_key x WHERE x.journal_entry_id = e.id))""",
                    "fundings_without_key", """
                    SELECT e.id::text
                    FROM journal_entries e
                    WHERE e.kind = 'FUNDING'
                      AND (SELECT count(*) FROM fundings f WHERE f.journal_entry_id = e.id) <> 1"""),
            // A balanced reversal for the wrong amount passes every check above. The two EXCEPT ALLs
            // compare the multisets of (account, amount) in both directions.
            new Check("I9", "reversal doesn't mirror the entry it reverses", """
                    SELECT r.id::text
                    FROM journal_entries r
                    WHERE r.kind = 'REVERSAL'
                      AND EXISTS (
                        (SELECT account_id, -amount_minor FROM postings WHERE journal_entry_id = r.reverses_id
                         EXCEPT ALL
                         SELECT account_id, amount_minor FROM postings WHERE journal_entry_id = r.id)
                        UNION ALL
                        (SELECT account_id, amount_minor FROM postings WHERE journal_entry_id = r.id
                         EXCEPT ALL
                         SELECT account_id, -amount_minor FROM postings WHERE journal_entry_id = r.reverses_id))"""),
            // A balanced entry for a different amount still passes I5–I9. POSTED and REVERSED
            // payments keep the original entry on journal_entry_id (the reversal is a second entry).
            new Check("I12", "posted payment entry does not move exactly its amount", """
                    SELECT p.id::text
                    FROM payments p
                    WHERE p.status IN ('POSTED', 'REVERSED')
                      AND (
                        (SELECT count(*) FROM postings g WHERE g.journal_entry_id = p.journal_entry_id) <> 2
                        OR NOT EXISTS (
                            SELECT 1 FROM postings s
                            WHERE s.journal_entry_id = p.journal_entry_id
                              AND s.account_id = p.source_account_id
                              AND s.amount_minor = -p.amount_minor
                              AND s.currency = p.currency)
                        OR NOT EXISTS (
                            SELECT 1 FROM postings d
                            WHERE d.journal_entry_id = p.journal_entry_id
                              AND d.account_id = p.dest_account_id
                              AND d.amount_minor = p.amount_minor
                              AND d.currency = p.currency))"""),
            new Check("I12", "reversed payment reversal entry does not point back to its own entry", """
                    SELECT p.id::text
                    FROM payments p
                    WHERE p.status = 'REVERSED'
                      AND NOT EXISTS (
                        SELECT 1 FROM journal_entries r
                        WHERE r.id = p.reversal_entry_id
                          AND r.kind = 'REVERSAL'
                          AND r.reverses_id = p.journal_entry_id)"""),
            new Check("I13", "payment missing its outbox event", """
                    SELECT p.id::text
                    FROM payments p
                    WHERE (p.status IN ('POSTED', 'REVERSED') AND NOT EXISTS (
                            SELECT 1 FROM outbox_events e
                            WHERE e.aggregate_id = p.id AND e.event_type = 'transfer.posted'))
                       OR (p.status = 'DECLINED' AND NOT EXISTS (
                            SELECT 1 FROM outbox_events e
                            WHERE e.aggregate_id = p.id AND e.event_type = 'transfer.declined'))
                       OR (p.status = 'REVERSED' AND NOT EXISTS (
                            SELECT 1 FROM outbox_events e
                            WHERE e.aggregate_id = p.id AND e.event_type = 'transfer.reversed'))
                       OR (p.status = 'REVIEW_REQUIRED' AND NOT EXISTS (
                            SELECT 1 FROM outbox_events e
                            WHERE e.aggregate_id = p.id AND e.event_type = 'transfer.review'))"""),
            // The only entries allowed no actor are those V11 recorded by id (pre-V11 fundings, whose
            // operator lived only in idempotency snapshots, and entries written outside the API).
            new Check("I9b", "entry without an actor that V11 did not record", """
                    SELECT e.id::text
                    FROM journal_entries e
                    WHERE e.actor_id IS NULL
                      AND NOT EXISTS (SELECT 1 FROM journal_entries_without_actor x WHERE x.journal_entry_id = e.id)""",
                    "journal_entries_without_actor", """
                    SELECT e.id::text FROM journal_entries e WHERE e.actor_id IS NULL"""),
            new Check("I9b", "actor constraint missing", """
                    SELECT 'journal_entries_actor_required'
                    WHERE NOT EXISTS (
                        SELECT 1 FROM pg_constraint
                        WHERE conname = 'journal_entries_actor_required' AND conrelid = 'journal_entries'::regclass)"""),
            // Accounts from before V14 have no events and must still be ACTIVE. After a change, the
            // last event's new_status is the account's status.
            new Check("I15", "account status disagrees with its last status event", """
                    SELECT a.id::text
                    FROM accounts a
                    LEFT JOIN LATERAL (
                        SELECT e.new_status
                        FROM account_status_events e
                        WHERE e.account_id = a.id
                        ORDER BY e.created_at DESC, e.id DESC
                        LIMIT 1
                    ) last ON true
                    WHERE (last.new_status IS NULL AND a.status <> 'ACTIVE')
                       OR (last.new_status IS NOT NULL AND last.new_status <> a.status)"""));

    /** One REPEATABLE READ READ ONLY snapshot for the whole command. */
    public static <T> T inReadOnlySnapshot(DSLContext db, Function<DSLContext, T> work) {
        return db.transactionResult(configuration -> {
            DSLContext tx = DSL.using(configuration);
            tx.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
            return work.apply(tx);
        });
    }

    public List<Violation> check(DSLContext db) {
        List<Violation> violations = new ArrayList<>();
        for (Check check : CHECKS) {
            String sql = check.sql();
            if (check.evidence() != null && !tableExists(db, check.evidence())) {
                violations.add(new Violation(check.invariant(), "migration evidence missing: " + check.evidence()));
                sql = check.withoutEvidence();
            }
            for (Record row : db.fetch(sql)) {
                violations.add(new Violation(check.invariant(), check.description() + ": " + row.get(0)));
            }
        }
        return violations;
    }

    public List<TrialBalance> trialBalance(DSLContext db) {
        List<TrialBalance> rows = new ArrayList<>();
        for (Record currencyRow : db.fetch("SELECT DISTINCT currency FROM accounts ORDER BY currency")) {
            String currency = currencyRow.get(0, String.class).trim();
            long customer = number(db.fetchValue(
                    "SELECT coalesce(sum(balance_minor), 0) FROM accounts WHERE currency = ? AND kind = 'CUSTOMER'",
                    currency));
            long system = number(db.fetchValue(
                    "SELECT coalesce(sum(balance_minor), 0) FROM accounts WHERE currency = ? AND kind = 'SYSTEM'",
                    currency));
            long accounts = number(db.fetchValue("SELECT count(*) FROM accounts WHERE currency = ?", currency));
            long entries = number(db.fetchValue("SELECT count(*) FROM journal_entries WHERE currency = ?", currency));
            long postings = number(db.fetchValue("SELECT count(*) FROM postings WHERE currency = ?", currency));
            Map<String, Long> byStatus = new LinkedHashMap<>();
            for (Record statusRow : db.fetch(
                    "SELECT status, count(*) FROM payments WHERE currency = ? GROUP BY status ORDER BY status",
                    currency)) {
                byStatus.put(statusRow.get(0, String.class), statusRow.get(1, Long.class));
            }
            long pending = number(db.fetchValue(
                    "SELECT count(*) FROM outbox_events WHERE status = 'PENDING'"));
            long dead = number(db.fetchValue(
                    "SELECT count(*) FROM outbox_events WHERE status = 'DEAD'"));
            rows.add(new TrialBalance(currency, customer, system, customer + system, accounts, entries, postings,
                    byStatus, pending, dead));
        }
        return rows;
    }

    private static long number(Object value) {
        return value == null ? 0L : ((Number) value).longValue();
    }

    private static boolean tableExists(DSLContext db, String table) {
        return Boolean.TRUE.equals(db.fetchValue("SELECT to_regclass(?) IS NOT NULL", "public." + table));
    }

    /** Selects each named trigger that doesn't exist or doesn't fire in normal operation. */
    private static String missingTriggers(String... names) {
        String expected = Arrays.stream(names).map(name -> "('" + name + "')").collect(Collectors.joining(", "));
        return """
                SELECT expected.name
                FROM (VALUES %s) AS expected(name)
                WHERE NOT EXISTS (
                    SELECT 1 FROM pg_trigger t WHERE t.tgname = expected.name AND t.tgenabled IN ('O', 'A'))"""
                .formatted(expected);
    }
}
