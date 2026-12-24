package io.paymentslab.outbox;

import java.util.Random;

/**
 * Retry delay for a failed publish: {@code min(2^attempts seconds, 5 minutes)} with ±20% jitter
 * (DESIGN §10). {@code attempts} is the count after the failure that is being scheduled, starting
 * at 1.
 */
public final class OutboxBackoff {

    public static final long CAP_MILLIS = 300_000L;

    /** Adds a value in {@code [-spreadMillis, +spreadMillis]} to the base delay. */
    @FunctionalInterface
    public interface Jitter {
        long delta(long spreadMillis);

        Jitter NONE = spread -> 0L;
    }

    private OutboxBackoff() {}

    public static Jitter randomJitter(Random random) {
        return spread -> spread == 0 ? 0L : random.nextLong(2 * spread + 1) - spread;
    }

    public static long delayMillis(int attempts, Jitter jitter) {
        if (attempts < 1) {
            throw new IllegalArgumentException("attempts must be at least 1");
        }
        long base = Math.min(1000L << Math.min(attempts, 18), CAP_MILLIS);
        long spread = base / 5;
        long delta = jitter.delta(spread);
        if (delta > spread || delta < -spread) {
            throw new IllegalArgumentException("jitter outside ±20%");
        }
        return base + delta;
    }
}
