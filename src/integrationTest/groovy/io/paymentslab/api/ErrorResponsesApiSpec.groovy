package io.paymentslab.api

import static io.paymentslab.support.ApiClient.contentType
import static io.paymentslab.support.ApiClient.json

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import io.paymentslab.app.App
import io.paymentslab.platform.FaultInjector
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.CallerFixtures.TestCaller
import io.paymentslab.support.ContractSchemas
import io.paymentslab.support.LedgerFixtures
import io.paymentslab.support.LogCapture
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import java.util.Arrays
import spock.lang.Specification

/** Errors are problem+json and never leak internals (threat T10). Each feature gets its own database. */
class ErrorResponsesApiSpec extends Specification {

    static final String UUID_TEXT = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/

    TestDatabase db = TestDatabases.create()
    App app
    ApiClient api
    TestCaller alice
    UUID aliceAccount

    def setup() {
        app = App.start(db.appConfig())
        api = new ApiClient(app.port())
        alice = CallerFixtures.customer(db.dsl)
        aliceAccount = LedgerFixtures.accountFor(db.dsl, alice.id)
    }

    def cleanup() {
        app?.close()
        db.close()
    }

    def "an unknown route (#path) gets a NOT_FOUND problem, not Spark's HTML page"() {
        when:
        def response = api.get(path, alice.bearer)

        then:
        response.statusCode() == 404
        contentType(response).startsWith("application/problem+json")
        json(response).code == "NOT_FOUND"
        ContractSchemas.violations(json(response), "Problem") == []

        where:
        path << ["/v1/no-such-route", "/no-such-route"]
    }

    def "an unexpected failure gets a generic 500; the details go to the log under the same correlation id"() {
        given: "a schema the code doesn't expect, so the account query fails with SQL in its message"
        db.dsl.execute("ALTER TABLE accounts RENAME COLUMN balance_minor TO balance_minor_renamed")
        def logs = new LogCapture()

        when:
        def response = api.get("/v1/accounts/$aliceAccount", alice.bearer)
        def body = json(response)

        then: "the client sees no internals"
        response.statusCode() == 500
        contentType(response).startsWith("application/problem+json")
        body.findAll { it.key != "correlationId" } == [type: "about:blank", title: "Internal Server Error", status: 500,
                                                       code: "INTERNAL", detail: "Unexpected error. Quote the correlationId if you report it."]
        body.correlationId ==~ UUID_TEXT
        !response.body().contains("balance_minor")
        ContractSchemas.violations(body, "Problem") == []

        and: "the log has the full error under that id"
        def logged = logs.events().find { it.level == Level.ERROR && it.formattedMessage.contains(body.correlationId) }
        logged != null
        ThrowableProxyUtil.asString(logged.throwableProxy).contains("balance_minor")

        cleanup:
        logs?.close()
    }

    def "a POST larger than 16 KiB is 413 CONTENT_TOO_LARGE and stores nothing"() {
        given:
        def before = counts()
        def payload = new byte[16 * 1024 + 1]

        when:
        def response = api.postBytes("/v1/transfers", alice.bearer, UUID.randomUUID().toString(), payload)
        def body = json(response)

        then:
        response.statusCode() == 413
        contentType(response).startsWith("application/problem+json")
        body.code == "CONTENT_TOO_LARGE"
        body.status == 413
        response.headers().firstValue("Connection").orElse("").equalsIgnoreCase("close")
        !response.body().contains("idempotency")
        ContractSchemas.violations(body, "Problem") == []
        counts() == before
    }

    def "a chunked POST with no Content-Length is 411 LENGTH_REQUIRED"() {
        when:
        def response = api.postChunked("/v1/transfers", alice.bearer, UUID.randomUUID().toString(), "{}".bytes)
        def body = json(response)

        then:
        response.statusCode() == 411
        contentType(response).startsWith("application/problem+json")
        body.code == "LENGTH_REQUIRED"
        body.status == 411
        ContractSchemas.violations(body, "Problem") == []
        counts()["keys"] == 0
    }

    def "the connection closes after a chunked #method, so bytes behind its body are never a second request"() {
        given: "a chunked request and another one behind it on the same connection"
        def chunked = "$method $path HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\r\n0\r\n\r\n"
        def second = "GET /health/live HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"

        when:
        def answer = new Socket("127.0.0.1", app.port()).withCloseable { socket ->
            socket.soTimeout = 10_000
            socket.outputStream.write((chunked + second).getBytes("US-ASCII"))
            socket.outputStream.flush()
            new String(socket.inputStream.readAllBytes(), "US-ASCII")
        }

        then: "readAllBytes returned, so the server closed the connection"
        answer.startsWith("HTTP/1.1 $status")
        answer.count("HTTP/1.1 ") == 1
        answer.toLowerCase(Locale.ROOT).contains("connection: close")

        where:
        method | path             | status
        "POST" | "/v1/transfers"  | 411
        "GET"  | "/health/live"   | 200
        "GET"  | "/no-such-route" | 404
    }

    def "a body of exactly 16 KiB is parsed, so an invalid one is 400 and not 413"() {
        given:
        def payload = new byte[16 * 1024]
        Arrays.fill(payload, (byte) 'x')

        when:
        def response = api.postBytes("/v1/transfers", alice.bearer, UUID.randomUUID().toString(), payload)
        def body = json(response)

        then:
        response.statusCode() == 400
        contentType(response).startsWith("application/problem+json")
        body.code == "VALIDATION_FAILED"
        ContractSchemas.violations(body, "Problem") == []
        counts()["keys"] == 0
    }

    def "a StackOverflowError inside a route becomes a generic 500, not Jetty's error page"() {
        given:
        app.close()
        app = null
        FaultInjector faults = { String point ->
            if (point == "transfer.before-commit") {
                throw new StackOverflowError("boom")
            }
        }
        app = App.start(db.appConfig(), faults)
        api = new ApiClient(app.port())
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def logs = new LogCapture()
        def payload = """{"sourceAccountId":"$aliceAccount","destinationAccountId":"$destination","amountMinor":2500,"currency":"EUR"}"""

        when:
        def response = api.post("/v1/transfers", alice.bearer, UUID.randomUUID().toString(), payload)
        def body = json(response)

        then:
        response.statusCode() == 500
        contentType(response).startsWith("application/problem+json")
        body.findAll { it.key != "correlationId" } == [type: "about:blank", title: "Internal Server Error", status: 500,
                                                       code: "INTERNAL", detail: "Unexpected error. Quote the correlationId if you report it."]
        body.correlationId ==~ UUID_TEXT
        !response.body().contains("at io.paymentslab")
        !response.body().contains("java.lang")
        !response.body().contains("boom")
        ContractSchemas.violations(body, "Problem") == []

        and:
        def logged = logs.events().find { it.level == Level.ERROR && it.formattedMessage.contains(body.correlationId) }
        logged != null
        ThrowableProxyUtil.asString(logged.throwableProxy).contains("StackOverflowError")

        cleanup:
        logs?.close()
    }

    private Map counts() {
        [payments: count("payments"), entries: count("journal_entries"), keys: count("idempotency_keys")]
    }

    private long count(String table) {
        db.dsl.fetchValue("SELECT count(*) FROM " + table) as long
    }
}
