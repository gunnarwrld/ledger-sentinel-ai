package io.paymentslab.ledger;

/** The account's current status doesn't allow the requested change. Nothing was written. */
public final class AccountStateTransitionException extends RuntimeException {

    public AccountStateTransitionException(String detail) {
        super(detail, null, false, false);
    }
}
