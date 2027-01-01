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
import io.paymentslab.payments.IdempotencyPurge
import io.paymentslab.platform.DbRoles
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.CallerFixtures.TestCaller
import io.paymentslab.support.ContractSchemas
import io.paymentslab.support.LedgerFixtures
import io.paymentslab.support.LogCapture
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import org.jooq.impl.DSL
import spock.lang.Shared
import spock.lang.Specification

/**
 * Fraud rules through the API, with thresholds low enough to fire, and operator review.
 * Redis is up, so the outage rule does not fire here.
 */
class FraudApiSpec extends Specification {

    static final Currency EUR = Currency.getInstance("EUR")
    static final FraudLimits LIMITS = new FraudLimits(10_000L, 50_000L, 10_000, 1_000_000_000_000L, 100_000_001L)
    // Review and decline sit above 2_000, so NEW_DESTINATION is the only rule that can hold that amount.
    static final FraudLimits DEST_LIMITS = new FraudLimits(50_000L, 80_000L, 10_000, 1_000_000_000_000L, 1_000L)

    @Shared TestDatabase db = TestDatabases.create()
    @Shared App app
    @Shared ApiClient api
    @Shared App destApp
    @Shared ApiClient destApi
    @Shared TestCaller alice
    @Shared TestCaller operator
    InvariantChecker invariants = new InvariantChecker()

    def setupSpec() {
        def config = db.appConfig(4, TestDatabases.redisUrl(), LIMITS)
        // Both review decisions update decline_reason and journal_entry_id, which V10 grants to the runtime role.
        assert config.dbUser() == DbRoles.APP
        app = App.start(config)
        api = new ApiClient(app.port())
        destApp = App.start(db.appConfig(4, TestDatabases.redisUrl(), DEST_LIMITS))
        destApi = new ApiClient(destApp.port())
        alice = CallerFixtures.customer(db.dsl)
        operator = CallerFixtures.operator(db.dsl)
    }

