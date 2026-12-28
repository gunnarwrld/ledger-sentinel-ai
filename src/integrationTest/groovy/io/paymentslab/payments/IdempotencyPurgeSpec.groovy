package io.paymentslab.payments

import io.paymentslab.ledger.FundingService
import io.paymentslab.ledger.LedgerService
import io.paymentslab.money.TransferAmount
import io.paymentslab.platform.DbRoles
import io.paymentslab.platform.FaultInjector
import io.paymentslab.platform.Migrations
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import org.flywaydb.core.Flyway
import org.jooq.Configuration
import org.jooq.DSLContext
import org.jooq.TransactionalCallable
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

    def "a writer older than V8 cannot fund twice with a purged key (its own SQL, as payments_app)"() {
        given: "a database at V8 with purge enabled, and a funding under key K by a server at V7"
        def v8 = v8Database()
        def operator = UUID.randomUUID()
        def account = UUID.randomUUID()
        v8.dsl.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, 'OPERATOR', ?)",
                operator, "v7-writer-$operator".toString(), new byte[32])
        v8.dsl.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')",
                account, operator)
        IdempotencyPurge.enable(v8.dsl)
        def legacy = DSL.using(v8.jdbcUrl, DbRoles.APP, DbRoles.LOCAL_APP_PASSWORD)
        def first = v7Funding(legacy, operator, account, "v7-funding-key", 400)

        when: "its snapshot expires and is purged; the batch turns the snapshot into the backstop"
        v8.dsl.execute("UPDATE idempotency_keys SET expires_at = now() - interval '1 second'")
        def deleted = IdempotencyPurge.run(v8.dsl, 10)

        then:
        deleted == 1
        fundingRow(v8, first) == [operator.toString(), "v7-funding-key", 400L]

        when: "the V7 server retries K: its claim finds no snapshot and it posts again"
        v7Funding(legacy, operator, account, "v7-funding-key", 400)

        then: "the commit is refused, so the account is funded once"
        def refused = thrown(DataAccessException)
        refused.sqlState() == "23505"
        refused.cause.message.contains("its snapshot has expired")
        balance(v8, account) == 400
        v8.dsl.fetchValue("SELECT count(*) FROM postings WHERE account_id = ?::uuid", account) == 1
        v8.dsl.fetchValue("SELECT sum(amount_minor) FROM postings WHERE account_id = ?::uuid", account) == 400

        cleanup:
        legacy?.close()
        v8?.close()
    }

    def "a writer older than V8 cannot open a second account with a purged key (its own SQL, as payments_app)"() {
        given:
        def v8 = v8Database()
        def customer = UUID.randomUUID()
        v8.dsl.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, 'CUSTOMER', ?)",
                customer, "v7-opener-$customer".toString(), new byte[32])
        IdempotencyPurge.enable(v8.dsl)
        def legacy = DSL.using(v8.jdbcUrl, DbRoles.APP, DbRoles.LOCAL_APP_PASSWORD)
        def first = v7Opening(legacy, customer, "v7-opening-key")

        when:
        v8.dsl.execute("UPDATE idempotency_keys SET expires_at = now() - interval '1 second'")
        def deleted = IdempotencyPurge.run(v8.dsl, 10)

        then:
        deleted == 1
        v8.dsl.fetchValue("SELECT opening_idempotency_key FROM accounts WHERE id = ?::uuid", first) == "v7-opening-key"

        when:
        v7Opening(legacy, customer, "v7-opening-key")

        then:
        def refused = thrown(DataAccessException)
        refused.sqlState() == "23505"
        v8.dsl.fetchValue("SELECT count(*) FROM accounts WHERE owner_id = ?::uuid", customer) == 1

        cleanup:
        legacy?.close()
        v8?.close()
    }

    def "disabling between two batches stops the run: nothing is deleted after disable returns"() {
        given:
        def fresh = purgeDatabase()
        3.times { insertSnapshot(fresh, "between-$it", "now() - interval '1 day'") }
        def faults = { String point ->
            if (point == IdempotencyPurge.BETWEEN_BATCHES) {
                IdempotencyPurge.disable(fresh.dsl)
            }
        } as FaultInjector

        when:
        def deleted = IdempotencyPurge.run(fresh.dsl, 1, faults)

        then:
        deleted == 1
        fresh.dsl.fetchValue("SELECT count(*) FROM idempotency_keys WHERE idempotency_key LIKE 'between-%'") == 2
        !IdempotencyPurge.enabled(fresh.dsl)

        cleanup:
        fresh?.close()
    }

    def "disable waits for a running batch to commit, and no batch starts after it"() {
        given:
        def fresh = purgeDatabase()
        3.times { insertSnapshot(fresh, "during-$it", "now() - interval '1 day'") }
        Thread disabler = null
        boolean disableWaited = false
        def faults = { String point ->
            if (point == IdempotencyPurge.IN_BATCH && disabler == null) {
                disabler = Thread.start { IdempotencyPurge.disable(fresh.dsl) }
                disableWaited = waitForLockWait(fresh, "DELETE FROM idempotency_purge_gate")
            }
        } as FaultInjector

        when: "disable is issued while the first batch holds the gate"
        def deleted = IdempotencyPurge.run(fresh.dsl, 1, faults)
        disabler.join(10_000)

        then: "disable waited for that batch; the batch finished; no second batch ran"
        disableWaited
        !disabler.alive
        deleted == 1
        fresh.dsl.fetchValue("SELECT count(*) FROM idempotency_keys WHERE idempotency_key LIKE 'during-%'") == 2
        !IdempotencyPurge.enabled(fresh.dsl)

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

    /** A database migrated to V8 only: the newest schema a server at V7 can still write to. */
    private static TestDatabase v8Database() {
        def target = TestDatabases.createEmpty()
        Flyway.configure().dataSource(target.dataSource).locations("classpath:db/migration")
                .placeholders([appRole: DbRoles.APP]).target("8").load().migrate()
        target
    }

    private TestDatabase purgeDatabase() {
        def fresh = TestDatabases.create()
        fresh.dsl.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, 'OPERATOR', ?)",
                caller, "purge-$caller".toString(), new byte[32])
        IdempotencyPurge.enable(fresh.dsl)
        fresh
    }

    /** True once another session is waiting on a lock while running {@code sql}; false after 5 s. */
    private static boolean waitForLockWait(TestDatabase target, String sql) {
        for (int i = 0; i < 50; i++) {
            if (target.dsl.fetchValue("""SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock' AND query = ?""", sql) == 1) {
                return true
            }
            Thread.sleep(100)
        }
        false
    }

    private static final String SYSTEM_FUNDING = "00000000-0000-0000-0000-000000000001"

    // The statements below are what the V7 server (#15) sends, copied from PostgreSQL's statement log
    // while its FundingApiSpec and AccountCreationApiSpec ran (jOOQ's $n binds written as ?).
    private static final String V7_CLAIM = 'insert into "public"."idempotency_keys" ("caller_id", "operation", "idempotency_key", "request_hash") values (cast(? as uuid), ?, ?, ?) on conflict ("caller_id", "operation", "idempotency_key") do nothing'
    private static final String V7_LOCK = 'select "public"."accounts"."id", "public"."accounts"."owner_id", "public"."accounts"."kind", "public"."accounts"."currency", "public"."accounts"."status", "public"."accounts"."balance_minor", "public"."accounts"."allow_negative", "public"."accounts"."created_at", "public"."accounts"."updated_at" from "public"."accounts" where "public"."accounts"."id" in (cast(? as uuid), cast(? as uuid)) order by "public"."accounts"."id" for no key update'
    private static final String V7_ENTRY = 'insert into "public"."journal_entries" ("id", "kind", "currency", "reverses_id") values (cast(? as uuid), ?, ?, cast(? as uuid)) returning "public"."journal_entries"."created_at"'
    private static final String V7_POSTINGS = 'insert into "public"."postings" ("journal_entry_id", "account_id", "currency", "amount_minor") values (cast(? as uuid), cast(? as uuid), ?, ?), (cast(? as uuid), cast(? as uuid), ?, ?)'
    private static final String V7_BALANCE = 'update "public"."accounts" set "balance_minor" = ("public"."accounts"."balance_minor" + ?), "updated_at" = cast(current_timestamp as timestamp with time zone) where "public"."accounts"."id" = cast(? as uuid)'
    private static final String V7_OPEN = 'insert into "public"."accounts" ("id", "owner_id", "kind", "currency") values (cast(? as uuid), cast(? as uuid), ?, ?) returning "public"."accounts"."id", "public"."accounts"."owner_id", "public"."accounts"."kind", "public"."accounts"."currency", "public"."accounts"."status", "public"."accounts"."balance_minor", "public"."accounts"."allow_negative", "public"."accounts"."created_at", "public"."accounts"."updated_at"'
    private static final String V7_RESPONSE = 'update "public"."idempotency_keys" set "response_status" = ?, "response_body" = ?, "resource_id" = cast(? as uuid) where ("public"."idempotency_keys"."caller_id" = cast(? as uuid) and "public"."idempotency_keys"."operation" = ? and "public"."idempotency_keys"."idempotency_key" = ?)'

    /** POST /v1/admin/fundings on a V7 server: claim, lock, entry, postings, balances, response. */
    private static UUID v7Funding(DSLContext legacy, UUID operator, UUID account, String key, long amount) {
        legacy.transactionResult({ Configuration c ->
            def tx = DSL.using(c)
            if (tx.execute(V7_CLAIM, operator, "funding.create", key, new byte[32]) != 1) {
                throw new IllegalStateException("the V7 claim found a snapshot; it would replay it")
            }
            def entry = UUID.randomUUID()
            tx.fetch(V7_LOCK, SYSTEM_FUNDING, account)
            tx.fetch(V7_ENTRY, entry, "FUNDING", "EUR", null)
            tx.execute(V7_POSTINGS, entry, SYSTEM_FUNDING, "EUR", -amount, entry, account, "EUR", amount)
            tx.execute(V7_BALANCE, -amount, SYSTEM_FUNDING)
            tx.execute(V7_BALANCE, amount, account)
            tx.execute(V7_RESPONSE, 201, """{"id":"$entry"}""".toString(), entry, operator, "funding.create", key)
            entry
        } as TransactionalCallable<UUID>)
    }

    /** POST /v1/accounts on a V7 server: claim, insert the account, response. */
    private static UUID v7Opening(DSLContext legacy, UUID customer, String key) {
        legacy.transactionResult({ Configuration c ->
            def tx = DSL.using(c)
            if (tx.execute(V7_CLAIM, customer, "account.create", key, new byte[32]) != 1) {
                throw new IllegalStateException("the V7 claim found a snapshot; it would replay it")
            }
            def account = UUID.randomUUID()
            tx.fetch(V7_OPEN, account, customer, "CUSTOMER", "EUR")
            tx.execute(V7_RESPONSE, 201, """{"id":"$account"}""".toString(), account, customer, "account.create", key)
            account
        } as TransactionalCallable<UUID>)
    }

    private static long balance(TestDatabase target, UUID account) {
        target.dsl.fetchValue("SELECT balance_minor FROM accounts WHERE id = ?::uuid", account) as long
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
        insertSnapshot(db, key, expiresAt)
    }

    private void insertSnapshot(TestDatabase target, String key, String expiresAt) {
        def hash = new byte[32]
        target.dsl.execute("""
                INSERT INTO idempotency_keys
                    (caller_id, operation, idempotency_key, request_hash, response_status, response_body, expires_at)
                VALUES (?::uuid, 'funding.create', ?, ?, 201, '{}', $expiresAt)""", caller, key.toString(), hash)
    }
}
