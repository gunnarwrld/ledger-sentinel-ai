package io.paymentslab.ledger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * Re-checks the ledger invariants (DESIGN §5) with plain SQL, so the same queries can be pasted
 * into psql. Run after integration specs, property runs, load tests and crash demos. An empty
 * result means every check passed. I12 checks that a payment which moved money names an entry
 * that moves exactly its amount from its source to its destination.
 *
 * <p>I9b and I11 read {@code flyway_schema_history}, which {@code payments_app} may not read (V7): run
 * the checker as the migration user (the table owner), as the specs do.
 */
public final class InvariantChecker {

    public record Violation(String invariant, String detail) {}

    private record Check(String invariant, String description, String sql) {}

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
                    "fundings_append_only", "fundings_no_truncate")),
            // Every funding since V8 has its fundings row (the key's permanent backstop). V8 built rows
            // for older fundings from their snapshots. An older FUNDING entry with no snapshot was written
            // outside the API: it never had a key to protect and its operator is unknown (actor_id stays
            // NULL, V11), so it is exempt instead of failing this check forever. Missing V8 history
            // exempts nothing.
            new Check("I11", "FUNDING entry without exactly one fundings row", """
                    SELECT e.id::text
                    FROM journal_entries e
                    WHERE e.kind = 'FUNDING'
                      AND (SELECT count(*) FROM fundings f WHERE f.journal_entry_id = e.id) <> 1
                      AND NOT (
                        NOT EXISTS (SELECT 1 FROM fundings f WHERE f.journal_entry_id = e.id)
                        AND e.created_at < coalesce(
                            (SELECT installed_on FROM flyway_schema_history WHERE version = '8'), '-infinity'))"""),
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
            // Pre-V11 FUNDING rows may still be NULL: their operator lived only in idempotency snapshots.
            new Check("I9b", "entry posted after V11 without an actor", """
                    SELECT e.id::text
                    FROM journal_entries e
                    WHERE e.actor_id IS NULL
                      AND e.created_at >= (
                        SELECT installed_on FROM flyway_schema_history WHERE version = '11')"""));

    public List<Violation> check(DSLContext db) {
        List<Violation> violations = new ArrayList<>();
        for (Check check : CHECKS) {
            for (Record row : db.fetch(check.sql())) {
                violations.add(new Violation(check.invariant(), check.description() + ": " + row.get(0)));
            }
        }
        return violations;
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
