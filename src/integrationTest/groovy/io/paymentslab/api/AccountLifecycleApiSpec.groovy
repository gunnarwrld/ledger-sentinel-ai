package io.paymentslab.api

import static io.paymentslab.support.ApiClient.json
import static io.paymentslab.support.ApiClient.replayed

import io.paymentslab.app.App
import io.paymentslab.ledger.AccountLifecycleService
import io.paymentslab.ledger.AccountStatus
import io.paymentslab.ledger.InvariantChecker
import io.paymentslab.ledger.SystemAccounts
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.CallerFixtures.TestCaller
import io.paymentslab.support.Concurrency
import io.paymentslab.support.ContractSchemas
import io.paymentslab.support.LedgerFixtures
import io.paymentslab.support.LogCapture
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import spock.lang.Shared
import spock.lang.Specification

/** POST /v1/admin/accounts/{accountId}/status: operators freeze, unfreeze and close accounts. */
class AccountLifecycleApiSpec extends Specification {

    @Shared TestDatabase db = TestDatabases.create()
    @Shared App app
    @Shared ApiClient api
    @Shared TestCaller operator
    @Shared TestCaller alice
    @Shared TestCaller bob
    InvariantChecker invariants = new InvariantChecker()

    def setupSpec() {
        app = App.start(db.appConfig(10))
        api = new ApiClient(app.port())
        operator = CallerFixtures.operator(db.dsl)
        alice = CallerFixtures.customer(db.dsl)
        bob = CallerFixtures.customer(db.dsl)
    }

    def cleanupSpec() {
        app?.close()
        db?.close()
    }

    def cleanup() {
        assert invariants.check(db.dsl) == []
    }

    def "unauthenticated status change is 401; a customer gets 403; an operator can freeze"() {
        given:
        def account = openAndFund(alice, 100)
        def path = "/v1/admin/accounts/$account/status"

        when:
        def anonymous = api.post(path, null, "status-key-01", '{"status":"FROZEN","reason":"hold"}')
        def customer = api.post(path, alice.bearer, "status-key-02", '{"status":"FROZEN","reason":"hold"}')
        def frozen = change(account, "FROZEN", "fraud hold", "status-key-03")

        then:
        anonymous.statusCode() == 401
        customer.statusCode() == 403
        frozen.statusCode() == 200
        json(frozen).status == "FROZEN"
        json(api.get("/v1/accounts/$account", alice.bearer)).status == "FROZEN"
        ContractSchemas.violations(json(frozen), "AccountStatusChange") == []
    }

    def "freeze declines transfers; a reversal of an earlier transfer still succeeds; unfreeze restores transfers"() {
        given:
        def source = openAndFund(alice, 500)
        def dest = openAndFund(bob, 0)
        def posted = json(transfer(alice, source, dest, 100, "life-xfer-01"))
        assert posted.status == "POSTED"

        when:
        def freeze = change(dest, "FROZEN", "containment", "status-key-10")
        def blocked = json(transfer(alice, source, dest, 50, "life-xfer-02"))
        def reversed = api.post("/v1/transfers/${posted.id}/reversal", operator.bearer, "life-rev-01", "")
        def unfreeze = change(dest, "ACTIVE", "cleared", "status-key-11")
        def again = json(transfer(alice, source, dest, 50, "life-xfer-03"))

        then:
        freeze.statusCode() == 200
        blocked.status == "DECLINED"
        blocked.declineReason == "ACCOUNT_NOT_ACTIVE"
        reversed.statusCode() == 201
        json(reversed).status == "REVERSED"
        unfreeze.statusCode() == 200
        again.status == "POSTED"
    }

