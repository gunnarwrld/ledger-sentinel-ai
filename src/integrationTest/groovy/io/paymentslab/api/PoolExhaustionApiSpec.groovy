package io.paymentslab.api

import static io.paymentslab.support.ApiClient.contentType
import static io.paymentslab.support.ApiClient.json
import static io.paymentslab.support.ApiClient.replayed

import io.paymentslab.app.App
import io.paymentslab.ledger.FundingService
import io.paymentslab.ledger.InvariantChecker
import io.paymentslab.ledger.LedgerService
import io.paymentslab.money.TransferAmount
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.CallerFixtures.TestCaller
import io.paymentslab.support.ContractSchemas
import io.paymentslab.support.LedgerFixtures
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import java.net.http.HttpResponse
import java.sql.Connection
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import spock.lang.Specification

/**
 * Hikari gives up after 1 s when every connection is checked out. That is overload, not a bug:
 * the client gets 503 DEPENDENCY_UNAVAILABLE, and a transfer that was only waiting still commits
 * once a connection is free. One connection makes a single blocked transaction fill the pool
 * (ADR 0007: a duplicate holds its connection while it waits).
 */
class PoolExhaustionApiSpec extends Specification {

    static final Currency EUR = Currency.getInstance("EUR")

    TestDatabase db = TestDatabases.create()
    App app
    ApiClient api
    TestCaller alice
    def executor = Executors.newSingleThreadExecutor()
    List<Connection> holders = []
    InvariantChecker invariants = new InvariantChecker()

    def setup() {
        app = App.start(db.appConfig(1))
        api = new ApiClient(app.port())
        alice = CallerFixtures.customer(db.dsl)
    }

    def cleanup() {
        executor.shutdownNow()
        holders.each { if (!it.closed) { it.rollback(); it.close() } }
        app?.close()
        assert invariants.check(db.dsl) == []
        db.close()
    }

    def "an exhausted pool returns 503 DEPENDENCY_UNAVAILABLE, then the waiting transfer posts and replays"() {
        given: "the only connection will block on a row this transaction already holds"
        def source = fundedAccount(500)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def key = UUID.randomUUID().toString()
        def holder = lockAccount(source)

        when: "a transfer takes that connection and waits, and another request needs one too"
        Future<HttpResponse<String>> blocked = inBackground { transfer(key, source, destination, 100) }
        assert serverWaitsOnLock()
        long started = System.nanoTime()
        def response = api.get("/v1/accounts/$source", alice.bearer)
        def waited = Duration.ofNanos(System.nanoTime() - started)
        def body = json(response)

        then: "the client sees the dependency problem, not a generic 500, and nothing was committed"
        response.statusCode() == 503
        contentType(response).startsWith("application/problem+json")
        response.headers().firstValue("Retry-After").orElse(null) == "1"
        body.findAll { it.key != "correlationId" } == [type: "about:blank", title: "Service Unavailable", status: 503, code: "DEPENDENCY_UNAVAILABLE",
                 detail: "A dependency is unavailable. Nothing was changed; retry shortly."]
        body.correlationId == response.headers().firstValue("X-Request-Id").orElse(null)
        ContractSchemas.violations(body, "Problem") == []
        !response.body().toLowerCase().contains("connection")
        !response.body().toLowerCase().contains("sql")
        waited >= Duration.ofMillis(800)
        waited < Duration.ofSeconds(3)
        LedgerFixtures.balance(db.dsl, source) == 500

        when: "the pool is free again"
        holder.rollback()
        holder.close()
        def posted = blocked.get(10, TimeUnit.SECONDS)
        def replay = transfer(key, source, destination, 100)

        then: "the transfer that was waiting posts once, and a duplicate replays it"
        posted.statusCode() == 201
        json(posted).status == "POSTED"
        !replayed(posted)
        replay.statusCode() == 201
        replayed(replay)
        replay.body() == posted.body()
        LedgerFixtures.balance(db.dsl, source) == 400
        LedgerFixtures.balance(db.dsl, destination) == 100
    }

    private HttpResponse<String> transfer(String key, UUID source, UUID destination, long amount) {
        api.post("/v1/transfers", alice.bearer, key,
                """{"sourceAccountId":"$source","destinationAccountId":"$destination","amountMinor":$amount,"currency":"EUR"}""")
    }

    private UUID fundedAccount(long amount) {
        def account = LedgerFixtures.accountFor(db.dsl, alice.id)
        db.inTransaction { tx -> new FundingService(new LedgerService()).fund(tx, LedgerFixtures.caller(db.dsl), account, TransferAmount.of(amount, EUR)) }
        account
    }

    /** Holds a row lock until the caller rolls the connection back. */
    private Connection lockAccount(UUID accountId) {
        def connection = db.dataSource.connection
        connection.autoCommit = false
        holders << connection
        connection.prepareStatement("SELECT id FROM accounts WHERE id = ?::uuid FOR UPDATE").withCloseable { statement ->
            statement.setString(1, accountId.toString())
            statement.executeQuery().withCloseable { rows -> assert rows.next() }
        }
        connection
    }

    /** True once some session in this database is blocked on a lock (polls for up to 5 s). */
    private boolean serverWaitsOnLock() {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (System.nanoTime() < deadline) {
            if ((db.dsl.fetchValue("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock'""") as long) > 0) {
                return true
            }
            Thread.sleep(20)
        }
        false
    }

    private <T> Future<T> inBackground(Closure<T> work) {
        executor.submit(work as Callable<T>)
    }
}
