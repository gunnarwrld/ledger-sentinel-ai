package io.paymentslab.db

import io.paymentslab.ledger.InvariantChecker
import io.paymentslab.ledger.SystemAccounts
import io.paymentslab.platform.DbRoles
import io.paymentslab.platform.Migrations
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import org.flywaydb.core.Flyway
import spock.lang.Shared
import spock.lang.Specification

/**
 * V11 adds journal_entries.actor_id. Transfers and reversals already name their caller on the
 * payment, so those rows can be back-filled. Fundings from before V11 stay NULL. After the upgrade
 * every invariant holds, including I11 for a pre-V8 funding written outside the API (no snapshot,
 * so no fundings row) and I9b for a funding posted between V7 and V11 (no actor, but before V11).
 */
class JournalActorMigrationSpec extends Specification {

    @Shared TestDatabase database = TestDatabases.createEmpty()

    def cleanupSpec() {
        database.close()
    }

    def "V11 back-fills transfer and reversal actors, leaves old fundings NULL, and keeps append-only triggers on"() {
        given: "a V6 database with an API funding (its snapshot), a funding written outside the API (no snapshot), a posted transfer and a reversal"
        Flyway.configure()
                .dataSource(database.dataSource)
                .locations("classpath:db/migration")
                .target("6")
                .load()
                .migrate()
        def db = database.dsl
        def operator = insertCaller(db, "OPERATOR")
        def alice = insertCaller(db, "CUSTOMER")
        def bob = insertCaller(db, "CUSTOMER")
        def aliceAccount = insertAccount(db, alice)
        def bobAccount = insertAccount(db, bob)
        def funding = UUID.randomUUID()
        def apiFunding = UUID.randomUUID()
        def transfer = UUID.randomUUID()
        def reversal = UUID.randomUUID()
        def payment = UUID.randomUUID()

        db.connection { connection ->
            connection.autoCommit = false
            try {
                sql(connection, "INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'FUNDING', 'EUR')", funding)
                sql(connection, """INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                                   VALUES (?::uuid, ?::uuid, 'EUR', -10000), (?::uuid, ?::uuid, 'EUR', 10000)""",
                        funding, SystemAccounts.FUNDING, funding, aliceAccount)
                sql(connection, "UPDATE accounts SET balance_minor = balance_minor - 10000 WHERE id = ?::uuid", SystemAccounts.FUNDING)
                sql(connection, "UPDATE accounts SET balance_minor = balance_minor + 10000 WHERE id = ?::uuid", aliceAccount)

                // What POST /v1/admin/fundings wrote at V6: the entry, its postings and the snapshot.
                sql(connection, "INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'FUNDING', 'EUR')", apiFunding)
                sql(connection, """INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                                   VALUES (?::uuid, ?::uuid, 'EUR', -2500), (?::uuid, ?::uuid, 'EUR', 2500)""",
                        apiFunding, SystemAccounts.FUNDING, apiFunding, bobAccount)
                sql(connection, "UPDATE accounts SET balance_minor = balance_minor - 2500 WHERE id = ?::uuid", SystemAccounts.FUNDING)
                sql(connection, "UPDATE accounts SET balance_minor = balance_minor + 2500 WHERE id = ?::uuid", bobAccount)
                sql(connection, """INSERT INTO idempotency_keys
                                   (caller_id, operation, idempotency_key, request_hash, response_status, response_body, resource_id)
                                   VALUES (?::uuid, 'funding.create', 'v6-funding-key', ?, 201, '{}', ?::uuid)""",
                        operator, new byte[32], apiFunding)

                sql(connection, "INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'TRANSFER', 'EUR')", transfer)
                sql(connection, """INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                                   VALUES (?::uuid, ?::uuid, 'EUR', -4000), (?::uuid, ?::uuid, 'EUR', 4000)""",
                        transfer, aliceAccount, transfer, bobAccount)
                sql(connection, "UPDATE accounts SET balance_minor = balance_minor - 4000 WHERE id = ?::uuid", aliceAccount)
                sql(connection, "UPDATE accounts SET balance_minor = balance_minor + 4000 WHERE id = ?::uuid", bobAccount)
                sql(connection, """INSERT INTO payments (id, caller_id, idempotency_key, source_account_id, dest_account_id,
                                                        currency, amount_minor, status, journal_entry_id)
                                   VALUES (?::uuid, ?::uuid, 'migrate-key', ?::uuid, ?::uuid, 'EUR', 4000, 'POSTED', ?::uuid)""",
                        payment, alice, aliceAccount, bobAccount, transfer)

                sql(connection, "INSERT INTO journal_entries (id, kind, currency, reverses_id) VALUES (?::uuid, 'REVERSAL', 'EUR', ?::uuid)",
                        reversal, transfer)
                sql(connection, """INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                                   VALUES (?::uuid, ?::uuid, 'EUR', 4000), (?::uuid, ?::uuid, 'EUR', -4000)""",
                        reversal, aliceAccount, reversal, bobAccount)
                sql(connection, "UPDATE accounts SET balance_minor = balance_minor + 4000 WHERE id = ?::uuid", aliceAccount)
                sql(connection, "UPDATE accounts SET balance_minor = balance_minor - 4000 WHERE id = ?::uuid", bobAccount)
                sql(connection, """UPDATE payments SET status = 'REVERSED', reversal_entry_id = ?::uuid, reversed_by = ?::uuid
                                   WHERE id = ?::uuid""", reversal, operator, payment)
                sql(connection, """INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, event_type, payload)
                                   VALUES (?::uuid, 'transfer', ?::uuid, 'transfer.posted', '{}'::jsonb),
                                          (?::uuid, 'transfer', ?::uuid, 'transfer.reversed', '{}'::jsonb)""",
                        UUID.randomUUID(), payment, UUID.randomUUID(), payment)
                connection.commit()
            } catch (Exception e) {
                connection.rollback()
                throw e
            } finally {
                connection.autoCommit = true
            }
        }

        when:
        def result = Migrations.migrate(database.dataSource)

        then:
        result.success
        actorOf(db, funding) == null
        actorOf(db, apiFunding) == null
        actorOf(db, transfer) == alice
        actorOf(db, reversal) == operator
        db.fetchValue("""
                SELECT count(*) FROM pg_trigger
                WHERE tgname IN ('journal_entries_append_only', 'journal_entries_no_truncate',
                                 'postings_append_only', 'postings_no_truncate')
                  AND tgenabled IN ('O', 'A')""") == 4

        and: "V8 rebuilt the API funding's record from its snapshot; the other has none to rebuild from"
        fundingOperator(db, apiFunding) == operator
        fundingOperator(db, funding) == null

        and: "every invariant holds after the upgrade"
        new InvariantChecker().check(db) == []
    }

