# Test matrix

What each requirement is checked by, and whether that check has run. VERIFIED means the spec ran
green in the build recorded in `PROGRESS.md`. Invariant ids (I1–I14) are from DESIGN §5; threat ids
(T1–T25) are from `threat-model.md`.

**Levels:** unit = `./gradlew test` (no containers) · integration = `./gradlew integrationTest`
(real PostgreSQL 18 / Redis 8 via Testcontainers, or a real Jetty server).

## Phase 1 (implemented)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| I1 checked arithmetic: overflow throws, never wraps | `MoneySpec` (overflow ×3) | unit | VERIFIED |
| I1 same-currency arithmetic; mixing currencies rejected; currency required | `MoneySpec` | unit | VERIFIED |
| I3 only EUR accepted, exact code (`eur`, ` EUR`, `EURO`, `""`, null, USD rejected) | `SupportedCurrenciesSpec` | unit | VERIFIED |
| I2 transfer amount within 1..100,000,000 minor units; supported currency | `TransferAmountSpec` | unit | VERIFIED |
| Config: loopback default, overrides, blank → default, range checks, password redacted (T9, T12) | `AppConfigSpec` | unit | VERIFIED |
| Compose and build use the same images | `ComposeConsistencySpec` | unit | VERIFIED |
| Migrations apply to a clean DB; re-run is a no-op | `MigrationSpec` | integration | VERIFIED |
| jOOQ generated classes round-trip an account with its defaults | `MigrationSpec` | integration | VERIFIED |
| I3/I8 DB CHECKs: unsupported currency, negative customer balance, negative SYSTEM balance without flag, customer allowed negative, owner/kind mismatch ×2, unknown kind, unknown status, unknown caller role | `MigrationSpec` | integration | VERIFIED |
| jOOQ dialect supports the PostgreSQL server we run (D11) | `DatabaseVersionSpec` | integration | VERIFIED |
| `/health/live` 200 even with dependencies down | `HealthApiSpec` | integration | VERIFIED |
| `/health/ready` 200 when PG + Redis up; 503 within 2 s when PG stops (T13); 200 with `redis: DOWN` when Redis stops | `HealthApiSpec` | integration | VERIFIED |
| HTTP binds only the configured address (T12) | `HttpApiStartupSpec` | integration | VERIFIED (skipped automatically on machines with no LAN address) |
| Port conflict throws instead of exiting the JVM (T17) | `HttpApiStartupSpec` | integration | VERIFIED |
| Implemented routes and `openapi.yaml` match in both directions | `OpenApiContractSpec` | integration | VERIFIED (both directions checked by red run + mutation) |

## Phase 2, Slice 2a (implemented)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| I5 entry shape: ≥ 2 non-zero postings, one supported currency, each account once, sum exactly 0, overflow rejected; REVERSAL names its target; unmodifiable copy | `JournalEntryRequestSpec` | unit | VERIFIED |
| I5 unbalanced entry rejected at COMMIT (inserts accepted first); entry with no postings rejected | `LedgerGuardsSpec` | integration | VERIFIED |
| I3 posting currency must match its account (composite FK) | `LedgerGuardsSpec` | integration | VERIFIED |
| Zero posting rejected; REVERSAL must name its target; an entry can be reversed only once | `LedgerGuardsSpec` | integration | VERIFIED |
| I9 UPDATE, DELETE and TRUNCATE of ledger history rejected, including `TRUNCATE accounts CASCADE` (T5) | `LedgerGuardsSpec` | integration | VERIFIED |
| Funding posts one balanced entry; SYSTEM account goes negative | `LedgerServiceSpec` | integration | VERIFIED |
| A transfer entry moves both balances | `LedgerServiceSpec` | integration | VERIFIED |
| I8 overdraft refused before anything is written; the caller's transaction stays usable | `LedgerServiceSpec` | integration | VERIFIED |
| Unknown account and non-ACTIVE account refused | `LedgerServiceSpec` | integration | VERIFIED |
| I1 balance overflow refused, nothing written | `LedgerServiceSpec` | integration | VERIFIED |
| Opposite-direction postings never deadlock (ordered locks, ADR 0006) | `LedgerServiceSpec` | integration | VERIFIED (mutation-checked) |
| Checker reports nothing on clean ledgers and detects I5, I6, I7, I8 and I9 damage | `InvariantCheckerSpec` | integration | VERIFIED |

