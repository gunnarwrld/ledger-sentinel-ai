package io.paymentslab.platform;

import java.util.concurrent.locks.ReentrantLock;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps database traffic blocked until the runtime user has passed {@link RuntimeDbUser}'s check
 * (ADR 0011). If PostgreSQL is down at startup, or the schema has no {@code journal_entries} yet,
 * the check cannot run, so the gate stays closed and retries on the next readiness probe or request. Once the check passes the gate stays open; once
 * it refuses the user the gate stays closed for the life of the process. Liveness does not use it.
 */
public final class RuntimeDbUserGate {

    /** The check: true when verified, false when the database could not be queried, throws on refusal. */
    @FunctionalInterface
    public interface Check {
        boolean verify();
    }

    private enum State { UNVERIFIED, VERIFIED, REFUSED }

    private static final Logger log = LoggerFactory.getLogger(RuntimeDbUserGate.class);

    /** For callers with no database (unit-level HTTP specs). */
    public static final RuntimeDbUserGate OPEN = new RuntimeDbUserGate(() -> true);

    private final Check check;
    private final ReentrantLock checking = new ReentrantLock();
    private volatile State state = State.UNVERIFIED;
    private volatile String refusal;

    public RuntimeDbUserGate(Check check) {
        this.check = check;
    }

    public static RuntimeDbUserGate forDatabase(DSLContext db, boolean allowPrivileged) {
        return new RuntimeDbUserGate(() -> RuntimeDbUser.requireUnprivileged(db, allowPrivileged));
    }

    /**
     * Runs the check once at startup. A refused user fails startup; a database that cannot be
     * queried leaves the gate closed so the process still starts and reports it.
     */
    public void checkAtStartup() {
        isOpen();
        if (state == State.REFUSED) {
            throw new IllegalStateException(refusal);
        }
    }

    /**
     * True when database traffic may proceed. Runs the check if it has not passed yet; a request
     * that finds another thread checking does not wait and is treated as closed.
     */
    public boolean isOpen() {
        State current = state;
        if (current != State.UNVERIFIED) {
            return current == State.VERIFIED;
        }
        if (!checking.tryLock()) {
            return false;
        }
        try {
            if (state == State.UNVERIFIED) {
                try {
                    if (check.verify()) {
                        state = State.VERIFIED;
                    }
                } catch (IllegalStateException e) {
                    refusal = e.getMessage();
                    state = State.REFUSED;
                    log.error("database traffic blocked: {}", e.getMessage());
                }
            }
            return state == State.VERIFIED;
        } finally {
            checking.unlock();
        }
    }
}
