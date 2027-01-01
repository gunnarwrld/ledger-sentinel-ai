package io.paymentslab.db

import static io.paymentslab.support.ApiClient.json

import groovy.json.JsonSlurperClassic
import io.paymentslab.app.App
import io.paymentslab.ledger.InvariantChecker
import io.paymentslab.platform.DbRoles
import io.paymentslab.platform.Migrations
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.TestDatabases
import org.flywaydb.core.Flyway
import org.jooq.exception.DataAccessException
import spock.lang.Specification

/**
 * V10 on a database that already has payments (review finding on #14). Payments written before
 * screening existed become UNSCREENED instead of failing the migration, a historical POSTED payment
 * can still be reversed through the API as {@code payments_app}, and new payments must carry a real
 * decision.
 */
class FraudUpgradeSpec extends Specification {

    static final String SYSTEM = "00000000-0000-0000-0000-000000000001"

    def "a V9 database with payments upgrades; old payments are UNSCREENED, reversible, and new ones are screened"() {
        given: "a database at V9 with one POSTED and one DECLINED payment written before screening"
        def db = TestDatabases.createEmpty()
        App app = null
        Flyway.configure().dataSource(db.dataSource).locations("classpath:db/migration")
                .placeholders([appRole: DbRoles.APP]).target("9").load().migrate()
        def alice = CallerFixtures.customer(db.dsl)
        def operator = CallerFixtures.operator(db.dsl)
        def source = UUID.randomUUID()
        def dest = UUID.randomUUID()
        def funding = UUID.randomUUID()
        def transferEntry = UUID.randomUUID()
        def posted = UUID.randomUUID()
        def declined = UUID.randomUUID()
        db.inTransaction { tx ->
            [source, dest].each {
                tx.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')",
                        it, alice.id)
            }
            tx.execute("INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'FUNDING', 'EUR')", funding)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                    VALUES (?::uuid, ?::uuid, 'EUR', -1000), (?::uuid, ?::uuid, 'EUR', 1000)""",
                    funding, SYSTEM, funding, source)
            tx.execute("""INSERT INTO fundings (journal_entry_id, operator_id, idempotency_key, account_id, amount_minor)
                    VALUES (?::uuid, ?::uuid, 'legacy-funding', ?::uuid, 1000)""", funding, operator.id, source)
            tx.execute("INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'TRANSFER', 'EUR')", transferEntry)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                    VALUES (?::uuid, ?::uuid, 'EUR', -300), (?::uuid, ?::uuid, 'EUR', 300)""",
                    transferEntry, source, transferEntry, dest)
            tx.execute("""INSERT INTO payments (id, caller_id, idempotency_key, source_account_id, dest_account_id,
                            currency, amount_minor, status, journal_entry_id)
                    VALUES (?::uuid, ?::uuid, 'legacy-posted', ?::uuid, ?::uuid, 'EUR', 300, 'POSTED', ?::uuid)""",
                    posted, alice.id, source, dest, transferEntry)
            // Balances are kept by LedgerService, not by a trigger (I7), so the hand-written entries set them too.
            tx.execute("UPDATE accounts SET balance_minor = balance_minor - 1000 WHERE id = ?::uuid", SYSTEM)
            tx.execute("UPDATE accounts SET balance_minor = 700 WHERE id = ?::uuid", source)
            tx.execute("UPDATE accounts SET balance_minor = 300 WHERE id = ?::uuid", dest)
            tx.execute("""INSERT INTO payments (id, caller_id, idempotency_key, source_account_id, dest_account_id,
                            currency, amount_minor, status, decline_reason)
                    VALUES (?::uuid, ?::uuid, 'legacy-declined', ?::uuid, ?::uuid, 'EUR', 5000, 'DECLINED',
                            'INSUFFICIENT_FUNDS')""",
                    declined, alice.id, source, dest)
            tx.execute("""INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, event_type, payload)
                    VALUES (?::uuid, 'transfer', ?::uuid, 'transfer.posted', '{}'::jsonb),
                           (?::uuid, 'transfer', ?::uuid, 'transfer.declined', '{}'::jsonb)""",
                    UUID.randomUUID(), posted, UUID.randomUUID(), declined)
        }

        when: "the remaining migrations run on the populated database"
        Migrations.migrate(db.dataSource)

        then: "both old payments are marked UNSCREENED, with no ruleset and no reasons"
        db.dsl.fetch("""SELECT fraud_ruleset, fraud_outcome, cardinality(fraud_reasons) AS reasons
                FROM payments ORDER BY idempotency_key""").collect {
            [it.get("fraud_ruleset"), it.get("fraud_outcome"), it.get("reasons")]
        } == [["none", "UNSCREENED", 0], ["none", "UNSCREENED", 0]]

        when: "an operator reverses the old POSTED payment through the API, connected as payments_app"
        def config = db.appConfig()
        app = App.start(config)
        def api = new ApiClient(app.port())
        def reversal = api.post("/v1/transfers/$posted/reversal", operator.bearer, CallerFixtures.newKey(), "")

        then:
        config.dbUser() == DbRoles.APP
        reversal.statusCode() == 201
        json(reversal).status == "REVERSED"

        and: "its event says the payment was never screened"
        def event = new JsonSlurperClassic().parseText(db.dsl.fetchValue(
                "SELECT payload::text FROM outbox_events WHERE aggregate_id = ?::uuid AND event_type = 'transfer.reversed'",
                posted) as String)
        event.fraudOutcome == "UNSCREENED"
        event.fraudRuleset == null
        event.fraudReasons == []

        when: "a new transfer goes through the API"
        def created = api.post("/v1/transfers", alice.bearer, CallerFixtures.newKey(),
                """{"sourceAccountId":"$source","destinationAccountId":"$dest","amountMinor":100,"currency":"EUR"}""")

        then: "it carries a real decision"
        created.statusCode() == 201
        db.dsl.fetchValue("SELECT fraud_outcome FROM payments WHERE id = ?::uuid", UUID.fromString(json(created).id as String)) == "APPROVE"

        when: "a new row claims to be unscreened"
        db.dsl.execute("""INSERT INTO payments (id, caller_id, idempotency_key, source_account_id, dest_account_id,
                        currency, amount_minor, status, decline_reason, fraud_ruleset, fraud_outcome, fraud_reasons)
                VALUES (gen_random_uuid(), ?::uuid, 'new-unscreened', ?::uuid, ?::uuid, 'EUR', 1, 'DECLINED',
                        'INSUFFICIENT_FUNDS', 'none', 'UNSCREENED', '{}')""", alice.id, source, dest)

        then: "the insert is refused"
        def refused = thrown(DataAccessException)
        refused.sqlState() == "23514"

        and:
        new InvariantChecker().check(db.dsl) == []

        cleanup:
        app?.close()
        db?.close()
    }

    def "a held payment from before screening upgrades as UNSCREENED and is still settled by an operator"() {
        given: "a database at V9 with two REVIEW_REQUIRED payments (V5 allows them; no entry, no reason)"
        def db = TestDatabases.createEmpty()
        App app = null
        Flyway.configure().dataSource(db.dataSource).locations("classpath:db/migration")
                .placeholders([appRole: DbRoles.APP]).target("9").load().migrate()
        def alice = CallerFixtures.customer(db.dsl)
        def operator = CallerFixtures.operator(db.dsl)
        def source = UUID.randomUUID()
        def dest = UUID.randomUUID()
        def funding = UUID.randomUUID()
        def approveMe = UUID.randomUUID()
        def declineMe = UUID.randomUUID()
        db.inTransaction { tx ->
            [source, dest].each {
                tx.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')",
                        it, alice.id)
            }
            tx.execute("INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'FUNDING', 'EUR')", funding)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                    VALUES (?::uuid, ?::uuid, 'EUR', -1000), (?::uuid, ?::uuid, 'EUR', 1000)""",
                    funding, SYSTEM, funding, source)
            tx.execute("""INSERT INTO fundings (journal_entry_id, operator_id, idempotency_key, account_id, amount_minor)
                    VALUES (?::uuid, ?::uuid, 'legacy-funding', ?::uuid, 1000)""", funding, operator.id, source)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor - 1000 WHERE id = ?::uuid", SYSTEM)
            tx.execute("UPDATE accounts SET balance_minor = 1000 WHERE id = ?::uuid", source)
            [[approveMe, "legacy-held-1", 300], [declineMe, "legacy-held-2", 200]].each { id, key, amount ->
                tx.execute("""INSERT INTO payments (id, caller_id, idempotency_key, source_account_id, dest_account_id,
                                currency, amount_minor, status)
                        VALUES (?::uuid, ?::uuid, ?, ?::uuid, ?::uuid, 'EUR', ?, 'REVIEW_REQUIRED')""",
                        id, alice.id, key, source, dest, amount)
            }
        }

        when: "the remaining migrations run on the populated database"
        Migrations.migrate(db.dataSource)

        then: "both stay held, marked UNSCREENED: no screening evidence is made up and no money moved"
        db.dsl.fetch("""SELECT status, journal_entry_id IS NULL AS no_entry, fraud_ruleset, fraud_outcome,
                        cardinality(fraud_reasons) AS reasons
                FROM payments ORDER BY idempotency_key""").collect {
            [it.get("status"), it.get("no_entry"), it.get("fraud_ruleset"), it.get("fraud_outcome"), it.get("reasons")]
        } == [["REVIEW_REQUIRED", true, "none", "UNSCREENED", 0], ["REVIEW_REQUIRED", true, "none", "UNSCREENED", 0]]
        balanceOf(db, source) == 1000

        when: "an operator approves one and declines the other through the API, as payments_app"
        def config = db.appConfig()
        app = App.start(config)
        def api = new ApiClient(app.port())
        def approved = api.post("/v1/admin/reviews/$approveMe", operator.bearer, CallerFixtures.newKey(), '{"decision":"APPROVE"}')
        def declined = api.post("/v1/admin/reviews/$declineMe", operator.bearer, CallerFixtures.newKey(), '{"decision":"DECLINE"}')

        then: "approval posts the original transfer; decline moves nothing"
        config.dbUser() == DbRoles.APP
        approved.statusCode() == 200
        json(approved).status == "POSTED"
        declined.statusCode() == 200
        json(declined).status == "DECLINED"
        json(declined).declineReason == "RISK_DECLINED"
        balanceOf(db, source) == 700
        balanceOf(db, dest) == 300

        and: "the screening columns keep saying UNSCREENED, and so do the events"
        db.dsl.fetch("SELECT fraud_outcome FROM payments ORDER BY idempotency_key").collect { it.get(0) } ==
                ["UNSCREENED", "UNSCREENED"]
        eventOf(db, approveMe, "transfer.posted").fraudOutcome == "UNSCREENED"
        eventOf(db, approveMe, "transfer.posted").fraudRuleset == null
        eventOf(db, declineMe, "transfer.declined").fraudOutcome == "UNSCREENED"
        eventOf(db, declineMe, "transfer.declined").fraudReasons == []

        and:
        new InvariantChecker().check(db.dsl) == []

        cleanup:
        app?.close()
        db?.close()
    }

    def "a held payment from before screening whose caller does not own the source cannot be approved, and can be declined"() {
        given: "a database at V9 with a REVIEW_REQUIRED payment naming alice as caller and bob's funded account as source"
        def db = TestDatabases.createEmpty()
        App app = null
        Flyway.configure().dataSource(db.dataSource).locations("classpath:db/migration")
                .placeholders([appRole: DbRoles.APP]).target("9").load().migrate()
        def alice = CallerFixtures.customer(db.dsl)
        def bob = CallerFixtures.customer(db.dsl)
        def operator = CallerFixtures.operator(db.dsl)
        def bobs = UUID.randomUUID()
        def alices = UUID.randomUUID()
        def funding = UUID.randomUUID()
        def held = UUID.randomUUID()
        db.inTransaction { tx ->
            tx.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')", bobs, bob.id)
            tx.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')", alices, alice.id)
            tx.execute("INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'FUNDING', 'EUR')", funding)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                    VALUES (?::uuid, ?::uuid, 'EUR', -1000), (?::uuid, ?::uuid, 'EUR', 1000)""",
                    funding, SYSTEM, funding, bobs)
            tx.execute("""INSERT INTO fundings (journal_entry_id, operator_id, idempotency_key, account_id, amount_minor)
                    VALUES (?::uuid, ?::uuid, 'legacy-funding', ?::uuid, 1000)""", funding, operator.id, bobs)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor - 1000 WHERE id = ?::uuid", SYSTEM)
            tx.execute("UPDATE accounts SET balance_minor = 1000 WHERE id = ?::uuid", bobs)
            tx.execute("""INSERT INTO payments (id, caller_id, idempotency_key, source_account_id, dest_account_id,
                            currency, amount_minor, status)
                    VALUES (?::uuid, ?::uuid, 'legacy-foreign-hold', ?::uuid, ?::uuid, 'EUR', 300, 'REVIEW_REQUIRED')""",
                    held, alice.id, bobs, alices)
        }
        Migrations.migrate(db.dataSource)
        def entriesBefore = db.dsl.fetchValue("SELECT count(*) FROM journal_entries")

        when: "an operator approves it through the API, as payments_app"
        app = App.start(db.appConfig())
        def api = new ApiClient(app.port())
        def approved = api.post("/v1/admin/reviews/$held", operator.bearer, CallerFixtures.newKey(), '{"decision":"APPROVE"}')

        then: "refused; it stays held, and no money, entry or event moved"
        approved.statusCode() == 422
        json(approved).code == "INVALID_ACCOUNT_COMBINATION"
        db.dsl.fetchValue("SELECT status FROM payments WHERE id = ?::uuid", held) == "REVIEW_REQUIRED"
        db.dsl.fetchValue("SELECT count(*) FROM journal_entries") == entriesBefore
        db.dsl.fetchValue("SELECT count(*) FROM outbox_events WHERE aggregate_id = ?::uuid", held) == 0
        balanceOf(db, bobs) == 1000
        balanceOf(db, alices) == 0

        when: "the operator declines it instead"
        def declined = api.post("/v1/admin/reviews/$held", operator.bearer, CallerFixtures.newKey(), '{"decision":"DECLINE"}')

        then: "it is DECLINED and still nothing moved"
        declined.statusCode() == 200
        json(declined).status == "DECLINED"
        json(declined).declineReason == "RISK_DECLINED"
        balanceOf(db, bobs) == 1000
        balanceOf(db, alices) == 0
        db.dsl.fetchValue("SELECT count(*) FROM journal_entries") == entriesBefore

        and:
        new InvariantChecker().check(db.dsl) == []

        cleanup:
        app?.close()
        db?.close()
    }

    private static long balanceOf(db, UUID account) {
        db.dsl.fetchValue("SELECT balance_minor FROM accounts WHERE id = ?::uuid", account) as long
    }

    private static Map eventOf(db, UUID payment, String type) {
        new JsonSlurperClassic().parseText(db.dsl.fetchValue(
                "SELECT payload::text FROM outbox_events WHERE aggregate_id = ?::uuid AND event_type = ?",
                payment, type) as String) as Map
    }
}
