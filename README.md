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
| `DB_MIGRATION_USER` / `DB_MIGRATION_PASSWORD` | same as `DB_USER` / `DB_PASSWORD` | `migrate` and `create-caller`. For Compose, `payments` and the Compose password |
| `ALLOW_PRIVILEGED_DB_USER` | `false` | `serve` refuses a superuser or the owner of `journal_entries` unless this is `true` |
| `DB_POOL_SIZE` | `10` | 1–100 |
| `REDIS_URL` | `redis://localhost:56379` | |

## Upgrading a database that has data

Migrations change what a writer must send, so an older server must not keep writing across them.

**V10 (fraud decision).** V10 makes `fraud_ruleset`, `fraud_outcome` and `fraud_reasons` mandatory on
`payments`. A server built before V10 does not send them, so its transfers fail with `23502` once V10
is applied. Cut over in this order:

1. Drain the old writers: stop every server (or take it out of the load balancer and wait for its
   requests to finish). Nothing writes payments now.
2. Back up the database, then run `migrate`. Old payments become `UNSCREENED` (ruleset `none`, no
   reasons). A held `REVIEW_REQUIRED` payment stays held, with no screening evidence made up: an
   operator still approves (approval re-checks funds) or declines it with `POST /v1/admin/reviews/{id}`.
3. Start the servers built with V10 and send traffic again.

V10 is forward-only. If the new build has to go, fix forward. Going back to an old build needs the
database from step 2's backup, which loses every payment made since; do this only before traffic resumed.
An old build left running against the V10 schema fails closed: the database refuses its payment
inserts, so it moves no money, but it cannot create transfers.

## License

[MIT](LICENSE). Dependencies keep their own licenses.
