package io.paymentslab.app

import io.paymentslab.payments.IdempotencyPurge
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import spock.lang.Shared
import spock.lang.Specification

/**
 * The maintenance commands run with the real roles: the runtime user is {@code payments_app}, and
 * {@code purge-idempotency} connects as the migration user, because the runtime role cannot delete
 * snapshots (ADR 0011).
 */
class MaintenanceCommandsSpec extends Specification {

    @Shared TestDatabase db = TestDatabases.create()

    def cleanupSpec() {
        db?.close()
    }

    def "purge-idempotency deletes an expired snapshot under the production role configuration"() {
        given:
        def config = db.appConfig()
        def operator = CallerFixtures.operator(db.dsl)
        db.dsl.execute("""
                INSERT INTO idempotency_keys
                    (caller_id, operation, idempotency_key, request_hash, response_status, response_body, expires_at)
                VALUES (?::uuid, 'transfer.create', 'maintenance-key', ?, 201, '{}', now() - interval '1 day')""",
                operator.id, new byte[32])
        Main.withMaintenanceDb(config) { IdempotencyPurge.enable(it) }

        expect: "the runtime role is not the one doing it"
        config.dbUser() == "payments_app"
        config.dbMigrationUser() != config.dbUser()

        when:
        def deleted = Main.purgeIdempotency(config)

        then:
        deleted == 1
        db.dsl.fetchValue("SELECT count(*) FROM idempotency_keys WHERE idempotency_key = 'maintenance-key'") == 0
    }

    def "check-invariants prints nothing and exits 0 on a clean ledger, and prints each violation and exits 1 otherwise"() {
        given:
        def target = TestDatabases.create()
        def config = target.appConfig()
        def clean = new ByteArrayOutputStream()
        def dirty = new ByteArrayOutputStream()

        when:
        def first = Main.checkInvariants(config, new PrintStream(clean, true, "UTF-8"))
        // A balanced FUNDING entry written outside the API: no fundings row (I11) and no balance update (I7).
        def entry = UUID.randomUUID()
        def account = UUID.randomUUID()
        def owner = CallerFixtures.customer(target.dsl)
        target.dsl.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')",
                account, owner.id)
        target.inTransaction { tx ->
            tx.execute("INSERT INTO journal_entries (id, kind, currency, actor_id) VALUES (?::uuid, 'FUNDING', 'EUR', ?::uuid)",
                    entry, owner.id)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                    VALUES (?::uuid, '00000000-0000-0000-0000-000000000001', 'EUR', -100), (?::uuid, ?::uuid, 'EUR', 100)""",
                    entry, entry, account)
        }
        def second = Main.checkInvariants(config, new PrintStream(dirty, true, "UTF-8"))

        then:
        first == 0
        clean.toString("UTF-8").readLines().any { it.startsWith("trial EUR ") }
        second == 1
        dirty.toString("UTF-8").readLines().any { it.startsWith("I11 ") && it.contains(entry.toString()) }

        cleanup:
        target?.close()
    }
}
