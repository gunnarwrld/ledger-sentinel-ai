package io.paymentslab.payments

import io.paymentslab.ledger.FundingService
import io.paymentslab.ledger.LedgerService
import io.paymentslab.money.TransferAmount
import io.paymentslab.platform.DbRoles
import io.paymentslab.platform.Migrations
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import org.flywaydb.core.Flyway
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import spock.lang.Shared
import spock.lang.Specification

/** Expired snapshots are deleted in batches; the permanent backstops survive, including across the V8 backfill and writes by older servers. */
class IdempotencyPurgeSpec extends Specification {

    static final String NOT_ALLOWED = "42501"

    @Shared TestDatabase db = TestDatabases.create()
    @Shared UUID caller = UUID.randomUUID()

    def setupSpec() {
        def hash = new byte[32]
        db.dsl.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, 'OPERATOR', ?)",
                caller, "purge-$caller".toString(), hash)
        IdempotencyPurge.enable(db.dsl)
    }

    def cleanupSpec() {
        db.close()
    }

    def "purge deletes only expired snapshots, in batches, and a second run deletes nothing"() {
        given:
        3.times { insertSnapshot("expired-key-$it", "now() - interval '1 day'") }
        2.times { insertSnapshot("fresh-key-$it", "now() + interval '1 day'") }

        when:
        def deleted = IdempotencyPurge.run(db.dsl, 1)

        then:
        deleted == 3
        db.dsl.fetchValue("SELECT count(*) FROM idempotency_keys WHERE idempotency_key LIKE 'expired-key-%'") == 0
        db.dsl.fetchValue("SELECT count(*) FROM idempotency_keys WHERE idempotency_key LIKE 'fresh-key-%'") == 2

        when:
        def again = IdempotencyPurge.run(db.dsl, 1)

        then:
        again == 0
        db.dsl.fetchValue("SELECT count(*) FROM idempotency_keys WHERE idempotency_key LIKE 'fresh-key-%'") == 2
    }

    def "a fundings row cannot be updated, deleted or truncated"() {
        given:
        def account = UUID.randomUUID()
        def entry = UUID.randomUUID()
        db.dsl.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')",
                account, caller)
        db.inTransaction { tx ->
            tx.execute("INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'FUNDING', 'EUR')", entry)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                    VALUES (?::uuid, '00000000-0000-0000-0000-000000000001', 'EUR', -100),
                           (?::uuid, ?::uuid, 'EUR', 100)""", entry, entry, account)
            tx.execute("""INSERT INTO fundings (journal_entry_id, operator_id, idempotency_key, account_id, amount_minor)
                    VALUES (?::uuid, ?::uuid, ?, ?::uuid, 100)""", entry, caller, "guard-$entry".toString(), account)
        }

        when:
        db.dsl.execute(statement)

        then:
        def e = thrown(DataAccessException)
        e.sqlState() == NOT_ALLOWED

        where:
        statement << [
                "UPDATE fundings SET amount_minor = amount_minor + 1",
                "DELETE FROM fundings",
                "TRUNCATE fundings",
        ]
    }

    def "migrating a V6 database backfills fundings and opening keys from snapshots"() {
        def empty = TestDatabases.createEmpty()
        def owner = UUID.randomUUID()
        def account = UUID.randomUUID()
        def entry = UUID.randomUUID()
        try {
            Flyway.configure().dataSource(empty.dataSource).locations("classpath:db/migration").target("6").load().migrate()
            def hash = new byte[32]
            empty.dsl.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, 'CUSTOMER', ?)",
                    owner, "backfill-$owner".toString(), hash)
            empty.dsl.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')",
                    account, owner)
            empty.inTransaction { tx ->
                tx.execute("INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'FUNDING', 'EUR')", entry)
                tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                        VALUES (?::uuid, '00000000-0000-0000-0000-000000000001', 'EUR', -750),
                               (?::uuid, ?::uuid, 'EUR', 750)""", entry, entry, account)
                tx.execute("""INSERT INTO idempotency_keys
                        (caller_id, operation, idempotency_key, request_hash, response_status, response_body, resource_id)
                        VALUES (?::uuid, 'funding.create', 'funding-key', ?, 201, '{}', ?::uuid)""", owner, hash, entry)
                tx.execute("""INSERT INTO idempotency_keys
                        (caller_id, operation, idempotency_key, request_hash, response_status, response_body, resource_id)
                        VALUES (?::uuid, 'account.create', 'opening-key', ?, 201, '{}', ?::uuid)""", owner, hash, account)
            }
            Migrations.migrate(empty.dataSource)
            def funding = empty.dsl.fetchOne("""
                    SELECT operator_id::text, idempotency_key, account_id::text, amount_minor
                    FROM fundings WHERE journal_entry_id = ?::uuid""", entry)
            def opening = empty.dsl.fetchValue(
                    "SELECT opening_idempotency_key FROM accounts WHERE id = ?::uuid", account)
            assert funding.get(0) == owner.toString()
            assert funding.get(1) == "funding-key"
            assert funding.get(2) == account.toString()
            assert funding.get(3) == 750
            assert opening == "opening-key"
        } finally {
            empty.close()
        }
    }

    def "purge stays off until enabled, and a funding an older server records only as a snapshot keeps its backstop"() {
        given:
        def fresh = TestDatabases.create()
        def operator = UUID.randomUUID()
        def account = UUID.randomUUID()
        fresh.dsl.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, 'OPERATOR', ?)",
                operator, "legacy-$operator".toString(), new byte[32])
        fresh.dsl.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')",
                account, operator)

        when: "an older server funds after V8's backfill: journal and snapshot only, no fundings row"
        def before = legacyFunding(fresh, operator, account, "before-enable", 300)
        fresh.dsl.execute("UPDATE idempotency_keys SET expires_at = now() - interval '1 second'")
        IdempotencyPurge.run(fresh.dsl, 10)

        then: "purge refuses while it is disabled, and the snapshot stays"
        thrown(IllegalStateException)
        snapshots(fresh) == 1

        when: "enabling reconciles first; a later legacy write is reconciled by the purge batch that deletes it"
        def reconciled = IdempotencyPurge.enable(fresh.dsl)
        def late = legacyFunding(fresh, operator, account, "after-enable", 500)
        fresh.dsl.execute("UPDATE idempotency_keys SET expires_at = now() - interval '1 second'")
        def deleted = IdempotencyPurge.run(fresh.dsl, 10)

        then:
        reconciled == 1
        deleted == 2
        snapshots(fresh) == 0
        fundingRow(fresh, before) == [operator.toString(), "before-enable", 300L]
        fundingRow(fresh, late) == [operator.toString(), "after-enable", 500L]

        when: "the purged late key is retried"
        fresh.inTransaction { tx ->
            new FundingService(new LedgerService()).fund(tx, account,
                    TransferAmount.of(500, Currency.getInstance("EUR")), operator, "after-enable")
        }

        then: "the backstop refuses it, so money moves only once"
        def expired = thrown(IdempotencyKeyExpiredException)
        expired.message.contains(late.toString())

        when: "disabled again (before a rollback to an older server)"
        IdempotencyPurge.disable(fresh.dsl)
        IdempotencyPurge.run(fresh.dsl, 10)

        then:
        thrown(IllegalStateException)

        cleanup:
        fresh?.close()
    }

    def "the runtime role can neither enable nor run the purge (42501)"() {
        given:
        def app = DSL.using(db.jdbcUrl, DbRoles.APP, DbRoles.LOCAL_APP_PASSWORD)

        when:
        action(app)

        then:
        def e = thrown(DataAccessException)
        e.sqlState() == NOT_ALLOWED

        cleanup:
        app.close()

        where:
        action << [{ IdempotencyPurge.run(it, 10) }, { IdempotencyPurge.enable(it) }]
    }

    /** What a server without V8's code writes for a funding: the entry, its postings and the snapshot. */
    private static UUID legacyFunding(TestDatabase target, UUID operator, UUID account, String key, long amount) {
        def entry = UUID.randomUUID()
        target.inTransaction { tx ->
            tx.execute("INSERT INTO journal_entries (id, kind, currency) VALUES (?::uuid, 'FUNDING', 'EUR')", entry)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                    VALUES (?::uuid, '00000000-0000-0000-0000-000000000001', 'EUR', ?),
                           (?::uuid, ?::uuid, 'EUR', ?)""", entry, -amount, entry, account, amount)
            tx.execute("""INSERT INTO idempotency_keys
                    (caller_id, operation, idempotency_key, request_hash, response_status, response_body, resource_id)
                    VALUES (?::uuid, 'funding.create', ?, ?, 201, '{}', ?::uuid)""", operator, key, new byte[32], entry)
        }
        entry
    }

    private static long snapshots(TestDatabase target) {
        target.dsl.fetchValue("SELECT count(*) FROM idempotency_keys") as long
    }

    private static List fundingRow(TestDatabase target, UUID entry) {
        def row = target.dsl.fetchOne(
                "SELECT operator_id::text, idempotency_key, amount_minor FROM fundings WHERE journal_entry_id = ?::uuid", entry)
        row == null ? null : [row.get(0), row.get(1), row.get(2) as long]
    }

    private void insertSnapshot(String key, String expiresAt) {
        def hash = new byte[32]
        db.dsl.execute("""
                INSERT INTO idempotency_keys
                    (caller_id, operation, idempotency_key, request_hash, response_status, response_body, expires_at)
                VALUES (?::uuid, 'funding.create', ?, ?, 201, '{}', $expiresAt)""", caller, key.toString(), hash)
    }
}
