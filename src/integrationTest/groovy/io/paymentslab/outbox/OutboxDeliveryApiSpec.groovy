package io.paymentslab.outbox

import static io.paymentslab.support.ApiClient.json

import io.paymentslab.app.App
import io.paymentslab.ledger.InvariantChecker
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import spock.lang.Shared
import spock.lang.Specification

/**
 * A normal server delivers committed events: {@code App.start} runs the {@link OutboxWorker}
 * (as {@code serve} does unless {@code OUTBOX_RELAY_ENABLED=false}), as the runtime role.
 */
class OutboxDeliveryApiSpec extends Specification {

    @Shared TestDatabase db = TestDatabases.create()

    def cleanupSpec() {
        db?.close()
    }

    def "a posted transfer's event is published and applied once by the server's own worker"() {
        App app = null
        given:
        app = App.start(db.appConfigWithOutbox())
        def api = new ApiClient(app.port())
        def alice = CallerFixtures.customer(db.dsl)
        def bob = CallerFixtures.customer(db.dsl)
        def operator = CallerFixtures.operator(db.dsl)
        def source = json(api.post("/v1/accounts", alice.bearer, UUID.randomUUID().toString(), '{"currency":"EUR"}')).id
        def destination = json(api.post("/v1/accounts", bob.bearer, UUID.randomUUID().toString(), '{"currency":"EUR"}')).id
        api.post("/v1/admin/fundings", operator.bearer, UUID.randomUUID().toString(),
                """{"accountId":"$source","amountMinor":1000,"currency":"EUR"}""")

        when:
        def sent = api.post("/v1/transfers", alice.bearer, UUID.randomUUID().toString(),
                """{"sourceAccountId":"$source","destinationAccountId":"$destination","amountMinor":400,"currency":"EUR"}""")
        def paymentId = json(sent).id
        // The relay enqueues before it commits PUBLISHED, so the effect can be visible first: wait for both.
        for (int i = 0; i < 100 && !(effects(paymentId) == 1 && statuses(paymentId) == "PUBLISHED"); i++) {
            Thread.sleep(100)
        }

        then:
        sent.statusCode() == 201
        effects(paymentId) == 1
        statuses(paymentId) == "PUBLISHED"
        new InvariantChecker().check(db.dsl) == []

        cleanup:
        app?.close()
    }

    private String statuses(Object paymentId) {
        db.dsl.fetchValue("SELECT string_agg(DISTINCT status, ',') FROM outbox_events WHERE aggregate_id = ?::uuid", paymentId)
    }

    private long effects(Object paymentId) {
        db.dsl.fetchValue("""
                SELECT count(*) FROM consumer_effects c
                JOIN outbox_events e ON e.event_id = c.event_id
                WHERE e.aggregate_id = ?::uuid""", paymentId) as long
    }
}
