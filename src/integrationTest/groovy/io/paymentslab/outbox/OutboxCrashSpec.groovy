package io.paymentslab.outbox

import io.paymentslab.ledger.EntryKind
import io.paymentslab.ledger.FundingService
import io.paymentslab.ledger.InvariantChecker
import io.paymentslab.ledger.JournalEntryRequest
import io.paymentslab.ledger.LedgerService
import io.paymentslab.ledger.Posting
import io.paymentslab.money.Money
import io.paymentslab.money.TransferAmount
import io.paymentslab.platform.FaultInjector
import io.paymentslab.support.ArmedFaults
import io.paymentslab.support.LedgerFixtures
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import java.time.Duration
import spock.lang.Specification

/**
 * Crash points C1–C6 (DESIGN §10). In-process faults prove the branches. The kill script proves
 * the same points under SIGKILL, because an injected exception still runs {@code finally} and
 * returns the connection. Afterwards every committed payment has at least one delivery and exactly
 * one consumer effect. That is at-least-once delivery, not exactly-once.
 */
class OutboxCrashSpec extends Specification {

    static final Currency EUR = Currency.getInstance("EUR")

    TestDatabase db = TestDatabases.create()
    InvariantChecker invariants = new InvariantChecker()

    def cleanup() {
        db.close()
    }

    def "C3: a fault before publish leaves the event pending, and a later pass delivers it once"() {
        given:
        def eventId = pendingEvent()
        def faults = new ArmedFaults()
        faults.arm(OutboxRelay.BEFORE_PUBLISH)
        def queue = new InProcessOutboxQueue()
        def relay = new OutboxRelay(db.dsl, queue, faults, OutboxBackoff.Jitter.NONE)

        when:
        relay.publishAvailable()

        then:
        faults.fired == [OutboxRelay.BEFORE_PUBLISH]
        status(eventId) == "PENDING"
        queue.inFlight() == 0
        count("event_deliveries", eventId) == 0

        when:
        recover(queue)

        then:
        status(eventId) == "PUBLISHED"
        count("event_deliveries", eventId) == 1
        count("consumer_effects", eventId) == 1
    }

    def "C4: a fault after publish republishes, and the consumer applies the event once"() {
        given:
        def eventId = pendingEvent()
        def faults = new ArmedFaults()
        faults.arm(OutboxRelay.AFTER_PUBLISH)
        def queue = new InProcessOutboxQueue()
        def relay = new OutboxRelay(db.dsl, queue, faults, OutboxBackoff.Jitter.NONE)
        def consumer = new OutboxConsumer(db.dsl, queue, FaultInjector.NONE)

        when: "the transport already has the message, the row is still pending"
        relay.publishAvailable()
        consumer.consumeOne(1_000)

        then:
        status(eventId) == "PENDING"
        count("event_deliveries", eventId) == 1
        count("consumer_effects", eventId) == 1

        when: "the relay publishes the same row again"
        relay.publishAvailable()
        consumer.consumeOne(1_000)

        then:
        status(eventId) == "PUBLISHED"
        count("event_deliveries", eventId) == 2
        count("processed_events", eventId) == 1
        count("consumer_effects", eventId) == 1
    }

    def "C5: a fault after the effect commits and before ack redelivers without a second effect"() {
        given:
        def eventId = pendingEvent()
        def queue = new InProcessOutboxQueue()
        new OutboxRelay(db.dsl, queue, FaultInjector.NONE, OutboxBackoff.Jitter.NONE).publishAvailable()
        def faults = new ArmedFaults()
        faults.arm(OutboxConsumer.BEFORE_ACK)
        def consumer = new OutboxConsumer(db.dsl, queue, faults)

        when:
        consumer.consumeOne(1_000)

        then:
        thrown(ArmedFaults.InjectedFault)
        status(eventId) == "PUBLISHED"
        count("consumer_effects", eventId) == 1
        queue.inFlight() == 1

        when:
        queue.requeueInFlight()
        new OutboxConsumer(db.dsl, queue, FaultInjector.NONE).consumeOne(1_000)

        then:
        count("event_deliveries", eventId) == 2
        count("processed_events", eventId) == 1
        count("consumer_effects", eventId) == 1
        queue.inFlight() == 0
    }

    def "kill -9 at #point: #expectation"() {
        given:
        def eventId = point in ["C3", "C4", "C5", "C6"] ? seedPostedTransfer() : UUID.randomUUID()
        def aggregateId = point in ["C3", "C4", "C5", "C6"] ? paymentFor(eventId) : UUID.randomUUID()

        when:
        def output = kill(point, eventId, aggregateId)

        then:
        output.contains("killed $point")
        survived(eventId) == committed
        if (point == "C1") {
            assert count("event_deliveries", eventId) == 0
        }

        when: "the process is gone; recover unconsumed events, publish whatever is pending and consume it"
        if (committed) {
            recover(new InProcessOutboxQueue())
        }

        then:
        if (committed) {
            assert status(eventId) == "PUBLISHED"
            assert count("event_deliveries", eventId) >= 1
            assert count("consumer_effects", eventId) == 1
            assert paymentsCovered()
        }
        invariants.check(db.dsl) == []

        where:
        point | committed | expectation
        "C1"  | false     | "nothing was committed"
        "C2"  | true      | "the committed row is still there for the retry"
        "C3"  | true      | "the pending event is published after restart"
        "C4"  | true      | "republish dedupes to one effect"
        "C5"  | true      | "the effect survived and a redelivery does not repeat it"
        "C6"  | true      | "a message marked PUBLISHED but never polled is redelivered once"
    }

