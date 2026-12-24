package io.paymentslab.ledger;

import static io.paymentslab.db.Tables.ACCOUNTS;
import static io.paymentslab.db.Tables.FUNDINGS;

import io.paymentslab.money.Money;
import io.paymentslab.money.TransferAmount;
import io.paymentslab.payments.IdempotencyKeyExpiredException;
import io.paymentslab.payments.UniqueViolation;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;

/** Moves synthetic money from the SYSTEM funding account into an account (ADR 0005). */
public final class FundingService {

    private final LedgerService ledger;

    public FundingService(LedgerService ledger) {
        this.ledger = ledger;
    }

    /**
     * Funds {@code accountId} and records the account's owner as the operator under a fresh key.
     * Callers that have a real idempotency key use {@link #fund(DSLContext, UUID, TransferAmount, UUID, String)}.
     */
    public PostedEntry fund(DSLContext tx, UUID accountId, TransferAmount amount) {
        UUID owner = tx.select(ACCOUNTS.OWNER_ID).from(ACCOUNTS).where(ACCOUNTS.ID.eq(accountId))
                .fetchOne(ACCOUNTS.OWNER_ID);
        return fund(tx, accountId, amount, owner, "direct-" + UUID.randomUUID());
    }

    /**
     * Posts the funding and one immutable {@code fundings} row in this transaction. If this operator
     * already used {@code idempotencyKey}, the snapshot has expired: throws
     * {@link IdempotencyKeyExpiredException} before any write.
     */
    public PostedEntry fund(DSLContext tx, UUID accountId, TransferAmount amount, UUID operatorId, String idempotencyKey) {
        if (operatorId != null && idempotencyKey != null) {
            UUID existing = tx.select(FUNDINGS.JOURNAL_ENTRY_ID).from(FUNDINGS)
                    .where(FUNDINGS.OPERATOR_ID.eq(operatorId))
                    .and(FUNDINGS.IDEMPOTENCY_KEY.eq(idempotencyKey))
                    .fetchOne(FUNDINGS.JOURNAL_ENTRY_ID);
            if (existing != null) {
                throw IdempotencyKeyExpiredException.funding(existing);
            }
        }
        Money money = amount.money();
        PostedEntry posted = ledger.post(tx, new JournalEntryRequest(EntryKind.FUNDING, money.currency(), null, List.of(
                new Posting(SystemAccounts.FUNDING, money.negate()),
                new Posting(accountId, money))));
        if (operatorId == null || idempotencyKey == null) {
            return posted;
        }
        tx.execute("SAVEPOINT funding_backstop");
        try {
            tx.insertInto(FUNDINGS)
                    .set(FUNDINGS.JOURNAL_ENTRY_ID, posted.entryId())
                    .set(FUNDINGS.OPERATOR_ID, operatorId)
                    .set(FUNDINGS.IDEMPOTENCY_KEY, idempotencyKey)
                    .set(FUNDINGS.ACCOUNT_ID, accountId)
                    .set(FUNDINGS.AMOUNT_MINOR, money.minor())
                    .execute();
        } catch (DataAccessException e) {
            if (!UniqueViolation.matches(e, "fundings_one_per_key")) {
                throw e;
            }
            tx.execute("ROLLBACK TO SAVEPOINT funding_backstop");
            UUID existing = tx.select(FUNDINGS.JOURNAL_ENTRY_ID).from(FUNDINGS)
                    .where(FUNDINGS.OPERATOR_ID.eq(operatorId))
                    .and(FUNDINGS.IDEMPOTENCY_KEY.eq(idempotencyKey))
                    .fetchOne(FUNDINGS.JOURNAL_ENTRY_ID);
            throw IdempotencyKeyExpiredException.funding(existing);
        }
        tx.execute("RELEASE SAVEPOINT funding_backstop");
        return posted;
    }
}
