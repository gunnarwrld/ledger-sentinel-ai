package io.paymentslab.fraud;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Pure ruleset {@code v1}. Every rule that matches contributes its reason. The most severe outcome
 * wins: DECLINE, then REVIEW, then APPROVE.
 */
public final class FraudRules {

    public static final String VERSION = "v1";

    private final FraudLimits limits;

    public FraudRules(FraudLimits limits) {
        this.limits = limits;
    }

    public Decision decide(ScreeningFacts facts) {
        Set<ReasonCode> fired = EnumSet.noneOf(ReasonCode.class);
        if (facts.amountMinor() >= limits.declineAmountMinor()) {
            fired.add(ReasonCode.AMOUNT_LIMIT);
        }
        if (facts.amountMinor() >= limits.reviewAmountMinor()) {
            fired.add(ReasonCode.AMOUNT_THRESHOLD);
        }
        if (!facts.velocityAvailable()) {
            fired.add(ReasonCode.VELOCITY_UNAVAILABLE);
        } else {
            if (facts.attemptsInWindow() > limits.maxAttemptsInWindow()) {
                fired.add(ReasonCode.VELOCITY_WINDOW);
            }
            if (facts.dailySumMinor() > limits.dailySumLimitMinor()) {
                fired.add(ReasonCode.DAILY_SUM);
            }
        }
        if (facts.firstPaymentToDestination() && facts.amountMinor() > limits.newDestinationAmountMinor()) {
            fired.add(ReasonCode.NEW_DESTINATION);
        }

        Outcome outcome = Outcome.APPROVE;
        List<ReasonCode> reasons = new ArrayList<>();
        for (ReasonCode code : ReasonCode.values()) {
            if (!fired.contains(code)) {
                continue;
            }
            reasons.add(code);
            Outcome ruleOutcome = code == ReasonCode.AMOUNT_LIMIT ? Outcome.DECLINE : Outcome.REVIEW;
            if (ruleOutcome.atLeastAsSevereAs(outcome)) {
                outcome = ruleOutcome;
            }
        }
        return new Decision(VERSION, outcome, reasons);
    }
}
