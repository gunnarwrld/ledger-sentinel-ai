package io.paymentslab.api;

import static io.paymentslab.db.Tables.API_KEYS;
import static io.paymentslab.db.Tables.CALLERS;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Callers and their API keys (ADR 0008). The database keeps only SHA-256 hashes; a key exists in
 * plain text only inside {@link Created}, long enough to be shown once.
 */
public final class Callers {

    private static final Logger log = LoggerFactory.getLogger(Callers.class);

    /** Letters, digits, '.', '_' and '-': nothing that can break a log line or a terminal. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    /** A new caller and its API key. {@link #toString()} redacts the key. */
    public record Created(Caller caller, String apiKey) {
        @Override
        public String toString() {
            return "Created[caller=" + caller + ", apiKey=***]";
        }
    }

    /** A live key and the caller it belongs to. lastUsedAt is what the lookup already returned. */
    public record Authenticated(Caller caller, UUID keyId, OffsetDateTime lastUsedAt) {}

    /** One stored key, without the hash. */
    public record KeyInfo(UUID id, OffsetDateTime createdAt, OffsetDateTime expiresAt,
                          OffsetDateTime revokedAt, OffsetDateTime lastUsedAt) {}

    /** A newly rotated key. {@link #toString()} redacts the key. */
    public record Rotated(Caller caller, UUID keyId, String apiKey, int graceHours) {
        @Override
        public String toString() {
            return "Rotated[caller=" + caller + ", keyId=" + keyId + ", apiKey=***]";
        }
    }

