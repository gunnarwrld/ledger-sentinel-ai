package io.paymentslab.fraud

import spock.lang.Specification

/** Ruleset v1, with no I/O: thresholds, severity, and the Redis-down rule. */
class FraudRulesSpec extends Specification {

    FraudRules rules = new FraudRules(new FraudLimits(10_000L, 50_000L, 3, 10_000L, 2_000L))

    def "a transfer under every threshold is approved with no reasons"() {
        expect:
        rules.decide(facts(999, 3, true, 10_000, false)) == approved()
        rules.decide(facts(2_000, 1, true, 1, true)) == approved()
    }

    def "amount at the review threshold reviews, and the hard cap declines"() {
        expect:
        rules.decide(facts(10_000, 1, true, 1, false)).outcome() == Outcome.REVIEW
        rules.decide(facts(10_000, 1, true, 1, false)).reasons() == [ReasonCode.AMOUNT_THRESHOLD]

        and: "the cap is at least as severe as review, and both reasons are kept"
        def declined = rules.decide(facts(50_000, 1, true, 1, false))
        declined.outcome() == Outcome.DECLINE
        declined.reasons() == [ReasonCode.AMOUNT_THRESHOLD, ReasonCode.AMOUNT_LIMIT]
        declined.rulesetVersion() == FraudRules.VERSION
    }

    def "the attempt window fires only above N, and the daily sum only above the limit"() {
        expect:
        rules.decide(facts(1, 3, true, 10_000, false)) == approved()
        rules.decide(facts(1, 4, true, 1, false)).reasons() == [ReasonCode.VELOCITY_WINDOW]
        rules.decide(facts(1, 1, true, 10_001, false)).reasons() == [ReasonCode.DAILY_SUM]
    }

    def "the first payment to a destination reviews only when the amount is above X"() {
        expect:
        rules.decide(facts(2_000, 1, true, 1, true)) == approved()
        rules.decide(facts(2_001, 1, true, 1, true)).reasons() == [ReasonCode.NEW_DESTINATION]
        rules.decide(facts(2_001, 1, true, 1, false)) == approved()
    }

    def "a Redis outage reviews, ignores velocity numbers, and still lets a decline win"() {
        when:
        def reviewed = rules.decide(facts(1, 100, false, 99_999, false))

        then:
        reviewed.outcome() == Outcome.REVIEW
        reviewed.reasons() == [ReasonCode.VELOCITY_UNAVAILABLE]

        when:
        def declined = rules.decide(facts(50_000, 100, false, 99_999, true))

        then:
        declined.outcome() == Outcome.DECLINE
        declined.reasons() == [ReasonCode.AMOUNT_THRESHOLD, ReasonCode.NEW_DESTINATION, ReasonCode.AMOUNT_LIMIT, ReasonCode.VELOCITY_UNAVAILABLE]
    }

    private static Decision approved() {
        new Decision(FraudRules.VERSION, Outcome.APPROVE, [])
    }

    private static ScreeningFacts facts(long amount, int attempts, boolean velocity, long daily, boolean first) {
        new ScreeningFacts(amount, attempts, velocity, daily, first)
    }
}
