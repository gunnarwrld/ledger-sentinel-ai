-- Who posted each journal entry (threat T7). Fundings used to name their operator only in the
-- 7-day idempotency snapshot; the journal keeps the actor after that snapshot is purged.

-- Every writer is stopped for this migration (README). A server older than V8 that wrote after V8
-- recorded its fundings and account openings only in their snapshots. Turn those into their
-- backstops now, as enable-idempotency-purge would, so I11 holds without waiting for purge.
INSERT INTO fundings (journal_entry_id, operator_id, idempotency_key, account_id, amount_minor, created_at)
SELECT k.resource_id, k.caller_id, k.idempotency_key, p.account_id, p.amount_minor, e.created_at
FROM idempotency_keys k
JOIN journal_entries e ON e.id = k.resource_id
JOIN postings p ON p.journal_entry_id = k.resource_id
WHERE k.operation = 'funding.create'
  AND k.response_status IS NOT NULL
  AND p.amount_minor > 0
  AND p.account_id <> '00000000-0000-0000-0000-000000000001'
ON CONFLICT DO NOTHING;

UPDATE accounts a
SET opening_idempotency_key = k.idempotency_key
FROM idempotency_keys k
WHERE k.operation = 'account.create'
  AND k.response_status IS NOT NULL
  AND k.resource_id = a.id
  AND a.opening_idempotency_key IS NULL;

ALTER TABLE journal_entries ADD COLUMN actor_id uuid REFERENCES callers (id);

-- Back-fill what the payment row already says. The append-only trigger blocks UPDATE, so it is
-- disabled for this migration only and re-enabled in the same transaction. Old FUNDING rows stay
-- NULL: before V11 the journal recorded no actor. A funding's operator stays in fundings.operator_id
-- (V8); a FUNDING entry written outside the API before V8 has no fundings row and no known operator.
ALTER TABLE journal_entries DISABLE TRIGGER journal_entries_append_only;

UPDATE journal_entries e
SET actor_id = p.caller_id
FROM payments p
WHERE p.journal_entry_id = e.id
  AND e.kind = 'TRANSFER'
  AND e.actor_id IS NULL;

UPDATE journal_entries e
SET actor_id = p.reversed_by
FROM payments p
WHERE p.reversal_entry_id = e.id
  AND e.kind = 'REVERSAL'
  AND e.actor_id IS NULL;

ALTER TABLE journal_entries ENABLE TRIGGER journal_entries_append_only;

-- The entries left without an actor (fundings from before V11, entries written outside the API).
-- Recorded by id, so I9b exempts exactly these and nothing posted later, whatever its timestamp
-- says. Append-only.
CREATE TABLE journal_entries_without_actor (
  journal_entry_id uuid PRIMARY KEY REFERENCES journal_entries (id)
);

CREATE TRIGGER journal_entries_without_actor_append_only
  BEFORE UPDATE OR DELETE ON journal_entries_without_actor
  FOR EACH ROW EXECUTE FUNCTION ledger_reject_change();

CREATE TRIGGER journal_entries_without_actor_no_truncate
  BEFORE TRUNCATE ON journal_entries_without_actor
  FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_change();

INSERT INTO journal_entries_without_actor (journal_entry_id)
SELECT id FROM journal_entries WHERE actor_id IS NULL;

-- New rows must name an actor. NOT VALID leaves pre-V11 FUNDING rows that could not be back-filled.
ALTER TABLE journal_entries
  ADD CONSTRAINT journal_entries_actor_required CHECK (actor_id IS NOT NULL) NOT VALID;

CREATE INDEX journal_entries_actor_created_idx ON journal_entries (actor_id, created_at);
