package io.paymentslab.fraud;

import java.time.Duration;

/**
 * Thresholds for ruleset {@code v1}. Defaults sit above any legal transfer amount and far above
 * the attempt rates the existing suite produces, so screening approves unless a deployment lowers
 * them. Windows are fixed: 60 s for attempts, 24 h for the amount sum (DESIGN §10).
 */
public record FraudLimits(
        long reviewAmountMinor,
        long declineAmountMinor,
        int maxAttemptsInWindow,
        long dailySumLimitMinor,
        long newDestinationAmountMinor) {

    public static final Duration ATTEMPT_WINDOW = Duration.ofSeconds(60);
    public static final Duration DAILY_WINDOW = Duration.ofHours(24);

    /** Dormant thresholds: no legal transfer amount or suite-sized burst trips a rule. */
    public static FraudLimits defaults() {
        return new FraudLimits(100_000_001L, 100_000_001L, 10_000, 1_000_000_000_000L, 100_000_001L);
    }

    public FraudLimits {
        if (reviewAmountMinor < 1 || declineAmountMinor < 1 || dailySumLimitMinor < 1 || newDestinationAmountMinor < 1) {
            throw new IllegalArgumentException("fraud thresholds must be positive");
        }
        if (maxAttemptsInWindow < 1) {
            throw new IllegalArgumentException("fraud attempt limit must be positive");
        }
    }
}
