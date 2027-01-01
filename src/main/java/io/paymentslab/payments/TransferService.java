package io.paymentslab.payments;

import static io.paymentslab.db.Tables.PAYMENTS;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.paymentslab.db.tables.records.PaymentsRecord;
import io.paymentslab.fraud.Decision;
import io.paymentslab.fraud.FraudScreen;
import io.paymentslab.fraud.Outcome;
import io.paymentslab.fraud.ReasonCode;
import io.paymentslab.ledger.AccountNotActiveException;
import io.paymentslab.ledger.AccountQueries;
import io.paymentslab.ledger.EntryKind;
import io.paymentslab.ledger.InsufficientFundsException;
import io.paymentslab.ledger.JournalEntryRequest;
import io.paymentslab.ledger.LedgerService;
import io.paymentslab.ledger.Posting;
import io.paymentslab.money.Money;
import io.paymentslab.money.SupportedCurrencies;
import io.paymentslab.money.TransferAmount;
import io.paymentslab.outbox.OutboxWriter;
import io.paymentslab.platform.FaultInjector;
import java.io.UncheckedIOException;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

/**
 * Creates transfers (DESIGN §3.2) inside the caller's transaction, which also holds the idempotency
 * key. Locks are taken in a fixed order: the key first, then both accounts in id order (in
 * {@link LedgerService}), so neither duplicates nor opposite transfers can deadlock. Fraud screening
 * runs after the key is held and before any account lock.
 */
public final class TransferService {

    /** Fault point after every write of a transfer, just before commit (crash point C1). */
    public static final String BEFORE_COMMIT = "transfer.before-commit";
    /** Fault point after every write of a reversal, just before commit. */
    public static final String REVERSAL_BEFORE_COMMIT = "reversal.before-commit";

    private final LedgerService ledger;
    private final AccountQueries accounts;
    private final OutboxWriter outbox;
    private final FaultInjector faults;
    private final FraudScreen fraud;
    private final ObjectMapper json = new ObjectMapper();

    public TransferService(
            LedgerService ledger, AccountQueries accounts, OutboxWriter outbox, FaultInjector faults, FraudScreen fraud) {
        this.ledger = ledger;
        this.accounts = accounts;
        this.outbox = outbox;
        this.faults = faults;
        this.fraud = fraud;
    }

    /**
     * Posts the transfer, or records a decline when the ledger or the rules refuse it (ADR 0009).
     * REVIEW and a risk DECLINE write a payment and an outbox event and no journal entry. Either way
     * one payment row and one outbox event are written. The ledger refuses before writing anything,
     * so this transaction can still record a funds decline.
     *
     * @throws AccountNotVisibleException if the caller doesn't own the source or the destination doesn't exist
     */
    public Transfer create(DSLContext tx, TransferCommand command) {
        // After the snapshot is purged the payment row is still here. Refuse before any write.
        UUID existing = tx.select(PAYMENTS.ID).from(PAYMENTS)
                .where(PAYMENTS.CALLER_ID.eq(command.callerId()))
                .and(PAYMENTS.IDEMPOTENCY_KEY.eq(command.idempotencyKey()))
                .fetchOne(PAYMENTS.ID);
        if (existing != null) {
            throw IdempotencyKeyExpiredException.transfer(existing);
        }
        // Plain reads, no locks: ownership never changes and accounts are never deleted.
        if (accounts.findOwned(tx, command.callerId(), command.source()).isEmpty()
                || !accounts.exists(tx, command.destination())) {
            throw new AccountNotVisibleException();
        }
        Decision decision = fraud.screen(tx, command);
        if (decision.outcome() == Outcome.DECLINE) {
            return store(tx, command, PaymentStatus.DECLINED, DeclineReason.RISK_DECLINED, null, decision,
                    "transfer.declined");
        }
        if (decision.outcome() == Outcome.REVIEW) {
            return store(tx, command, PaymentStatus.REVIEW_REQUIRED, null, null, decision, "transfer.review");
        }

        PaymentStatus status = PaymentStatus.POSTED;
        DeclineReason declineReason = null;
        UUID entryId = null;
        try {
            entryId = ledger.post(tx, entry(command)).entryId();
        } catch (InsufficientFundsException refused) {
            status = PaymentStatus.DECLINED;
            declineReason = DeclineReason.INSUFFICIENT_FUNDS;
        } catch (AccountNotActiveException refused) {
            status = PaymentStatus.DECLINED;
            declineReason = DeclineReason.ACCOUNT_NOT_ACTIVE;
        }
        String event = status == PaymentStatus.POSTED ? "transfer.posted" : "transfer.declined";
        return store(tx, command, status, declineReason, entryId, decision, event);
    }

