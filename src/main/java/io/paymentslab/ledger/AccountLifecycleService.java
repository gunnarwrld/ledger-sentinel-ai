package io.paymentslab.ledger;

import static io.paymentslab.db.Tables.ACCOUNTS;
import static io.paymentslab.db.Tables.ACCOUNT_STATUS_EVENTS;

import io.paymentslab.db.tables.records.AccountsRecord;
import io.paymentslab.outbox.OutboxWriter;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

/**
 * Operator freeze, unfreeze and close. Runs in the caller's transaction. Locks the account with
 * {@code FOR NO KEY UPDATE} (DESIGN §7), then writes status, the audit row and the outbox event
 * together. The reason is stored and never put in the event.
 */
public final class AccountLifecycleService {

    public record Change(UUID accountId, AccountStatus previousStatus, AccountStatus status,
                         String reason, OffsetDateTime updatedAt) {}

    private final OutboxWriter outbox = new OutboxWriter();

    public Change changeStatus(DSLContext tx, UUID accountId, AccountStatus target, String reason, UUID operatorId) {
        AccountsRecord account = tx.selectFrom(ACCOUNTS)
                .where(ACCOUNTS.ID.eq(accountId))
                .forNoKeyUpdate()
                .fetchOne();
        if (account == null) {
            throw new AccountNotFoundException(accountId);
        }
        if ("SYSTEM".equals(account.getKind())) {
            throw new AccountStateTransitionException("the SYSTEM account stays ACTIVE");
        }
        AccountStatus current = AccountStatus.valueOf(account.getStatus());
        if (!current.canTransitionTo(target)) {
            throw new AccountStateTransitionException("a " + current + " account can't become " + target);
        }
        if (target == AccountStatus.CLOSED && account.getBalanceMinor() != 0L) {
            throw new AccountBalanceNotZeroException(accountId);
        }
        OffsetDateTime updatedAt = tx.update(ACCOUNTS)
                .set(ACCOUNTS.STATUS, target.name())
                .set(ACCOUNTS.UPDATED_AT, DSL.currentOffsetDateTime())
                .where(ACCOUNTS.ID.eq(accountId))
                .returningResult(ACCOUNTS.UPDATED_AT)
                .fetchSingle()
                .value1();
        tx.insertInto(ACCOUNT_STATUS_EVENTS)
                .set(ACCOUNT_STATUS_EVENTS.ID, UUID.randomUUID())
                .set(ACCOUNT_STATUS_EVENTS.ACCOUNT_ID, accountId)
                .set(ACCOUNT_STATUS_EVENTS.PREVIOUS_STATUS, current.name())
                .set(ACCOUNT_STATUS_EVENTS.NEW_STATUS, target.name())
                .set(ACCOUNT_STATUS_EVENTS.REASON, reason)
                .set(ACCOUNT_STATUS_EVENTS.ACTOR_ID, operatorId)
                .execute();
        outbox.append(tx, "account", accountId, eventType(current, target), payload(accountId, current, target));
        return new Change(accountId, current, target, reason, updatedAt);
    }

    private static String eventType(AccountStatus from, AccountStatus to) {
        if (to == AccountStatus.CLOSED) {
            return "account.closed";
        }
        if (to == AccountStatus.FROZEN) {
            return "account.frozen";
        }
        return "account.unfrozen";
    }

    private static String payload(UUID accountId, AccountStatus previous, AccountStatus status) {
        return "{\"accountId\":\"" + accountId + "\",\"previousStatus\":\"" + previous
                + "\",\"status\":\"" + status + "\"}";
    }
}
