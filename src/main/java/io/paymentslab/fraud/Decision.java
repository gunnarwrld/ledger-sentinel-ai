package io.paymentslab.fraud;

import java.util.List;

/** A versioned rule result: the winning outcome and every reason that fired. */
public record Decision(String rulesetVersion, Outcome outcome, List<ReasonCode> reasons) {

    public Decision {
        if (rulesetVersion == null || rulesetVersion.isBlank()) {
            throw new IllegalArgumentException("rulesetVersion");
        }
        if (outcome == null) {
            throw new IllegalArgumentException("outcome");
        }
        reasons = List.copyOf(reasons == null ? List.of() : reasons);
        if ((outcome == Outcome.APPROVE) != reasons.isEmpty()) {
            throw new IllegalArgumentException("APPROVE is the only outcome with no reasons");
        }
    }
}