    /**
     * Approves or declines a REVIEW_REQUIRED transfer. Approval re-checks the accounts and the
     * balance and may still decline (DESIGN A5). A decline here is a stored outcome, same as a
     * transfer the rules or the ledger refused. Lock order: the idempotency key (taken by the
     * caller), then this payment's row, then both accounts in id order.
     *
     * @throws TransferNotFoundException if there is no such transfer
     * @throws InvalidStateTransitionException unless the transfer is REVIEW_REQUIRED
     * @throws HoldSourceNotOwnedException on approval, if the recorded caller does not own the source
     */
    public Transfer review(DSLContext tx, UUID transferId, boolean approve, UUID operatorId, String note) {
        PaymentsRecord payment = tx.selectFrom(PAYMENTS).where(PAYMENTS.ID.eq(transferId)).forNoKeyUpdate().fetchOne();
        if (payment == null) {
            throw new TransferNotFoundException();
        }
        PaymentStatus current = PaymentStatus.valueOf(payment.getStatus());
        PaymentStatus target = approve ? PaymentStatus.POSTED : PaymentStatus.DECLINED;
        if (!current.canBecome(target)) {
            throw new InvalidStateTransitionException(current, target);
        }
        // A stored REVIEW decision, or none for a held payment older than screening (UNSCREENED, V10).
        Decision screened = decisionOf(payment);
        if (!approve) {
            return finishReview(tx, payment, PaymentStatus.DECLINED, DeclineReason.RISK_DECLINED, null, screened,
                    "transfer.declined", operatorId, "DECLINE", note);
        }
        TransferCommand command = commandFrom(payment);
        // create() checked ownership, but a hold imported from before screening never went through it.
        if (accounts.findOwned(tx, command.callerId(), command.source()).isEmpty()) {
            throw new HoldSourceNotOwnedException();
        }
        try {
            UUID entryId = ledger.post(tx, entry(command)).entryId();
            return finishReview(tx, payment, PaymentStatus.POSTED, null, entryId, screened, "transfer.posted",
                    operatorId, "APPROVE", note);
        } catch (InsufficientFundsException refused) {
            return finishReview(tx, payment, PaymentStatus.DECLINED, DeclineReason.INSUFFICIENT_FUNDS, null, screened,
                    "transfer.declined", operatorId, "APPROVE", note);
        } catch (AccountNotActiveException refused) {
            return finishReview(tx, payment, PaymentStatus.DECLINED, DeclineReason.ACCOUNT_NOT_ACTIVE, null, screened,
                    "transfer.declined", operatorId, "APPROVE", note);
        }
    }

    /**
     * Reverses a POSTED transfer with an entry that mirrors it (ADR 0010). Lock order: the idempotency
     * key (taken by the caller), then this payment's row, then both accounts in id order. The row lock
     * makes concurrent reversals of one transfer take turns: the second one sees REVERSED.
     *
     * <p>The status can't be set first and the entry added later: the CHECK constraints require a
     * REVERSED payment to name its reversal entry and its operator in the same statement.
     *
     * @throws TransferNotFoundException if there is no such transfer
     * @throws InvalidStateTransitionException unless the transfer is POSTED
     * @throws InsufficientFundsException if the destination can't cover it; nothing is written
     * @throws AccountNotActiveException if either account is CLOSED; nothing is written
     */
    public Transfer reverse(DSLContext tx, UUID transferId, UUID operatorId) {
        PaymentsRecord payment = tx.selectFrom(PAYMENTS).where(PAYMENTS.ID.eq(transferId)).forNoKeyUpdate().fetchOne();
        if (payment == null) {
            throw new TransferNotFoundException();
        }
        PaymentStatus current = PaymentStatus.valueOf(payment.getStatus());
        if (!current.canBecome(PaymentStatus.REVERSED)) {
            throw new InvalidStateTransitionException(current, PaymentStatus.REVERSED);
        }
        UUID reversalEntryId = ledger.reverse(tx, payment.getJournalEntryId(), operatorId).entryId();
        // Conditional on the expected status, as every transition is (DESIGN §4.3); under the row lock it always matches.
        PaymentsRecord reversed = tx.update(PAYMENTS)
                .set(PAYMENTS.STATUS, PaymentStatus.REVERSED.name())
                .set(PAYMENTS.REVERSAL_ENTRY_ID, reversalEntryId)
                .set(PAYMENTS.REVERSED_BY, operatorId)
                .set(PAYMENTS.UPDATED_AT, DSL.currentOffsetDateTime())
                .where(PAYMENTS.ID.eq(transferId))
                .and(PAYMENTS.STATUS.eq(current.name()))
                .returning()
                .fetchOne();
        if (reversed == null) {
            throw new IllegalStateException("payment " + transferId + " changed while its row was locked");
        }
        Transfer transfer = toTransfer(reversed);
        outbox.append(tx, "transfer", transfer.id(), "transfer.reversed", eventPayload(transfer, decisionOf(reversed)));
        faults.at(REVERSAL_BEFORE_COMMIT);
        return transfer;
    }

