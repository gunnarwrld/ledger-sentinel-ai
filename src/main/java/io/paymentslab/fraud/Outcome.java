package io.paymentslab.fraud;

/** What the rule set decided. DECLINE is more severe than REVIEW, which is more severe than APPROVE. */
public enum Outcome {
    APPROVE, REVIEW, DECLINE;

    public boolean atLeastAsSevereAs(Outcome other) {
        return rank() >= other.rank();
    }

    int rank() {
        return switch (this) {
            case APPROVE -> 0;
            case REVIEW -> 1;
            case DECLINE -> 2;
        };
    }
}
