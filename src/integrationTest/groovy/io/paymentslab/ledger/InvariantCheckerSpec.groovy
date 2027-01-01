package io.paymentslab.ledger

import static io.paymentslab.support.LedgerFixtures.caller
import static io.paymentslab.support.LedgerFixtures.customerAccount

import io.paymentslab.ledger.SystemAccounts

import io.paymentslab.money.Money
import io.paymentslab.money.TransferAmount
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import spock.lang.Specification

/**
 * The checker must report every kind of damage it claims to detect. Each feature breaks its own
 * database copy on purpose (disabling guards where needed) and expects the matching violation.
 */
class InvariantCheckerSpec extends Specification {

    static final Currency EUR = Currency.getInstance("EUR")

    TestDatabase db = TestDatabases.create()
    LedgerService ledger = new LedgerService()
    InvariantChecker invariants = new InvariantChecker()
    UUID alice = customerAccount(db.dsl)
    UUID bob = customerAccount(db.dsl)
    UUID actor = caller(db.dsl)

    def cleanup() {
        db.close()
    }

    def "a freshly migrated database has no violations"() {
        expect:
        invariants.check(db.dsl) == []
    }

    def "a ledger written by the service has no violations"() {
        given:
        db.inTransaction { tx -> new FundingService(ledger).fund(tx, actor, alice, TransferAmount.of(50_00, EUR)) }
        db.inTransaction { tx -> ledger.post(tx, transfer(alice, bob, 20_00)) }

        expect:
        invariants.check(db.dsl) == []
    }

    def "reports a balance that no longer matches its postings (I7) and the broken total (I6)"() {
        given:
        db.inTransaction { tx -> new FundingService(ledger).fund(tx, actor, alice, TransferAmount.of(50_00, EUR)) }

        when:
        db.dsl.execute("UPDATE accounts SET balance_minor = balance_minor + 1 WHERE id = ?::uuid", alice)
        def found = invariants.check(db.dsl)

        then:
        found*.invariant() as Set == ["I6", "I7"] as Set
        found.find { it.invariant() == "I7" }.detail().contains(alice.toString())
    }

    def "reports an unbalanced entry (I5) when the balance triggers have been bypassed"() {
        given:
        db.dsl.execute("ALTER TABLE postings DISABLE TRIGGER postings_entry_balanced")
        db.dsl.execute("ALTER TABLE journal_entries DISABLE TRIGGER journal_entries_balanced")
        def entry = UUID.randomUUID()

        when:
        db.inTransaction { tx ->
            tx.execute("INSERT INTO journal_entries (id, kind, currency, actor_id) VALUES (?::uuid, 'FUNDING', 'EUR', ?::uuid)", entry, actor)
            tx.execute("INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor) VALUES (?::uuid, ?::uuid, 'EUR', 100)", entry, alice)
        }
        def found = invariants.check(db.dsl)

        then:
        found.any { it.invariant() == "I5" && it.detail().contains(entry.toString()) }
        found.any { it.invariant() == "I5" && it.detail().contains("postings_entry_balanced") }
    }

    def "reports a customer account below zero (I8) when the CHECK constraint has been dropped"() {
        given:
        db.dsl.execute("ALTER TABLE accounts DROP CONSTRAINT accounts_no_overdraft")

        when:
        db.dsl.execute("UPDATE accounts SET balance_minor = -1 WHERE id = ?::uuid", alice)

        then:
        invariants.check(db.dsl).any { it.invariant() == "I8" && it.detail().contains(alice.toString()) }
    }

    def "reports a disabled append-only trigger (I9)"() {
        when:
        db.dsl.execute("ALTER TABLE postings DISABLE TRIGGER postings_append_only")

        then:
        invariants.check(db.dsl).any { it.invariant() == "I9" && it.detail().contains("postings_append_only") }
    }