    /** A transfer the caller created. */
    public Optional<Transfer> findForCaller(DSLContext db, UUID transferId, UUID callerId) {
        return db.selectFrom(PAYMENTS)
                .where(PAYMENTS.ID.eq(transferId))
                .and(PAYMENTS.CALLER_ID.eq(callerId))
                .fetchOptional(TransferService::toTransfer);
    }

    /** Any transfer; for operators. */
    public Optional<Transfer> findAny(DSLContext db, UUID transferId) {
        return db.selectFrom(PAYMENTS).where(PAYMENTS.ID.eq(transferId)).fetchOptional(TransferService::toTransfer);
    }

    /**
     * Payment ids for the journal entries on one statement page. One query for the whole page.
     * FUNDING entries have no payment, so they are absent from the map. V5 unique indexes cover
     * both {@code journal_entry_id} and {@code reversal_entry_id}.
     */
    public Map<UUID, UUID> transferIdsByEntry(DSLContext db, Collection<UUID> entryIds) {
        if (entryIds.isEmpty()) {
            return Map.of();
        }
        Set<UUID> wanted = Set.copyOf(entryIds);
        Map<UUID, UUID> found = new HashMap<>();
        db.select(PAYMENTS.ID, PAYMENTS.JOURNAL_ENTRY_ID, PAYMENTS.REVERSAL_ENTRY_ID)
                .from(PAYMENTS)
                .where(PAYMENTS.JOURNAL_ENTRY_ID.in(wanted).or(PAYMENTS.REVERSAL_ENTRY_ID.in(wanted)))
                .forEach(row -> {
                    UUID paymentId = row.get(PAYMENTS.ID);
                    UUID posted = row.get(PAYMENTS.JOURNAL_ENTRY_ID);
                    UUID reversed = row.get(PAYMENTS.REVERSAL_ENTRY_ID);
                    if (posted != null && wanted.contains(posted)) {
                        found.put(posted, paymentId);
                    }
                    if (reversed != null && wanted.contains(reversed)) {
                        found.put(reversed, paymentId);
                    }
                });
        return found;
    }

    private Transfer store(
            DSLContext tx, TransferCommand command, PaymentStatus status, DeclineReason declineReason, UUID entryId,
            Decision decision, String eventType) {
        // payments_one_per_key is the permanent backstop (V5): a key whose snapshot was purged
        // becomes 409 IDEMPOTENCY_KEY_EXPIRED here, and the savepoint keeps the transaction usable.
        tx.execute("SAVEPOINT payment_backstop");
        PaymentsRecord payment;
        try {
            payment = tx.insertInto(PAYMENTS)
                    .set(PAYMENTS.ID, UUID.randomUUID())
                    .set(PAYMENTS.CALLER_ID, command.callerId())
                    .set(PAYMENTS.IDEMPOTENCY_KEY, command.idempotencyKey())
                    .set(PAYMENTS.SOURCE_ACCOUNT_ID, command.source())
                    .set(PAYMENTS.DEST_ACCOUNT_ID, command.destination())
                    .set(PAYMENTS.CURRENCY, command.amount().money().currency().getCurrencyCode())
                    .set(PAYMENTS.AMOUNT_MINOR, command.amount().money().minor())
                    .set(PAYMENTS.REFERENCE, command.reference())
                    .set(PAYMENTS.STATUS, status.name())
                    .set(PAYMENTS.DECLINE_REASON, declineReason == null ? null : declineReason.name())
                    .set(PAYMENTS.JOURNAL_ENTRY_ID, entryId)
                    .set(PAYMENTS.FRAUD_RULESET, decision.rulesetVersion())
                    .set(PAYMENTS.FRAUD_OUTCOME, decision.outcome().name())
                    .set(PAYMENTS.FRAUD_REASONS, reasonNames(decision))
                    .returning()
                    .fetchSingle();
        } catch (DataAccessException e) {
            if (!UniqueViolation.matches(e, "payments_one_per_key")) {
                throw e;
            }
            tx.execute("ROLLBACK TO SAVEPOINT payment_backstop");
            UUID id = tx.select(PAYMENTS.ID).from(PAYMENTS)
                    .where(PAYMENTS.CALLER_ID.eq(command.callerId()))
                    .and(PAYMENTS.IDEMPOTENCY_KEY.eq(command.idempotencyKey()))
                    .fetchOne(PAYMENTS.ID);
            throw IdempotencyKeyExpiredException.transfer(id);
        }
        tx.execute("RELEASE SAVEPOINT payment_backstop");
        Transfer transfer = toTransfer(payment);
        outbox.append(tx, "transfer", transfer.id(), eventType, eventPayload(transfer, decision));
        faults.at(BEFORE_COMMIT);
        return transfer;
    }

