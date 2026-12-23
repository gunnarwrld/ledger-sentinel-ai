package io.paymentslab.platform;

import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.exception.DataAccessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The API must not run as a superuser or as the owner of the journal. Ownership cannot be revoked,
 * and the owner can disable the append-only triggers (ADR 0011).
 */
public final class RuntimeDbUser {

    private static final Logger log = LoggerFactory.getLogger(RuntimeDbUser.class);

    private RuntimeDbUser() {}

    /**
     * Throws when {@code current_user} is a superuser or owns {@code journal_entries}, unless
     * {@code allowPrivileged} is set. Returns {@code false} when the database cannot be queried, or
     * when {@code journal_entries} does not exist yet (the schema is not migrated): nothing was
     * verified, so {@link RuntimeDbUserGate} keeps database traffic blocked and retries. Without a
     * journal there is no owner to compare with, and the user that migrates later may be this one.
     */
    public static boolean requireUnprivileged(DSLContext db, boolean allowPrivileged) {
        Record row;
        try {
            row = db.fetchOne("""
                    SELECT current_user AS db_user,
                           r.rolsuper AS superuser,
                           to_regclass('public.journal_entries') IS NOT NULL AS journal_exists,
                           EXISTS (
                               SELECT 1
                               FROM pg_class c
                               JOIN pg_namespace n ON n.oid = c.relnamespace
                               WHERE n.nspname = 'public'
                                 AND c.relname = 'journal_entries'
                                 AND pg_get_userbyid(c.relowner) = current_user
                           ) AS owns_journal
                    FROM pg_roles r
                    WHERE r.rolname = current_user
                    """);
        } catch (DataAccessException e) {
            log.warn("database privilege check pending: PostgreSQL could not be queried ({})", e.getMessage());
            return false;
        }
        if (row == null) {
            throw new IllegalStateException("refusing to serve: current database user is not visible in pg_roles");
        }
        String user = row.get(0, String.class);
        boolean superuser = Boolean.TRUE.equals(row.get(1, Boolean.class));
        boolean journalExists = Boolean.TRUE.equals(row.get(2, Boolean.class));
        boolean ownsJournal = Boolean.TRUE.equals(row.get(3, Boolean.class));
        if (!superuser && !journalExists && !allowPrivileged) {
            log.warn("database privilege check pending: public.journal_entries does not exist yet (run migrate)");
            return false;
        }
        if (!superuser && !ownsJournal) {
            return true;
        }
        if (allowPrivileged) {
            log.warn("serving as privileged database user {} (superuser={}, owns journal_entries={}); ALLOW_PRIVILEGED_DB_USER is set",
                    user, superuser, ownsJournal);
            return true;
        }
        throw new IllegalStateException("refusing to serve as database user " + user
                + ": the runtime role must not be a superuser or own journal_entries"
                + " (ALLOW_PRIVILEGED_DB_USER=true overrides this)");
    }
}
