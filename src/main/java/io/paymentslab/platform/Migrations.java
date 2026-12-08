package io.paymentslab.platform;

import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.output.MigrateResult;

/**
 * Applies db/migration/*.sql. Run as its own step ({@code migrate}), not on every server start.
 *
 * <p>Flyway holds one connection and asks for a second, so a pooled DataSource needs at least two.
 */
public final class Migrations {

    private static final String LOCATION = "classpath:db/migration";

    private Migrations() {}

    public static Flyway flyway(DataSource dataSource) {
        return configured(Flyway.configure().dataSource(dataSource)).load();
    }

    /** Lets Flyway open its own connections, so migrating never depends on DB_POOL_SIZE. */
    public static Flyway flyway(String url, String user, String password) {
        return configured(Flyway.configure().dataSource(url, user, password)).load();
    }

    /**
     * {@code ${appRole}} in V7. No earlier migration contains {@code ${}, so the placeholder
     * does not change V1–V6. The code generator sets the same placeholder on its own Flyway
     * configuration (it cannot call this class).
     */
    private static FluentConfiguration configured(FluentConfiguration configuration) {
        return configuration.locations(LOCATION).placeholders(Map.of("appRole", DbRoles.APP));
    }

    public static MigrateResult migrate(DataSource dataSource) {
        return flyway(dataSource).migrate();
    }
}
