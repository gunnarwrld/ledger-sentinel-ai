package io.paymentslab.platform

import java.sql.SQLException
import java.util.concurrent.TimeUnit
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.jooq.tools.jdbc.MockConnection
import org.jooq.tools.jdbc.MockDataProvider
import org.jooq.tools.jdbc.MockResult
import spock.lang.Specification

/** What a scrape may cost and which labels a client can create (issue #22). */
class MetricsSpec extends Specification {

    int queries = 0
    boolean failing = false
    long now = 0
    Metrics metrics = new Metrics()

    def cleanup() {
        metrics.close()
    }

    def "one scrape reads the outbox with one query and the next ones reuse it for ten seconds"() {
        given:
        metrics.bindOutbox(outbox(PENDING: 3, DEAD: 1), { true }, { now })

        when:
        def first = metrics.scrape()
        now += TimeUnit.SECONDS.toNanos(9)
        metrics.scrape()

        then:
        queries == 1
        value(first, 'payments_outbox_events{status="PENDING"}') == 3
        value(first, 'payments_outbox_events{status="DEAD"}') == 1
        value(first, 'payments_outbox_events{status="PUBLISHED"}') == 0

        when:
        now += TimeUnit.SECONDS.toNanos(2)
        metrics.scrape()

        then:
        queries == 2
    }

    def "no outbox query runs while the runtime user is unverified"() {
        given:
        def verified = false
        metrics.bindOutbox(outbox(PENDING: 3), { verified }, { now })

        when:
        def closed = metrics.scrape()

        then:
        queries == 0
        value(closed, 'payments_outbox_events{status="PENDING"}').isNaN()

        when: "the gate opens"
        verified = true
        def open = metrics.scrape()

        then: "the next scrape reads, without waiting ten seconds"
        value(open, 'payments_outbox_events{status="PENDING"}') == 3
    }

    def "a failed outbox query leaves the scrape working and isn't repeated by every gauge"() {
        given:
        failing = true
        metrics.bindOutbox(outbox(PENDING: 3), { true }, { now })

        when:
        def scrape = metrics.scrape()

        then:
        queries == 1
        value(scrape, 'payments_outbox_events{status="PENDING"}').isNaN()
        scrape.contains("jvm_memory_used_bytes")
    }

    def "a method name the client made up shares one label"() {
        when:
        metrics.http("GET", "/metrics", 200, 1)
        metrics.http("MADEUP1", "unmatched", 404, 1)
        metrics.http("MADEUP2", "unmatched", 404, 1)
        def scrape = metrics.scrape()

        then:
        scrape.contains('method="GET"')
        scrape.contains('method="OTHER"')
        !scrape.contains("MADEUP")
    }

    def "the counters exist at zero before the first event, under labels that can really occur"() {
        when:
        def scrape = metrics.scrape()

        then:
        ["40P01", "40001", "55P03"].every { value(scrape, "payments_tx_retries_total{sqlstate=\"$it\"}") == 0 }
        ["fresh", "replayed", "conflict", "in_progress"].every { value(scrape, "payments_idempotency_total{outcome=\"$it\"}") == 0 }
        !scrape.contains('sqlstate="none"')
    }

    private outbox(Map<String, Long> counts) {
        def provider = { context ->
            queries++
            if (failing) {
                throw new SQLException("down")
            }
            def create = DSL.using(SQLDialect.POSTGRES)
            def status = DSL.field("status", SQLDataType.VARCHAR)
            def count = DSL.field("count", SQLDataType.BIGINT)
            def rows = create.newResult(status, count)
            counts.each { name, value -> rows.add(create.newRecord(status, count).values(name as String, value as Long)) }
            [new MockResult(rows.size(), rows)] as MockResult[]
        } as MockDataProvider
        DSL.using(new MockConnection(provider), SQLDialect.POSTGRES)
    }

    private static Double value(String scrape, String series) {
        def line = scrape.readLines().find { it.startsWith(series + " ") }
        assert line != null: "no $series in the scrape"
        line.substring(series.length() + 1).toDouble()
    }
}
