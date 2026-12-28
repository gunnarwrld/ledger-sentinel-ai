package io.paymentslab.db

import io.paymentslab.ledger.InvariantChecker
import io.paymentslab.ledger.SystemAccounts
import io.paymentslab.platform.DbRoles
import io.paymentslab.platform.Migrations
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import org.flywaydb.core.Flyway
import org.jooq.Configuration
import org.jooq.DSLContext
import org.jooq.TransactionalCallable
import org.jooq.impl.DSL
import spock.lang.Specification

/**
 * I11 and I9b exempt only what V8 and V11 recorded by id (review finding on #21): never an entry by
 * its age. A lost fundings row, a backdated entry, another session time zone, missing migration
 * history or missing evidence, and a V7 writer's late funding are each handled without a date.
 */
class UpgradeEvidenceSpec extends Specification {

    InvariantChecker checker = new InvariantChecker()

    def "a matched legacy funding whose fundings row is lost is reported; the funding V8 found unkeyed stays exempt"() {
        given: "a V6 database with an API funding (snapshot) and a funding written outside the API, upgraded to V8"
        def target = TestDatabases.createEmpty()
        migrate(target, "6")
        def legacy = legacyFixture(target)
        migrate(target, "8")

        when: "the matched funding's row and snapshot are both gone before V11 (a restore after purge)"
        removeFundingRow(target, legacy.matched)
        target.dsl.execute("DELETE FROM idempotency_keys WHERE resource_id = ?::uuid", legacy.matched)
        Migrations.migrate(target.dataSource)

        then: "V8 recorded only the unkeyed one, so I11 reports exactly the lost row"
        recorded(target, "fundings_without_key") == [legacy.unkeyed]
        checker.check(target.dsl) == [i11(legacy.matched)]

        cleanup:
        target?.close()
    }

    def "a matched funding row lost after the upgrade, with its snapshot still there, is reported too"() {
        given:
        def target = TestDatabases.createEmpty()
        migrate(target, "6")
        def legacy = legacyFixture(target)
        Migrations.migrate(target.dataSource)
        assert checker.check(target.dsl) == []

        when:
        removeFundingRow(target, legacy.matched)

        then:
        checker.check(target.dsl) == [i11(legacy.matched)]

        cleanup:
        target?.close()
    }

    def "an entry backdated before the migrations is no exemption: a FUNDING without its row, or an entry without an actor"() {
        given: "a populated V6 database upgraded to the latest version"
        def target = TestDatabases.createEmpty()
        migrate(target, "6")
        def legacy = legacyFixture(target)
        Migrations.migrate(target.dataSource)
        def operator = caller(target.dsl, "OPERATOR")
        def account = account(target.dsl, caller(target.dsl, "CUSTOMER"))

        when: "a FUNDING entry dated 2000 is posted with an actor but no fundings row"
        def backdated = balancedEntry(target, "FUNDING", account, 100, operator, "2000-01-01 00:00:00+00")

        then:
        checker.check(target.dsl) == [i11(backdated)]

        when: "the actor constraint is dropped and an entry dated 2000 is posted without an actor"
        target.dsl.execute("ALTER TABLE journal_entries DROP CONSTRAINT journal_entries_actor_required")
        def other = UpgradeEvidenceSpec.account(target.dsl, caller(target.dsl, "CUSTOMER"))
        def anonymous = balancedEntry(target, "TRANSFER", other, 50, null, "2000-01-01 00:00:00+00", account)

        then: "I9b reports the entry and the missing constraint; the pre-V11 fundings stay exempt"
        checker.check(target.dsl) as Set == [i11(backdated), i9b(anonymous),
                new InvariantChecker.Violation("I9b", "actor constraint missing: journal_entries_actor_required")] as Set
        recorded(target, "journal_entries_without_actor") as Set == [legacy.matched, legacy.unkeyed] as Set

        when: "the constraint is added back NOT VALID"
        target.dsl.execute("""ALTER TABLE journal_entries ADD CONSTRAINT journal_entries_actor_required
                CHECK (actor_id IS NOT NULL) NOT VALID""")

        then: "the entry stays reported"
        checker.check(target.dsl) as Set == [i11(backdated), i9b(anonymous)] as Set

        cleanup:
        target?.close()
    }

    def "the checker gives the same answer in any session time zone, and does not read the migration history"() {
        given: "an upgraded database and a FUNDING entry posted right after the upgrade without its row"
        def target = TestDatabases.createEmpty()
        migrate(target, "6")
        def legacy = legacyFixture(target)
        Migrations.migrate(target.dataSource)
        def account = account(target.dsl, caller(target.dsl, "CUSTOMER"))
        def fresh = balancedEntry(target, "FUNDING", account, 100, caller(target.dsl, "OPERATOR"), null)

        expect: "west and east of every server zone"
        inZone(target, "Etc/GMT+12") == [i11(fresh)]
        inZone(target, "Etc/GMT-14") == [i11(fresh)]

        when: "the history rows of V8 and V11 are gone"
        target.dsl.execute("DELETE FROM flyway_schema_history WHERE version IN ('8', '11')")

        then: "nothing changes: the exemptions are the recorded ids"
        checker.check(target.dsl) == [i11(fresh)]
        recorded(target, "fundings_without_key") == [legacy.unkeyed]

        cleanup:
        target?.close()
    }