## Phase 2, Slice 2b (implemented)

API specs start the whole app (same wiring as `Main`) on a template-copy database. Response bodies
are checked against the contract with `ContractSchemas`, which also rejects undeclared fields.

| Requirement | Spec | Level | Status |
|---|---|---|---|
| Key format `pl_test_` + 32 random bytes in base64url; keys don't repeat; hash is SHA-256 of the whole key (FIPS 180-2 vector); 11 malformed shapes rejected | `ApiKeysSpec` | unit | VERIFIED |
| `Authorization: Bearer` parsing: scheme in any case, one or more spaces, token68; 11 malformed headers yield no token | `BearerTokenSpec` | unit | VERIFIED |
| Statement cursor: round trip, opaque and URL-safe; 18 kinds of broken or hand-made cursors rejected | `EntryCursorSpec` | unit | VERIFIED |
| `create-caller` arguments: both orders parse; 10 mistakes rejected with a message saying what is wrong | `CreateCallerOptionsSpec` | unit | VERIFIED |
| T1: every documented `/v1` operation (planned ones too) and an unmapped `/v1` path × 9 bad-credential variants → the same 401 problem and `WWW-Authenticate`; health stays public; a valid key works with the scheme in any case | `AuthApiSpec` | integration | VERIFIED (mutation-checked) |
| T9: no API key in any log line, with our loggers at TRACE (requests and `create-caller`) | `AuthApiSpec`, `CreateCallerCommandSpec` | integration | VERIFIED |
| T8: the owner reads balance and status in the contract's shape; another customer, an operator, the SYSTEM account and a non-UUID id all get the same 404 body as an unknown id, on both account routes | `AccountApiSpec` | integration | VERIFIED (mutation-checked) |
| Statement: newest first, signed per account, with kinds and entry ids; empty statement; a page walk has no duplicates or gaps; pages stay stable while postings arrive (keyset, not offset); default limit 50; limits 1 and 200 accepted; 13 invalid limit/cursor queries → 400 naming every bad field; a padded cursor the pager never emits → 400 VALIDATION_FAILED | `AccountApiSpec` | integration | VERIFIED (page boundary mutation-checked); padded-cursor case VERIFIED in CI |
| T10: unknown routes → problem+json 404; a SQL failure → generic 500 with a correlation id; the details are logged under that id; a `StackOverflowError` inside a route → the same generic 500, with no stack text in the body and the stack in the log under that id | `ErrorResponsesApiSpec` | integration | VERIFIED |
| T16: POST `Content-Length` above 16 KiB → 413 `CONTENT_TOO_LARGE`, `Connection: close`, nothing stored; a chunked POST → 411 `LENGTH_REQUIRED`; a body of exactly 16 KiB is parsed (400, not 413) | `ErrorResponsesApiSpec` | integration | VERIFIED |
| `create-caller`: the key is printed once and works; only its SHA-256 hash is stored; taken and malformed names are refused with nothing stored; `Created.toString()` redacts the key | `CreateCallerCommandSpec` | integration | VERIFIED |
| API key lifecycle: V13 backfills one `api_keys` row per caller; revoke, expire and unknown share the same 401; rotate with grace 0 and with a window; `last_used_at` at most once a minute; `payments_app` can select keys and update `last_used_at` only | `ApiKeysMigrationSpec`, `ApiKeyLifecycleApiSpec`, `RuntimeRoleSpec` | integration | VERIFIED |
| The response validator itself rejects missing, undeclared, mistyped and out-of-enum values | `ContractSchemasSpec` | integration | VERIFIED |

