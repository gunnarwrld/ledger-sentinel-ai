package io.paymentslab.ledger;

import static io.paymentslab.db.Tables.ACCOUNTS;

import io.paymentslab.db.tables.records.AccountsRecord;
import io.paymentslab.ledger.AccountQueries.AccountView;
import io.paymentslab.money.SupportedCurrencies;
import io.paymentslab.payments.IdempotencyKeyExpiredException;
import io.paymentslab.payments.UniqueViolation;
import java.util.Currency;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;

/** Opens customer accounts: ACTIVE, zero balance, never allowed to go negative. */
public final class AccountOpening {

    /**
     * Opens an account and stores {@code idempotencyKey} on it. A second open by the same owner with
     * the same key, after the snapshot was purged, throws {@link IdempotencyKeyExpiredException}.
     */
    public AccountView open(DSLContext tx, UUID ownerId, Currency currency, String idempotencyKey) {
        SupportedCurrencies.require(currency);
        UUID existing = tx.select(ACCOUNTS.ID).from(ACCOUNTS)
                .where(ACCOUNTS.OWNER_ID.eq(ownerId))
                .and(ACCOUNTS.OPENING_IDEMPOTENCY_KEY.eq(idempotencyKey))
                .fetchOne(ACCOUNTS.ID);
        if (existing != null) {
            throw IdempotencyKeyExpiredException.account(existing);
        }
        tx.execute("SAVEPOINT account_backstop");
        AccountsRecord account;
        try {
            account = tx.insertInto(ACCOUNTS)
                    .set(ACCOUNTS.ID, UUID.randomUUID())
                    .set(ACCOUNTS.OWNER_ID, ownerId)
                    .set(ACCOUNTS.KIND, "CUSTOMER")
                    .set(ACCOUNTS.CURRENCY, currency.getCurrencyCode())
                    .set(ACCOUNTS.OPENING_IDEMPOTENCY_KEY, idempotencyKey)
                    .returning()
                    .fetchSingle();
        } catch (DataAccessException e) {
            if (!UniqueViolation.matches(e, "accounts_one_per_opening_key")) {
                throw e;
            }
            tx.execute("ROLLBACK TO SAVEPOINT account_backstop");
            UUID id = tx.select(ACCOUNTS.ID).from(ACCOUNTS)
                    .where(ACCOUNTS.OWNER_ID.eq(ownerId))
                    .and(ACCOUNTS.OPENING_IDEMPOTENCY_KEY.eq(idempotencyKey))
                    .fetchOne(ACCOUNTS.ID);
            throw IdempotencyKeyExpiredException.account(id);
        }
        tx.execute("RELEASE SAVEPOINT account_backstop");
        return new AccountView(account.getId(), account.getCurrency(), account.getStatus(),
                account.getBalanceMinor(), account.getCreatedAt());
    }
}
