package io.paymentslab.fraud

import io.paymentslab.support.TestContainers
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.testcontainers.containers.GenericContainer
import spock.lang.Shared
import spock.lang.Specification

/** The Lua sliding window against real Redis, driven by an injected clock. */
class RedisVelocitySpec extends Specification {

    @Shared GenericContainer redis = TestContainers.redis()
    MutableClock clock = new MutableClock(Instant.ofEpochMilli(1_700_000_000_000L))
    RedisVelocityStore store

    def setupSpec() {
        redis.start()
    }

    def cleanupSpec() {
        redis.stop()
    }

    def setup() {
        clock.current = Instant.ofEpochMilli(1_700_000_000_000L)
        store = new RedisVelocityStore(redisUrl(), clock)
    }

    def cleanup() {
        store?.close()
    }

    def "a score of now minus the window is excluded and one millisecond later is included"() {
        given:
        long now = 1_700_000_000_000L
        long window = FraudLimits.ATTEMPT_WINDOW.toMillis()
        def source = UUID.randomUUID()
        def caller = UUID.randomUUID()

        when: "the older attempt sits exactly on the excluded edge"
        clock.current = Instant.ofEpochMilli(now - window)
        store.record(source, caller, "edge", 10).get()
        clock.current = Instant.ofEpochMilli(now)
        def excluded = store.record(source, caller, "current", 10).get()

        then: "the 60s window dropped it; the 24h sum still holds both amounts"
        excluded.attemptsInWindow() == 1
        excluded.dailySumMinor() == 20

        when: "a different source keeps an attempt one millisecond inside the window"
        def other = UUID.randomUUID()
        clock.current = Instant.ofEpochMilli(now - window + 1)
        store.record(other, caller, "inside", 7).get()
        clock.current = Instant.ofEpochMilli(now)
        def included = store.record(other, caller, "current", 5).get()

        then:
        included.attemptsInWindow() == 2
        included.dailySumMinor() == 12
    }

    def "the 24h sum drops an amount exactly one window old and keeps one millisecond newer"() {
        given:
        long now = 1_700_000_000_000L
        long window = FraudLimits.DAILY_WINDOW.toMillis()
        def caller = UUID.randomUUID()
        def dropped = UUID.randomUUID()
        def kept = UUID.randomUUID()

        when:
        clock.current = Instant.ofEpochMilli(now - window)
        store.record(dropped, caller, "old", 7).get()
        clock.current = Instant.ofEpochMilli(now)
        def without = store.record(dropped, caller, "new", 5).get()

        clock.current = Instant.ofEpochMilli(now - window + 1)
        store.record(kept, caller, "old", 7).get()
        clock.current = Instant.ofEpochMilli(now)
        def with = store.record(kept, caller, "new", 5).get()

        then:
        without.dailySumMinor() == 5
        with.dailySumMinor() == 12
    }

    def "a retried idempotency key is counted once"() {
        given:
        def source = UUID.randomUUID()
        def caller = UUID.randomUUID()

        when:
        def first = store.record(source, caller, "same-key", 40).get()
        def second = store.record(source, caller, "same-key", 99).get()

        then:
        first.newlyCounted()
        !second.newlyCounted()
        second.attemptsInWindow() == 1
        second.dailySumMinor() == 40
    }

    def "concurrent record calls against a blackhole do not serialize connect timeouts"() {
        given:
        def blackhole = new ServerSocket(0, 50, InetAddress.loopbackAddress)
        Thread.startDaemon("redis-blackhole") {
            while (!blackhole.closed) {
                try {
                    blackhole.accept()
                } catch (IOException ignored) {
                    return
                }
            }
        }
        def down = new RedisVelocityStore("redis://127.0.0.1:${blackhole.localPort}", clock)
        int n = 10
        def start = new CountDownLatch(1)
        def done = new CountDownLatch(n)

        when:
        long began = System.nanoTime()
        n.times {
            Thread.start {
                start.await()
                try {
                    down.record(UUID.randomUUID(), UUID.randomUUID(), "k", 1)
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        def finished = done.await(8, java.util.concurrent.TimeUnit.SECONDS)
        long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)

        then:
        finished
        elapsedMs < 2_500

        cleanup:
        down.close()
        blackhole.close()
    }

    def "after Redis returns, the same store records again without a restart"() {
        given:
        def redisHostPort = (redisUrl() =~ "redis://([^:/]+):(\\d+)")
        redisHostPort.find()
        def relay = new io.paymentslab.support.TcpRelay(redisHostPort.group(1), redisHostPort.group(2) as int)
        def recovering = new RedisVelocityStore("redis://127.0.0.1:${relay.port()}", Clock.systemUTC())
        def source = UUID.randomUUID()
        def caller = UUID.randomUUID()
        assert recovering.record(source, caller, "up", 1).present

        when:
        relay.down()
        def during = recovering.record(source, caller, "down", 1)

        then:
        during.empty

        when:
        relay.up()
        def recovered = waitUntilPresent(recovering, source, caller)

        then:
        recovered.present

        cleanup:
        recovering.close()
        relay.close()
    }

    private Optional waitUntilPresent(RedisVelocityStore recovering, UUID source, UUID caller) {
        Optional last = Optional.empty()
        for (int i = 0; i < 20; i++) {
            last = recovering.record(source, caller, "back-$i", 1)
            if (last.present) {
                return last
            }
            Thread.sleep(100)
        }
        last
    }

    def "N concurrent attempts on one source count as N"() {
        given:
        int n = 32
        def source = UUID.randomUUID()
        def caller = UUID.randomUUID()
        def start = new CountDownLatch(1)
        def done = new CountDownLatch(n)
        def added = new AtomicInteger()
        def errors = []

        when:
        n.times { i ->
            Thread.start {
                start.await()
                try {
                    if (store.record(source, caller, "attempt-$i", 1).get().newlyCounted()) {
                        added.incrementAndGet()
                    }
                } catch (Throwable t) {
                    synchronized (errors) { errors << t }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        def finished = done.await(10, java.util.concurrent.TimeUnit.SECONDS)
        def again = store.record(source, caller, "attempt-0", 1).get()

        then:
        finished
        errors.empty
        added.get() == n
        !again.newlyCounted()
        again.attemptsInWindow() == n
        again.dailySumMinor() == n
    }

    private String redisUrl() {
        "redis://${redis.host}:${redis.getMappedPort(TestContainers.REDIS_PORT)}"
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
}
