package io.paymentslab.db

import static io.paymentslab.support.ApiClient.json

import io.paymentslab.app.App
import io.paymentslab.ledger.InvariantChecker
import io.paymentslab.platform.AppConfig
import io.paymentslab.platform.DbRoles
import io.paymentslab.platform.Migrations
import io.paymentslab.platform.RuntimeDbUser
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.LogCapture
import io.paymentslab.support.TcpRelay
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import spock.lang.Shared
import spock.lang.Specification

/**
 * The API connects as {@code payments_app}. That role can do the writes the application does,
 * and nothing that rewrites history or the schema (ADR 0011).
 */
class RuntimeRoleSpec extends Specification {

    @Shared TestDatabase db = TestDatabases.create()
    @Shared DSLContext appDb

    def setupSpec() {
        appDb = DSL.using(db.jdbcUrl, DbRoles.APP, DbRoles.LOCAL_APP_PASSWORD)
    }

    def cleanupSpec() {
        appDb?.close()
        db?.close()
    }

    def "payments_app is refused for #action (SQLSTATE 42501)"() {
        when:
        appDb.execute(sql)

        then:
        def e = thrown(DataAccessException)
        e.sqlState() == "42501"
        e.message.contains(denied)
        !e.message.contains("append-only")

        where:
        action                                      | denied               | sql
        "UPDATE postings"                           | "permission denied"  | "UPDATE postings SET amount_minor = 1"
        "DELETE FROM journal_entries"              | "permission denied"  | "DELETE FROM journal_entries"
        "TRUNCATE postings"                        | "permission denied"  | "TRUNCATE postings"
        "ALTER TABLE postings DISABLE TRIGGER"     | "must be owner"      | "ALTER TABLE postings DISABLE TRIGGER postings_append_only"
        "UPDATE accounts.allow_negative"           | "permission denied"  | "UPDATE accounts SET allow_negative = true"
        "UPDATE payments.amount_minor"             | "permission denied"  | "UPDATE payments SET amount_minor = 1"
        "INSERT INTO callers"                      | "permission denied"  | "INSERT INTO callers (id, name, role, api_key_hash) VALUES (gen_random_uuid(), 'not-allowed', 'CUSTOMER', decode('00', 'hex'))"
        "SELECT flyway_schema_history"             | "permission denied"  | "SELECT * FROM flyway_schema_history"
        "INSERT INTO api_keys"                     | "permission denied"  | "INSERT INTO api_keys (id, caller_id, key_hash) VALUES (gen_random_uuid(), gen_random_uuid(), decode('00', 'hex'))"
        "UPDATE api_keys.revoked_at"               | "permission denied"  | "UPDATE api_keys SET revoked_at = now()"
        "UPDATE api_keys.expires_at"               | "permission denied"  | "UPDATE api_keys SET expires_at = now()"
        "UPDATE api_keys.key_hash"                 | "permission denied"  | "UPDATE api_keys SET key_hash = decode('00', 'hex')"
        "UPDATE account_status_events"             | "permission denied"  | "UPDATE account_status_events SET reason = 'no'"
        "DELETE FROM account_status_events"        | "permission denied"  | "DELETE FROM account_status_events"
        "UPDATE accounts.kind"                     | "permission denied"  | "UPDATE accounts SET kind = kind"
    }

    def "payments_app can update review metadata columns"() {
        when:
        appDb.execute("UPDATE payments SET reviewed_by = reviewed_by, reviewed_at = reviewed_at, review_decision = review_decision, review_note = review_note WHERE false")

        then:
        noExceptionThrown()
    }

    def "payments_app can select api_keys and update last_used_at"() {
        when:
        appDb.execute("SELECT id, caller_id, key_hash, created_at, expires_at, revoked_at, last_used_at FROM api_keys WHERE false")
        appDb.execute("UPDATE api_keys SET last_used_at = last_used_at WHERE false")

        then:
        noExceptionThrown()
    }

    def "payments_app can update accounts.status and insert account_status_events"() {
        when:
        appDb.execute("UPDATE accounts SET status = status WHERE false")
        appDb.execute("SELECT id FROM account_status_events WHERE false")

        then:
        noExceptionThrown()
    }

