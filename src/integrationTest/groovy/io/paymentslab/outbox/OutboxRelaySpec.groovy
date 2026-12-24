package io.paymentslab.outbox

import io.paymentslab.platform.FaultInjector
import io.paymentslab.support.LogCapture
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import java.time.Duration
import spock.lang.Specification

/**
 * Relay batching, backoff and the consumer inbox. Crash points are in {@link OutboxCrashSpec}.
 * Delivery is at-least-once; the effect happens once.
 */
class OutboxRelaySpec extends Specification {

    TestDatabase db = TestDatabases.create()
    InProcessOutboxQueue queue = new InProcessOutboxQueue()
    OutboxRelay relay = new OutboxRelay(db.dsl, queue, FaultInjector.NONE, OutboxBackoff.Jitter.NONE)
    OutboxConsumer consumer = new OutboxConsumer(db.dsl, queue, FaultInjector.NONE)

    def cleanup() {
        db.close()
    }

    def "a pending event is published once and applied once"() {
        given:
        def eventId = insertPending()

        when:
        def handled = relay.publishAvailable()
        def consumed = consumer.consumeOne(1_000)

        then:
        handled == 1
        consumed
        status(eventId) == "PUBLISHED"
        count("event_deliveries", eventId) == 1
        count("processed_events", eventId) == 1
        count("consumer_effects", eventId) == 1
        !consumer.consumeOne(50)
    }

    def "a second relay skips rows another transaction holds"() {
        given:
        def first = insertPending()
        def second = insertPending()
        def connection = db.dataSource.connection
        connection.autoCommit = false
        def locked = connection.createStatement().executeQuery(
                "SELECT id FROM outbox_events WHERE status = 'PENDING' ORDER BY id FOR UPDATE")
        while (locked.next()) { }
        locked.close()

        when:
        def whileHeld = relay.publishAvailable()
        connection.rollback()
        connection.close()
        def after = relay.publishAvailable()

        then:
        whileHeld == 0
        after == 2
        status(first) == "PUBLISHED"
        status(second) == "PUBLISHED"
    }

    def "a failed publish backs off, then goes DEAD, and both are observable"() {
        given:
        def eventId = insertPending()
        def failing = new OutboxRelay(db.dsl, { OutboxMessage message ->
            throw new IllegalStateException("broker down")
        }, FaultInjector.NONE, OutboxBackoff.Jitter.NONE)
        db.dsl.execute("UPDATE outbox_events SET created_at = clock_timestamp() - interval '3 seconds' WHERE event_id = ?::uuid", eventId)
        def logs = new LogCapture("io.paymentslab.outbox.OutboxRelay")

        when:
        failing.publishAvailable()

        then:
        def row = db.dsl.fetchOne("""
                SELECT attempts, status,
                       available_at > clock_timestamp() + interval '1.5 seconds' AS delayed,
                       available_at < clock_timestamp() + interval '2.5 seconds' AS bounded
                FROM outbox_events WHERE event_id = ?::uuid""", eventId)
        row.get("attempts") == 1
        row.get("status") == "PENDING"
        row.get("delayed") == true
        row.get("bounded") == true
        failing.snapshot().backlog() == 1
        failing.snapshot().oldestAgeMillis() >= 2_000
        failing.snapshot().dead() == 0
        logs.text().contains("backlog=1")

        when: "the row is not due yet"
        failing.publishAvailable()

        then:
        db.dsl.fetchValue("SELECT attempts FROM outbox_events WHERE event_id = ?::uuid", eventId) == 1

        when: "the eighth failure marks it DEAD"
        db.dsl.execute("""
                UPDATE outbox_events
                SET attempts = 7, available_at = clock_timestamp()
                WHERE event_id = ?::uuid""", eventId)
        failing.publishAvailable()

        then:
        status(eventId) == "DEAD"
        db.dsl.fetchValue("SELECT attempts FROM outbox_events WHERE event_id = ?::uuid", eventId) == 8
        failing.snapshot().backlog() == 0
        failing.snapshot().dead() == 1
        logs.text().contains("marked DEAD")

        cleanup:
        logs.close()
    }

    def "a full in-process queue leaves the remaining rows PENDING, without counting an attempt"() {
        given:
        def small = new InProcessOutboxQueue(2)
        def bounded = new OutboxRelay(db.dsl, small, FaultInjector.NONE, OutboxBackoff.Jitter.NONE)
        def events = (1..3).collect { insertPending() }

        when:
        def handled = bounded.publishAvailable()

        then: "two fit; the third waits in the outbox, untouched"
        handled == 2
        small.queued() == 2
        events.take(2).collect { status(it) } == ["PUBLISHED", "PUBLISHED"]
        status(events[2]) == "PENDING"
        db.dsl.fetchValue("SELECT attempts FROM outbox_events WHERE event_id = ?::uuid", events[2]) == 0
        db.dsl.fetchValue("SELECT last_error FROM outbox_events WHERE event_id = ?::uuid", events[2]) == null

        when: "the consumer takes one, and the next pass has room"
        small.ack(small.poll(1_000))
        bounded.publishAvailable()

        then:
        status(events[2]) == "PUBLISHED"
        small.queued() == 2
    }

    def "after repeated consumer failures the live worker holds no lease, and recovery applies the event once"() {
        given: "the first five delivery records fail, as a statement timeout would"
        db.dsl.execute("CREATE SEQUENCE delivery_failures")
        db.dsl.execute('''
                CREATE FUNCTION fail_first_deliveries() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  IF nextval('delivery_failures') <= 5 THEN
                    RAISE EXCEPTION 'simulated statement timeout' USING ERRCODE = 'query_canceled';
                  END IF;
                  RETURN NEW;
                END $$''')
        db.dsl.execute("""CREATE TRIGGER fail_first_deliveries BEFORE INSERT ON event_deliveries
                FOR EACH ROW EXECUTE FUNCTION fail_first_deliveries()""")
        def eventId = insertPending()

        when: "the server's worker runs (recovery on every pass, so each failure is redelivered from SQL)"
        def worker = new OutboxWorker(db.dsl, Duration.ofMillis(50), Duration.ZERO, { true }).start()
        for (int i = 0; i < 200 && count("consumer_effects", eventId) == 0; i++) {
            Thread.sleep(50)
        }
        for (int i = 0; i < 100 && (worker.leasesHeld() > 0 || worker.queued() > 0); i++) {
            Thread.sleep(50)
        }
        def leases = worker.leasesHeld()
        def queued = worker.queued()
        worker.close()

        then: "five failures happened, the effect exists once, and nothing is left in memory"
        (db.dsl.fetchValue("SELECT last_value FROM delivery_failures") as long) >= 6
        count("processed_events", eventId) == 1
        count("consumer_effects", eventId) == 1
        leases == 0
        queued == 0
    }

    private UUID insertPending() {
        def eventId = UUID.randomUUID()
        db.dsl.execute("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, event_type, payload)
                VALUES (?::uuid, 'transfer', ?::uuid, 'transfer.posted', '{}'::jsonb)""",
                eventId, UUID.randomUUID())
        eventId
    }

    private String status(UUID eventId) {
        db.dsl.fetchValue("SELECT status FROM outbox_events WHERE event_id = ?::uuid", eventId)
    }

    private long count(String table, UUID eventId) {
        db.dsl.fetchValue("SELECT count(*) FROM $table WHERE event_id = ?::uuid", eventId) as long
    }
}
