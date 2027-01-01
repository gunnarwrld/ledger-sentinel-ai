# Ledger Sentinel

Ledger Sentinel is a Java 21 backend for internal account-to-account transfers on a double-entry ledger, with idempotent APIs and concurrency that is proven by tests. It is a portfolio project for backend and banking-tech work, and the code and docs use the working name `payments-lab`. **Synthetic data only. Not a real payment system.**

**Java 21 · SparkJava · jOOQ · PostgreSQL 18 · Redis 8 · Spock and Testcontainers**

[![CI](https://github.com/gunnarwrld/ledger-sentinel-ai/actions/workflows/ci.yml/badge.svg)](https://github.com/gunnarwrld/ledger-sentinel-ai/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

> **Status:** Phases 1 to 4 of 6 are built and verified: the ledger core, API keys, account opening and fundings, transfers, operator reversals and model-based runs, the outbox relay with crash demos, and deterministic fraud rules with operator review. Parts of Phase 5 are in as well: a restricted runtime database role, request size limits, request ids with JSON logs, and a first set of Prometheus metrics. The rest of Phase 5 (audit trail, hardening, the remaining metrics) and Phase 6 (benchmarks, local Kubernetes) is planned and not built. Nothing here uses AI or machine learning; the fraud rules are deterministic. It runs locally only; there is no hosted demo. [PROGRESS.md](PROGRESS.md) has the evidence for each phase and records who wrote and decided what.

## Highlights

- **A retried request moves money once.** Every POST needs an `Idempotency-Key`. The same key and payload replay the stored response byte for byte with `Idempotent-Replayed: true`; a different payload gets 422. `TransferConcurrencySpec` sends 50 concurrent duplicates and gets one payment, one entry and identical responses; `IdempotencyApiSpec` covers replays, reused keys and mid-flight duplicates.
- **Racing transfers cannot overdraw an account.** Twenty transfers of 10 race for a balance of 100: exactly 10 post, 10 are declined, none fail, and the balance ends at 0 (`TransferConcurrencySpec`).
- **Opposite-direction transfers do not deadlock.** Accounts are locked in one ordered statement ([ADR 0006](docs/adr/0006-row-locks-in-account-order.md)). `TransferConcurrencySpec` runs 100 transfers in opposite directions and all post; `LedgerServiceSpec` checks the same at service level.
- **The journal is append-only and always balanced.** PostgreSQL rejects unbalanced entries at commit and rejects UPDATE, DELETE and TRUNCATE of ledger history. Corrections are reversal entries that mirror the original exactly. `LedgerGuardsSpec`, `InvariantCheckerSpec` and `ReversalApiSpec` cover this.
- **A crash before commit leaves nothing behind.** A fault injected after every write, before commit, leaves no payment, entry, balance change, outbox event or stored key, and the same key then posts once (`TransferAtomicitySpec`).
- **Events survive a crash.** Each transfer writes its event in the same transaction as the payment. A relay publishes those rows at least once and the consumer applies each event once; this is at-least-once delivery, not exactly-once. `scripts/outbox-crash.sh` kills the process at five points, and `OutboxCrashSpec` runs it ([ADR 0012](docs/adr/0012-in-process-outbox-transport.md)).
- **Fraud rules decide before money moves.** Each transfer is approved, held for review or declined, and the decision and reason codes are stored on the payment. If Redis is down, the transfer is held for an operator instead of waved through (`FraudApiSpec`, `FraudOutageSpec`, [ADR 0013](docs/adr/0013-redis-outage-routes-velocity-to-review.md)). The default thresholds sit above any legal amount, so nothing is held for its amount until you lower them.
- **The API agrees with an independent model.** `LedgerModelSpec` runs 50 seeds × 200 random operations through the real API and checks every answer, then the balances and invariants, against an in-memory model. It caught each of three injected bugs; at the time, two of them were caught by no other spec.
- **The contract cannot drift silently.** `OpenApiContractSpec` fails when the registered routes and [openapi.yaml](docs/api/openapi.yaml) differ, and account, statement, funding, transfer and error bodies are checked against its schemas. Health responses are not.

## Architecture

```mermaid
flowchart LR
    CLIENT["Client<br/>(Bearer API key)"]
    subgraph App["payments-lab (one JVM)"]
        HTTP["Spark HTTP on Jetty<br/>/v1 auth filter, problem+json"]
        IDEM["Idempotency + TxRunner<br/>one transaction per request"]
        SVC["TransferService<br/>FundingService, AccountOpening"]
        FRAUD["Fraud rules<br/>approve, review, decline"]
        LEDGER["LedgerService<br/>ordered row locks, signed postings"]
        OUTW["OutboxWriter"]
        RELAY["Outbox relay and consumer<br/>in-process queue"]
        HEALTH["HealthService"]
    end
    PG[("PostgreSQL 18<br/>accounts, journal, payments,<br/>idempotency keys, outbox")]
    REDIS[("Redis 8<br/>velocity counter, advisory")]

    CLIENT --> HTTP
    HTTP --> IDEM --> SVC --> LEDGER --> PG
    SVC --> FRAUD -.->|velocity| REDIS
    SVC --> OUTW --> PG
    HTTP --> HEALTH
    HEALTH --> PG
    HEALTH -.->|advisory| REDIS
    PG --> RELAY --> PG
```

PostgreSQL is the only source of truth. Money is `long` minor units with checked arithmetic, and only EUR is accepted. Schema changes are Flyway migrations, and jOOQ classes are generated from a real PostgreSQL at build time ([ADR 0002](docs/adr/0002-jooq-codegen-from-real-postgres.md)).

| Document | What it covers |
|---|---|
| [docs/DESIGN.md](docs/DESIGN.md) | Architecture, invariants, schema, phases, open decisions |
| [docs/api/openapi.yaml](docs/api/openapi.yaml) | API contract (implemented and planned operations) |
| [docs/threat-model.md](docs/threat-model.md) | Assets, trust boundaries, STRIDE threats with status |
| [docs/test-matrix.md](docs/test-matrix.md) | Requirement → spec → verified or planned |
| [docs/adr/](docs/adr/) | Architecture decision records 0001 to 0013 |
| [docs/fraud-rules.md](docs/fraud-rules.md) | Fraud rules, reason codes and operator review |
| [docs/operations.md](docs/operations.md) | Database roles, idempotency purge and upgrading a database that has data |
| [PROGRESS.md](PROGRESS.md) | Status, evidence, known gaps, authorship log |

## Quick start

You need JDK 21 and Docker. Docker is needed to compile too, because jOOQ code generation starts a throwaway PostgreSQL container. Point Gradle at JDK 21 (Homebrew path shown):

```bash
export JAVA_HOME="$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home"
git clone https://github.com/gunnarwrld/ledger-sentinel-ai.git
cd ledger-sentinel-ai
docker compose up -d --wait      # PostgreSQL on 127.0.0.1:55432, Redis on 127.0.0.1:56379

# Migrations run as the owner of the tables; the server connects as the restricted payments_app role
export DB_MIGRATION_USER=payments DB_MIGRATION_PASSWORD=payments-local-only
./gradlew run --args=migrate     # apply the Flyway migrations
./gradlew run --args="check-invariants --json"  # invariant report and trial balance
./gradlew run                    # serve on http://127.0.0.1:8080
curl -s localhost:8080/health/ready
```

If your Compose volume is older than the `payments_app` role, create the role first ([operations](docs/operations.md#database-roles)).

Every `/v1` route needs an API key. In a second terminal with the same two `DB_MIGRATION_*` variables, create a synthetic caller; the command prints its key once on stdout and stores only a SHA-256 hash. Logs go to stderr, so don't run it where stdout is collected as logs.

```bash
./gradlew -q run --args="create-caller --role CUSTOMER --name alice"
```

`list-keys --caller alice` shows key ids. `rotate-key --caller alice` prints a new key once.
`revoke-key --key-id …` and `revoke-caller --caller alice` stop a key. Those commands use the
schema owner, like `create-caller`.

A customer opens an account and reads it:

```bash
curl -s -H "Authorization: Bearer $API_KEY" -H "Idempotency-Key: $(uuidgen)" \
  -H "Content-Type: application/json" -d '{"currency":"EUR"}' localhost:8080/v1/accounts
curl -s -H "Authorization: Bearer $API_KEY" localhost:8080/v1/accounts/$ACCOUNT_ID
```

An operator (`--role OPERATOR`) funds an account with `POST /v1/admin/fundings` and `{"accountId": "…", "amountMinor": 2500, "currency": "EUR"}`. The owner moves money with `POST /v1/transfers` and `{"sourceAccountId": "…", "destinationAccountId": "…", "amountMinor": 1000, "currency": "EUR"}`. A refusal for lack of funds is `201` with `"status": "DECLINED"` ([ADR 0009](docs/adr/0009-business-declines-are-201-declined.md)). An operator reverses a posted transfer with `POST /v1/transfers/{transferId}/reversal`, and approves or declines a held one with `POST /v1/admin/reviews/{transferId}`.

Stored responses are kept for 7 days. Deleting expired ones is a separate command that is off by default ([operations](docs/operations.md#idempotency-purge)).

Configuration comes from environment variables; blank means unset. The defaults match Compose and are for local use only.

| Variable | Default | Notes |
|---|---|---|
| `HTTP_BIND_ADDRESS` | `127.0.0.1` | Set `0.0.0.0` inside containers |
| `HTTP_PORT` | `8080` | `0` picks a free port |
| `DB_URL` | `jdbc:postgresql://localhost:55432/payments` | |
| `DB_USER` / `DB_PASSWORD` | `payments_app` / `payments-app-local-only` | Runtime connection. Never logged |
| `DB_MIGRATION_USER` / `DB_MIGRATION_PASSWORD` | same as `DB_USER` / `DB_PASSWORD` | `migrate`, `check-invariants`, `create-caller` and the key commands. For Compose, `payments` and the Compose password |
| `ALLOW_PRIVILEGED_DB_USER` | `false` | `serve` refuses a superuser or the owner of `journal_entries` unless this is `true` |
| `DB_POOL_SIZE` | `10` | 1–100 |
| `REDIS_URL` | `redis://localhost:56379` | |
| `OUTBOX_RELAY_ENABLED` | `true` | `false` turns the relay and consumer off |
| `FRAUD_*` | never trigger on a legal amount | Thresholds for the rules in [docs/fraud-rules.md](docs/fraud-rules.md) |

## Upgrading a database that has data

Don't run `migrate` directly on a database from schema V6 or older that holds data you want to keep: servers from before this version cannot write correctly to the new schema. Stop every writer and follow [the upgrade procedure](docs/operations.md#upgrading-a-database-that-has-data).

## Tests and CI

CI runs on every push to `main` and on every pull request, on `ubuntu-latest` with Temurin 21:

```bash
./gradlew test               # unit specs, no containers (compiling still needs Docker)
./gradlew integrationTest    # real PostgreSQL 18 and Redis 8 via Testcontainers, real Jetty
./gradlew build              # both, through check
```

The CI run of `main` at 4f82447 passed 650 specs: 221 unit and 429 integration, none failed or skipped. To replay one model seed exactly, or to try new random seeds:

```bash
./gradlew integrationTest --tests '*LedgerModelSpec' -PmodelSeeds=17
./gradlew integrationTest --tests '*LedgerModelSpec' -PmodelRandomSeeds=200
```

[docs/test-matrix.md](docs/test-matrix.md) maps each requirement to its spec.

CodeQL and a dependency scan run on every pull request and once a week. Accepted findings, each with its reason, are in [osv-scanner.toml](osv-scanner.toml).

Gradle checks every download against `gradle/verification-metadata.xml`. After changing a dependency, write the new checksums and read the difference before committing it:

```bash
./gradlew --write-verification-metadata sha256 testClasses integrationTestClasses
```

A database image is named in both `docker-compose.yml` and `gradle.properties`. Change the two together.

## Limits

- Synthetic accounts and transactions only. Only EUR is supported.
- Outbox events go to an in-process queue, not to an external broker.
- The fraud rules are simple thresholds and counters on synthetic data. No learned model is built.
- Authentication is an API key per caller, with rotate and revoke ([ADR 0008](docs/adr/0008-minimal-api-key-auth-in-phase-2.md)). A fuller audit trail is planned for Phase 5.
- `GET /metrics` needs no key and is meant for an internal network only. Fraud decisions per rule and the age of the outbox are not measured yet.
- There are no benchmarks yet; throughput is measured in Phase 6.
- More gaps are listed under "Current known gaps" in [PROGRESS.md](PROGRESS.md).

## License

MIT. See [LICENSE](LICENSE). Dependencies keep their own licenses.