    private Transfer finishReview(
            DSLContext tx, PaymentsRecord payment, PaymentStatus status, DeclineReason declineReason, UUID entryId,
            Decision screened, String eventType, UUID operatorId, String reviewDecision, String note) {
        PaymentsRecord updated = tx.update(PAYMENTS)
                .set(PAYMENTS.STATUS, status.name())
                .set(PAYMENTS.DECLINE_REASON, declineReason == null ? null : declineReason.name())
                .set(PAYMENTS.JOURNAL_ENTRY_ID, entryId)
                .set(PAYMENTS.REVIEWED_BY, operatorId)
                .set(PAYMENTS.REVIEWED_AT, DSL.currentOffsetDateTime())
                .set(PAYMENTS.REVIEW_DECISION, reviewDecision)
                .set(PAYMENTS.REVIEW_NOTE, note)
                .set(PAYMENTS.UPDATED_AT, DSL.currentOffsetDateTime())
                .where(PAYMENTS.ID.eq(payment.getId()))
                .and(PAYMENTS.STATUS.eq(PaymentStatus.REVIEW_REQUIRED.name()))
                .returning()
                .fetchOne();
        if (updated == null) {
            throw new IllegalStateException("payment " + payment.getId() + " changed while its row was locked");
        }
        Transfer transfer = toTransfer(updated);
        outbox.append(tx, "transfer", transfer.id(), eventType, eventPayload(transfer, screened));
        faults.at(BEFORE_COMMIT);
        return transfer;
    }

    private static JournalEntryRequest entry(TransferCommand command) {
        Money money = command.amount().money();
        return new JournalEntryRequest(EntryKind.TRANSFER, money.currency(), null, List.of(
                new Posting(command.source(), money.negate()),
                new Posting(command.destination(), money)), command.callerId());
    }

    /** Rebuilds the original request so approval posts the same entry the transfer would have. */
    private static TransferCommand commandFrom(PaymentsRecord payment) {
        return new TransferCommand(
                payment.getCallerId(),
                payment.getIdempotencyKey(),
                payment.getSourceAccountId(),
                payment.getDestAccountId(),
                TransferAmount.of(payment.getAmountMinor(), SupportedCurrencies.parse(payment.getCurrency().trim())),
                payment.getReference());
    }

    /** Stored outcome for payments written before screening existed (V10). */
    static final String UNSCREENED = "UNSCREENED";

    /** The decision stored at screening time, or null for a payment older than screening (UNSCREENED). */
    private static Decision decisionOf(PaymentsRecord row) {
        if (row.getFraudOutcome() == null || UNSCREENED.equals(row.getFraudOutcome())) {
            return null;
        }
        String[] codes = row.getFraudReasons();
        List<ReasonCode> reasons = codes == null
                ? List.of()
                : java.util.Arrays.stream(codes).map(ReasonCode::valueOf).toList();
        return new Decision(row.getFraudRuleset(), Outcome.valueOf(row.getFraudOutcome()), reasons);
    }

    private static String[] reasonNames(Decision decision) {
        return decision.reasons().stream().map(Enum::name).toArray(String[]::new);
    }

    private static Transfer toTransfer(PaymentsRecord row) {
        return new Transfer(row.getId(), row.getCallerId(), PaymentStatus.valueOf(row.getStatus()),
                row.getDeclineReason() == null ? null : DeclineReason.valueOf(row.getDeclineReason()),
                row.getSourceAccountId(), row.getDestAccountId(), row.getAmountMinor(), row.getCurrency(),
                row.getReference(), row.getCreatedAt(),
                row.getReviewedBy(), row.getReviewedAt(), row.getReviewDecision(), row.getReviewNote());
    }

    /**
     * What consumers need, and no free text: the reference stays out of the event stream. A null
     * decision is a payment older than screening: outcome UNSCREENED, no ruleset, no reasons.
     */
    private String eventPayload(Transfer transfer, Decision decision) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("transferId", transfer.id().toString());
        payload.put("status", transfer.status().name());
        payload.put("declineReason", transfer.declineReason() == null ? null : transfer.declineReason().name());
        payload.put("sourceAccountId", transfer.source().toString());
        payload.put("destinationAccountId", transfer.destination().toString());
        payload.put("amountMinor", transfer.amountMinor());
        payload.put("currency", transfer.currency());
        payload.put("createdAt", DateTimeFormatter.ISO_INSTANT.format(transfer.createdAt().toInstant()));
        payload.put("fraudRuleset", decision == null ? null : decision.rulesetVersion());
        payload.put("fraudOutcome", decision == null ? UNSCREENED : decision.outcome().name());
        payload.put("fraudReasons", decision == null ? List.of() : decision.reasons().stream().map(Enum::name).toList());
        try {
            return json.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }
}