    /** @throws IllegalArgumentException if the name is malformed or already taken */
    public Created create(DSLContext db, String name, CallerRole role) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("name must be 1 to 64 letters, digits, '.', '_' or '-'");
        }
        Objects.requireNonNull(role, "role");
        UUID id = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        String key = ApiKeys.generate();
        byte[] hash = ApiKeys.hash(key);
        db.transaction(configuration -> {
            DSLContext tx = DSL.using(configuration);
            // ON CONFLICT instead of check-then-insert: two concurrent creates can't both win.
            int inserted = tx.insertInto(CALLERS)
                    .set(CALLERS.ID, id)
                    .set(CALLERS.NAME, name)
                    .set(CALLERS.ROLE, role.name())
                    .set(CALLERS.API_KEY_HASH, hash)
                    .onConflict(CALLERS.NAME).doNothing()
                    .execute();
            if (inserted == 0) {
                throw new IllegalArgumentException("a caller named " + name + " already exists");
            }
            tx.insertInto(API_KEYS)
                    .set(API_KEYS.ID, keyId)
                    .set(API_KEYS.CALLER_ID, id)
                    .set(API_KEYS.KEY_HASH, hash)
                    .execute();
        });
        return new Created(new Caller(id, name, role), key);
    }

    /** The caller holding this key. A malformed key is rejected without touching the database. */
    public Optional<Caller> findByApiKey(DSLContext db, String key) {
        return authenticate(db, key).map(Authenticated::caller);
    }

    /**
     * Live key lookup. Revoked, expired and unknown all return empty. Expiry uses the database clock.
     */
    public Optional<Authenticated> authenticate(DSLContext db, String key) {
        if (!ApiKeys.isWellFormed(key)) {
            return Optional.empty();
        }
        return db.select(CALLERS.ID, CALLERS.NAME, CALLERS.ROLE, API_KEYS.ID, API_KEYS.LAST_USED_AT)
                .from(API_KEYS)
                .join(CALLERS).on(CALLERS.ID.eq(API_KEYS.CALLER_ID))
                .where(API_KEYS.KEY_HASH.eq(ApiKeys.hash(key)))
                .and(liveKey())
                .fetchOptional(row -> new Authenticated(
                        new Caller(row.value1(), row.value2(), CallerRole.valueOf(row.value3())),
                        row.value4(),
                        row.value5()));
    }

    /**
     * Best-effort last_used_at. The lookup value decides whether to try; the UPDATE is conditional
     * and uses the database clock. A failure is logged and the request continues.
     */
    public void touchLastUsedIfDue(DSLContext db, Authenticated authenticated) {
        OffsetDateTime lastUsed = authenticated.lastUsedAt();
        if (lastUsed != null && lastUsed.isAfter(OffsetDateTime.now().minusMinutes(1))) {
            return;
        }
        try {
            db.update(API_KEYS)
                    .set(API_KEYS.LAST_USED_AT, DSL.field("now()", OffsetDateTime.class))
                    .where(API_KEYS.ID.eq(authenticated.keyId()))
                    .and(API_KEYS.LAST_USED_AT.isNull()
                            .or(DSL.condition("{0} < now() - interval '1 minute'", API_KEYS.LAST_USED_AT)))
                    .execute();
        } catch (RuntimeException failed) {
            log.warn("could not update last_used_at for key {}", authenticated.keyId());
        }
    }

    /**
     * Issues a new key and shortens the life of older live keys to the earlier of their expiry and
     * now plus grace. Already revoked or expired keys stay that way. Locks the caller row.
     */
    public Rotated rotate(DSLContext db, String callerName, int graceHours) {
        if (graceHours < 0 || graceHours > 720) {
            throw new IllegalArgumentException("grace-hours must be between 0 and 720");
        }
        return db.transactionResult(configuration -> {
            DSLContext tx = DSL.using(configuration);
            Caller caller = lockCallerByName(tx, callerName);
            tx.update(API_KEYS)
                    .set(API_KEYS.EXPIRES_AT, DSL.field(
                            "LEAST(COALESCE({0}, now() + ({1} * interval '1 hour')), now() + ({1} * interval '1 hour'))",
                            OffsetDateTime.class, API_KEYS.EXPIRES_AT, DSL.val(graceHours)))
                    .where(API_KEYS.CALLER_ID.eq(caller.id()))
                    .and(liveKey())
                    .execute();
            UUID keyId = UUID.randomUUID();
            String key = ApiKeys.generate();
            byte[] hash = ApiKeys.hash(key);
            tx.insertInto(API_KEYS)
                    .set(API_KEYS.ID, keyId)
                    .set(API_KEYS.CALLER_ID, caller.id())
                    .set(API_KEYS.KEY_HASH, hash)
                    .execute();
            return new Rotated(caller, keyId, key, graceHours);
        });
    }

    /** Sets revoked_at once. Repeating the call leaves the first timestamp. */
    public void revokeKey(DSLContext db, UUID keyId) {
        Objects.requireNonNull(keyId, "keyId");
        db.transaction(configuration -> {
            DSLContext tx = DSL.using(configuration);
            boolean exists = tx.fetchExists(tx.selectFrom(API_KEYS).where(API_KEYS.ID.eq(keyId)));
            if (!exists) {
                throw new IllegalArgumentException("no API key with id " + keyId);
            }
            tx.update(API_KEYS)
                    .set(API_KEYS.REVOKED_AT, DSL.field("now()", OffsetDateTime.class))
                    .where(API_KEYS.ID.eq(keyId))
                    .and(API_KEYS.REVOKED_AT.isNull())
                    .execute();
        });
    }

    /** Revokes every key of the named caller. Repeating the call changes nothing. */
    public Caller revokeCaller(DSLContext db, String callerName) {
        return db.transactionResult(configuration -> {
            DSLContext tx = DSL.using(configuration);
            Caller caller = lockCallerByName(tx, callerName);
            tx.update(API_KEYS)
                    .set(API_KEYS.REVOKED_AT, DSL.field("now()", OffsetDateTime.class))
                    .where(API_KEYS.CALLER_ID.eq(caller.id()))
                    .and(API_KEYS.REVOKED_AT.isNull())
                    .execute();
            return caller;
        });
    }

    public List<KeyInfo> listKeys(DSLContext db, String callerName) {
        Caller caller = findCallerByName(db, callerName);
        return db.select(API_KEYS.ID, API_KEYS.CREATED_AT, API_KEYS.EXPIRES_AT, API_KEYS.REVOKED_AT, API_KEYS.LAST_USED_AT)
                .from(API_KEYS)
                .where(API_KEYS.CALLER_ID.eq(caller.id()))
                .orderBy(API_KEYS.CREATED_AT, API_KEYS.ID)
                .fetch(row -> new KeyInfo(row.value1(), row.value2(), row.value3(), row.value4(), row.value5()));
    }

    public Caller findCallerByName(DSLContext db, String callerName) {
        if (callerName == null || callerName.isBlank()) {
            throw new IllegalArgumentException("caller name is required");
        }
        return db.select(CALLERS.ID, CALLERS.NAME, CALLERS.ROLE)
                .from(CALLERS)
                .where(CALLERS.NAME.eq(callerName))
                .fetchOptional(row -> new Caller(row.value1(), row.value2(), CallerRole.valueOf(row.value3())))
                .orElseThrow(() -> new IllegalArgumentException("no caller named " + callerName));
    }

    private static Caller lockCallerByName(DSLContext tx, String callerName) {
        if (callerName == null || callerName.isBlank()) {
            throw new IllegalArgumentException("caller name is required");
        }
        return tx.select(CALLERS.ID, CALLERS.NAME, CALLERS.ROLE)
                .from(CALLERS)
                .where(CALLERS.NAME.eq(callerName))
                .forUpdate()
                .fetchOptional(row -> new Caller(row.value1(), row.value2(), CallerRole.valueOf(row.value3())))
                .orElseThrow(() -> new IllegalArgumentException("no caller named " + callerName));
    }

    /** Database clock, in one place: a key is live when it is not revoked and not expired. */
    static Condition liveKey() {
        return API_KEYS.REVOKED_AT.isNull()
                .and(DSL.condition("({0} is null or {0} > now())", API_KEYS.EXPIRES_AT));
    }
}
