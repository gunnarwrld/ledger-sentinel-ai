package io.paymentslab.fraud;

/** Counts after this attempt was applied. {@code newlyCounted} is false when the same caller and key was already in the window. */
public record VelocitySnapshot(int attemptsInWindow, long dailySumMinor, boolean newlyCounted) {}
