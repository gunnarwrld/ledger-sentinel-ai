-- Who posted each journal entry (threat T7). Fundings used to name their operator only in the
-- 7-day idempotency snapshot; the journal keeps the actor after that snapshot is purged.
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

-- New rows must name an actor. NOT VALID leaves pre-V11 FUNDING rows that could not be back-filled.
ALTER TABLE journal_entries
  ADD CONSTRAINT journal_entries_actor_required CHECK (actor_id IS NOT NULL) NOT VALID;

CREATE INDEX journal_entries_actor_created_idx ON journal_entries (actor_id, created_at);