    def "closing a funded account is 409 ACCOUNT_BALANCE_NOT_ZERO; draining then closing is terminal"() {
        given:
        def account = openAndFund(alice, 200)
        def sink = openAndFund(bob, 0)

        when:
        def refused = change(account, "CLOSED", "done", "status-key-20")
        def stillActive = json(api.get("/v1/accounts/$account", alice.bearer)).status
        transfer(alice, account, sink, 200, "life-drain-01")
        def closed = change(account, "CLOSED", "done", "status-key-21")
        def reopen = change(account, "ACTIVE", "oops", "status-key-22")
        def freezeClosed = change(account, "FROZEN", "oops", "status-key-23")

        then:
        refused.statusCode() == 409
        json(refused).code == "ACCOUNT_BALANCE_NOT_ZERO"
        stillActive == "ACTIVE"
        closed.statusCode() == 200
        json(closed).status == "CLOSED"
        reopen.statusCode() == 409
        json(reopen).code == "INVALID_STATE_TRANSITION"
        freezeClosed.statusCode() == 409
        json(freezeClosed).code == "INVALID_STATE_TRANSITION"
    }

    def "the SYSTEM funding account cannot be frozen or closed"() {
        when:
        def freeze = change(SystemAccounts.FUNDING, "FROZEN", "no", "status-key-30")
        def close = change(SystemAccounts.FUNDING, "CLOSED", "no", "status-key-31")
        def control = change(openAndFund(alice, 0), "FROZEN", "control", "status-key-32")

        then:
        freeze.statusCode() == 409
        json(freeze).code == "INVALID_STATE_TRANSITION"
        close.statusCode() == 409
        json(close).code == "INVALID_STATE_TRANSITION"
        control.statusCode() == 200
        db.dsl.fetchValue("SELECT status FROM accounts WHERE id = ?::uuid", SystemAccounts.FUNDING) == "ACTIVE"
    }

    def "a missing account is 404; a real freeze still succeeds"() {
        given:
        def missing = UUID.randomUUID()
        def account = openAndFund(alice, 0)

        when:
        def notFound = change(missing, "FROZEN", "gone", "status-key-40")
        def ok = change(account, "FROZEN", "here", "status-key-41")

        then:
        notFound.statusCode() == 404
        ok.statusCode() == 200
    }

    def "replay returns the stored body and does not write a second event"() {
        given:
        def account = openAndFund(alice, 0)
        def body = '{"status":"FROZEN","reason":"once"}'

        when:
        def first = api.post("/v1/admin/accounts/$account/status", operator.bearer, "status-key-50", body)
        def second = api.post("/v1/admin/accounts/$account/status", operator.bearer, "status-key-50", body)

        then:
        first.statusCode() == 200
        second.statusCode() == 200
        replayed(second)
        json(second) == json(first)
        db.dsl.fetchValue("SELECT count(*) FROM account_status_events WHERE account_id = ?::uuid", account) == 1
        db.dsl.fetchValue("""SELECT count(*) FROM outbox_events
                             WHERE aggregate_id = ?::uuid AND event_type = 'account.frozen'""", account) == 1
    }

    def "reason is stored, not logged, and not written to the outbox"() {
        given:
        def account = openAndFund(alice, 0)
        def logs = new LogCapture("io.paymentslab")
        def reason = "secret-reason-token-xyz"

        when:
        def response = change(account, "FROZEN", reason, "status-key-60")
        def stored = db.dsl.fetchValue("SELECT reason FROM account_status_events WHERE account_id = ?::uuid", account)
        def payload = db.dsl.fetchValue("""SELECT payload::text FROM outbox_events
                                           WHERE aggregate_id = ?::uuid AND event_type = 'account.frozen'""", account) as String

        then:
        response.statusCode() == 200
        stored == reason
        !payload.contains(reason)
        !logs.text().contains(reason)

        cleanup:
        logs.close()
    }