## Phase 2, Slice 2c (implemented)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| **R3:** a duplicate INSERT of a key waits (seen in `pg_stat_activity`) until the first transaction commits, then reads its response; a rollback lets it take the key; `lock_timeout` → 55P03; other callers and operations don't wait; a key row can't commit without a response | `IdempotencyProtocolSpec` | integration (plain SQL) | VERIFIED — **R3 retired** |
| Request fingerprint: deterministic SHA-256 over length-prefixed parts (exact format pinned); every field, the operation, part boundaries and absent vs empty all change it | `RequestFingerprintSpec` | unit | VERIFIED |
| Strict JSON bodies: amounts only as JSON integers in range (11 rejected forms); exact currency codes; canonical UUIDs; unknown fields rejected; duplicate fields, trailing data and non-objects rejected; all problems reported at once | `RequestBodySpec` | unit | VERIFIED |
| Transactions: 2 s `lock_timeout`; 40P01, 40001 and 55P03 retried with the failed attempt rolled back; 3 attempts then `ContentionException`; backoff 10 ms then 20 ms ± 50 %; other errors not retried; a real deadlock is retried and both sides finish | `TxRunnerSpec` | integration | VERIFIED |
| I11: same key and payload → byte-identical replay with `Idempotent-Replayed: true`, money moved once; rewritten payloads (field order, whitespace, UUID case) still replay; different payload → 422 and the original stays replayable; keys are per caller; validation errors and refusals aren't stored; missing key → `IDEMPOTENCY_KEY_MISSING`, malformed → `VALIDATION_FAILED` | `IdempotencyApiSpec` | integration | VERIFIED (mutation-checked) |
| I11 after expiry: a purged funding, transfer or account-opening key returns `409 IDEMPOTENCY_KEY_EXPIRED` (Location for transfers and accounts; journal entry id in the detail for fundings) and nothing moves again; 20 concurrent retries of an expired funding key all get 409 and one FUNDING entry | `IdempotencyApiSpec` | integration | VERIFIED |
| `purge-idempotency` deletes only expired snapshots, in batches, and a second run deletes nothing; `fundings` rejects UPDATE/DELETE/TRUNCATE with 42501; V8 backfills fundings and opening keys from snapshots still present at V6 | `IdempotencyPurgeSpec` | integration | VERIFIED |
| I11: a FUNDING entry with no `fundings` row is reported | `InvariantCheckerSpec` | integration | VERIFIED |
| A duplicate whose snapshot is purged between its conflicting claim and its read claims again and gets `409 IDEMPOTENCY_KEY_EXPIRED`, not 500; one FUNDING entry | `IdempotencyApiSpec` | integration | IMPLEMENTED (runs in CI) |
| Purge refuses until `enable-idempotency-purge`; on a V8 database, enabling and each purge batch rebuild the `fundings` row of a funding a V7 server (its own SQL, as `payments_app`) recorded only as a snapshot; after upgrading to the latest version its retry is refused and every invariant holds; disabling stops purge again; `payments_app` can neither enable nor purge (42501) | `IdempotencyPurgeSpec` | integration | VERIFIED (local PostgreSQL 16) |
| A server at V7, replayed with the exact SQL it sends, cannot fund twice or open a second account with a key whose snapshot was purged: V8's deferred `idempotency_key_not_expired` check refuses the commit (23505), the money and the account exist once | `IdempotencyPurgeSpec` | integration | VERIFIED (local PostgreSQL 16) |
| `disable-idempotency-purge` between two batches stops the run (nothing deleted after it returns); issued during a batch it waits on the gate row until that batch commits, and no further batch runs | `IdempotencyPurgeSpec` | integration | VERIFIED (local PostgreSQL 16) |
| After purge, one operator's reversal key still cannot reverse a second transfer: purge keeps reversal snapshots, so the API (and a V7 writer's claim, as `payments_app`) gets the stored fingerprint and refuses (422); B's entries, balances, status and events are unchanged before and after purge; an independent key still reverses B | `ReversalApiSpec` | integration | VERIFIED (local PostgreSQL 16) |
| `purge-idempotency` deletes an expired snapshot with the production roles (runtime `payments_app`, purge as the migration user) | `MaintenanceCommandsSpec` | integration | IMPLEMENTED (runs in CI) |
| I11 under concurrency: 20 simultaneous duplicates → one funding, identical responses, 19 replays; a mid-flight duplicate replays the committed response, takes over after a rollback, or gets 409 with `Retry-After: 1` after `lock_timeout` | `IdempotencyApiSpec` | integration | VERIFIED (mutation-checked) |
| `POST /v1/accounts`: a customer opens an ACTIVE, zero-balance EUR account only they can read; operators get 403; 7 invalid bodies (including `ownerId` and `balanceMinor`) → 400 and nothing created | `AccountCreationApiSpec` | integration | VERIFIED |
| `POST /v1/admin/fundings` (T18): one FUNDING entry the owner sees; customers get 403; unknown account → 404; SYSTEM account → 422 `INVALID_ACCOUNT_COMBINATION`; frozen account → 422 `ACCOUNT_NOT_ACTIVE`; 9 invalid bodies → 400; nothing posted on any refusal | `FundingApiSpec` | integration | VERIFIED (role check mutation-checked) |