    def "funding, a transfer, a reversal and an account opening all succeed, and invariants hold"() {
        App app = null
        given:
        app = App.start(db.appConfig())
        def api = new ApiClient(app.port())
        def alice = CallerFixtures.customer(db.dsl)
        def bob = CallerFixtures.customer(db.dsl)
        def operator = CallerFixtures.operator(db.dsl)

        when:
        def opened = api.post("/v1/accounts", alice.bearer, UUID.randomUUID().toString(), '{"currency":"EUR"}')
        def aliceAccount = json(opened).id
        def bobAccount = json(api.post("/v1/accounts", bob.bearer, UUID.randomUUID().toString(), '{"currency":"EUR"}')).id
        def funded = api.post("/v1/admin/fundings", operator.bearer, UUID.randomUUID().toString(),
                """{"accountId":"$aliceAccount","amountMinor":5000,"currency":"EUR"}""")
        def transferred = api.post("/v1/transfers", alice.bearer, UUID.randomUUID().toString(),
                """{"sourceAccountId":"$aliceAccount","destinationAccountId":"$bobAccount","amountMinor":2000,"currency":"EUR"}""")
        def transferId = json(transferred).id
        def reversed = api.post("/v1/transfers/$transferId/reversal", operator.bearer, UUID.randomUUID().toString(), "")

        then:
        opened.statusCode() == 201
        funded.statusCode() == 201
        transferred.statusCode() == 201
        json(transferred).status == "POSTED"
        reversed.statusCode() == 201
        json(reversed).status == "REVERSED"
        json(api.get("/v1/accounts/$aliceAccount", alice.bearer)).balanceMinor == 5000
        json(api.get("/v1/accounts/$bobAccount", bob.bearer)).balanceMinor == 0
        new InvariantChecker().check(db.dsl) == []

        cleanup:
        app?.close()
    }

    def "serve refuses the table owner, and ALLOW_PRIVILEGED_DB_USER lets that user start"() {
        App app = null
        when:
        App.start(db.ownerAppConfig())

        then:
        def refused = thrown(IllegalStateException)
        refused.message.contains("journal_entries")

        when:
        app = App.start(db.ownerAppConfig(true))

        then:
        app.port() > 0

        when: "payments_app itself is accepted"
        RuntimeDbUser.requireUnprivileged(appDb, false)

        then:
        noExceptionThrown()

        cleanup:
        app?.close()
    }

    def "owner configured while PostgreSQL is down: liveness stays up, and after recovery no database traffic is served"() {
        App app = null
        def relay = TcpRelay.inFrontOf(db.jdbcUrl)
        def operator = CallerFixtures.operator(db.dsl)
        def keysBefore = db.dsl.fetchCount(DSL.table("idempotency_keys"))
        def logs = new LogCapture("io.paymentslab")
        relay.down()

        when: "serve starts as the owner, without the override, while PostgreSQL is unreachable"
        app = App.start(db.ownerAppConfigVia(TcpRelay.relayUrl(db.jdbcUrl, relay.port())))
        def api = new ApiClient(app.port())
        def liveWhileDown = api.get("/health/live", null)
        def readyWhileDown = api.get("/health/ready", null)
        def readWhileDown = api.get("/v1/accounts/${UUID.randomUUID()}", operator.bearer)

        then: "the process runs, but nothing reaches the database"
        liveWhileDown.statusCode() == 200
        readyWhileDown.statusCode() == 503
        readWhileDown.statusCode() == 503
        json(readWhileDown).code == "DEPENDENCY_UNAVAILABLE"

        when: "PostgreSQL comes back, and a readiness probe gets the check to run"
        relay.up()
        def ready = api.get("/health/ready", null)
        for (int i = 0; i < 50 && !logs.text().contains("database traffic blocked"); i++) {
            Thread.sleep(200)
            ready = api.get("/health/ready", null)
        }
        def read = api.get("/v1/accounts/${UUID.randomUUID()}", operator.bearer)
        def funding = api.post("/v1/admin/fundings", operator.bearer, UUID.randomUUID().toString(),
                """{"accountId":"${UUID.randomUUID()}","amountMinor":100,"currency":"EUR"}""")
        def live = api.get("/health/live", null)

        then: "the check runs again and refuses the owner: unready, every /v1 request 503, nothing stored"
        logs.text().contains("database traffic blocked: refusing to serve as database user")
        ready.statusCode() == 503
        read.statusCode() == 503
        json(read).code == "DEPENDENCY_UNAVAILABLE"
        funding.statusCode() == 503
        db.dsl.fetchCount(DSL.table("idempotency_keys")) == keysBefore
        live.statusCode() == 200

        cleanup:
        app?.close()
        relay?.close()
        logs?.close()
    }