    def "a funding posted between V7 and V11 has no actor, and that is not an I9b violation"() {
        given: "a database at V10 and a funding made through this schema (with its fundings row)"
        def target = TestDatabases.createEmpty()
        Flyway.configure().dataSource(target.dataSource).locations("classpath:db/migration")
                .placeholders([appRole: DbRoles.APP]).target("10").load().migrate()
        def db = target.dsl
        def operator = insertCaller(db, "OPERATOR")
        def account = insertAccount(db, insertCaller(db, "CUSTOMER"))
        def entry = UUID.randomUUID()
        target.inTransaction { tx ->
            tx.execute("INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'FUNDING', 'EUR')", entry)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                    VALUES (?::uuid, ?::uuid, 'EUR', -900), (?::uuid, ?::uuid, 'EUR', 900)""",
                    entry, SystemAccounts.FUNDING, entry, account)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor - 900 WHERE id = ?::uuid", SystemAccounts.FUNDING)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor + 900 WHERE id = ?::uuid", account)
            tx.execute("""INSERT INTO fundings (journal_entry_id, operator_id, idempotency_key, account_id, amount_minor)
                    VALUES (?::uuid, ?::uuid, 'v10-funding-key', ?::uuid, 900)""", entry, operator, account)
        }

        when:
        Migrations.migrate(target.dataSource)

        then:
        actorOf(db, entry) == null
        new InvariantChecker().check(db) == []

        cleanup:
        target?.close()
    }

    private static UUID fundingOperator(def db, UUID entryId) {
        db.fetchValue("SELECT operator_id FROM fundings WHERE journal_entry_id = ?::uuid", entryId) as UUID
    }

    private static UUID insertCaller(def db, String role) {
        def id = UUID.randomUUID()
        db.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, ?, ?)",
                id, "${role.toLowerCase()}-$id".toString(), role, UUID.randomUUID().toString().bytes)
        id
    }

    private static UUID insertAccount(def db, UUID ownerId) {
        def id = UUID.randomUUID()
        db.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')",
                id, ownerId)
        id
    }

    private static UUID actorOf(def db, UUID entryId) {
        db.fetchValue("SELECT actor_id FROM journal_entries WHERE id = ?::uuid", entryId) as UUID
    }

    private static void sql(def connection, String statement, Object... args) {
        connection.prepareStatement(statement).withCloseable { prepared ->
            args.eachWithIndex { arg, i -> prepared.setObject(i + 1, arg) }
            prepared.execute()
        }
    }
}
