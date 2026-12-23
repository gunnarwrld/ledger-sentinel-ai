package io.paymentslab.api

import static io.paymentslab.support.ApiClient.json

import java.net.http.HttpResponse
import io.paymentslab.app.App
import io.paymentslab.fraud.FraudLimits
import io.paymentslab.ledger.FundingService
import io.paymentslab.ledger.LedgerService
import io.paymentslab.money.TransferAmount
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.CallerFixtures.TestCaller
import io.paymentslab.support.ContractSchemas
import io.paymentslab.support.LedgerFixtures
import io.paymentslab.support.TestContainers
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import org.testcontainers.containers.GenericContainer
import spock.lang.Specification

/** ADR 0013: Redis down does not fail the transfer and does not gate readiness. Velocity routes to REVIEW. */
class FraudOutageSpec extends Specification {

    static final Currency EUR = Currency.getInstance("EUR")

    TestDatabase db = TestDatabases.create()
    GenericContainer redis = TestContainers.redis()
    App app
    ApiClient api
    TestCaller alice

    def setup() {
        redis.start()
        app = App.start(db.appConfig(4, redisUrl(), FraudLimits.defaults()))
        api = new ApiClient(app.port())
        alice = CallerFixtures.customer(db.dsl)
    }

    def cleanup() {
        app?.close()
        redis.stop()
        db?.close()
    }

    def "stopping Redis routes the next transfer to review and leaves readiness up"() {
        given:
        def source = funded(50_00)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def posted = json(transfer(source, destination, 10_00))
        assert posted.status == "POSTED"
        assert balance(source) == 40_00

        when:
        redis.stop()
        def response = transfer(source, destination, 10_00)
        def body = json(response)
        def ready = api.get("/health/ready", null)

        then:
        response.statusCode() == 201
        body.status == "REVIEW_REQUIRED"
        body.declineReason == null
        ContractSchemas.violations(body, "Transfer") == []
        screening(body.id) == [outcome: "REVIEW", reasons: "VELOCITY_UNAVAILABLE", entry: false]
        balance(source) == 40_00
        ready.statusCode() == 200
        json(ready).checks.redis == "DOWN"
        json(ready).checks.postgres == "UP"
    }

    private HttpResponse transfer(UUID source, UUID destination, long amount) {
        def body = groovy.json.JsonOutput.toJson([
                sourceAccountId: source.toString(), destinationAccountId: destination.toString(),
                amountMinor: amount, currency: "EUR"])
        api.post("/v1/transfers", alice.bearer, UUID.randomUUID().toString(), body)
    }

    private UUID funded(long amount) {
        def account = LedgerFixtures.accountFor(db.dsl, alice.id)
        db.inTransaction { tx -> new FundingService(new LedgerService()).fund(tx, LedgerFixtures.caller(db.dsl), account, TransferAmount.of(amount, EUR)) }
        account
    }

    private Map screening(String transferId) {
        def row = db.dsl.fetchOne("""
                SELECT fraud_outcome, array_to_string(fraud_reasons, ',') AS reasons,
                       journal_entry_id IS NOT NULL AS has_entry
                FROM payments WHERE id = ?::uuid
                """, transferId)
        [outcome: row.get(0, String), reasons: row.get(1, String), entry: row.get(2, Boolean)]
    }

    private long balance(UUID account) {
        LedgerFixtures.balance(db.dsl, account)
    }

    private String redisUrl() {
        "redis://${redis.host}:${redis.getMappedPort(TestContainers.REDIS_PORT)}"
    }
}