## Phase 2, Slice 2d (implemented)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| I12: transitions exactly REVIEW_REQUIRED → POSTED/DECLINED and POSTED → REVERSED; REVERSED is never a starting state; only POSTED and REVERSED moved money | `PaymentStatusSpec` | unit | VERIFIED |
| Optional free text (`reference`): absent or ≤ 140 characters, counted as PostgreSQL counts them (accents, emoji); numbers, null, objects and 141 characters rejected | `RequestBodySpec` | unit | VERIFIED |
| Happy path: one TRANSFER entry seen from both sides, both balances moved, the Transfer reads back identically, one `transfer.posted` event | `TransferApiSpec` | integration | VERIFIED |
| D4 / ADR 0009: insufficient funds or a frozen source or destination → 201 DECLINED with a coarse reason, a stored payment, no entry, no money moved, one `transfer.declined` event; a decline is final for its key | `TransferApiSpec` | integration | VERIFIED (mutation-checked) |
| T8: someone else's source or an unknown destination → the same 404 as an unknown account, nothing stored; a transfer is readable by its creator and operators only | `TransferApiSpec` | integration | VERIFIED (mutation-checked) |
| I2/I4/T6: same account on both sides → 422; operators → 403; 10 invalid bodies (amounts 0, −1, max + 1, 1.5, "10", 2^63; USD; 141-character reference; a `status` field; no destination) → 400, nothing stored | `TransferApiSpec` | integration | VERIFIED |
| A NUL in a transfer `reference` or a review `note` is 400 `VALIDATION_FAILED`, stores nothing, and leaves the idempotency key free for a corrected request | `RequestBodySpec`, `TransferApiSpec`, `FraudApiSpec` | unit, integration | VERIFIED |
| T9: the reference is stored and returned but never logged (our loggers at TRACE) | `TransferApiSpec` | integration | VERIFIED |
| I10, crash point C1: a fault after every write, before commit → generic 500 and no payment, entry, posting, balance change, outbox event or key; the same key then posts exactly once | `TransferAtomicitySpec` | integration | VERIFIED |
| I11: 50 concurrent duplicates → one payment, one entry, identical responses, 49 replays | `TransferConcurrencySpec` | integration | VERIFIED |
| I8, R4: 20 debits of 10 racing for a balance of 100 → exactly 10 POSTED and 10 DECLINED(INSUFFICIENT_FUNDS), 0 errors, balance 0 | `TransferConcurrencySpec` | integration | VERIFIED (mutation-checked) |
| R4: 100 transfers in opposite directions (4 workers) → all POSTED, no deadlock reaches a client, balances unchanged | `TransferConcurrencySpec` | integration | VERIFIED |
| Hot account: 100 concurrent transfers into one account → all POSTED, exact balance | `TransferConcurrencySpec` | integration | VERIFIED (throughput measured in Phase 6) |
| I13: each transfer writes one outbox event in its transaction | `TransferApiSpec`, `TransferAtomicitySpec` | integration | VERIFIED (mutation-checked) |
| T9: PostgreSQL error details, which can quote rows, are dropped from the app pool's exception messages (control: the driver default keeps them) | `DatabaseSpec` | integration | VERIFIED |

