package io.paymentslab.fraud;

/**
 * Why a rule fired. Stored and logged. Customers still see only the coarse {@code declineReason}.
 * Names match {@code payments_fraud_reasons_known}.
 */
public enum ReasonCode {
    /** Amount is at or above the review threshold. Outcome REVIEW. */
    AMOUNT_THRESHOLD,
    /** More than N attempts from this source in the sliding window. Outcome REVIEW. */
    VELOCITY_WINDOW,
    /** Sum of attempt amounts from this source in 24 h is above the limit. Outcome REVIEW. */
    DAILY_SUM,
    /** First payment from this source to this destination, for an amount above X. Outcome REVIEW. */
    NEW_DESTINATION,
    /** Amount is at or above the hard cap. Outcome DECLINE. */
    AMOUNT_LIMIT,
    /** Velocity could not be read. Outcome REVIEW (ADR 0011). */
    VELOCITY_UNAVAILABLE
}
