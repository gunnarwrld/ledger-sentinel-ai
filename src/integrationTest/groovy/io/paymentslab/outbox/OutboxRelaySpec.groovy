package io.paymentslab.outbox

import io.paymentslab.platform.FaultInjector
import io.paymentslab.support.LogCapture
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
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
