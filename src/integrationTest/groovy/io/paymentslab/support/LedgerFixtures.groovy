package io.paymentslab.support

import java.security.SecureRandom
import org.jooq.DSLContext

/** Test data written with plain SQL, the way an external client would. Synthetic only. */
final class LedgerFixtures {

    private static final SecureRandom RANDOM = new SecureRandom()

    private LedgerFixtures() {}

    /** A caller with no API key of its own, for ledger specs that post as that caller. */
    static UUID caller(DSLContext db, String role = "OPERATOR") {
        def callerId = UUID.randomUUID()
        def keyHash = new byte[32]
        RANDOM.nextBytes(keyHash)
        db.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, ?, ?)",
                callerId, "${role.toLowerCase()}-$callerId".toString(), role, keyHash)
        CallerFixtures.insertApiKeyIfPresent(db, callerId, keyHash)
        callerId
    }

    /** A new customer (caller) and an empty, active EUR account they own. Returns the account id. */
    static UUID customerAccount(DSLContext db) {
        def callerId = UUID.randomUUID()
        def keyHash = new byte[32]
        RANDOM.nextBytes(keyHash)
        db.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, 'CUSTOMER', ?)",
                callerId, "customer-$callerId".toString(), keyHash)
        CallerFixtures.insertApiKeyIfPresent(db, callerId, keyHash)
        accountFor(db, callerId)
    }

    /** An empty, active EUR account owned by an existing caller. Returns the account id. */
    static UUID accountFor(DSLContext db, UUID ownerId) {
        def accountId = UUID.randomUUID()
        db.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')",
                accountId, ownerId)
        accountId
    }

    static long balance(DSLContext db, UUID accountId) {
        db.fetchValue("SELECT balance_minor FROM accounts WHERE id = ?::uuid", accountId) as long
    }

    /**
     * Sets status the way a pre-API fixture did, and writes the matching audit row so I15 holds.
     * CLOSED still requires a zero balance.
     */
    static void setStatus(DSLContext db, UUID accountId, String status) {
        def previous = db.fetchValue("SELECT status FROM accounts WHERE id = ?::uuid", accountId) as String
        if (previous == status) {
            return
        }
        def actor = db.fetchValue("SELECT owner_id FROM accounts WHERE id = ?::uuid", accountId)
        if (actor == null) {
            actor = caller(db)
        }
        db.execute("UPDATE accounts SET status = ? WHERE id = ?::uuid", status, accountId)
        db.execute("""INSERT INTO account_status_events
                (id, account_id, previous_status, new_status, reason, actor_id)
                VALUES (?::uuid, ?::uuid, ?, ?, 'fixture', ?::uuid)""",
                UUID.randomUUID(), accountId, previous, status, actor)
    }
}