    def "a blank reason, a control character, or an unknown field is 400"() {
        given:
        def account = openAndFund(alice, 0)

        when:
        def blank = api.post("/v1/admin/accounts/$account/status", operator.bearer, "status-key-70",
                '{"status":"FROZEN","reason":""}')
        def control = api.post("/v1/admin/accounts/$account/status", operator.bearer, "status-key-71",
                '{"status":"FROZEN","reason":"bad\\u0001"}')
        def extra = api.post("/v1/admin/accounts/$account/status", operator.bearer, "status-key-72",
                '{"status":"FROZEN","reason":"ok","note":"no"}')

        then:
        blank.statusCode() == 400
        control.statusCode() == 400
        extra.statusCode() == 400
        json(api.get("/v1/accounts/$account", alice.bearer)).status == "ACTIVE"
    }

    def "the history keeps the real order when a change waited for an earlier one"() {
        given: "two changes: the one that starts first is the one that gets the account last"
        def account = openAndFund(alice, 0)
        def lifecycle = new AccountLifecycleService()

        when:
        db.inTransaction { first ->
            first.fetchValue("SELECT now()")
            db.inTransaction { second -> lifecycle.changeStatus(second, account, AccountStatus.FROZEN, "hold", operator.id) }
            lifecycle.changeStatus(first, account, AccountStatus.ACTIVE, "cleared", operator.id)
        }
        def events = db.dsl.fetch(
                "SELECT new_status, created_at FROM account_status_events WHERE account_id = ?::uuid ORDER BY seq", account)

        then:
        events*.get("new_status") == ["FROZEN", "ACTIVE"]
        events[0].get("created_at", java.time.OffsetDateTime) < events[1].get("created_at", java.time.OffsetDateTime)
        db.dsl.fetchValue("SELECT status FROM accounts WHERE id = ?::uuid", account) == "ACTIVE"
        invariants.check(db.dsl) == []
    }

    def "closing while a transfer into the account runs never leaves CLOSED with money and never 500"() {
        given:
        def rounds = 20

        when:
        def failures = []
        def closedWithMoney = []
        rounds.times { int i ->
            def source = openAndFund(alice, 100)
            def dest = openAndFund(bob, 0)
            def outcome = Concurrency.run(2) { int worker ->
                if (worker == 0) {
                    api.post("/v1/transfers", alice.bearer, "race-xfer-$i".toString(),
                            """{"sourceAccountId":"$source","destinationAccountId":"$dest","amountMinor":100,"currency":"EUR"}""")
                } else {
                    api.post("/v1/admin/accounts/$dest/status", operator.bearer, "race-close-$i".toString(),
                            '{"status":"CLOSED","reason":"race"}')
                }
            }
            failures.addAll(outcome.failures)
            outcome.results.each { response ->
                if (response.statusCode() >= 500) {
                    failures << response.statusCode()
                }
            }
            def row = db.dsl.fetchOne("SELECT status, balance_minor FROM accounts WHERE id = ?::uuid", dest)
            if (row.get(0) == "CLOSED" && (row.get(1) as long) != 0L) {
                closedWithMoney << dest
            }
        }

        then:
        failures == []
        closedWithMoney == []
    }

    private def change(UUID accountId, String status, String reason, String key) {
        api.post("/v1/admin/accounts/$accountId/status", operator.bearer, key,
                """{"status":"$status","reason":"$reason"}""")
    }

    private UUID openAndFund(TestCaller owner, long amount) {
        def opened = api.post("/v1/accounts", owner.bearer, "open-${UUID.randomUUID()}".toString(),
                '{"currency":"EUR"}')
        def id = UUID.fromString(json(opened).id as String)
        if (amount > 0) {
            api.post("/v1/admin/fundings", operator.bearer, "fund-${UUID.randomUUID()}".toString(),
                    """{"accountId":"$id","amountMinor":$amount,"currency":"EUR"}""")
        }
        id
    }

    private def transfer(TestCaller owner, UUID source, UUID dest, long amount, String key) {
        api.post("/v1/transfers", owner.bearer, key,
                """{"sourceAccountId":"$source","destinationAccountId":"$dest","amountMinor":$amount,"currency":"EUR"}""")
    }
}
