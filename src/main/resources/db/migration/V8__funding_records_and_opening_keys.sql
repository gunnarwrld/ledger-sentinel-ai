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

-- The API records and checks fundings as the runtime role (ADR 0011). New columns on accounts are
-- covered by V7's table-level SELECT and INSERT. Purging runs as the migration user, not the API.
GRANT SELECT, INSERT ON fundings TO ${appRole};

-- Purge stays off until an operator enables it, after every writer runs this version: an older
-- binary writes only the snapshot, so purging it would remove the only record of the key.
-- One row (enabled) or none (disabled). The runtime role has no access.
CREATE TABLE idempotency_purge_gate (
  singleton  boolean PRIMARY KEY DEFAULT true CONSTRAINT idempotency_purge_gate_one_row CHECK (singleton),
  enabled_at timestamptz NOT NULL DEFAULT now()
);
