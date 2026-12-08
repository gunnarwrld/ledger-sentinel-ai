package io.paymentslab.outbox

import spock.lang.Specification

class OutboxBackoffSpec extends Specification {

    def "delay doubles each attempt and caps at five minutes"() {
        expect:
        OutboxBackoff.delayMillis(attempts, OutboxBackoff.Jitter.NONE) == millis

        where:
        attempts | millis
        1        | 2_000L
        2        | 4_000L
        3        | 8_000L
        8        | 256_000L
        9        | OutboxBackoff.CAP_MILLIS
        20       | OutboxBackoff.CAP_MILLIS
    }

    def "jitter stays inside twenty percent"() {
        given:
        def jitter = OutboxBackoff.randomJitter(new Random(4))

        expect:
        (1..50).every {
            def delay = OutboxBackoff.delayMillis(1, jitter)
            delay >= 1_600L && delay <= 2_400L
        }
    }

    def "zero attempts is rejected"() {
        when:
        OutboxBackoff.delayMillis(0, OutboxBackoff.Jitter.NONE)

        then:
        thrown(IllegalArgumentException)
    }
}
