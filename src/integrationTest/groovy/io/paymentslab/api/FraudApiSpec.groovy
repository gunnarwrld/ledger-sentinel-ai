package io.paymentslab.api

import static io.paymentslab.support.ApiClient.json
import static io.paymentslab.support.ApiClient.replayed

import java.net.http.HttpResponse
import io.paymentslab.app.App
import io.paymentslab.fraud.FraudLimits
import io.paymentslab.ledger.FundingService
import io.paymentslab.ledger.InvariantChecker
import io.paymentslab.ledger.LedgerService
import io.paymentslab.money.TransferAmount
import io.paymentslab.platform.DbRoles
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.CallerFixtures.TestCaller
import io.paymentslab.support.ContractSchemas
import io.paymentslab.support.LedgerFixtures
import io.paymentslab.support.LogCapture
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import spock.lang.Shared
import spock.lang.Specification

/**
 * Fraud rules through the API, with thresholds low enough to fire, and operator review.
 * Redis is up, so the outage rule does not fire here.
 */
class FraudApiSpec extends Specification {

    static final Currency EUR = Currency.getInstance("EUR")
    static final FraudLimits LIMITS = new FraudLimits(10_000L, 50_000L, 10_000, 1_000_000_000_000L, 100_000_001L)

    @Shared TestDatabase db = TestDatabases.create()
    @Shared App app
    @Shared ApiClient api
    @Shared TestCaller alice
    @Shared TestCaller operator
    InvariantChecker invariants = new InvariantChecker()

    def setupSpec() {
        def config = db.appConfig(4, TestDatabases.redisUrl(), LIMITS)
        // Both review decisions update decline_reason and journal_entry_id, which V10 grants to the runtime role.
        assert config.dbUser() == DbRoles.APP
        app = App.start(config)
        api = new ApiClient(app.port())
        alice = CallerFixtures.customer(db.dsl)
        operator = CallerFixtures.operator(db.dsl)
    }

    def cleanupSpec() {
        app?.close()
        db?.close()
    }

    def cleanup() {
        assert invariants.check(db.dsl) == []
    }

