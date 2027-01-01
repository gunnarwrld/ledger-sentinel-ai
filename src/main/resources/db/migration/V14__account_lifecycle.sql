-- Account freeze, unfreeze and close, with an append-only audit trail.
-- Run check-invariants before migrating: a CLOSED account that still holds money will fail
-- accounts_closed_requires_zero_balance and stop this migration.
-- Posting updates balance_minor and updated_at, never status. Status changes update status and
-- updated_at, never the balance. The CHECK is evaluated at the end of each statement.

ALTER TABLE accounts
  ADD CONSTRAINT accounts_closed_requires_zero_balance
    CHECK (status <> 'CLOSED' OR balance_minor = 0),
  ADD CONSTRAINT accounts_system_always_active
    CHECK (kind <> 'SYSTEM' OR status = 'ACTIVE');

CREATE TABLE account_status_events (
  id               uuid PRIMARY KEY,
  -- The order of the changes. The row is written while the account is locked, so this number can't
  -- run against the real order; the start time of a transaction that had to wait for the lock can.
  seq              bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
  account_id       uuid NOT NULL REFERENCES accounts (id),
  previous_status  text NOT NULL
                     CONSTRAINT account_status_events_previous_known
                     CHECK (previous_status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
  new_status       text NOT NULL
                     CONSTRAINT account_status_events_new_known
                     CHECK (new_status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
  reason           text NOT NULL
                     CONSTRAINT account_status_events_reason_length CHECK (char_length(reason) BETWEEN 1 AND 200),
  actor_id         uuid NOT NULL REFERENCES callers (id),
  created_at       timestamptz NOT NULL DEFAULT clock_timestamp(),
  CONSTRAINT account_status_events_changed CHECK (previous_status <> new_status)
);

CREATE INDEX account_status_events_account_idx ON account_status_events (account_id, seq);

CREATE TRIGGER account_status_events_append_only
  BEFORE UPDATE OR DELETE ON account_status_events
  FOR EACH ROW EXECUTE FUNCTION ledger_reject_change();

CREATE TRIGGER account_status_events_no_truncate
  BEFORE TRUNCATE ON account_status_events
  FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_change();

GRANT UPDATE (status) ON accounts TO ${appRole};
GRANT SELECT, INSERT ON account_status_events TO ${appRole};
