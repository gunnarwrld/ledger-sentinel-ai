package io.paymentslab.payments

import io.paymentslab.platform.Migrations
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import org.flywaydb.core.Flyway
import org.jooq.exception.DataAccessException
import spock.lang.Shared
import spock.lang.Specification

/** Expired snapshots are deleted in batches; the permanent backstops survive, including across the V7 backfill. */
class IdempotencyPurgeSpec extends Specification {

    static final String NOT_ALLOWED = "42501"

    @Shared TestDatabase db = TestDatabases.create()
    @Shared UUID caller = UUID.randomUUID()

    def setupSpec() {
        def hash = new byte[32]
        db.dsl.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, 'OPERATOR', ?)",
                caller, "purge-$caller".toString(), hash)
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

    private void insertSnapshot(String key, String expiresAt) {
        def hash = new byte[32]
        db.dsl.execute("""
                INSERT INTO idempotency_keys
                    (caller_id, operation, idempotency_key, request_hash, response_status, response_body, expires_at)
                VALUES (?::uuid, 'funding.create', ?, ?, 201, '{}', $expiresAt)""", caller, key.toString(), hash)
    }
}
