package io.paymentslab.api

import static io.paymentslab.support.ApiClient.json

import io.paymentslab.app.App
import io.paymentslab.ledger.FundingService
import io.paymentslab.ledger.InvariantChecker
import io.paymentslab.ledger.LedgerService
import io.paymentslab.money.TransferAmount
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.CallerFixtures.TestCaller
import io.paymentslab.support.LedgerFixtures
import io.paymentslab.support.LogCapture
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import spock.lang.Shared
import spock.lang.Specification

/** Request ids, JSON logs and Prometheus metrics (issue #22, threat T7). */
class ObservabilityApiSpec extends Specification {

    static final String UUID_TEXT = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/
    static final String VALID_ID = "client-req-22"
    static final Currency EUR = Currency.getInstance("EUR")

    @Shared TestDatabase db = TestDatabases.create()
    @Shared App app
    @Shared ApiClient api
    @Shared TestCaller alice
    @Shared TestCaller bob
    @Shared TestCaller operator
    @Shared UUID bobAccount
    InvariantChecker invariants = new InvariantChecker()
    HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()

    def setupSpec() {
        app = App.start(db.appConfig())
        api = new ApiClient(app.port())
        alice = CallerFixtures.customer(db.dsl)
        bob = CallerFixtures.customer(db.dsl)
        operator = CallerFixtures.operator(db.dsl)
        bobAccount = LedgerFixtures.accountFor(db.dsl, bob.id)
    }

    def cleanupSpec() {
        app?.close()
        db?.close()
    }

    def cleanup() {
        assert invariants.check(db.dsl) == []
    }

    def "a valid X-Request-Id is echoed on #label"() {
        when:
        def response = send(method, path, auth, key, body, VALID_ID)

        then:
        response.statusCode() == status
        response.headers().firstValue("X-Request-Id").orElse(null) == VALID_ID
        if (status >= 400) {
            json(response).correlationId == VALID_ID
        }

        where:
        label     | method | path                                      | auth          | key     | body | status
        "200"     | "GET"  | "/health/live"                            | null          | null    | null | 200
        "201"     | "POST" | "/v1/accounts"                            | "alice"       | "key"   | '{"currency":"EUR"}' | 201
        "400"     | "POST" | "/v1/accounts"                            | "alice"       | "key"   | '{}' | 400
        "401"     | "GET"  | "/v1/accounts/${UUID.randomUUID()}"       | null          | null    | null | 401
        "404"     | "GET"  | "/no-such-route"                          | null          | null    | null | 404
    }

    def "a 500 Problem correlationId matches X-Request-Id"() {
        given:
        db.dsl.execute("ALTER TABLE accounts RENAME COLUMN balance_minor TO balance_minor_renamed")
        def account = LedgerFixtures.accountFor(db.dsl, alice.id)

        when:
        def response = send("GET", "/v1/accounts/$account", "alice", null, null, VALID_ID)

        then:
        response.statusCode() == 500
        response.headers().firstValue("X-Request-Id").orElse(null) == VALID_ID
        json(response).correlationId == VALID_ID

        cleanup:
        db.dsl.execute("ALTER TABLE accounts RENAME COLUMN balance_minor_renamed TO balance_minor")
    }

    def "a missing X-Request-Id is replaced with a UUIDv4 on every answer"() {
        when:
        def live = send("GET", "/health/live", null, null, null, null)
        def missing = send("GET", "/v1/accounts/${UUID.randomUUID()}", null, null, null, null)
        def unknown = send("GET", "/no-such-route", null, null, null, null)

        then:
        live.headers().firstValue("X-Request-Id").orElse("") ==~ UUID_TEXT
        missing.statusCode() == 401
        missing.headers().firstValue("X-Request-Id").orElse("") ==~ UUID_TEXT
        json(missing).correlationId == missing.headers().firstValue("X-Request-Id").orElse(null)
        unknown.statusCode() == 404
        unknown.headers().firstValue("X-Request-Id").orElse("") ==~ UUID_TEXT
        json(unknown).correlationId == unknown.headers().firstValue("X-Request-Id").orElse(null)
    }

