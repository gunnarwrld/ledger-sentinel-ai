-- Permanent idempotency backstops (issue #10). Snapshots in idempotency_keys expire; these do not.
-- A purged key must not fund an account twice or open a second account. Transfers already have
-- payments_one_per_key (V5).

CREATE TABLE fundings (
  journal_entry_id uuid PRIMARY KEY REFERENCES journal_entries (id),
  operator_id      uuid NOT NULL REFERENCES callers (id),
  idempotency_key  text NOT NULL,
  account_id       uuid NOT NULL REFERENCES accounts (id),
  amount_minor     bigint NOT NULL CONSTRAINT fundings_amount_positive CHECK (amount_minor > 0),
  created_at       timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT fundings_one_per_key UNIQUE (operator_id, idempotency_key)
);

-- Append-only, like the journal. Reuses ledger_reject_change() from V2 (SQLSTATE 42501).
CREATE TRIGGER fundings_append_only
  BEFORE UPDATE OR DELETE ON fundings
  FOR EACH ROW EXECUTE FUNCTION ledger_reject_change();

CREATE TRIGGER fundings_no_truncate
  BEFORE TRUNCATE ON fundings
  FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_change();

-- NULL keys stay distinct, so accounts opened outside the API (no key) are unaffected.
ALTER TABLE accounts
  ADD COLUMN opening_idempotency_key text,
  ADD CONSTRAINT accounts_one_per_opening_key UNIQUE (owner_id, opening_idempotency_key);

CREATE INDEX idempotency_keys_expires_idx ON idempotency_keys (expires_at);

-- Nothing has been purged yet, so every API funding and account opening still has its snapshot.
-- The customer posting is the positive one; the SYSTEM funding account is the other side.
INSERT INTO fundings (journal_entry_id, operator_id, idempotency_key, account_id, amount_minor, created_at)
SELECT k.resource_id, k.caller_id, k.idempotency_key, p.account_id, p.amount_minor, e.created_at
FROM idempotency_keys k
JOIN journal_entries e ON e.id = k.resource_id
JOIN postings p ON p.journal_entry_id = k.resource_id
WHERE k.operation = 'funding.create'
  AND k.response_status IS NOT NULL
  AND p.amount_minor > 0
  AND p.account_id <> '00000000-0000-0000-0000-000000000001';

UPDATE accounts a
SET opening_idempotency_key = k.idempotency_key
FROM idempotency_keys k
WHERE k.operation = 'account.create'
  AND k.response_status IS NOT NULL
  AND k.resource_id = a.id;

-- The FUNDING entries that no snapshot names, so V8 could not key them: written outside the API,
-- they never had a key to protect. Recorded by id, once, so a later check can tell them from a
-- funding whose fundings row went missing (a snapshot purged since V8 can no longer tell). Append-only.
CREATE TABLE fundings_without_key (
  journal_entry_id uuid PRIMARY KEY REFERENCES journal_entries (id)
);

CREATE TRIGGER fundings_without_key_append_only
  BEFORE UPDATE OR DELETE ON fundings_without_key
  FOR EACH ROW EXECUTE FUNCTION ledger_reject_change();

CREATE TRIGGER fundings_without_key_no_truncate
  BEFORE TRUNCATE ON fundings_without_key
  FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_change();

INSERT INTO fundings_without_key (journal_entry_id)
SELECT e.id
FROM journal_entries e
WHERE e.kind = 'FUNDING'
  AND NOT EXISTS (SELECT 1 FROM fundings f WHERE f.journal_entry_id = e.id)
  AND NOT EXISTS (SELECT 1 FROM idempotency_keys k WHERE k.operation = 'funding.create' AND k.resource_id = e.id);

-- A writer older than V8 records a funding or an opening only in its snapshot and answers a retry
-- from the snapshot alone. Once purge has deleted a snapshot, such a writer would claim the key again
-- and move money twice. This check closes that for every writer, old or new: at commit, a snapshot
-- created in this transaction may not reuse a key whose permanent backstop belongs to another
-- resource. It is deferred so that this version's writers, which look the backstop up before any
-- write and roll back with 409 IDEMPOTENCY_KEY_EXPIRED, never reach it. A first use of a key, and a
-- replay that finds its snapshot (ON CONFLICT DO NOTHING inserts nothing), are unaffected.
CREATE FUNCTION idempotency_key_not_expired() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
  created uuid;
BEGIN
  SELECT k.resource_id INTO created
  FROM idempotency_keys k
  WHERE k.caller_id = NEW.caller_id AND k.operation = NEW.operation AND k.idempotency_key = NEW.idempotency_key;
  IF NEW.operation = 'funding.create' AND EXISTS (
       SELECT 1 FROM fundings f
       WHERE f.operator_id = NEW.caller_id AND f.idempotency_key = NEW.idempotency_key
         AND f.journal_entry_id IS DISTINCT FROM created)
  OR NEW.operation = 'account.create' AND EXISTS (
       SELECT 1 FROM accounts a
       WHERE a.owner_id = NEW.caller_id AND a.opening_idempotency_key = NEW.idempotency_key
         AND a.id IS DISTINCT FROM created) THEN
    RAISE EXCEPTION 'idempotency key already used for %; its snapshot has expired', NEW.operation
      USING ERRCODE = 'unique_violation', CONSTRAINT = 'idempotency_key_expired';
  END IF;
  RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER idempotency_key_not_expired
  AFTER INSERT ON idempotency_keys
  DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW EXECUTE FUNCTION idempotency_key_not_expired();

-- The API records and checks fundings as the runtime role (ADR 0011). New columns on accounts are
-- covered by V7's table-level SELECT and INSERT. Purging runs as the migration user, not the API.
GRANT SELECT, INSERT ON fundings TO ${appRole};

-- Purge stays off until an operator enables it, after every writer runs this version: an older
-- binary writes only the snapshot, so purge reconciles it into a backstop before deleting it.
-- One row (enabled) or none (disabled). Each purge batch holds this row FOR SHARE, so disabling
-- waits for a running batch and no batch starts after it. The runtime role has no access.
CREATE TABLE idempotency_purge_gate (
  singleton  boolean PRIMARY KEY DEFAULT true CONSTRAINT idempotency_purge_gate_one_row CHECK (singleton),
  enabled_at timestamptz NOT NULL DEFAULT now()
);
