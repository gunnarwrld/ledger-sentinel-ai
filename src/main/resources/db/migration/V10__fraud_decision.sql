-- The screening decision is stored on the payment, in the same transaction as the payment itself.
-- fraud_outcome is what the rules returned. Later operator review can move status to POSTED or
-- DECLINED; these columns stay as they were at screening time.
--
-- Staged so that a database with payments can upgrade: the columns start nullable, payments written
-- before screening existed are marked UNSCREENED (ruleset 'none', no reasons), and only then do the
-- columns become NOT NULL. UNSCREENED is for those historical rows only: an INSERT that claims it is
-- refused, so every new payment carries a real decision.
--
-- V5 allows a REVIEW_REQUIRED payment (held: no journal entry, no decline reason). The transfer API
-- never wrote one before screening, but imported or hand-written rows can exist. Such a row stays
-- REVIEW_REQUIRED and becomes UNSCREENED like every other old row: no screening evidence is invented,
-- no money moves, and an operator still approves or declines it through the review endpoint.
ALTER TABLE payments
  ADD COLUMN fraud_ruleset text,
  ADD COLUMN fraud_outcome text,
  ADD COLUMN fraud_reasons text[];

UPDATE payments
   SET fraud_ruleset = 'none', fraud_outcome = 'UNSCREENED', fraud_reasons = '{}'
 WHERE fraud_outcome IS NULL;

ALTER TABLE payments
  ALTER COLUMN fraud_ruleset SET NOT NULL,
  ALTER COLUMN fraud_outcome SET NOT NULL,
  ALTER COLUMN fraud_reasons SET NOT NULL,
  ADD CONSTRAINT payments_fraud_outcome_known
    CHECK (fraud_outcome IN ('APPROVE', 'REVIEW', 'DECLINE', 'UNSCREENED')),
  ADD CONSTRAINT payments_unscreened_has_no_ruleset
    CHECK ((fraud_outcome = 'UNSCREENED') = (fraud_ruleset = 'none')),
  ADD CONSTRAINT payments_fraud_reasons_known
    CHECK (fraud_reasons <@ ARRAY[
      'AMOUNT_THRESHOLD', 'VELOCITY_WINDOW', 'DAILY_SUM',
      'NEW_DESTINATION', 'AMOUNT_LIMIT', 'VELOCITY_UNAVAILABLE'
    ]::text[]),
  ADD CONSTRAINT payments_fraud_reasons_match_outcome
    CHECK ((fraud_outcome IN ('APPROVE', 'UNSCREENED')) = (cardinality(fraud_reasons) = 0)),
  ADD CONSTRAINT payments_review_was_screened_review
    CHECK (status <> 'REVIEW_REQUIRED' OR fraud_outcome IN ('REVIEW', 'UNSCREENED')),
  ADD CONSTRAINT payments_fraud_decline_is_risk
    CHECK (fraud_outcome <> 'DECLINE' OR (status = 'DECLINED' AND decline_reason = 'RISK_DECLINED'));

CREATE FUNCTION payments_refuse_unscreened_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'payments: new payments must carry a screening decision (UNSCREENED is for rows older than V10)'
    USING ERRCODE = 'check_violation';
END;
$$;

CREATE TRIGGER payments_screened_on_insert
  BEFORE INSERT ON payments
  FOR EACH ROW WHEN (NEW.fraud_outcome = 'UNSCREENED')
  EXECUTE FUNCTION payments_refuse_unscreened_insert();

-- Operator review (TransferService.review) moves REVIEW_REQUIRED to POSTED or DECLINED, which also
-- writes the decline reason or the journal entry. V7 granted only the reversal columns.
GRANT UPDATE (decline_reason, journal_entry_id) ON payments TO ${appRole};