    def "kill -9 at C6, then a restarted OutboxWorker delivers the lost message once"() {
        given:
        def eventId = seedPostedTransfer()
        def output = kill("C6", eventId, paymentFor(eventId))
        assert output.contains("killed C6")
        assert status(eventId) == "PUBLISHED"
        assert count("event_deliveries", eventId) == 0

        when: "the server's worker starts again (no grace period, so recovery runs at once)"
        def worker = new OutboxWorker(db.dsl, Duration.ofMillis(100), Duration.ZERO, { true }).start()
        for (int i = 0; i < 100 && count("consumer_effects", eventId) == 0; i++) {
            Thread.sleep(100)
        }
        worker.close()

        then:
        status(eventId) == "PUBLISHED"
        count("event_deliveries", eventId) >= 1
        count("processed_events", eventId) == 1
        count("consumer_effects", eventId) == 1
        paymentsCovered()
        invariants.check(db.dsl) == []
    }

    /** Posted payment plus its outbox event. Returns the event id; the payment id is the aggregate. */
    private UUID seedPostedTransfer() {
        def alice = LedgerFixtures.customerAccount(db.dsl)
        def bob = LedgerFixtures.customerAccount(db.dsl)
        def ledger = new LedgerService()
        def actor = LedgerFixtures.caller(db.dsl)
        db.inTransaction { tx -> new FundingService(ledger).fund(tx, actor, alice, TransferAmount.of(50_00, EUR)) }
        def entry = db.inTransaction { tx ->
            ledger.post(tx, new JournalEntryRequest(EntryKind.TRANSFER, EUR, null, [
                    new Posting(alice, Money.of(-20_00, EUR)),
                    new Posting(bob, Money.of(20_00, EUR))], actor))
        }.entryId()
        def owner = db.dsl.fetchValue("SELECT owner_id FROM accounts WHERE id = ?::uuid", alice)
        def paymentId = UUID.randomUUID()
        def eventId = UUID.randomUUID()
        db.dsl.execute("""INSERT INTO payments (id, caller_id, idempotency_key, source_account_id, dest_account_id,
                currency, amount_minor, status, journal_entry_id, fraud_ruleset, fraud_outcome, fraud_reasons)
                VALUES (?::uuid, ?::uuid, ?, ?::uuid, ?::uuid, 'EUR', 2000, 'POSTED', ?::uuid, 'v1', 'APPROVE', '{}')""",
                paymentId, owner, "idem-$paymentId".toString(), alice, bob, entry)
        db.dsl.execute("""INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, event_type, payload)
                VALUES (?::uuid, 'transfer', ?::uuid, 'transfer.posted', '{}'::jsonb)""",
                eventId, paymentId)
        eventId
    }

    private UUID paymentFor(UUID eventId) {
        db.dsl.fetchValue("SELECT aggregate_id FROM outbox_events WHERE event_id = ?::uuid", eventId) as UUID
    }

    private void recover(InProcessOutboxQueue queue) {
        def relay = new OutboxRelay(db.dsl, queue, FaultInjector.NONE, OutboxBackoff.Jitter.NONE)
        def consumer = new OutboxConsumer(db.dsl, queue, FaultInjector.NONE)
        relay.recoverUnconsumed(Duration.ZERO)
        relay.publishAvailable()
        while (consumer.consumeOne(200)) { }
    }

    private boolean paymentsCovered() {
        db.dsl.fetch("""
                SELECT p.id
                FROM payments p
                WHERE p.status IN ('POSTED', 'REVERSED')
                  AND (
                    (SELECT count(*) FROM event_deliveries d
                       JOIN outbox_events e ON e.event_id = d.event_id
                      WHERE e.aggregate_id = p.id) < 1
                    OR (SELECT count(*) FROM consumer_effects c
                          JOIN outbox_events e ON e.event_id = c.event_id
                         WHERE e.aggregate_id = p.id) <> 1)
                """).isEmpty()
    }

    private String kill(String point, UUID eventId, UUID aggregateId) {
        def env = new LinkedHashMap<>(System.getenv())
        env.CRASH_POINT = point
        env.CRASH_EVENT_ID = eventId.toString()
        env.CRASH_AGGREGATE_ID = aggregateId.toString()
        env.DB_URL = db.jdbcUrl
        env.DB_USER = db.username
        env.DB_PASSWORD = db.password
        env.CLASSPATH = System.getProperty("java.class.path")
        env.JAVA_HOME = System.getProperty("java.home")
        def proc = ["bash", "scripts/outbox-crash.sh"].execute(
                env.collect { key, value -> "$key=$value" } as String[], new File("."))
        def stdout = new StringBuffer()
        def stderr = new StringBuffer()
        proc.waitForProcessOutput(stdout, stderr)
        def output = stdout.toString() + stderr.toString()
        assert proc.exitValue() == 0: output
        output
    }

    private UUID pendingEvent() {
        def eventId = UUID.randomUUID()
        db.dsl.execute("""INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, event_type, payload)
                VALUES (?::uuid, 'transfer', ?::uuid, 'transfer.posted', '{}'::jsonb)""",
                eventId, UUID.randomUUID())
        eventId
    }

    private boolean survived(UUID eventId) {
        (db.dsl.fetchValue("SELECT count(*) FROM outbox_events WHERE event_id = ?::uuid", eventId) as long) == 1L
    }

    private String status(UUID eventId) {
        db.dsl.fetchValue("SELECT status FROM outbox_events WHERE event_id = ?::uuid", eventId)
    }

    private long count(String table, UUID eventId) {
        db.dsl.fetchValue("SELECT count(*) FROM $table WHERE event_id = ?::uuid", eventId) as long
    }
}
