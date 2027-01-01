package io.paymentslab.ledger;

/** Account lifecycle. CLOSED is terminal. Must match the accounts.status CHECK. */
public enum AccountStatus {
    ACTIVE,
    FROZEN,
    CLOSED;

    public boolean canTransitionTo(AccountStatus next) {
        if (next == null || this == next || this == CLOSED) {
            return false;
        }
        return next == ACTIVE || next == FROZEN || next == CLOSED;
    }
}