## Phase 2, Slice 2e (implemented)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| ADR 0010: only REVERSAL entries may post to FROZEN accounts; nothing posts to CLOSED ones | `EntryKindSpec` | unit | VERIFIED (mutation-checked) |
| `LedgerService.reverse`: the exact mirror, linked by `reverses_id`, balances restored; FROZEN receiver allowed; CLOSED account refused; a receiver who spent the money refused before any write, transaction still usable; no second reversal, no reversal of a reversal | `LedgerServiceSpec` | integration | VERIFIED |
| I9: a balanced reversal for the wrong amount, which passes every other check, is reported | `InvariantCheckerSpec` | integration | VERIFIED |
| Reversal through the API: mirroring entry on both statements, balances restored, transfer reads back REVERSED, operator recorded, `transfer.reversed` event | `ReversalApiSpec` | integration | VERIFIED |
| I12: same key replays; another key or another operator → 409 `INVALID_STATE_TRANSITION`; a DECLINED transfer → 409; nothing written on any refusal | `ReversalApiSpec` | integration | VERIFIED (mutation-checked) |
| ADR 0010: a receiver who spent the money → 422 `INSUFFICIENT_FUNDS`, nothing written, and the same key works once covered; FROZEN source or destination still reversible; CLOSED either side → 422 `ACCOUNT_NOT_ACTIVE` | `ReversalApiSpec` | integration | VERIFIED |
| T18: customers (sender or receiver) → 403; unknown or non-UUID transfer → 404 (with a control); body must be empty or `{}`; missing key → 400 | `ReversalApiSpec` | integration | VERIFIED |
| Concurrency: ten simultaneous reversals → exactly one 201, nine 409, one mirror entry; a reversal racing the receiver's own spending → exactly one of them gets the money, in all 20 rounds | `ReversalApiSpec` | integration | VERIFIED (row lock mutation-checked) |
| I10: a fault after the reversal's writes, before commit → nothing survives, the transfer stays POSTED; the same key then reverses once | `TransferAtomicitySpec` | integration | VERIFIED |

## Phase 2, Slice 2f (implemented)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| I6, I7 and the whole API contract under random use: 50 seeds × 200 operations (fundings, valid and invalid transfers, exact retries, reused keys, reversals, status changes, reads) through the real API; every answer matches an independent in-memory model; afterwards balances, statuses, row counts and the SYSTEM account match it and every invariant holds | `LedgerModelSpec` | integration | VERIFIED (3 mutations: caught in 38, 32 and 49 of 50 seeds) |
| The default seeds reach every kind of answer at least once (21 kinds, from boundary declines to keys moved between operations) | `LedgerModelSpec` | integration | VERIFIED |
| I11: keys are scoped per operation: an operator's funding key used again for a reversal is a new request | `IdempotencyApiSpec` | integration | VERIFIED (mutation-checked) |
| I8 boundary: one cent more than the balance is declined; exactly the balance posts and leaves 0 | `TransferApiSpec` | integration | VERIFIED (mutation-checked) |

**Phase 2 is complete:** every row above is VERIFIED.

## Follow-up

| Requirement | Spec | Level | Status |
|---|---|---|---|
| Hikari's 1 s acquire timeout (pool exhausted) returns 503 `DEPENDENCY_UNAVAILABLE` with `Retry-After: 1`, not a generic 500; the waiting transfer then posts once and a duplicate replays it | `PoolExhaustionApiSpec` | integration | VERIFIED |

## Runtime database role (ADR 0011)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| `DB_USER` defaults to `payments_app`; migration credentials fall back to it and can be set separately; both passwords are redacted; `ALLOW_PRIVILEGED_DB_USER` is true only for the word `true` | `AppConfigSpec` | unit | VERIFIED |
| As `payments_app`, `UPDATE postings`, `DELETE FROM journal_entries`, `TRUNCATE postings`, `ALTER TABLE postings DISABLE TRIGGER`, `UPDATE accounts.allow_negative`, `UPDATE payments.amount_minor`, `INSERT INTO callers` and `SELECT flyway_schema_history` fail with SQLSTATE 42501 | `RuntimeRoleSpec` | integration | VERIFIED |
| As `payments_app`, a funding, a transfer, a reversal and an account opening succeed through the API; `InvariantChecker` reports nothing afterwards | `RuntimeRoleSpec` | integration | VERIFIED |
| `serve` refuses the table owner and accepts `payments_app`; `ALLOW_PRIVILEGED_DB_USER=true` lets the owner start | `RuntimeRoleSpec` | integration | VERIFIED |
| The privilege check gates database traffic: pending while PostgreSQL is down, opens once it passes, stays closed once it refuses | `RuntimeDbUserGateSpec` | unit | VERIFIED |
| Owner configured while PostgreSQL is down: liveness 200; after recovery readiness and every `/v1` request stay 503 and nothing is stored. `payments_app` in the same sequence is served (control) | `RuntimeRoleSpec` | integration | IMPLEMENTED (runs in CI) |
| A non-superuser login that serves before migrating stays pending while `journal_entries` is missing, and is refused once its own migration makes it the owner | `RuntimeRoleSpec` | integration | VERIFIED (local PostgreSQL 16) |

