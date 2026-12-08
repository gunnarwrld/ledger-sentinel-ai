-- The screening decision is stored on the payment, in the same transaction as the payment itself.
-- fraud_outcome is what the rules returned. Later operator review can move status to POSTED or
-- DECLINED; these columns stay as they were at screening time.
ALTER TABLE payments
  ADD COLUMN fraud_ruleset text NOT NULL,
  ADD COLUMN fraud_outcome text NOT NULL,
  ADD COLUMN fraud_reasons text[] NOT NULL,
  ADD CONSTRAINT payments_fraud_outcome_known
    CHECK (fraud_outcome IN ('APPROVE', 'REVIEW', 'DECLINE')),
  ADD CONSTRAINT payments_fraud_reasons_known
    CHECK (fraud_reasons <@ ARRAY[
      'AMOUNT_THRESHOLD', 'VELOCITY_WINDOW', 'DAILY_SUM',
      'NEW_DESTINATION', 'AMOUNT_LIMIT', 'VELOCITY_UNAVAILABLE'
    ]::text[]),
  ADD CONSTRAINT payments_fraud_reasons_match_outcome
    CHECK ((fraud_outcome = 'APPROVE') = (cardinality(fraud_reasons) = 0)),
  ADD CONSTRAINT payments_review_was_screened_review
    CHECK (status <> 'REVIEW_REQUIRED' OR fraud_outcome = 'REVIEW'),
  ADD CONSTRAINT payments_fraud_decline_is_risk
    CHECK (fraud_outcome <> 'DECLINE' OR (status = 'DECLINED' AND decline_reason = 'RISK_DECLINED'));
