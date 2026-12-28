package io.paymentslab.payments;

/**
 * A held transfer names a source account its recorded caller does not own. Only a hold that came
 * from outside the API (before screening, V10) can be like this. Approving it would move another
 * owner's money, so approval is refused and the transfer stays held; an operator can decline it.
 */
public final class HoldSourceNotOwnedException extends RuntimeException {

    public HoldSourceNotOwnedException() {
        super("the held transfer's caller does not own its source account", null, false, false);
    }
}
