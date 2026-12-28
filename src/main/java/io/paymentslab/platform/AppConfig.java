package io.paymentslab.platform;

import io.paymentslab.fraud.FraudLimits;
import java.util.Map;

/**
 * Runtime configuration, read from environment variables. Blank values count as unset. The
 * defaults match docker-compose.yml and are for local development only: loopback-only HTTP,
 * synthetic data, a local-only password. Containers set {@code HTTP_BIND_ADDRESS=0.0.0.0}.
 */
public record AppConfig(
        String httpBindAddress,
        int httpPort,
        String dbUrl,
        String dbUser,
        String dbPassword,
        int dbPoolSize,
        String redisUrl,
        String dbMigrationUser,
        String dbMigrationPassword,
        boolean allowPrivilegedDbUser,
        boolean outboxRelayEnabled,
        FraudLimits fraudLimits) {

    /** Without the outbox worker and with the default fraud thresholds (specs that inspect PENDING rows, tools). */
    public AppConfig(String httpBindAddress, int httpPort, String dbUrl, String dbUser, String dbPassword,
                     int dbPoolSize, String redisUrl, String dbMigrationUser, String dbMigrationPassword,
                     boolean allowPrivilegedDbUser) {
        this(httpBindAddress, httpPort, dbUrl, dbUser, dbPassword, dbPoolSize, redisUrl, dbMigrationUser,
                dbMigrationPassword, allowPrivilegedDbUser, false);
    }

    /** With the default fraud thresholds. */
    public AppConfig(String httpBindAddress, int httpPort, String dbUrl, String dbUser, String dbPassword,
                     int dbPoolSize, String redisUrl, String dbMigrationUser, String dbMigrationPassword,
                     boolean allowPrivilegedDbUser, boolean outboxRelayEnabled) {
        this(httpBindAddress, httpPort, dbUrl, dbUser, dbPassword, dbPoolSize, redisUrl, dbMigrationUser,
                dbMigrationPassword, allowPrivilegedDbUser, outboxRelayEnabled, FraudLimits.defaults());
    }

    public static AppConfig fromEnv(Map<String, String> env) {
        String dbUser = stringVar(env, "DB_USER", DbRoles.APP);
        String dbPassword = stringVar(env, "DB_PASSWORD", DbRoles.LOCAL_APP_PASSWORD);
        return new AppConfig(
                stringVar(env, "HTTP_BIND_ADDRESS", "127.0.0.1"),
                // 0 asks the OS for a free port (used by tests).
                intVar(env, "HTTP_PORT", 8080, 0, 65_535),
                stringVar(env, "DB_URL", "jdbc:postgresql://localhost:55432/payments"),
                dbUser,
                dbPassword,
                // PostgreSQL's default max_connections is 100; a bigger pool is almost always a mistake.
                intVar(env, "DB_POOL_SIZE", 10, 1, 100),
                stringVar(env, "REDIS_URL", "redis://localhost:56379"),
                // migrate and create-caller. Falls back to the runtime user when unset.
                stringVar(env, "DB_MIGRATION_USER", dbUser),
                stringVar(env, "DB_MIGRATION_PASSWORD", dbPassword),
                booleanVar(env, "ALLOW_PRIVILEGED_DB_USER"),
                // serve delivers outbox events (ADR 0012) unless this is exactly "false".
                !"false".equalsIgnoreCase(stringVar(env, "OUTBOX_RELAY_ENABLED", "true")),
                fraudLimits(env));
    }

    private static FraudLimits fraudLimits(Map<String, String> env) {
        FraudLimits defaults = FraudLimits.defaults();
        return new FraudLimits(
                longVar(env, "FRAUD_REVIEW_AMOUNT_MINOR", defaults.reviewAmountMinor(), 1, 100_000_001L),
                longVar(env, "FRAUD_DECLINE_AMOUNT_MINOR", defaults.declineAmountMinor(), 1, 100_000_001L),
                (int) longVar(env, "FRAUD_MAX_ATTEMPTS", defaults.maxAttemptsInWindow(), 1, 1_000_000L),
                longVar(env, "FRAUD_DAILY_SUM_MINOR", defaults.dailySumLimitMinor(), 1, 1_000_000_000_000L),
                longVar(env, "FRAUD_NEW_DESTINATION_MINOR", defaults.newDestinationAmountMinor(), 1, 100_000_001L));
    }

    private static String stringVar(Map<String, String> env, String name, String defaultValue) {
        String value = env.get(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }

    private static boolean booleanVar(Map<String, String> env, String name) {
        return "true".equalsIgnoreCase(stringVar(env, name, "false"));
    }

    private static int intVar(Map<String, String> env, String name, int defaultValue, int min, int max) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer");
        }
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
        }
        return parsed;
    }

    private static long longVar(Map<String, String> env, String name, long defaultValue, long min, long max) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        long parsed;
        try {
            parsed = Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer");
        }
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
        }
        return parsed;
    }

    /** Records print every component by default; never let a password reach a log line. */
    @Override
    public String toString() {
        return "AppConfig[httpBindAddress=%s, httpPort=%d, dbUrl=%s, dbUser=%s, dbPassword=***, dbPoolSize=%d, redisUrl=%s, dbMigrationUser=%s, dbMigrationPassword=***, allowPrivilegedDbUser=%s, outboxRelayEnabled=%s, fraudRuleset=v1]"
                .formatted(httpBindAddress, httpPort, dbUrl, dbUser, dbPoolSize, redisUrl, dbMigrationUser, allowPrivilegedDbUser,
                        outboxRelayEnabled);
    }
}