    def "a malformed X-Request-Id is replaced and never appears in the logs"() {
        given:
        def logs = new LogCapture("io.paymentslab")
        def malformed = "bad id with spaces"

        when:
        def response = send("GET", "/health/live", null, null, null, malformed)
        def echoed = response.headers().firstValue("X-Request-Id").orElse("")

        then:
        response.statusCode() == 200
        echoed ==~ UUID_TEXT
        echoed != malformed
        !logs.text().contains(malformed)
        logs.events().every { event ->
            def id = event.MDCPropertyMap["requestId"]
            id == null || id == echoed
        }

        cleanup:
        logs.close()
    }

    def "authenticated calls put callerId in MDC and never put the API key there"() {
        given:
        def logs = new LogCapture("io.paymentslab")
        def account = LedgerFixtures.accountFor(db.dsl, alice.id)

        when:
        def response = send("GET", "/v1/accounts/$account", "alice", null, null, VALID_ID)

        then:
        response.statusCode() == 200
        logs.events().any { it.MDCPropertyMap["requestId"] == VALID_ID && it.MDCPropertyMap["callerId"] == alice.id.toString() }
        !logs.text().contains(alice.apiKey)
        logs.events().every { event ->
            !event.MDCPropertyMap.values().any { it?.contains(alice.apiKey) }
        }

        cleanup:
        logs.close()
    }

    def "GET /metrics reports bounded counters after a transfer, a replay and a failed request"() {
        given:
        def source = fundedAccount(alice, 100_00)
        def destination = bobAccount
        def key = UUID.randomUUID().toString()
        def payload = """{"sourceAccountId":"$source","destinationAccountId":"$destination","amountMinor":2500,"currency":"EUR","reference":"metrics-ref"}"""
        def logs = new LogCapture("io.paymentslab")

        when:
        def posted = api.post("/v1/transfers", alice.bearer, key, payload)
        def replay = api.post("/v1/transfers", alice.bearer, key, payload)
        def failed = api.get("/v1/accounts/${UUID.randomUUID()}", alice.bearer)
        def transferId = json(posted).id
        def metrics = send("GET", "/metrics", null, null, null, VALID_ID)
        def scrape = metrics.body()

        then:
        posted.statusCode() == 201
        replay.statusCode() == 201
        failed.statusCode() == 404
        metrics.statusCode() == 200
        metrics.headers().firstValue("Content-Type").orElse("").startsWith("text/plain")
        metrics.headers().firstValue("X-Request-Id").orElse(null) == VALID_ID
        scrape.contains("hikaricp_connections_")
        scrape.contains("http_server_requests_seconds")
        scrape.contains("payments_transfers_total")
        scrape.contains("payments_idempotency_total")
        scrape.contains("payments_tx_retries_total")
        scrape.contains("/v1/transfers")
        scrape.contains("/v1/accounts/{accountId}")
        !scrape.contains(source.toString())
        !scrape.contains(destination.toString())
        !scrape.contains(transferId.toString())
        !scrape.contains(alice.id.toString())
        !scrape.contains("metrics-ref")
        !scrape.contains(alice.apiKey)
        !logs.text().contains("metrics-ref")
        !logs.text().contains(alice.apiKey)

        cleanup:
        logs.close()
    }

    private HttpResponse<String> send(String method, String path, String who, String key, String body, String requestId) {
        def builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port()}$path"))
                .timeout(Duration.ofSeconds(10))
        if (who == "alice") {
            builder.header("Authorization", alice.bearer)
        }
        if (key != null) {
            builder.header("Idempotency-Key", UUID.randomUUID().toString())
        }
        if (requestId != null) {
            builder.header("X-Request-Id", requestId)
        }
        if (method == "POST") {
            builder.header("Content-Type", "application/json")
            builder.POST(HttpRequest.BodyPublishers.ofString(body ?: ""))
        } else {
            builder.GET()
        }
        http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private UUID fundedAccount(TestCaller owner, long amount) {
        def account = LedgerFixtures.accountFor(db.dsl, owner.id)
        db.inTransaction { tx ->
            new FundingService(new LedgerService()).fund(tx, operator.id, account, TransferAmount.of(amount, EUR))
        }
        account
    }
}
