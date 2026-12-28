package io.paymentslab.platform;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * The runtime database role. It is created outside Flyway (roles are cluster-wide) by Compose's
 * init script, by tests, and by jOOQ code generation. Migrations only grant to it.
 */
public final class DbRoles {

    public static final String APP = "payments_app";

    /** Local Compose and dev password. Production sets {@code DB_PASSWORD}. */
    public static final String LOCAL_APP_PASSWORD = "payments-app-local-only";

    private DbRoles() {}

    /**
     * {@code CREATE ROLE} cannot run inside a transaction, so this uses autocommit. The password
     * matches {@code docker/postgres-init/01-app-role.sql} and the code generator.
     */
    public static void createAppRoleIfMissing(Connection connection) throws SQLException {
        boolean originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(true);
        try {
            if (roleExists(connection)) {
                return;
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE ROLE " + APP + " LOGIN PASSWORD '" + LOCAL_APP_PASSWORD + "'");
            }
        } finally {
            connection.setAutoCommit(originalAutoCommit);
        }
    }

    private static boolean roleExists(Connection connection) throws SQLException {
        try (PreparedStatement exists = connection.prepareStatement("SELECT 1 FROM pg_roles WHERE rolname = ?")) {
            exists.setString(1, APP);
            try (ResultSet rows = exists.executeQuery()) {
                return rows.next();
            }
        }
    }
}