    def "reports an entry posted after V11 without an actor (I9b)"() {
        given:
        db.dsl.execute("ALTER TABLE journal_entries DROP CONSTRAINT journal_entries_actor_required")
        def entry = UUID.randomUUID()

        when:
        db.inTransaction { tx ->
            tx.execute("INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'FUNDING', 'EUR')", entry)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                          VALUES (?::uuid, ?::uuid, 'EUR', -100), (?::uuid, ?::uuid, 'EUR', 100)""",
                    entry, SystemAccounts.FUNDING, entry, alice)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor - 100 WHERE id = ?::uuid", SystemAccounts.FUNDING)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor + 100 WHERE id = ?::uuid", alice)
        }
        def found = invariants.check(db.dsl)

        then:
        found.any { it.invariant() == "I9b" && it.detail().contains(entry.toString()) }
    }

    def "reports a reversal that doesn't mirror the entry it reverses (I9)"() {
        given:
        db.inTransaction { tx -> new FundingService(ledger).fund(tx, actor, alice, TransferAmount.of(50_00, EUR)) }
        def original = db.inTransaction { tx -> ledger.post(tx, transfer(alice, bob, 20_00)) }.entryId()
        def wrong = UUID.randomUUID()

        when: "a balanced reversal for the wrong amount, written with plain SQL that keeps every balance consistent"
        db.inTransaction { tx ->
            tx.execute("INSERT INTO journal_entries (id, kind, currency, reverses_id, actor_id) VALUES (?::uuid, 'REVERSAL', 'EUR', ?::uuid, ?::uuid)", wrong, original, actor)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                          VALUES (?::uuid, ?::uuid, 'EUR', -500), (?::uuid, ?::uuid, 'EUR', 500)""", wrong, bob, wrong, alice)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor - 500 WHERE id = ?::uuid", bob)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor + 500 WHERE id = ?::uuid", alice)
        }
        def found = invariants.check(db.dsl)

        then: "only the mirror check notices: every entry balances and every balance matches its postings"
        found*.invariant() == ["I9"]
        found[0].detail().contains(wrong.toString())
    }

    def "reports a FUNDING entry inserted with plain SQL and no fundings row"() {
        given:
        def entry = UUID.randomUUID()
        db.inTransaction { tx ->
            tx.execute("INSERT INTO journal_entries (id, kind, currency, actor_id) VALUES (?::uuid, 'FUNDING', 'EUR', ?::uuid)", entry, actor)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                    VALUES (?::uuid, ?::uuid, 'EUR', -100), (?::uuid, ?::uuid, 'EUR', 100)""",
                    entry, SystemAccounts.FUNDING, entry, alice)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor - 100 WHERE id = ?::uuid", SystemAccounts.FUNDING)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor + 100 WHERE id = ?::uuid", alice)
        }

        expect:
        invariants.check(db.dsl).any { it.invariant() == "I11" && it.detail().contains(entry.toString()) }
    }

    def "reports a posted payment whose entry does not move exactly its amount (I12)"() {
        given:
        db.inTransaction { tx -> new FundingService(ledger).fund(tx, actor, alice, TransferAmount.of(50_00, EUR)) }
        def entry = db.inTransaction { tx -> ledger.post(tx, transfer(alice, bob, 20_00)) }.entryId()
        def owner = db.dsl.fetchValue("SELECT owner_id FROM accounts WHERE id = ?::uuid", alice)
        def payment = UUID.randomUUID()
        db.dsl.execute("""INSERT INTO payments (id, caller_id, idempotency_key, source_account_id, dest_account_id,
                currency, amount_minor, status, journal_entry_id, fraud_ruleset, fraud_outcome, fraud_reasons)
                VALUES (?::uuid, ?::uuid, ?, ?::uuid, ?::uuid, 'EUR', 2000, 'POSTED', ?::uuid, 'v1', 'APPROVE', '{}')""",
                payment, owner, "idem-$payment".toString(), alice, bob, entry)
        db.dsl.execute("""INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, event_type, payload)
                VALUES (?::uuid, 'transfer', ?::uuid, 'transfer.posted', '{}'::jsonb)""",
                UUID.randomUUID(), payment)

        expect: "the matching amount is clean"
        !invariants.check(db.dsl).any { it.invariant() == "I12" }

        when: "the payment claims a different amount from the one its entry posted"
        db.dsl.execute("UPDATE payments SET amount_minor = 1900 WHERE id = ?::uuid", payment)

        then:
        def found = invariants.check(db.dsl)
        found*.invariant() == ["I12"]
        found[0].detail().contains(payment.toString())
    }

    def "reports a reversed payment whose reversal entry does not point back to its own entry (I12)"() {
        given:
        db.inTransaction { tx -> new FundingService(ledger).fund(tx, actor, alice, TransferAmount.of(50_00, EUR)) }
        def first = db.inTransaction { tx -> ledger.post(tx, transfer(alice, bob, 10_00)) }.entryId()
        def second = db.inTransaction { tx -> ledger.post(tx, transfer(alice, bob, 10_00)) }.entryId()
        def firstReversal = db.inTransaction { tx -> ledger.reverse(tx, first, actor) }.entryId()
        def secondReversal = db.inTransaction { tx -> ledger.reverse(tx, second, actor) }.entryId()
        def owner = db.dsl.fetchValue("SELECT owner_id FROM accounts WHERE id = ?::uuid", alice)
        def payment = UUID.randomUUID()
        db.dsl.execute("""INSERT INTO payments (id, caller_id, idempotency_key, source_account_id, dest_account_id,
                currency, amount_minor, status, journal_entry_id, reversal_entry_id, reversed_by,
                fraud_ruleset, fraud_outcome, fraud_reasons)
                VALUES (?::uuid, ?::uuid, ?, ?::uuid, ?::uuid, 'EUR', 1000, 'REVERSED', ?::uuid, ?::uuid, ?::uuid,
                'v1', 'APPROVE', '{}')""",
                payment, owner, "idem-$payment".toString(), alice, bob, first, firstReversal, actor)
        db.dsl.execute("""INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, event_type, payload)
                VALUES (?::uuid, 'transfer', ?::uuid, 'transfer.posted', '{}'::jsonb),
                       (?::uuid, 'transfer', ?::uuid, 'transfer.reversed', '{}'::jsonb)""",
                UUID.randomUUID(), payment, UUID.randomUUID(), payment)

        expect: "a matching reversal link is clean for I12"
        !invariants.check(db.dsl).any { it.invariant() == "I12" && it.detail().contains(payment.toString()) }

        when: "the payment names the other transfer's reversal entry"
        db.dsl.execute("UPDATE payments SET reversal_entry_id = ?::uuid WHERE id = ?::uuid", secondReversal, payment)

        then:
        def found = invariants.check(db.dsl)
        found.any { it.invariant() == "I12" && it.detail().contains(payment.toString()) }
    }

    def "reports an account whose last status event disagrees with accounts.status"() {
        given:
        def operator = caller(db.dsl)
        db.dsl.execute("""INSERT INTO account_status_events
                (id, account_id, previous_status, new_status, reason, actor_id)
                VALUES (?::uuid, ?::uuid, 'ACTIVE', 'FROZEN', 'mismatch', ?::uuid)""",
                UUID.randomUUID(), alice, operator)

        when:
        def found = invariants.check(db.dsl)

        then:
        found.any { it.detail().contains(alice.toString()) }
    }

    def "reports a posted payment that has no transfer.posted outbox event (I13)"() {
        given:
        db.inTransaction { tx -> new FundingService(ledger).fund(tx, actor, alice, TransferAmount.of(50_00, EUR)) }
        def entry = db.inTransaction { tx -> ledger.post(tx, transfer(alice, bob, 20_00)) }.entryId()
        def owner = db.dsl.fetchValue("SELECT owner_id FROM accounts WHERE id = ?::uuid", alice)
        def payment = UUID.randomUUID()
        db.dsl.execute("""INSERT INTO payments (id, caller_id, idempotency_key, source_account_id, dest_account_id,
                currency, amount_minor, status, journal_entry_id, fraud_ruleset, fraud_outcome, fraud_reasons)
                VALUES (?::uuid, ?::uuid, ?, ?::uuid, ?::uuid, 'EUR', 2000, 'POSTED', ?::uuid, 'v1', 'APPROVE', '{}')""",
                payment, owner, "idem-$payment".toString(), alice, bob, entry)

        when:
        def found = invariants.check(db.dsl)

        then:
        found.any { it.invariant() == "I13" && it.detail().contains(payment.toString()) }
    }

    def "trial balance reports zero net, customer and system sums, and counts after funding, transfer and reversal"() {
        given:
        db.inTransaction { tx -> new FundingService(ledger).fund(tx, actor, alice, TransferAmount.of(50_00, EUR)) }
        def entry = db.inTransaction { tx -> ledger.post(tx, transfer(alice, bob, 20_00)) }.entryId()
        db.inTransaction { tx -> ledger.reverse(tx, entry, actor) }

        when:
        def rows = invariants.trialBalance(db.dsl)
        def eur = rows.find { it.currency() == "EUR" }

        then:
        eur != null
        eur.netBalanceSumMinor() == 0
        eur.customerBalanceSumMinor() + eur.systemBalanceSumMinor() == 0
        eur.customerBalanceSumMinor() == 50_00
        eur.accountCount() >= 3
        eur.journalEntryCount() == 3
        eur.postingCount() == 6
    }

    private JournalEntryRequest transfer(UUID from, UUID to, long minor) {
        new JournalEntryRequest(EntryKind.TRANSFER, EUR, null, [
                new Posting(from, Money.of(-minor, EUR)),
                new Posting(to, Money.of(minor, EUR))], actor)
    }
}
