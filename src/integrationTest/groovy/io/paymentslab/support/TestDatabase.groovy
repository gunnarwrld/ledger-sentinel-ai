package io.paymentslab.support

import com.zaxxer.hikari.HikariDataSource
import io.paymentslab.fraud.FraudLimits
import io.paymentslab.platform.AppConfig
import io.paymentslab.platform.DbRoles
import org.jooq.Configuration
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.TransactionalCallable
import org.jooq.impl.DSL

/** A database owned by one spec (or one feature). Closing it drops the database. */
final class TestDatabase implements AutoCloseable {

    /** For configs that never post a transfer (privilege-check specs): Redis is only read lazily. */
    private static final String UNUSED_REDIS = "redis://127.0.0.1:1"

    final String name
    final String jdbcUrl
    final HikariDataSource dataSource
    final DSLContext dsl
    private final String username
    private final String password

    TestDatabase(String name, String jdbcUrl, String username, String password) {
        this.name = name
        this.jdbcUrl = jdbcUrl
        this.username = username
        this.password = password
        this.dataSource = new HikariDataSource(
                jdbcUrl: jdbcUrl, username: username, password: password, poolName: name, maximumPoolSize: 10)
        this.dsl = DSL.using(dataSource, SQLDialect.POSTGRES)
    }

    /** Runs the closure in one transaction and returns its result; an exception rolls back. */
    def <T> T inTransaction(Closure<T> work) {
        dsl.transactionResult({ Configuration configuration -> work(DSL.using(configuration)) } as TransactionalCallable<T>)
    }

    /** Config for starting the whole app (same wiring as Main) on this database, shared Redis, and an ephemeral port. */
    AppConfig appConfig(int poolSize = 4) {
        appConfig(poolSize, TestDatabases.redisUrl(), FraudLimits.defaults())
    }

    /** Same database, with an explicit Redis and fraud thresholds (outage and rule specs). */
    AppConfig appConfig(int poolSize, String redisUrl, FraudLimits limits) {
        new AppConfig("127.0.0.1", 0, jdbcUrl, DbRoles.APP, DbRoles.LOCAL_APP_PASSWORD, poolSize, redisUrl,
                username, password, false, false, limits)
    }

    /** The container superuser, which owns the tables. Used to prove serve rejects that user. */
    AppConfig ownerAppConfig(boolean allowPrivileged = false) {
        new AppConfig("127.0.0.1", 0, jdbcUrl, username, password, 4, UNUSED_REDIS,
                username, password, allowPrivileged)
    }

    /** Like {@link #appConfig}, with the outbox worker that {@code serve} runs by default (ADR 0012). */
    AppConfig appConfigWithOutbox() {
        new AppConfig("127.0.0.1", 0, jdbcUrl, DbRoles.APP, DbRoles.LOCAL_APP_PASSWORD, 4, TestDatabases.redisUrl(),
                username, password, false, true)
    }

    /** {@link #appConfig} and {@link #ownerAppConfig} through another JDBC URL (for example a {@link TcpRelay}). */
    AppConfig appConfigVia(String url) {
        new AppConfig("127.0.0.1", 0, url, DbRoles.APP, DbRoles.LOCAL_APP_PASSWORD, 4, UNUSED_REDIS,
                username, password, false)
    }

    AppConfig ownerAppConfigVia(String url) {
        new AppConfig("127.0.0.1", 0, url, username, password, 4, UNUSED_REDIS, username, password, false)
    }

    @Override
    void close() {
        dataSource.close()
        TestDatabases.drop(name)
    }
}