## Phase 3 (implemented)

Delivery is at-least-once. The consumer dedupes by `event_id`. Nothing here is end-to-end exactly-once.

| Requirement | Spec | Level | Status |
|---|---|---|---|
| D10: in-process queue behind `OutboxTransport` (ADR 0012) | `OutboxRelaySpec`, `OutboxCrashSpec` | integration | VERIFIED |
| Backoff: `2^attempts` seconds, cap 5 minutes, ±20% jitter | `OutboxBackoffSpec` | unit | VERIFIED |
| SKIP LOCKED batch, exponential backoff, DEAD after 8 attempts; backlog, age and dead count logged | `OutboxRelaySpec` | integration | VERIFIED |
| Consumer: `processed_events` with `ON CONFLICT DO NOTHING` in the same transaction as `consumer_effects`; redelivery does not repeat the effect | `OutboxRelaySpec`, `OutboxCrashSpec` | integration | VERIFIED |
| I12: a POSTED payment whose entry moved a different amount is reported; a matching payment is not | `InvariantCheckerSpec` | integration | VERIFIED |
| I12: a REVERSED payment whose reversal entry does not reverse its own journal entry is reported | `InvariantCheckerSpec` | integration | VERIFIED |
| I13: a payment missing the outbox event for its status is reported | `InvariantCheckerSpec` | integration | VERIFIED |
| C1–C5 in-process, and the same points under `kill -9` (`scripts/outbox-crash.sh`); after recovery every committed payment has ≥ 1 delivery and exactly one effect | `OutboxCrashSpec` | integration | VERIFIED |
| C6 under `kill -9`: an event marked PUBLISHED but never polled is redelivered once after restart, by the recovery and by a restarted `OutboxWorker` | `OutboxCrashSpec` | integration | IMPLEMENTED (runs in CI) |
| `serve`'s worker (`App.start` with the outbox on, as `payments_app`) publishes and applies a posted transfer's event once | `OutboxDeliveryApiSpec` | integration | VERIFIED (local PostgreSQL 16; waits for the effect and PUBLISHED together) |
| A full in-process queue leaves the rest of the batch `PENDING` with no attempt counted; after five failed consumptions the live worker holds no lease and nothing queued, and recovery applies the event once | `OutboxRelaySpec`, `InProcessOutboxQueueSpec` | integration, unit | VERIFIED (local PostgreSQL 16) |
| `OUTBOX_RELAY_ENABLED` is on unless it is the word `false` | `AppConfigSpec` | unit | VERIFIED |

