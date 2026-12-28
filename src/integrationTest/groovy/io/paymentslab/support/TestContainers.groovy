package io.paymentslab.support

import io.paymentslab.fraud.FraudLimits
import io.paymentslab.platform.AppConfig
import io.paymentslab.platform.DbRoles
import java.sql.DriverManager
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/** Container factories. Image tags come from gradle.properties via system properties. */
final class TestContainers {

    static final int REDIS_PORT = 6379

    private TestContainers() {}

    static PostgreSQLContainer postgres() {
        new PostgreSQLContainer(DockerImageName.parse(System.getProperty("postgres.image")))
    }

    static GenericContainer redis() {
        new GenericContainer(DockerImageName.parse(System.getProperty("redis.image")))
                .withExposedPorts(REDIS_PORT)
    }

    /** App config pointing at the given containers, on an ephemeral HTTP port, as the runtime role. */
    static AppConfig appConfig(PostgreSQLContainer postgres, GenericContainer redis) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).withCloseable {
            DbRoles.createAppRoleIfMissing(it)
        }
        new AppConfig(
                "127.0.0.1",
                0,
                postgres.jdbcUrl,
                DbRoles.APP,
                DbRoles.LOCAL_APP_PASSWORD,
                4,
                "redis://${redis.host}:${redis.getMappedPort(REDIS_PORT)}".toString(),
                postgres.username,
                postgres.password,
                false,
                false,
                FraudLimits.defaults())
    }
}
