package io.paymentslab.ledger;

import java.util.UUID;

/** Closing requires a zero balance so funds are not stranded. */
public final class AccountBalanceNotZeroException extends RuntimeException {

    public AccountBalanceNotZeroException(UUID accountId) {
        super("account " + accountId + " still holds money", null, false, false);
    }
}
