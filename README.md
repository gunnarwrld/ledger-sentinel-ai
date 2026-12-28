# ledger-sentinel-ai

[![CI](https://github.com/gunnarwrld/ledger-sentinel-ai/actions/workflows/ci.yml/badge.svg)](https://github.com/gunnarwrld/ledger-sentinel-ai/actions/workflows/ci.yml)

A Java 21 portfolio project: internal account-to-account transfers on a double-entry ledger, with
idempotent APIs and safe concurrency. **Synthetic data only. Not a real payment system.** The code and
docs use the working name `payments-lab`.

**Built and verified (Phases 1–3 of 6):** the ledger core, API keys and account reads, idempotent account opening
and fundings, transfers with concurrency proofs, operator reversals, model-based runs (50 seeds ×
200 random operations checked against a model), and the outbox relay. Transfers write an event in
the same transaction as the payment. A relay publishes those rows at least once; the consumer
applies each event once. That is at-least-once delivery, not exactly-once. Crash points C1–C6 are
covered by `scripts/outbox-crash.sh`. `serve` runs the relay and consumer (`OUTBOX_RELAY_ENABLED=false`
turns them off).

**Phase 4 is in the tree:** deterministic fraud rules (`APPROVE`, `REVIEW`, `DECLINE`) with a Redis
sliding-window velocity counter, decisions stored on the payment, and operator review. See
[docs/fraud-rules.md](docs/fraud-rules.md) and [ADR 0013](docs/adr/0013-redis-outage-routes-velocity-to-review.md).

**Planned, not built yet:** operations and security hardening (Phase 5), benchmarks and local
Kubernetes (Phase 6). The fraud rules are deterministic. A later learned model is described in
`docs/fraud-rules.md` and is not built.

[PROGRESS.md](PROGRESS.md) has what is implemented and verified, with the evidence, and says who wrote
and decided what.

## Documentation

| Document | What it covers |
|---|---|
| [docs/DESIGN.md](docs/DESIGN.md) | Architecture, invariants, schema, phases, open decisions |
| [docs/api/openapi.yaml](docs/api/openapi.yaml) | API contract (implemented and planned operations) |
| [docs/threat-model.md](docs/threat-model.md) | Assets, trust boundaries, STRIDE threats with status |
| [docs/test-matrix.md](docs/test-matrix.md) | Requirement → spec → verified or planned |
| [docs/adr/](docs/adr/) | Architecture decision records |

## Prerequisites

- JDK 21 (for example `brew install openjdk@21`)
- Docker running. Compiling needs it too: jOOQ classes are generated from a real PostgreSQL
  ([ADR 0002](docs/adr/0002-jooq-codegen-from-real-postgres.md)).

Point Gradle at JDK 21 (Homebrew path shown):

```bash
export JAVA_HOME="$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home"
```

## Build and test

```bash
./gradlew test
```

```bash
./gradlew integrationTest
```

`test` runs fast unit specs. `integrationTest` runs specs against real PostgreSQL 18 and Redis 8
containers and a real Jetty server. `./gradlew build` runs both.

## Run locally

```bash
docker compose up -d --wait
```

The Compose user `payments` is a superuser and owns the tables. It is only for migrations and
`create-caller`. The API connects as `payments_app`, created by `docker/postgres-init/01-app-role.sql`.
That script runs only when the data directory is empty. On a volume created before this role existed,
create the role in place before `migrate` (V7 grants to it), and keep the data:

```bash
docker compose exec postgres psql -U payments -d payments \
  -c "CREATE ROLE payments_app LOGIN PASSWORD 'payments-app-local-only'"
```

Deleting the volume (`docker compose down -v`) also works, but only for throwaway local data.

```bash
DB_MIGRATION_USER=payments DB_MIGRATION_PASSWORD=payments-local-only ./gradlew run --args=migrate
```

```bash
./gradlew run
```

```bash
curl -s localhost:8080/health/ready
```

Every `/v1` route needs an API key. Create a synthetic caller; the command prints its key once and
stores only a SHA-256 hash:

```bash
DB_MIGRATION_USER=payments DB_MIGRATION_PASSWORD=payments-local-only ./gradlew -q run --args="create-caller --role CUSTOMER --name alice"
```

Logs go to stderr, so stdout carries only the command's output. Don't run it where stdout is
collected as logs. Every POST needs an `Idempotency-Key`; repeating a request with the same key
returns the stored response instead of doing the work twice. Snapshots are kept for 7 days.
`./gradlew run --args=purge-idempotency` deletes the expired ones; the transfer, funding or account
they created stays, and a retry then gets `409 IDEMPOTENCY_KEY_EXPIRED`. Reversal snapshots are never
purged: no other record stops their key from reversing a second transfer. Purge connects as
`DB_MIGRATION_USER` and stays off until `./gradlew run --args=enable-idempotency-purge` has run, once
every server runs schema version 8 or later. `disable-idempotency-purge` waits for a running batch and
no batch starts after it. Rolling back to a server older than V8 after a purge stays safe for money: V8
refuses, at commit, any snapshot that reuses a key whose funding or account already exists, so such a
server's retry of a purged key fails instead of moving money again. A customer opens an account:

```bash
curl -s -H "Authorization: Bearer $API_KEY" -H "Idempotency-Key: $(uuidgen)" -H "Content-Type: application/json" -d '{"currency":"EUR"}' localhost:8080/v1/accounts
```

An operator (`--role OPERATOR`) funds it with `POST /v1/admin/fundings` and
`{"accountId": "…", "amountMinor": 2500, "currency": "EUR"}`. The owner moves money with
`POST /v1/transfers` and `{"sourceAccountId": "…", "destinationAccountId": "…", "amountMinor": 1000,
"currency": "EUR"}`; a refusal for lack of funds is `201` with `"status": "DECLINED"` (ADR 0009).
The owner reads the balance:

```bash
curl -s -H "Authorization: Bearer $API_KEY" localhost:8080/v1/accounts/$ACCOUNT_ID
```

Compose exposes PostgreSQL on `127.0.0.1:55432` and Redis on `127.0.0.1:56379` (non-default ports
to avoid clashing with other local services).

Configuration comes from environment variables; blank means unset. The defaults match Compose and
are for local use only.

| Variable | Default | Notes |
|---|---|---|
| `HTTP_BIND_ADDRESS` | `127.0.0.1` | Set `0.0.0.0` inside containers |
| `HTTP_PORT` | `8080` | `0` picks a free port |
| `DB_URL` | `jdbc:postgresql://localhost:55432/payments` | |
| `DB_USER` / `DB_PASSWORD` | `payments_app` / `payments-app-local-only` | Runtime connection. Never logged |
| `DB_MIGRATION_USER` / `DB_MIGRATION_PASSWORD` | same as `DB_USER` / `DB_PASSWORD` | `migrate`, `check-invariants` and `create-caller`. For Compose, `payments` and the Compose password |
| `ALLOW_PRIVILEGED_DB_USER` | `false` | `serve` refuses a superuser or the owner of `journal_entries` unless this is `true` |
| `DB_POOL_SIZE` | `10` | 1–100 |
| `REDIS_URL` | `redis://localhost:56379` | |

## Upgrading a database that has data

One procedure, from the version on `main` (schema V6) straight to this build. `migrate` applies every
pending migration it bundles (V7 to V11) in one run, and older builds cannot write correctly across
them: V10 makes the fraud columns mandatory (a build before V10 has its transfers refused, `23502`)
and V11 requires an actor on every journal entry (a build before V11 has every posting refused,
`23514`). So no older build may run against the database after step 8, and no build in between is
ever started.

The database (the one `DB_URL` names, `payments` below) is locked from step 2 until step 7 or 8:
nobody can connect to it, so nothing can be written to it. `migrate` and `check-invariants` run on a
copy, and a rollback opens the locked database again instead of restoring a backup over it. Every
SQL step below runs as a superuser (in Compose, `payments`), in `psql` connected to another database
on the same server (`postgres`), never to `payments` itself. You also need free disk for one more
copy of the database.

1. **Stop every writer.** Every `serve` process (it also runs the outbox worker), every scheduled
   `purge-idempotency`, and nobody running `create-caller`. Taking a server out of the load balancer
   is not enough; step 2 makes sure.
2. **Lock the database.** `ALTER DATABASE payments ALLOW_CONNECTIONS false;` then end the sessions
   still open:
   `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = 'payments' AND backend_type = 'client backend';`
   The lock holds when these two checks pass:
   `SELECT datallowconn FROM pg_database WHERE datname = 'payments';` returns `f`, and
   `SELECT usename, application_name, client_addr FROM pg_stat_activity WHERE datname = 'payments' AND backend_type = 'client backend';`
   returns no rows. From here no role can open a session on `payments`, superusers included.
   `CONNECTION LIMIT 0` or `REVOKE CONNECT` would not do: neither applies to a superuser, and on
   `main` the server logs in as the owner of the tables (`payments`, a superuser in Compose). The
   lock is stored in the catalog, so it stays if your session drops or the server restarts. If you
   lose your session before step 8, connect to `postgres` again, run the two checks, drop the copy
   if there is one (`DROP DATABASE IF EXISTS payments_upgrade;`) and go on from step 3. Step 8 says
   what to do if you lose it between its two renames.
3. **Copy, then back up the copy.** `CREATE DATABASE payments_upgrade TEMPLATE payments OWNER payments;`
   (name the owner of `payments`; `\l` shows it). If it reports other sessions on `payments`, run the
   two checks again and retry. The copy holds every write acknowledged before the lock; the locked
   `payments` stays as it is and is the restore point. Then back up the copy off the server:
   `pg_dump -Fc -d payments_upgrade`. `CREATE DATABASE` does not copy database-level `GRANT`s or
   `ALTER DATABASE … SET` values; `main` sets none, so apply to the copy any you added yourself.
4. **Create the runtime role** if the server does not have it yet: `CREATE ROLE payments_app LOGIN
   PASSWORD '…';` (V7 grants to it; see "Run locally").
5. **Migrate the copy with this build,** as the owner of the tables (in Compose, `payments` and its
   password):
   `DB_URL=jdbc:postgresql://…/payments_upgrade DB_MIGRATION_USER=… DB_MIGRATION_PASSWORD=… ./gradlew run --args=migrate`
   It logs the schema version; it must be 11. What it does to existing rows:
   - V8 records each funding and account opening from its snapshot, and lists by id the FUNDING
     entries no snapshot names (written outside the API, never keyed).
   - V10 marks old payments `UNSCREENED` (ruleset `none`, no reasons). A held `REVIEW_REQUIRED` payment
     stays held, with no screening evidence made up: an operator approves it (approval re-checks the
     source's owner and its funds) or declines it with `POST /v1/admin/reviews/{id}`.
   - V11 first records any funding or opening that an older server left only in its snapshot, then
     names the actor of old transfers and reversals from the payment row. Old fundings keep no actor
     (their operator stays in `fundings`); V11 lists by id every entry left without one.
6. **Check the copy** with the same three variables; it must print nothing and exit 0:
   `DB_URL=jdbc:postgresql://…/payments_upgrade DB_MIGRATION_USER=… DB_MIGRATION_PASSWORD=… ./gradlew run --args=check-invariants`
   I11 and I9b exempt only the entries V8 and V11 listed, never an entry by its date; if a list is
   missing they say so and exempt nothing.
7. **Roll back if step 5 or 6 failed:** `DROP DATABASE payments_upgrade;` then
   `ALTER DATABASE payments ALLOW_CONNECTIONS true;` and start the old build. Nothing is restored and
   nothing is lost: nobody has been able to write to `payments` since step 2. Otherwise go on.
8. **Switch, then start this build.** Run the two checks of step 2 again; only if they pass,
   `ALTER DATABASE payments RENAME TO payments_before_upgrade;` and then
   `ALTER DATABASE payments_upgrade RENAME TO payments;`. The new `payments` accepts connections; the
   old one stays locked under its new name. If you lose your session between the two renames, `\l`
   lists `payments_before_upgrade` and `payments_upgrade` but no `payments`: connect to `postgres`
   again and run the second rename; do not drop anything. Start this build (`DB_URL` naming
   `payments` again, `DB_USER=payments_app` and its password) on one server without traffic;
   `GET /health/ready` must answer 200. Then start the others and send traffic.

From step 8 on, fix forward only: never go back to `payments_before_upgrade` or the dump (they lack
every write since) and never start an older build against the database (it cannot post, and the
database does not let it post without an actor). Drop `payments_before_upgrade` once you no longer
need it to compare. The dump is only for losing the server before step 8: `pg_restore` it into an
empty database on the new server before any writer starts (nothing is locked there, so it connects
as usual). Purge stays as it was; enable it only once every server runs this build.

Rehearsed on a disposable local PostgreSQL 16 server, as a superuser, with synthetic data written by
the `main` build plus one FUNDING entry written outside the API (V8 listed it, and step 6 passed):
the full path from V6 to this build (schema 11), one rollback at step 7 and one session lost between
the two renames of step 8. The commands were copied from this section; only the `…` placeholders
were filled in. `PROGRESS.md` records the output. Not rehearsed: a role that is not a superuser,
other PostgreSQL versions, a database of real size (how long the copy takes and how much disk it
needs), servers behind a load balancer, and restoring the dump on another server.

## License

[MIT](LICENSE). Dependencies keep their own licenses.