    def "an amount at the review threshold is REVIEW_REQUIRED and writes no journal entry"() {
        given:
        def source = funded(100_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        long before = entries()

        when:
        def response = transfer(alice, newKey(), source, destination, 10_000, null)
        def body = json(response)

        then:
        response.statusCode() == 201
        body.status == "REVIEW_REQUIRED"
        body.declineReason == null
        ContractSchemas.violations(body, "Transfer") == []
        screening(body.id) == [ruleset: "v1", outcome: "REVIEW", reasons: "AMOUNT_THRESHOLD", entry: false]
        entries() == before
        balance(source) == 100_000
        outboxTypes(body.id) == ["transfer.review"]

        and: "a smaller amount still posts, so the threshold is the boundary"
        json(transfer(alice, newKey(), source, destination, 9_999, null)).status == "POSTED"
    }

    def "an amount at the hard cap is DECLINED for risk and writes no journal entry"() {
        given:
        def source = funded(80_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        long before = entries()

        when:
        def body = json(transfer(alice, newKey(), source, destination, 50_000, null))

        then:
        body.status == "DECLINED"
        body.declineReason == "RISK_DECLINED"
        ContractSchemas.violations(body, "Transfer") == []
        screening(body.id).outcome == "DECLINE"
        screening(body.id).reasons == "AMOUNT_THRESHOLD,AMOUNT_LIMIT"
        screening(body.id).entry == false
        entries() == before
        balance(source) == 80_000
    }

    def "an operator approves a review when funds remain, and a replay does not post again"() {
        given:
        def source = funded(30_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def created = json(transfer(alice, newKey(), source, destination, 12_000, null))
        assert created.status == "REVIEW_REQUIRED"
        def key = newKey()

        when:
        def approved = api.post("/v1/admin/reviews/$created.id", operator.bearer, key, '{"decision":"APPROVE"}')
        def again = api.post("/v1/admin/reviews/$created.id", operator.bearer, key, '{"decision":"APPROVE"}')

        then:
        approved.statusCode() == 200
        json(approved).status == "POSTED"
        json(approved).declineReason == null
        ContractSchemas.violations(json(approved), "Transfer") == []
        screening(created.id).entry == true
        balance(source) == 18_000
        balance(destination) == 12_000
        replayed(again)
        again.body() == approved.body()
        outboxTypes(created.id) == ["transfer.review", "transfer.posted"]
    }

    def "an operator decline writes no journal entry, and approval can still decline for funds"() {
        given:
        def source = funded(20_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def held = json(transfer(alice, newKey(), source, destination, 15_000, null))
        def uncovered = json(transfer(alice, newKey(), source, destination, 25_000, null))

        when:
        def declined = api.post("/v1/admin/reviews/$held.id", operator.bearer, newKey(), '{"decision":"DECLINE"}')

        then:
        declined.statusCode() == 200
        json(declined).status == "DECLINED"
        json(declined).declineReason == "RISK_DECLINED"
        screening(held.id).entry == false
        balance(source) == 20_000

        when: "the other review is larger than the balance"
        def refused = api.post("/v1/admin/reviews/$uncovered.id", operator.bearer, newKey(), '{"decision":"APPROVE"}')

        then:
        refused.statusCode() == 200
        json(refused).status == "DECLINED"
        json(refused).declineReason == "INSUFFICIENT_FUNDS"
        screening(uncovered.id).entry == false
        balance(source) == 20_000
        entriesFor(uncovered.id) == false
    }

    def "review is operator-only, unknown ids match the not-found body, and a posted transfer conflicts"() {
        given:
        def source = funded(5_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def posted = json(transfer(alice, newKey(), source, destination, 1_000, null))
        assert posted.status == "POSTED"
        def unknownId = UUID.randomUUID()

        when:
        def forbidden = api.post("/v1/admin/reviews/$posted.id", alice.bearer, newKey(), '{"decision":"APPROVE"}')
        def missing = api.post("/v1/admin/reviews/$unknownId", operator.bearer, newKey(), '{"decision":"DECLINE"}')
        def conflict = api.post("/v1/admin/reviews/$posted.id", operator.bearer, newKey(), '{"decision":"APPROVE"}')
        def held = json(transfer(alice, newKey(), source, destination, 10_000, null))
        def control = api.post("/v1/admin/reviews/$held.id", operator.bearer, newKey(), '{"decision":"DECLINE"}')

        then:
        forbidden.statusCode() == 403
        missing.statusCode() == 404
        json(missing).code == "NOT_FOUND"
        conflict.statusCode() == 409
        json(conflict).code == "INVALID_STATE_TRANSITION"
        control.statusCode() == 200
        json(control).status == "DECLINED"
        balance(source) == 4_000
    }

    def "logs carry the decision and the rule code, and not the reference, the key, or a balance"() {
        given:
        def source = funded(40_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def reference = "synthetic-reference-" + UUID.randomUUID()
        def key = "idem-" + UUID.randomUUID()
        def logs = new LogCapture("io.paymentslab")

        when:
        def body = json(transfer(alice, key, source, destination, 10_000, reference))

        then:
        body.status == "REVIEW_REQUIRED"
        def text = logs.text()
        text.contains("outcome=REVIEW")
        text.contains("AMOUNT_THRESHOLD")
        text.contains("ruleset=v1")
        !text.contains(reference)
        !text.contains(key)
        !text.contains("balance")

        cleanup:
        logs.close()
    }

    private HttpResponse transfer(TestCaller caller, String key, UUID source, UUID destination, long amount, String reference) {
        def fields = [sourceAccountId: source.toString(), destinationAccountId: destination.toString(), amountMinor: amount, currency: "EUR"]
        if (reference != null) {
            fields.reference = reference
        }
        api.post("/v1/transfers", caller.bearer, key, groovy.json.JsonOutput.toJson(fields))
    }

    private UUID funded(long amount) {
        def account = LedgerFixtures.accountFor(db.dsl, alice.id)
        db.inTransaction { tx -> new FundingService(new LedgerService()).fund(tx, account, TransferAmount.of(amount, EUR)) }
        account
    }

    private Map screening(String transferId) {
        def row = db.dsl.fetchOne("""
                SELECT fraud_ruleset, fraud_outcome, array_to_string(fraud_reasons, ',') AS reasons,
                       journal_entry_id IS NOT NULL AS has_entry
                FROM payments WHERE id = ?::uuid
                """, transferId)
        [ruleset: row.get(0, String), outcome: row.get(1, String), reasons: row.get(2, String), entry: row.get(3, Boolean)]
    }

    private boolean entriesFor(String transferId) {
        screening(transferId).entry
    }

    private long entries() {
        db.dsl.fetchValue("SELECT count(*) FROM journal_entries") as long
    }

    private long balance(UUID account) {
        LedgerFixtures.balance(db.dsl, account)
    }

    private List<String> outboxTypes(String transferId) {
        db.dsl.fetch("SELECT event_type FROM outbox_events WHERE aggregate_id = ?::uuid ORDER BY id", transferId).getValues(0, String)
    }

    private static String newKey() {
        UUID.randomUUID().toString()
    }
}
