package io.paymentslab.db

import static io.paymentslab.support.ApiClient.json

import io.paymentslab.app.App
import io.paymentslab.ledger.InvariantChecker
import io.paymentslab.platform.DbRoles
import io.paymentslab.platform.RuntimeDbUser
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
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
}