    def "missing migration evidence exempts nothing and is reported"() {
        given:
        def target = TestDatabases.createEmpty()
        migrate(target, "6")
        def legacy = legacyFixture(target)
        Migrations.migrate(target.dataSource)
        assert checker.check(target.dsl) == []

        when:
        target.dsl.execute("DROP TABLE fundings_without_key, journal_entries_without_actor")
        def found = checker.check(target.dsl)

        then: "both lists are reported missing, the unkeyed funding fails I11 and both old fundings fail I9b"
        found.containsAll([
                new InvariantChecker.Violation("I11", "migration evidence missing: fundings_without_key"),
                new InvariantChecker.Violation("I9b", "migration evidence missing: journal_entries_without_actor"),
                i11(legacy.unkeyed), i9b(legacy.unkeyed), i9b(legacy.matched)])
        !found.contains(i11(legacy.matched))

        cleanup:
        target?.close()
    }

    def "a V7 writer's funding on V8, with purge never enabled, gets its fundings row from V11"() {
        given: "a database at V8 and a funding by a V7 server (its own SQL, as payments_app): journal and snapshot only"
        def target = TestDatabases.createEmpty()
        Flyway.configure().dataSource(target.dataSource).locations("classpath:db/migration")
                .placeholders([appRole: DbRoles.APP]).target("8").load().migrate()
        def operator = caller(target.dsl, "OPERATOR")
        def account = account(target.dsl, operator)
        def writer = DSL.using(target.jdbcUrl, DbRoles.APP, DbRoles.LOCAL_APP_PASSWORD)
        def late = v7Funding(writer, operator, account, "v7-late-key", 600)
        assert fundingRows(target, late) == 0

        when: "the writer is drained and the database upgraded"
        Migrations.migrate(target.dataSource)

        then: "V11 rebuilt its fundings row from the snapshot; it is not in V8's list; every invariant holds"
        target.dsl.fetchValue("SELECT operator_id FROM fundings WHERE journal_entry_id = ?::uuid", late) == operator
        recorded(target, "fundings_without_key") == []
        recorded(target, "journal_entries_without_actor") == [late]
        checker.check(target.dsl) == []

        cleanup:
        writer?.close()
        target?.close()
    }

    // --- fixtures ---

    private static void migrate(TestDatabase target, String version) {
        Flyway.configure().dataSource(target.dataSource).locations("classpath:db/migration")
                .placeholders([appRole: DbRoles.APP]).target(version).load().migrate()
    }

    /** At V6: an API funding with its snapshot (matched) and a funding written outside the API (unkeyed). */
    private static Map legacyFixture(TestDatabase target) {
        def operator = caller(target.dsl, "OPERATOR")
        def account = account(target.dsl, caller(target.dsl, "CUSTOMER"))
        def matched = balancedEntry(target, "FUNDING", account, 700, null, null)
        target.dsl.execute("""INSERT INTO idempotency_keys
                (caller_id, operation, idempotency_key, request_hash, response_status, response_body, resource_id)
                VALUES (?::uuid, 'funding.create', 'v6-api-funding', ?, 201, '{}', ?::uuid)""", operator, new byte[32], matched)
        def unkeyed = balancedEntry(target, "FUNDING", account, 300, null, null)
        [matched: matched, unkeyed: unkeyed]
    }

    /** A balanced entry moving {@code amount} from {@code from} (default the SYSTEM funding account) to the account. */
    private static UUID balancedEntry(TestDatabase target, String kind, UUID account, long amount, UUID actor, String createdAt,
                                      UUID from = SystemAccounts.FUNDING) {
        def id = UUID.randomUUID()
        boolean hasActor = target.dsl.fetchValue("""SELECT count(*) FROM information_schema.columns
                WHERE table_name = 'journal_entries' AND column_name = 'actor_id'""") == 1
        target.inTransaction { tx ->
            def columns = "id, kind, currency" + (hasActor ? ", actor_id" : "") + (createdAt ? ", created_at" : "")
            def values = "?::uuid, ?, 'EUR'" + (hasActor ? ", ?::uuid" : "") + (createdAt ? ", ?::timestamptz" : "")
            def args = [id, kind] + (hasActor ? [actor] : []) + (createdAt ? [createdAt] : [])
            tx.execute("INSERT INTO journal_entries ($columns) VALUES ($values)".toString(), *args)
            tx.execute("""INSERT INTO postings (journal_entry_id, account_id, currency, amount_minor)
                    VALUES (?::uuid, ?::uuid, 'EUR', ?), (?::uuid, ?::uuid, 'EUR', ?)""", id, from, -amount, id, account, amount)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor - ? WHERE id = ?::uuid", amount, from)
            tx.execute("UPDATE accounts SET balance_minor = balance_minor + ? WHERE id = ?::uuid", amount, account)
        }
        id
    }

