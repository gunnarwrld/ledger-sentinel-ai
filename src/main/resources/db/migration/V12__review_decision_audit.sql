-- Durable operator review attribution. The idempotency snapshot can expire; these columns stay.
-- review_decision is what the operator sent (APPROVE or DECLINE), even when APPROVE later stores
-- DECLINED because funds or account status refused the post.
ALTER TABLE payments
  ADD COLUMN reviewed_by uuid REFERENCES callers (id),
  ADD COLUMN reviewed_at timestamptz,
  ADD COLUMN review_decision text
    CONSTRAINT payments_review_decision_known CHECK (review_decision IN ('APPROVE', 'DECLINE')),
  ADD COLUMN review_note varchar(500);

ALTER TABLE payments
  ADD CONSTRAINT payments_review_attribution_together
    CHECK ((reviewed_by IS NULL) = (reviewed_at IS NULL)
       AND (reviewed_by IS NULL) = (review_decision IS NULL)),
  ADD CONSTRAINT payments_review_note_needs_decision
    CHECK (review_note IS NULL OR reviewed_by IS NOT NULL);

CREATE FUNCTION payments_review_written_once() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
  IF OLD.reviewed_at IS NOT NULL AND (
        NEW.reviewed_by IS DISTINCT FROM OLD.reviewed_by
        OR NEW.reviewed_at IS DISTINCT FROM OLD.reviewed_at
        OR NEW.review_decision IS DISTINCT FROM OLD.review_decision
        OR NEW.review_note IS DISTINCT FROM OLD.review_note) THEN
    RAISE EXCEPTION 'payments: review metadata is written once'
      USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END;
$$;

CREATE TRIGGER payments_review_written_once
  BEFORE UPDATE ON payments
  FOR EACH ROW
  EXECUTE FUNCTION payments_review_written_once();

GRANT UPDATE (reviewed_by, reviewed_at, review_decision, review_note) ON payments TO ${appRole};