## Phase 4 (implemented)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| Ruleset v1: amount ≥ review threshold → REVIEW; amount ≥ hard cap → DECLINE (both reasons kept); attempts fire only above N; daily sum fires only above the limit; first payment to a new destination fires only above X; Redis-down reviews and a decline still wins | `FraudRulesSpec` | unit | VERIFIED |
| I14: Lua window excludes `now−w` and includes `now−w+1ms` (attempts and 24 h sum), injected clock; same key counts once; 32 concurrent attempts count as 32 | `RedisVelocitySpec` | integration | VERIFIED |
| Redis connect is not held under the store lock; concurrent callers fail fast during cooldown; after Redis returns the same store records again | `RedisVelocityStoreSpec`, `RedisVelocitySpec` | unit, integration | VERIFIED |
| REVIEW_REQUIRED and RISK_DECLINED store the ruleset, outcome and reason codes and write no journal entry; a sub-threshold amount still posts | `FraudApiSpec` | integration | VERIFIED |
| NEW_DESTINATION fires when earlier transfers to the destination are only REVIEW_REQUIRED, DECLINED or REVERSED; a POSTED payment to that destination stops it | `FraudApiSpec` | integration | VERIFIED |
| Operator review: approve posts once and replays; decline writes no entry; approve with insufficient funds stores DECLINED(INSUFFICIENT_FUNDS) and no entry; customers get 403; unknown id 404 with a control; a POSTED transfer gets 409 | `FraudApiSpec` | integration | VERIFIED |
| Review stores operator, time, decision and note; customers never see the note; metadata survives purge; a refused review writes none; `payments_app` can update the new columns | `FraudApiSpec`, `RuntimeRoleSpec` | integration | VERIFIED |
| Logs contain `ruleset`, `outcome` and reason codes, and not the reference, the idempotency key or the word balance | `FraudApiSpec` | integration | VERIFIED |
| Upgrade: V10 on a V9 database with payments marks them `UNSCREENED` (ruleset `none`, no reasons); an old POSTED payment reverses through the API as `payments_app` with an `UNSCREENED` event; a new transfer stores a real decision; an `UNSCREENED` insert is refused (23514) | `FraudUpgradeSpec` | integration | IMPLEMENTED (runs in CI) |
| Both review decisions run as `payments_app` (V10 grants `decline_reason` and `journal_entry_id`) | `FraudApiSpec` | integration | IMPLEMENTED (runs in CI) |
| Upgrade: a V9 `REVIEW_REQUIRED` payment stays held and `UNSCREENED` (no invented evidence); as `payments_app` an operator approves one (posts) and declines another (`RISK_DECLINED`); events say `UNSCREENED`; invariants clean | `FraudUpgradeSpec` | integration | VERIFIED (local PostgreSQL 16.16) |
| Upgrade: a V9 `REVIEW_REQUIRED` payment whose caller does not own the source (bob's funded account, alice as caller) cannot be approved: 422 `INVALID_ACCOUNT_COMBINATION`, still held, no entry, no event, balances unchanged; declining it works and moves nothing | `FraudUpgradeSpec` | integration | VERIFIED (local PostgreSQL 16) |
| After purge, one operator's review key still cannot approve a second held transfer: purge keeps review snapshots, so the API (and a V7 writer's claim, as `payments_app`) gets the stored fingerprint and refuses (422); B stays held with no entry, its events and balances unchanged before and after purge; an independent key approves B | `FraudApiSpec` | integration | VERIFIED (local PostgreSQL 16) |
| `check-invariants` prints a trial balance and exits 0 on a clean ledger; prints each violation (I11 for an entry written outside the API) and exits 1 otherwise; `--json` writes violations and the trial balance; an unknown flag exits 2 | `MaintenanceCommandsSpec`, `CheckInvariantsCommandSpec` | integration | VERIFIED |
| D5: stopping Redis routes the next transfer to REVIEW (`VELOCITY_UNAVAILABLE`), moves no money, and `/health/ready` stays 200 with `redis: DOWN` | `FraudOutageSpec` | integration | VERIFIED |
| Concurrent transfers during a Redis outage go to REVIEW; account reads stay 200; after Redis returns, posting resumes without a restart | `FraudOutageSpec` | integration | VERIFIED |

## Request ids, logs and metrics (issue #22)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| T7: every answer carries `X-Request-Id`; a safe value is echoed, anything else is replaced; `correlationId` in an error body is the same id | `RequestIdsSpec`, `ObservabilityApiSpec` | unit, integration | VERIFIED |
| A log entry is one line of JSON on stderr with the request fields, also when the message contains a line break | `LogbackJsonSpec` | unit | VERIFIED |
| T9: no API key, reference, account, transfer or caller id in a scrape | `ObservabilityApiSpec` | integration | VERIFIED |
| A transfer and its key are counted once, after the commit; a rolled-back attempt and a replay are not counted as transfers | `ObservabilityApiSpec` | integration | VERIFIED |
| A scrape runs at most one outbox query every ten seconds and none before the runtime user check; made-up HTTP methods share one label | `MetricsSpec` | unit | VERIFIED |