    /** A restore that lost the row: the append-only trigger is lifted for this one statement, as the owner. */
    private static void removeFundingRow(TestDatabase target, UUID entry) {
        target.inTransaction { tx ->
            tx.execute("ALTER TABLE fundings DISABLE TRIGGER fundings_append_only")
            tx.execute("DELETE FROM fundings WHERE journal_entry_id = ?::uuid", entry)
            tx.execute("ALTER TABLE fundings ENABLE TRIGGER fundings_append_only")
        }
    }

    private List inZone(TestDatabase target, String zone) {
        def session = DSL.using(target.jdbcUrl, target.dataSource.username, target.dataSource.password)
        try {
            session.execute("SET TIME ZONE '$zone'".toString())
            checker.check(session)
        } finally {
            session.close()
        }
    }

    private static List<UUID> recorded(TestDatabase target, String table) {
        target.dsl.fetch("SELECT journal_entry_id FROM " + table).getValues(0, UUID)
    }

    private static long fundingRows(TestDatabase target, UUID entry) {
        target.dsl.fetchValue("SELECT count(*) FROM fundings WHERE journal_entry_id = ?::uuid", entry) as long
    }

    private static InvariantChecker.Violation i11(UUID entry) {
        new InvariantChecker.Violation("I11", "FUNDING entry without exactly one fundings row: " + entry)
    }

    private static InvariantChecker.Violation i9b(UUID entry) {
        new InvariantChecker.Violation("I9b", "entry without an actor that V11 did not record: " + entry)
    }

    private static UUID caller(DSLContext db, String role) {
        def id = UUID.randomUUID()
        db.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, ?, ?)",
                id, "${role.toLowerCase()}-$id".toString(), role, UUID.randomUUID().toString().bytes)
        id
    }

    private static UUID account(DSLContext db, UUID owner) {
        def id = UUID.randomUUID()
        db.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')", id, owner)
        id
    }

    // What the V7 server (#15) sends for POST /v1/admin/fundings, copied from PostgreSQL's statement log
    // (the same statements IdempotencyPurgeSpec replays).
    private static final String V7_CLAIM = 'insert into "public"."idempotency_keys" ("caller_id", "operation", "idempotency_key", "request_hash") values (cast(? as uuid), ?, ?, ?) on conflict ("caller_id", "operation", "idempotency_key") do nothing'
    private static final String V7_LOCK = 'select "public"."accounts"."id", "public"."accounts"."owner_id", "public"."accounts"."kind", "public"."accounts"."currency", "public"."accounts"."status", "public"."accounts"."balance_minor", "public"."accounts"."allow_negative", "public"."accounts"."created_at", "public"."accounts"."updated_at" from "public"."accounts" where "public"."accounts"."id" in (cast(? as uuid), cast(? as uuid)) order by "public"."accounts"."id" for no key update'
    private static final String V7_ENTRY = 'insert into "public"."journal_entries" ("id", "kind", "currency", "reverses_id") values (cast(? as uuid), ?, ?, cast(? as uuid)) returning "public"."journal_entries"."created_at"'
    private static final String V7_POSTINGS = 'insert into "public"."postings" ("journal_entry_id", "account_id", "currency", "amount_minor") values (cast(? as uuid), cast(? as uuid), ?, ?), (cast(? as uuid), cast(? as uuid), ?, ?)'
    private static final String V7_BALANCE = 'update "public"."accounts" set "balance_minor" = ("public"."accounts"."balance_minor" + ?), "updated_at" = cast(current_timestamp as timestamp with time zone) where "public"."accounts"."id" = cast(? as uuid)'
    private static final String V7_RESPONSE = 'update "public"."idempotency_keys" set "response_status" = ?, "response_body" = ?, "resource_id" = cast(? as uuid) where ("public"."idempotency_keys"."caller_id" = cast(? as uuid) and "public"."idempotency_keys"."operation" = ? and "public"."idempotency_keys"."idempotency_key" = ?)'

    private static UUID v7Funding(DSLContext writer, UUID operator, UUID account, String key, long amount) {
        writer.transactionResult({ Configuration c ->
            def tx = DSL.using(c)
            assert tx.execute(V7_CLAIM, operator, "funding.create", key, new byte[32]) == 1
            def entry = UUID.randomUUID()
            tx.fetch(V7_LOCK, SystemAccounts.FUNDING, account)
            tx.fetch(V7_ENTRY, entry, "FUNDING", "EUR", null)
            tx.execute(V7_POSTINGS, entry, SystemAccounts.FUNDING, "EUR", -amount, entry, account, "EUR", amount)
            tx.execute(V7_BALANCE, -amount, SystemAccounts.FUNDING)
            tx.execute(V7_BALANCE, amount, account)
            tx.execute(V7_RESPONSE, 201, """{"id":"$entry"}""".toString(), entry, operator, "funding.create", key)
            entry
        } as TransactionalCallable<UUID>)
    }
}
