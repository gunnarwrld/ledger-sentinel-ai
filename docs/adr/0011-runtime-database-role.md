# ADR 0011: The API connects as `payments_app`, not as the table owner

- **Status:** Accepted. Specified by issue #9.
- **Date:** 2026-12-08

## Context

Compose's `POSTGRES_USER` (`payments`) is a superuser, and the application connected as that user.
The table owner can `ALTER TABLE postings DISABLE TRIGGER postings_append_only` and then rewrite
history. That right cannot be revoked from the owner. The append-only triggers only stop roles that
do not own the tables.

## Decision

- The runtime role is `payments_app`. It is created outside Flyway (roles are cluster-wide): Compose's
  init script, the test containers, and jOOQ code generation. V7 only grants.
- Grants are the statements the application runs: `SELECT` on `callers`; `SELECT` and `INSERT` on
  `accounts`, `journal_entries`, `postings`, `payments`, `idempotency_keys` and `outbox_events`;
  `UPDATE` of `accounts(balance_minor, updated_at)`, `payments(status, reversal_entry_id, reversed_by, updated_at)`
  and `idempotency_keys(response_status, response_body, resource_id)`; `USAGE` and `SELECT` on sequences
  so identity columns can insert. No `DELETE`, `TRUNCATE`, `TRIGGER` or `REFERENCES`, and no access to
  `flyway_schema_history`.
- `serve` uses `DB_USER` (default `payments_app`). `migrate` and `create-caller` use
  `DB_MIGRATION_USER` / `DB_MIGRATION_PASSWORD`, which fall back to the runtime credentials.
  `create-caller` stays on the owner because the runtime role cannot insert into `callers`.
- At startup, `serve` refuses a superuser or the owner of `journal_entries` unless
  `ALLOW_PRIVILEGED_DB_USER=true`. If PostgreSQL cannot be queried, the process still starts (liveness
  answers) but no database traffic is allowed: `RuntimeDbUserGate` keeps `/v1` at 503
  `DEPENDENCY_UNAVAILABLE` and readiness at 503, and reruns the check on the next probe or request.
  The same holds while `journal_entries` does not exist (the schema is not migrated yet): there is no
  owner to compare with, and the login that migrates later may be the runtime login itself.
  Once it passes, traffic flows; if it refuses the user after recovery, traffic stays blocked until
  restart and the refusal is logged with the user's name.

## Consequences

- A stolen API database password cannot disable a guard trigger, edit a posting, or change a balance
  except through the column updates the ledger itself performs.
- Local `migrate` and `create-caller` need the owner credentials (`payments` on Compose). An existing
  data volume does not re-run the init script. On a database with data, create `payments_app` in place
  (`CREATE ROLE payments_app LOGIN PASSWORD …`) before running V7; never delete the volume to get it.
- Later migrations that add tables must grant to `payments_app` themselves. V7 does not set default
  privileges.
- `${appRole}` is a Flyway placeholder. Migrations must not contain any other `${`.

## Alternatives

| Option | Why not |
|---|---|
| Connect as the owner and rely on the triggers | The owner can disable the triggers. Ownership cannot be revoked |
| Create the role inside a Flyway migration | Roles are cluster-wide and `CREATE ROLE` cannot run in Flyway's transaction |
| Give `payments_app` `INSERT` on `callers` | Creating a caller is an admin action; the API only needs to look keys up |

## Explain-back (student)

- Why is revoking `UPDATE` and `DELETE` from the table owner not enough?
- Why does `create-caller` use the migration user while the API is only granted `SELECT` on `callers`?
