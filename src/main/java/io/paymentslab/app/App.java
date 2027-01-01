package io.paymentslab.app;

import io.paymentslab.api.HttpApi;
import io.paymentslab.fraud.FraudScreen;
import io.paymentslab.fraud.RedisVelocityStore;
import io.paymentslab.outbox.OutboxWorker;
import io.paymentslab.platform.AppConfig;
import io.paymentslab.platform.Database;
import io.paymentslab.platform.FaultInjector;
import io.paymentslab.platform.HealthService;
import io.paymentslab.platform.Metrics;
import io.paymentslab.platform.RedisPinger;
import io.paymentslab.platform.RuntimeDbUserGate;
import java.time.Clock;
import java.util.List;

/** Wires the application together. Main and the integration specs both start it through here. */
public final class App implements AutoCloseable {

    private final Database database;
    private final RedisPinger redis;
    private final HttpApi api;
    private final OutboxWorker outbox;
    private final Metrics metrics;

    private App(Database database, RedisPinger redis, HttpApi api, OutboxWorker outbox, Metrics metrics) {
        this.database = database;
        this.redis = redis;
        this.api = api;
        this.outbox = outbox;
        this.metrics = metrics;
    }

    public static App start(AppConfig config) {
        return start(config, FaultInjector.NONE);
    }

    /** With fault injection, for specs that prove what survives a failure. */
    public static App start(AppConfig config, FaultInjector faults) {
        Metrics metrics = new Metrics();
        Database database = new Database(config, metrics.registry());
        RedisPinger redis = new RedisPinger(config.redisUrl());
        FraudScreen fraud = new FraudScreen(config.fraudLimits(), new RedisVelocityStore(config.redisUrl(), Clock.systemUTC()));
        HttpApi api = null;
        try {
            // A refused user fails startup. If PostgreSQL is down the check is retried, and no
            // request reaches the database until it passes (ADR 0011).
            RuntimeDbUserGate dbUser = RuntimeDbUserGate.forDatabase(database.dsl(), config.allowPrivilegedDbUser());
            dbUser.checkAtStartup();
            metrics.bindOutbox(database.dsl(), dbUser::isOpen);
            api = new HttpApi(config.httpBindAddress(), config.httpPort(),
                    new HealthService(database.dsl(), redis, dbUser), database.dsl(), faults, fraud, dbUser, metrics);
            api.start();
            // Delivers committed outbox events (ADR 0012). Started after the privilege check.
            OutboxWorker outbox = config.outboxRelayEnabled() ? new OutboxWorker(database.dsl(), dbUser::isOpen).start() : null;
            return new App(database, redis, api, outbox, metrics);
        } catch (RuntimeException e) {
            if (api != null) {
                api.stop();
            } else {
                fraud.close();
            }
            redis.close();
            database.close();
            metrics.close();
            throw e;
        }
    }

    public int port() {
        return api.port();
    }

    /** Registered routes, for specs that check every one (for example, that each /v1 route needs a key). */
    public List<String> routes() {
        return api.routes();
    }

    /** Stop taking requests first, then release the dependencies they use. */
    @Override
    public void close() {
        api.stop();
        if (outbox != null) {
            outbox.close();
        }
        redis.close();
        database.close();
        metrics.close();
    }
}
