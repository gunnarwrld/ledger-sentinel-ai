package io.paymentslab.fraud;

import static io.paymentslab.db.Tables.PAYMENTS;

import io.paymentslab.payments.PaymentStatus;
import io.paymentslab.payments.TransferCommand;
import java.util.Optional;
import java.util.stream.Collectors;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Screens one transfer: velocity (advisory), whether this destination is new, then the pure rules.
 * Runs after the idempotency key is held and before any account lock. Logs the decision and the
 * reason codes only.
 */
public final class FraudScreen implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(FraudScreen.class);

    private final FraudRules rules;
    private final VelocityStore velocity;

    public FraudScreen(FraudLimits limits, VelocityStore velocity) {
        this.rules = new FraudRules(limits);
        this.velocity = velocity;
    }

    public Decision screen(DSLContext tx, TransferCommand command) {
        Optional<VelocitySnapshot> snapshot = velocity.record(
                command.source(), command.callerId(), command.idempotencyKey(), command.amount().money().minor());
        // Only a payment that is POSTED now establishes the destination.
        boolean firstDestination = !tx.fetchExists(tx.selectOne()
                .from(PAYMENTS)
                .where(PAYMENTS.SOURCE_ACCOUNT_ID.eq(command.source()))
                .and(PAYMENTS.DEST_ACCOUNT_ID.eq(command.destination()))
                .and(PAYMENTS.STATUS.eq(PaymentStatus.POSTED.name())));
        long amount = command.amount().money().minor();
        ScreeningFacts facts = snapshot
                .map(seen -> new ScreeningFacts(amount, seen.attemptsInWindow(), true, seen.dailySumMinor(), firstDestination))
                .orElseGet(() -> new ScreeningFacts(amount, 0, false, 0, firstDestination));
        Decision decision = rules.decide(facts);
        log.info("fraud decision ruleset={} outcome={} reasons={}",
                decision.rulesetVersion(), decision.outcome(),
                decision.reasons().stream().map(Enum::name).collect(Collectors.joining(",")));
        return decision;
    }

    @Override
    public void close() {
        velocity.close();
    }
}