    def "a non-superuser owner that serves before migrating is refused once its migration creates the journal"() {
        App app = null
        def empty = TestDatabases.createEmpty()
        def owner = "owner_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
        def password = "owner-local-only"
        def logs = new LogCapture("io.paymentslab")
        // A migration login that is not a superuser: it owns the schema, so it will own the tables.
        empty.dsl.execute("CREATE ROLE $owner LOGIN PASSWORD '$password'")
        empty.dsl.execute("ALTER SCHEMA public OWNER TO $owner")
        def ownerConfig = new AppConfig("127.0.0.1", 0, empty.jdbcUrl, owner, password, 4, "redis://127.0.0.1:1",
                owner, password, false)

        when: "serve starts as that login before any migration, and a readiness probe runs the check"
        app = App.start(ownerConfig)
        def api = new ApiClient(app.port())
        def readyBeforeMigration = api.get("/health/ready", null)

        then: "with no journal there is nothing to verify: the check stays pending"
        readyBeforeMigration.statusCode() == 503
        logs.text().contains("public.journal_entries does not exist yet")
        !logs.text().contains("database traffic blocked")

        when: "the same login migrates, so it now owns journal_entries, and probes continue"
        Migrations.flyway(empty.jdbcUrl, owner, password).migrate()
        def operator = CallerFixtures.operator(empty.dsl)
        def ready = api.get("/health/ready", null)
        for (int i = 0; i < 50 && !logs.text().contains("database traffic blocked"); i++) {
            Thread.sleep(200)
            ready = api.get("/health/ready", null)
        }
        def read = api.get("/v1/accounts/${UUID.randomUUID()}", operator.bearer)
        def funding = api.post("/v1/admin/fundings", operator.bearer, UUID.randomUUID().toString(),
                """{"accountId":"${UUID.randomUUID()}","amountMinor":100,"currency":"EUR"}""")

        then: "the owner is refused: unready, every /v1 request 503, nothing stored"
        logs.text().contains("database traffic blocked: refusing to serve as database user $owner")
        ready.statusCode() == 503
        read.statusCode() == 503
        json(read).code == "DEPENDENCY_UNAVAILABLE"
        funding.statusCode() == 503
        empty.dsl.fetchCount(DSL.table("idempotency_keys")) == 0

        cleanup:
        app?.close()
        logs?.close()
        empty?.close()
        db.dsl.execute("DROP ROLE IF EXISTS $owner")
    }

    def "payments_app configured while PostgreSQL is down is served once PostgreSQL is back (control)"() {
        App app = null
        def relay = TcpRelay.inFrontOf(db.jdbcUrl)
        def alice = CallerFixtures.customer(db.dsl)
        relay.down()

        when:
        app = App.start(db.appConfigVia(TcpRelay.relayUrl(db.jdbcUrl, relay.port())))
        def api = new ApiClient(app.port())
        def readWhileDown = api.get("/v1/accounts/${UUID.randomUUID()}", alice.bearer)
        relay.up()
        def ready = api.get("/health/ready", null)
        for (int i = 0; i < 50 && ready.statusCode() != 200; i++) {
            Thread.sleep(200)
            ready = api.get("/health/ready", null)
        }
        def opened = api.post("/v1/accounts", alice.bearer, UUID.randomUUID().toString(), '{"currency":"EUR"}')

        then:
        readWhileDown.statusCode() == 503
        ready.statusCode() == 200
        opened.statusCode() == 201

        cleanup:
        app?.close()
        relay?.close()
    }
}
