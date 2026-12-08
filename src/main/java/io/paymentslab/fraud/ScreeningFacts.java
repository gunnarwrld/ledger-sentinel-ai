package io.paymentslab.fraud;

/**
 * Everything the rules look at. Velocity numbers are meaningful only when {@code velocityAvailable}
 * is true; otherwise the outage rule fires and the numbers are ignored.
 */
public record ScreeningFacts(
        long amountMinor,
        int attemptsInWindow,
        boolean velocityAvailable,
        long dailySumMinor,
        boolean firstPaymentToDestination) {}
