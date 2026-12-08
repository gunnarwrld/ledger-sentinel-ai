package io.paymentslab.codegen;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.jooq.codegen.GenerationTool;
import org.jooq.meta.jaxb.Configuration;
import org.jooq.meta.jaxb.Database;
import org.jooq.meta.jaxb.Generate;
import org.jooq.meta.jaxb.Generator;
import org.jooq.meta.jaxb.Jdbc;
import org.jooq.meta.jaxb.Target;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Generates jOOQ classes from the real schema: start a throwaway PostgreSQL container,
 * apply the Flyway migrations, then read the resulting catalog. See docs/adr/0002.
 *
 * <p>Arguments: migrations directory, output directory, PostgreSQL image.
 */
public final class JooqCodegen {

    private JooqCodegen() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("usage: JooqCodegen <migrationsDir> <outputDir> <postgresImage>");
        }
        Path migrations = Path.of(args[0]);
        Path outputDir = Path.of(args[1]);
        DockerImageName image = DockerImageName.parse(args[2]);

        try (PostgreSQLContainer postgres = new PostgreSQLContainer(image)) {
            postgres.start();
            // V7 grants to this role. Keep the name and password in sync with DbRoles and
            // docker/postgres-init/01-app-role.sql. CREATE ROLE cannot run inside a transaction.
            createAppRole(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());

            Flyway.configure()
                    .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                    .locations("filesystem:" + migrations.toAbsolutePath())
                    .placeholders(Map.of("appRole", "payments_app"))
                    .load()
                    .migrate();

            GenerationTool.generate(new Configuration()
                    .withJdbc(new Jdbc()
                            .withDriver("org.postgresql.Driver")
                            .withUrl(postgres.getJdbcUrl())
                            .withUser(postgres.getUsername())
                            .withPassword(postgres.getPassword()))
                    .withGenerator(new Generator()
                            .withDatabase(new Database()
                                    .withName("org.jooq.meta.postgres.PostgresDatabase")
                                    .withInputSchema("public")
                                    .withExcludes("flyway_schema_history")
                                    // The plpgsql guard functions are database-side only; Java never calls them.
                                    .withIncludeRoutines(false))
                            .withGenerate(new Generate()
                                    .withRecords(true)
                                    .withPojos(false)
                                    .withJavaTimeTypes(true))
                            .withTarget(new Target()
                                    .withPackageName("io.paymentslab.db")
                                    .withDirectory(outputDir.toAbsolutePath().toString()))));
        }
    }

    private static void createAppRole(String url, String user, String password) throws Exception {
        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            connection.setAutoCommit(true);
            try (PreparedStatement exists = connection.prepareStatement(
                    "SELECT 1 FROM pg_roles WHERE rolname = ?")) {
                exists.setString(1, "payments_app");
                try (ResultSet rows = exists.executeQuery()) {
                    if (rows.next()) {
                        return;
                    }
                }
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE ROLE payments_app LOGIN PASSWORD 'payments-app-local-only'");
            }
        }
    }
}
