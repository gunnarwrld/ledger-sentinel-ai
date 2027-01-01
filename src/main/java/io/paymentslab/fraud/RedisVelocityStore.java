package io.paymentslab.fraud;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One Lua script, run atomically, for the attempt window and the 24 h amount sum. The window is
 * {@code (now − w, now]}: a score of {@code now − w} is removed, {@code now − w + 1ms} stays.
 * {@code ZADD NX} keeps a retried idempotency key at one count. The clock is injected.
 *
 * <p>Commands time out after 500 ms and fail while disconnected, so a Redis brownout cannot hold
 * the caller's database transaction open (threat T14).
 */
public final class RedisVelocityStore implements VelocityStore {

    private static final Logger log = LoggerFactory.getLogger(RedisVelocityStore.class);
    private static final Duration TIMEOUT = Duration.ofMillis(500);
    static final Duration INITIAL_RECONNECT_WAIT = Duration.ofMillis(200);
    static final Duration MAX_RECONNECT_WAIT = Duration.ofSeconds(2);

    /**
     * KEYS: attempt zset, amount hash, daily zset.
     * ARGV: now ms, attempt window ms, daily window ms, member, amount, attempt ttl ms, daily ttl ms.
     * Returns {attempt count, daily sum, 1 if this member was new}.
     */
    static final String SCRIPT = """
            local now = tonumber(ARGV[1])
            local attemptWindow = tonumber(ARGV[2])
            local dailyWindow = tonumber(ARGV[3])
            local member = ARGV[4]
            local amount = tonumber(ARGV[5])
            local attemptTtl = ARGV[6]
            local dailyTtl = ARGV[7]

            local function trim(zkey, hkey, width)
              local cutoff = now - width
              if hkey then
                local stale = redis.call('ZRANGEBYSCORE', zkey, '-inf', cutoff)
                for i = 1, #stale do
                  redis.call('HDEL', hkey, stale[i])
                end
              end
              redis.call('ZREMRANGEBYSCORE', zkey, '-inf', cutoff)
            end

            trim(KEYS[1], false, attemptWindow)
            local added = redis.call('ZADD', KEYS[1], 'NX', now, member)
            local count = redis.call('ZCARD', KEYS[1])
            redis.call('PEXPIRE', KEYS[1], attemptTtl)

            trim(KEYS[3], KEYS[2], dailyWindow)
            local sumAdded = redis.call('ZADD', KEYS[3], 'NX', now, member)
            if sumAdded == 1 then
              redis.call('HSET', KEYS[2], member, amount)
            end
            local members = redis.call('ZRANGE', KEYS[3], 0, -1)
            local sum = 0
            for i = 1, #members do
              local part = redis.call('HGET', KEYS[2], members[i])
              if part then
                sum = sum + tonumber(part)
              end
            end
            redis.call('PEXPIRE', KEYS[2], dailyTtl)
            redis.call('PEXPIRE', KEYS[3], dailyTtl)
            return {count, sum, added}
            """;

    private final RedisClient client;
    private final Clock clock;
    private volatile StatefulRedisConnection<String, String> connection;
    private volatile boolean closed;
    private volatile long nextConnectAtMillis;
    private long reconnectWaitMillis = INITIAL_RECONNECT_WAIT.toMillis(); // guarded by this
    private boolean connecting; // guarded by this

    public RedisVelocityStore(String redisUrl, Clock clock) {
        this.clock = clock;
        RedisURI uri = RedisURI.create(redisUrl);
        uri.setTimeout(TIMEOUT);
        this.client = RedisClient.create(uri);
        client.setOptions(ClientOptions.builder()
                .autoReconnect(true)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .socketOptions(SocketOptions.builder().connectTimeout(TIMEOUT).build())
                .timeoutOptions(TimeoutOptions.enabled(TIMEOUT))
                .build());
    }

    @Override
    public Optional<VelocitySnapshot> record(UUID sourceAccountId, UUID callerId, String idempotencyKey, long amountMinor) {
        long now = clock.instant().toEpochMilli();
        String member = AttemptMember.hash(callerId, idempotencyKey);
        try {
            @SuppressWarnings("unchecked")
            List<Object> result = (List<Object>) connection().sync().eval(
                    SCRIPT,
                    ScriptOutputType.MULTI,
                    new String[] {attemptsKey(sourceAccountId), amountsKey(sourceAccountId), dailyKey(sourceAccountId)},
                    Long.toString(now),
                    Long.toString(FraudLimits.ATTEMPT_WINDOW.toMillis()),
                    Long.toString(FraudLimits.DAILY_WINDOW.toMillis()),
                    member,
                    Long.toString(amountMinor),
                    Long.toString(FraudLimits.ATTEMPT_WINDOW.toMillis()),
                    Long.toString(FraudLimits.DAILY_WINDOW.toMillis()));
            int count = number(result.get(0)).intValue();
            long sum = number(result.get(1)).longValue();
            boolean added = number(result.get(2)).longValue() == 1L;
            return Optional.of(new VelocitySnapshot(count, sum, added));
        } catch (RuntimeException e) {
            // The message can echo the script arguments. Keep the key and the member out of the log.
            log.warn("velocity store unavailable ({})", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @Override
    public void close() {
        StatefulRedisConnection<String, String> toClose;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            toClose = connection;
            connection = null;
            notifyAll();
        }
        if (toClose != null) {
            toClose.close();
        }
        client.shutdown(0, 2, TimeUnit.SECONDS);
    }

    private StatefulRedisConnection<String, String> connection() {
        StatefulRedisConnection<String, String> current = this.connection;
        if (current != null && current.isOpen()) {
            return current;
        }
        synchronized (this) {
            while (true) {
                if (closed) {
                    throw new IllegalStateException("velocity store is closed");
                }
                current = this.connection;
                if (current != null && current.isOpen()) {
                    return current;
                }
                if (clock.instant().toEpochMilli() < nextConnectAtMillis) {
                    throw new IllegalStateException("velocity store reconnect cooling down");
                }
                if (!connecting) {
                    connecting = true;
                    break;
                }
                try {
                    wait(TIMEOUT.toMillis());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("velocity store connect interrupted");
                }
            }
        }
        try {
            // Connect outside the monitor so a timeout cannot pin every caller, or a database
            // connection those callers still hold (threat T14).
            StatefulRedisConnection<String, String> opened = client.connect();
            synchronized (this) {
                connecting = false;
                notifyAll();
                if (closed) {
                    opened.close();
                    throw new IllegalStateException("velocity store is closed");
                }
                connection = opened;
                nextConnectAtMillis = 0;
                reconnectWaitMillis = INITIAL_RECONNECT_WAIT.toMillis();
                return opened;
            }
        } catch (RuntimeException failed) {
            synchronized (this) {
                connecting = false;
                long wait = reconnectWaitMillis;
                nextConnectAtMillis = clock.instant().toEpochMilli() + wait;
                reconnectWaitMillis = Math.min(MAX_RECONNECT_WAIT.toMillis(), wait * 2);
                notifyAll();
            }
            throw failed;
        }
    }

    private static Number number(Object value) {
        if (value instanceof Number number) {
            return number;
        }
        return Long.parseLong(String.valueOf(value));
    }

    private static String attemptsKey(UUID source) {
        return "fraud:attempts:" + source;
    }

    private static String amountsKey(UUID source) {
        return "fraud:amounts:" + source;
    }

    private static String dailyKey(UUID source) {
        return "fraud:daily:" + source;
    }
}
