package io.paymentslab.outbox;

import io.paymentslab.platform.FaultInjector;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The delivery path of a running server (ADR 0012): one relay thread and one consumer thread
 * sharing an {@link InProcessOutboxQueue}. On start, and then every {@code redeliverAfter}, the
 * relay puts back events that were marked PUBLISHED but never consumed, because the queue does not
 * survive the process. {@code serve} starts it unless {@code OUTBOX_RELAY_ENABLED=false}.
 */
public final class OutboxWorker implements AutoCloseable {

    /** How long a published event may wait for its consumer before it is redelivered. */
    public static final Duration DEFAULT_REDELIVER_AFTER = Duration.ofSeconds(30);
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(500);

    private static final Logger log = LoggerFactory.getLogger(OutboxWorker.class);

    private final InProcessOutboxQueue queue;
    private final OutboxRelay relay;
    private final OutboxConsumer consumer;
    private final Duration pollInterval;
    private final Duration redeliverAfter;
    private final BooleanSupplier mayUseDatabase;
    private final Thread relayThread;
    private final Thread consumerThread;
    private volatile boolean running = true;

    /** {@code mayUseDatabase} is the runtime-user gate (ADR 0011): no pass runs while it is closed. */
    public OutboxWorker(DSLContext db, BooleanSupplier mayUseDatabase) {
        this(db, DEFAULT_POLL_INTERVAL, DEFAULT_REDELIVER_AFTER, mayUseDatabase);
    }

    public OutboxWorker(DSLContext db, Duration pollInterval, Duration redeliverAfter, BooleanSupplier mayUseDatabase) {
        this(db, pollInterval, redeliverAfter, mayUseDatabase, InProcessOutboxQueue.DEFAULT_CAPACITY);
    }

    public OutboxWorker(DSLContext db, Duration pollInterval, Duration redeliverAfter, BooleanSupplier mayUseDatabase,
            int queueCapacity) {
        this.queue = new InProcessOutboxQueue(queueCapacity);
        this.relay = new OutboxRelay(db, queue, FaultInjector.NONE);
        this.consumer = new OutboxConsumer(db, queue, FaultInjector.NONE);
        this.pollInterval = pollInterval;
        this.redeliverAfter = redeliverAfter;
        this.mayUseDatabase = mayUseDatabase;
        this.relayThread = new Thread(this::relayLoop, "outbox-relay");
        this.consumerThread = new Thread(this::consumerLoop, "outbox-consumer");
        relayThread.setDaemon(true);
        consumerThread.setDaemon(true);
    }

    public OutboxWorker start() {
        relayThread.start();
        consumerThread.start();
        return this;
    }

    private void relayLoop() {
        long nextRecovery = System.nanoTime(); // the first pass recovers
        while (running) {
            try {
                if (!mayUseDatabase.getAsBoolean()) {
                    sleep(pollInterval);
                    continue;
                }
                if (System.nanoTime() - nextRecovery >= 0) {
                    relay.recoverUnconsumed(redeliverAfter);
                    nextRecovery = System.nanoTime() + Math.max(redeliverAfter.toNanos(), pollInterval.toNanos());
                }
                relay.publishAvailable();
            } catch (RuntimeException e) {
                // PostgreSQL down or busy: the rows stay in the outbox and the next pass retries.
                log.warn("outbox relay pass failed: {}", e.getMessage());
            }
            sleep(pollInterval);
        }
    }

    private void consumerLoop() {
        while (running) {
            try {
                consumer.consumeOne(pollInterval.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                // The consumer released the lease; the relay's recovery redelivers the event.
                log.warn("outbox consumer failed: {}", e.getMessage());
            }
        }
    }

    /** Leases held by the consumer right now (a message taken and neither acked nor released). */
    public int leasesHeld() {
        return queue.inFlight();
    }

    /** Messages waiting in the in-process queue. */
    public int queued() {
        return queue.queued();
    }

    private void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }

    /** Stops both threads and waits briefly for them. Undelivered messages stay in the outbox. */
    @Override
    public void close() {
        running = false;
        relayThread.interrupt();
        consumerThread.interrupt();
        try {
            relayThread.join(5_000);
            consumerThread.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