## Journal actor attribution (issue #19)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| An entry names the caller who posted it; a missing actor is rejected | `JournalEntryRequestSpec` | unit | VERIFIED |
| Funding, transfer and reversal entries store the authenticated caller; attribution survives deleting the idempotency row | `FundingApiSpec`, `TransferApiSpec`, `ReversalApiSpec` | integration | VERIFIED |
| `LedgerService.post` refuses a null actor before any write; a posted funding records its actor | `LedgerServiceSpec` | integration | VERIFIED |
| New journal rows without `actor_id` are rejected by the database | `LedgerGuardsSpec` | integration | VERIFIED |
| `InvariantChecker` reports an entry without an actor that V11 did not record (I9b) | `InvariantCheckerSpec` | integration | VERIFIED |
| V11 back-fills TRANSFER from `payments.caller_id` and REVERSAL from `payments.reversed_by`; old FUNDING rows stay NULL; append-only triggers stay enabled. The V6 data also passes V7–V10 (populated upgrade across the stack): V8 rebuilds the API funding's `fundings` row from its snapshot, and the whole `InvariantChecker` list is clean, including I11 for a pre-V8 funding with no snapshot | `JournalActorMigrationSpec` | integration | VERIFIED (local PostgreSQL 16) |
| A funding posted between V7 and V11 (no actor column yet) is not reported by I9b after the upgrade (fails with a V7 cutoff) | `JournalActorMigrationSpec` | integration | VERIFIED (local PostgreSQL 16) |
| I11 and I9b exempt only the ids V8 (`fundings_without_key`) and V11 (`journal_entries_without_actor`) recorded: a matched legacy funding whose row is lost (before V11 with its snapshot purged, or after V11) is reported while the unkeyed one stays exempt; an entry backdated to 2000 is reported (FUNDING without its row; no actor after the constraint is dropped, also reported as a missing constraint); the answer is the same in session zones UTC−12 and UTC+14 and without the V8/V11 history rows; missing evidence tables are reported and exempt nothing; a V7 writer's funding on V8 (purge never enabled) gets its row from V11 and every invariant holds. All six fail on the round-2 date cutoffs | `UpgradeEvidenceSpec` | integration | VERIFIED (local PostgreSQL 16) |

## Account lifecycle (issue #23)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| Status transitions: ACTIVE and FROZEN may swap or close; CLOSED is terminal; same-status is refused | `AccountStatusSpec` | unit | VERIFIED |
| Operators freeze, unfreeze and close; customers get 403; close with money is 409 `ACCOUNT_BALANCE_NOT_ZERO`; SYSTEM stays ACTIVE; freeze declines transfers; reversal of a prior transfer still works on FROZEN; replay does not duplicate events; reason is stored and not logged | `AccountLifecycleApiSpec` | integration | VERIFIED |
| Closing while a transfer into the account runs never leaves CLOSED with money and never 500 | `AccountLifecycleApiSpec` | integration | VERIFIED |
| CHECK: CLOSED requires zero balance; SYSTEM stays ACTIVE; `account_status_events` is append-only | `MigrationSpec`, `LedgerGuardsSpec` | integration | VERIFIED |
| Last status event agrees with `accounts.status`; accounts without events are ACTIVE | `InvariantCheckerSpec` | integration | VERIFIED |
| `payments_app` can `UPDATE accounts.status` and insert events, not update or delete them | `RuntimeRoleSpec` | integration | VERIFIED |

## Account lifecycle (issue #23)

| Requirement | Spec | Level | Status |
|---|---|---|---|
| Status transitions: ACTIVE and FROZEN may swap or close; CLOSED is terminal; same-status is refused | `AccountStatusSpec` | unit | VERIFIED |
| Operators freeze, unfreeze and close; customers get 403; close with money is 409 `ACCOUNT_BALANCE_NOT_ZERO`; SYSTEM stays ACTIVE; freeze declines transfers; reversal of a prior transfer still works on FROZEN; replay does not duplicate events; reason is stored and not logged | `AccountLifecycleApiSpec` | integration | VERIFIED |
| Closing while a transfer into the account runs never leaves CLOSED with money and never 500 | `AccountLifecycleApiSpec` | integration | VERIFIED |
| CHECK: CLOSED requires zero balance; SYSTEM stays ACTIVE; `account_status_events` is append-only | `MigrationSpec`, `LedgerGuardsSpec` | integration | VERIFIED |
| Last status event agrees with `accounts.status`; accounts without events are ACTIVE | `InvariantCheckerSpec` | integration | VERIFIED |
| `payments_app` can `UPDATE accounts.status` and insert events, not update or delete them | `RuntimeRoleSpec` | integration | VERIFIED |

Phases 5 and 6 are listed in DESIGN §12 and get rows here when each phase starts.