    def cleanupSpec() {
        destApp?.close()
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
        and: "the approved entry names the customer who asked for the transfer (V11), as any transfer entry does"
        db.dsl.fetchValue("""SELECT e.actor_id FROM journal_entries e JOIN payments p ON p.journal_entry_id = e.id
                WHERE p.id = ?::uuid""", created.id) as UUID == alice.id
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

    def "after purge one operator's review key still cannot approve a second held transfer, not even through an older writer"() {
        given: "a fresh operator approves held A with key K; held B waits"
        def reviewer = CallerFixtures.operator(db.dsl)
        def sourceA = funded(20_000)
        def sourceB = funded(20_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def a = json(transfer(alice, newKey(), sourceA, destination, 11_000, null))
        def b = json(transfer(alice, newKey(), sourceB, destination, 11_000, null))
        assert [a.status, b.status] == ["REVIEW_REQUIRED", "REVIEW_REQUIRED"]
        def key = newKey()
        def first = review(reviewer, a.id, key)

        when: "before purge, K on B"
        def before = review(reviewer, b.id, key)

        then: "refused by the fingerprint; B is still held and nothing moved"
        first.statusCode() == 200
        json(first).status == "POSTED"
        before.statusCode() == 422
        json(before).code == "IDEMPOTENCY_KEY_REUSED"
        stillHeld(b.id, sourceB, destination)

        when: "the reviewer's and alice's snapshots expire and purge runs"
        def snapshot = keyRow(reviewer.id, key)
        db.dsl.execute("UPDATE idempotency_keys SET expires_at = now() - interval '1 second' WHERE caller_id IN (?::uuid, ?::uuid)",
                reviewer.id, alice.id)
        IdempotencyPurge.enable(db.dsl)
        def deleted = IdempotencyPurge.run(db.dsl, 100)

        then: "alice's transfer snapshots, which have a backstop, are gone"
        deleted >= 2
        db.dsl.fetchValue("SELECT count(*) FROM idempotency_keys WHERE caller_id = ?::uuid", alice.id) == 0

        when: "after purge, K on B through this server"
        def after = review(reviewer, b.id, key)

        then: "still refused, B untouched: the review snapshot was kept unchanged"
        after.statusCode() == 422
        json(after).code == "IDEMPOTENCY_KEY_REUSED"
        stillHeld(b.id, sourceB, destination)
        keyRow(reviewer.id, key) == snapshot

        when: "an older writer claims K with the SQL it sends (as payments_app)"
        def legacy = DSL.using(db.jdbcUrl, DbRoles.APP, DbRoles.LOCAL_APP_PASSWORD)
        def claimed = legacy.execute(V7_CLAIM, reviewer.id, "transfer.review", key, new byte[32])

        then: "its claim inserts nothing, so it reads the kept snapshot, whose fingerprint (A's) refuses B"
        claimed == 0
        keyRow(reviewer.id, key) == snapshot
        stillHeld(b.id, sourceB, destination)

        when: "control: an independent key approves B"
        def other = review(reviewer, b.id, newKey())

        then:
        other.statusCode() == 200
        json(other).status == "POSTED"
        balance(sourceB) == 9_000

        cleanup:
        legacy?.close()
    }

    def "a REVIEW_REQUIRED attempt does not establish the destination: a later amount above X is held for NEW_DESTINATION"() {
        given:
        def source = funded(20_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def held = json(destTransfer(alice, newKey(), source, destination, 2_000, null))
        assert held.status == "REVIEW_REQUIRED"
        assert screening(held.id).reasons == "NEW_DESTINATION"

        when:
        def later = json(destTransfer(alice, newKey(), source, destination, 2_000, null))

        then:
        later.status == "REVIEW_REQUIRED"
        screening(later.id).reasons == "NEW_DESTINATION"
        screening(later.id).entry == false
        balance(source) == 20_000
    }

    def "a DECLINED transfer for insufficient funds does not establish the destination"() {
        given:
        def source = funded(100)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def declined = json(destTransfer(alice, newKey(), source, destination, 500, null))
        assert declined.status == "DECLINED"
        assert declined.declineReason == "INSUFFICIENT_FUNDS"
        db.inTransaction { tx -> new FundingService(new LedgerService()).fund(tx, operator.id, source, TransferAmount.of(20_000, EUR)) }

        when:
        def later = json(destTransfer(alice, newKey(), source, destination, 2_000, null))

        then:
        later.status == "REVIEW_REQUIRED"
        screening(later.id).reasons == "NEW_DESTINATION"
        screening(later.id).entry == false
        balance(source) == 20_100
    }

    def "an operator decline does not establish the destination"() {
        given:
        def source = funded(20_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def held = json(destTransfer(alice, newKey(), source, destination, 2_000, null))
        assert held.status == "REVIEW_REQUIRED"
        def declined = destApi.post("/v1/admin/reviews/$held.id", operator.bearer, newKey(), '{"decision":"DECLINE"}')
        assert declined.statusCode() == 200
        assert json(declined).status == "DECLINED"

        when:
        def later = json(destTransfer(alice, newKey(), source, destination, 2_000, null))

        then:
        later.status == "REVIEW_REQUIRED"
        screening(later.id).reasons == "NEW_DESTINATION"
        screening(later.id).entry == false
        balance(source) == 20_000
    }

    def "a REVERSED payment does not establish the destination: only a payment that is POSTED now does"() {
        given:
        def source = funded(20_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def posted = json(destTransfer(alice, newKey(), source, destination, 500, null))
        assert posted.status == "POSTED"
        def reversed = destApi.post("/v1/transfers/$posted.id/reversal", operator.bearer, newKey(), "")
        assert reversed.statusCode() == 201
        assert json(reversed).status == "REVERSED"

        when:
        def later = json(destTransfer(alice, newKey(), source, destination, 2_000, null))

        then:
        later.status == "REVIEW_REQUIRED"
        screening(later.id).reasons == "NEW_DESTINATION"
        screening(later.id).entry == false
        balance(source) == 20_000
    }

    def "after a POSTED payment to the same destination, a later amount above X does not trigger NEW_DESTINATION"() {
        given:
        def source = funded(20_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def posted = json(destTransfer(alice, newKey(), source, destination, 500, null))
        assert posted.status == "POSTED"

        when:
        def later = json(destTransfer(alice, newKey(), source, destination, 2_000, null))

        then:
        later.status == "POSTED"
        screening(later.id).outcome == "APPROVE"
        screening(later.id).reasons == ""
        screening(later.id).entry == true
        balance(source) == 17_500
        balance(destination) == 2_500
    }

    def "approve and decline store the operator, time, decision and note, including when approval ends DECLINED"() {
        given:
        def approveSource = funded(30_000)
        def declineSource = funded(20_000)
        def poorSource = funded(5_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def toApprove = json(transfer(alice, newKey(), approveSource, destination, 12_000, null))
        def toDecline = json(transfer(alice, newKey(), declineSource, destination, 12_000, null))
        def uncovered = json(transfer(alice, newKey(), poorSource, destination, 12_000, null))
        assert [toApprove.status, toDecline.status, uncovered.status] == ["REVIEW_REQUIRED", "REVIEW_REQUIRED", "REVIEW_REQUIRED"]

        when:
        def approved = api.post("/v1/admin/reviews/$toApprove.id", operator.bearer, newKey(),
                '{"decision":"APPROVE","note":"release"}')
        def declined = api.post("/v1/admin/reviews/$toDecline.id", operator.bearer, newKey(),
                '{"decision":"DECLINE"}')
        def refusedFunds = api.post("/v1/admin/reviews/$uncovered.id", operator.bearer, newKey(),
                '{"decision":"APPROVE","note":"still short"}')

        then:
        approved.statusCode() == 200
        json(approved).status == "POSTED"
        json(approved).reviewedBy == operator.id.toString()
        json(approved).reviewDecision == "APPROVE"
        json(approved).reviewNote == "release"
        json(approved).reviewedAt != null
        ContractSchemas.violations(json(approved), "Transfer") == []
        declined.statusCode() == 200
        json(declined).status == "DECLINED"
        json(declined).reviewDecision == "DECLINE"
        json(declined).reviewNote == null
        refusedFunds.statusCode() == 200
        json(refusedFunds).status == "DECLINED"
        json(refusedFunds).declineReason == "INSUFFICIENT_FUNDS"
        json(refusedFunds).reviewDecision == "APPROVE"
        json(refusedFunds).reviewNote == "still short"
        reviewRow(toApprove.id) == [operator.id.toString(), "APPROVE", "release"]
        reviewRow(toDecline.id)[0] == operator.id.toString()
        reviewRow(toDecline.id)[1] == "DECLINE"
        reviewRow(uncovered.id) == [operator.id.toString(), "APPROVE", "still short"]

        and: "the customer never sees the note; the operator still does after a later read"
        def asCustomer = json(api.get("/v1/transfers/$toApprove.id", alice.bearer))
        def asOperator = json(api.get("/v1/transfers/$toApprove.id", operator.bearer))
        !asCustomer.containsKey("reviewNote")
        !asCustomer.containsKey("reviewedBy")
        asOperator.reviewNote == "release"
        asOperator.reviewedBy == operator.id.toString()
        ContractSchemas.violations(asCustomer, "Transfer") == []
        ContractSchemas.violations(asOperator, "Transfer") == []
    }

    def "review metadata survives idempotency purge, and a refused review writes none"() {
        given:
        def source = funded(20_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def held = json(transfer(alice, newKey(), source, destination, 12_000, null))
        def posted = json(transfer(alice, newKey(), source, destination, 1_000, null))
        assert held.status == "REVIEW_REQUIRED"
        assert posted.status == "POSTED"
        def approved = api.post("/v1/admin/reviews/$held.id", operator.bearer, newKey(),
                '{"decision":"APPROVE","note":"keep"}')
        assert approved.statusCode() == 200

        when:
        db.dsl.execute("UPDATE idempotency_keys SET expires_at = now() - interval '1 second' WHERE caller_id = ?::uuid",
                operator.id)
        IdempotencyPurge.enable(db.dsl)
        IdempotencyPurge.run(db.dsl, 100)
        def refused = api.post("/v1/admin/reviews/$posted.id", operator.bearer, newKey(),
                '{"decision":"DECLINE","note":"too late"}')

        then:
        reviewRow(held.id) == [operator.id.toString(), "APPROVE", "keep"]
        refused.statusCode() == 409
        db.dsl.fetchValue("SELECT reviewed_by FROM payments WHERE id = ?::uuid", posted.id) == null
        db.dsl.fetchValue("SELECT review_note FROM payments WHERE id = ?::uuid", posted.id) == null
    }

    def "the database refuses to change a stored review: #change"() {
        given:
        def source = funded(20_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def held = json(transfer(alice, newKey(), source, destination, 12_000, null))
        assert api.post("/v1/admin/reviews/$held.id", operator.bearer, newKey(),
                '{"decision":"APPROVE","note":"first"}').statusCode() == 200
        def stored = reviewRow(held.id)

        when:
        db.dsl.execute("UPDATE payments SET $change WHERE id = ?::uuid".toString(), held.id)

        then:
        def refused = thrown(org.jooq.exception.DataAccessException)
        refused.message.contains("review metadata is written once")
        reviewRow(held.id) == stored

        where:
        change << ["review_note = 'second'", "review_decision = 'DECLINE'", "reviewed_at = now() + interval '1 day'",
                   "reviewed_by = NULL, reviewed_at = NULL, review_decision = NULL, review_note = NULL"]
    }

    def "a NUL in a review note is 400 VALIDATION_FAILED, writes nothing, and leaves the key free"() {
        given:
        def source = funded(20_000)
        def destination = LedgerFixtures.accountFor(db.dsl, alice.id)
        def held = json(transfer(alice, newKey(), source, destination, 12_000, null))
        assert held.status == "REVIEW_REQUIRED"
        def key = newKey()

        when:
        def rejected = api.post("/v1/admin/reviews/$held.id", operator.bearer, key,
                '{"decision":"APPROVE","note":"ok\\u0000no"}')

        then:
        rejected.statusCode() == 400
        json(rejected).code == "VALIDATION_FAILED"
        json(rejected).errors*.field == ["note"]
        db.dsl.fetchValue("SELECT status FROM payments WHERE id = ?::uuid", held.id) == "REVIEW_REQUIRED"
        screening(held.id).entry == false
        balance(source) == 20_000

        when: "the same key with a corrected note"
        def approved = api.post("/v1/admin/reviews/$held.id", operator.bearer, key,
                '{"decision":"APPROVE","note":"ok"}')

        then:
        approved.statusCode() == 200
        json(approved).status == "POSTED"
        balance(source) == 8_000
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
        postTransfer(api, caller, key, source, destination, amount, reference)
    }

    private HttpResponse destTransfer(TestCaller caller, String key, UUID source, UUID destination, long amount, String reference) {
        postTransfer(destApi, caller, key, source, destination, amount, reference)
    }

    private HttpResponse postTransfer(ApiClient client, TestCaller caller, String key, UUID source, UUID destination, long amount, String reference) {
        def fields = [sourceAccountId: source.toString(), destinationAccountId: destination.toString(), amountMinor: amount, currency: "EUR"]
        if (reference != null) {
            fields.reference = reference
        }
        client.post("/v1/transfers", caller.bearer, key, groovy.json.JsonOutput.toJson(fields))
    }

    private UUID funded(long amount) {
        def account = LedgerFixtures.accountFor(db.dsl, alice.id)
        db.inTransaction { tx -> new FundingService(new LedgerService()).fund(tx, operator.id, account, TransferAmount.of(amount, EUR)) }
        account
    }

    private HttpResponse review(TestCaller reviewer, Object transferId, String key) {
        api.post("/v1/admin/reviews/$transferId", reviewer.bearer, key, '{"decision":"APPROVE"}')
    }

    /** B still REVIEW_REQUIRED: no entry, only its review event, and balances as after A's approval. */
    private void stillHeld(String transferId, UUID source, UUID destination) {
        assert db.dsl.fetchValue("SELECT status FROM payments WHERE id = ?::uuid", transferId) == "REVIEW_REQUIRED"
        assert !screening(transferId).entry
        assert outboxTypes(transferId) == ["transfer.review"]
        assert balance(source) == 20_000
        assert balance(destination) == 11_000
    }

    private List keyRow(UUID caller, String key) {
        def row = db.dsl.fetchOne("""SELECT encode(request_hash, 'hex'), response_status, response_body, resource_id::text
                FROM idempotency_keys WHERE caller_id = ?::uuid AND operation = 'transfer.review' AND idempotency_key = ?""",
                caller, key)
        row == null ? null : row.intoList()
    }

    // The claim a V7 server (#15) sends for every POST, copied from PostgreSQL's statement log.
    private static final String V7_CLAIM = 'insert into "public"."idempotency_keys" ("caller_id", "operation", "idempotency_key", "request_hash") values (cast(? as uuid), ?, ?, ?) on conflict ("caller_id", "operation", "idempotency_key") do nothing'

    private List reviewRow(String transferId) {
        def row = db.dsl.fetchOne("""
                SELECT reviewed_by::text, review_decision, review_note, reviewed_at IS NOT NULL AS stamped
                FROM payments WHERE id = ?::uuid
                """, transferId)
        assert row.get(3, Boolean)
        [row.get(0, String), row.get(1, String), row.get(2, String)]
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
