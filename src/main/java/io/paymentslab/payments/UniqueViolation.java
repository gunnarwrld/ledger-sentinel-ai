package io.paymentslab.payments;

import io.paymentslab.platform.TxRunner;
import java.sql.SQLException;

/** True when PostgreSQL rejected a write because of one named unique constraint (SQLSTATE 23505). */
public final class UniqueViolation {

    private UniqueViolation() {}

    public static boolean matches(Throwable failure, String constraint) {
        if (!"23505".equals(TxRunner.sqlState(failure))) {
            return false;
        }
        String quoted = "\"" + constraint + "\"";
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getMessage() != null && sql.getMessage().contains(quoted)) {
                return true;
            }
        }
        return failure.getMessage() != null && failure.getMessage().contains(quoted);
    }
}
