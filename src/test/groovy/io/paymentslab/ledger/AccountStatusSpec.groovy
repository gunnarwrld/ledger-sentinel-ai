package io.paymentslab.ledger

import spock.lang.Specification

/** Account status transitions: ACTIVE and FROZEN may swap or close; CLOSED is terminal. */
class AccountStatusSpec extends Specification {

    static final Set<List<AccountStatus>> ALLOWED = [
            [AccountStatus.ACTIVE, AccountStatus.FROZEN],
            [AccountStatus.ACTIVE, AccountStatus.CLOSED],
            [AccountStatus.FROZEN, AccountStatus.ACTIVE],
            [AccountStatus.FROZEN, AccountStatus.CLOSED],
    ] as Set

    def "#from → #to is #verdict"() {
        expect:
        from.canTransitionTo(to) == ([from, to] in ALLOWED)

        where:
        [from, to] << [AccountStatus.values(), AccountStatus.values()].combinations()
        verdict = [from, to] in ALLOWED ? "allowed" : "refused"
    }
}
