package io.paymentslab.fraud

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import spock.lang.Specification

/** Connect cooldown and fail-fast, driven by an injected clock. No Redis process is required. */
class RedisVelocityStoreSpec extends Specification {

    MutableClock clock = new MutableClock(Instant.ofEpochMilli(1_700_000_000_000L))
    Blackhole redis
    RedisVelocityStore store

    def setup() {
        redis = new Blackhole()
        store = new RedisVelocityStore(redis.url(), clock)
    }

    def cleanup() {
        store?.close()
        redis?.close()
    }

    def "ten concurrent record calls against a blackhole finish in about one connect timeout"() {
        given:
        int n = 10
        def start = new CountDownLatch(1)
        def done = new CountDownLatch(n)
        def empty = []

        when:
        long began = System.nanoTime()
        n.times {
            Thread.start {
                start.await()
                try {
                    // Outside the lock below, or the calls would run one after the other.
                    boolean nothing = store.record(UUID.randomUUID(), UUID.randomUUID(), "k", 1).empty
                    synchronized (empty) {
                        empty << nothing
                    }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        def finished = done.await(8, TimeUnit.SECONDS)
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)

        then:
        finished
        empty.size() == n
        empty.every { it }
        elapsedMs < 2_500
    }

    def "during the cooldown further calls fail immediately"() {
        given:
        assert store.record(UUID.randomUUID(), UUID.randomUUID(), "first", 1).empty

        when:
        long began = System.nanoTime()
        def again = (1..10).collect { store.record(UUID.randomUUID(), UUID.randomUUID(), "later-$it", 1) }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)

        then:
        again.every { it.empty }
        elapsedMs < 300
    }

    def "after the cooldown the injected clock allows another connect attempt"() {
        given:
        assert store.record(UUID.randomUUID(), UUID.randomUUID(), "first", 1).empty
        clock.current = clock.current.plus(RedisVelocityStore.MAX_RECONNECT_WAIT)

        when:
        long began = System.nanoTime()
        def retry = store.record(UUID.randomUUID(), UUID.randomUUID(), "retry", 1)
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)

        then:
        retry.empty
        elapsedMs >= 200
    }

    private static final class MutableClock extends Clock {
        Instant current
        private final ZoneId zone = ZoneOffset.UTC

        MutableClock(Instant current) {
            this.current = current
        }

        @Override
        ZoneId getZone() { zone }

        @Override
        Clock withZone(ZoneId zone) { this }

        @Override
        Instant instant() { current }
    }

    /** Accepts TCP and never speaks Redis, so connect waits for the client timeout. */
    private static final class Blackhole implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.loopbackAddress)
        private final List<Socket> held = []

        Blackhole() {
            Thread.startDaemon("redis-blackhole") {
                while (!server.closed) {
                    try {
                        held << server.accept()
                    } catch (IOException ignored) {
                        return
                    }
                }
            }
        }

        String url() {
            "redis://127.0.0.1:${server.localPort}"
        }

        @Override
        void close() {
            server.close()
            held.each { it.close() }
        }
    }
}
