# Progress log

Labels: **PLANNED** (designed, no code) · **IMPLEMENTED** (code exists) · **VERIFIED** (run here, output captured below).

## Feature status

| Area | Status |
|---|---|
| Design proposal (`docs/DESIGN.md`) | D1–D4, D7, D8, D9, D10, D11 decided; D5 and D6 recorded in ADR 0013 with Phase 4 |
| Phase 2 plan (`docs/phase-2-plan.md`) | Approved by the student (2026-10-29) |
| Phase 1: skeleton, PostgreSQL 18, health, Money, config, OpenAPI v0, threat model, ADRs, test matrix | **VERIFIED** (2026-10-29) |
| Phase 2, Slice 2a: ledger core (journal, guards, LedgerService, InvariantChecker) | **VERIFIED** (2026-10-29) |
| Phase 2, Slice 2b: API keys, `create-caller`, problem+json errors, account balance and statement reads | **VERIFIED** (2026-10-30) |
| Phase 2, Slice 2c: idempotency protocol (R3 retired), `TxRunner`, `POST /v1/accounts`, `POST /v1/admin/fundings` | **VERIFIED** (2026-10-30) |
| Phase 2, Slice 2d: transfers (D4 = 201 + DECLINED), outbox writes, fault injection, API concurrency (R4) | **VERIFIED** (2026-10-30) |
| Phase 2, Slice 2e: reversals (D7, ADR 0010), I9 mirror check, `reversed_by` | **VERIFIED** (2026-11-03) |
| Phase 2, Slice 2f: model-based runs (50 seeds × 200 operations through the API) | **VERIFIED** (2026-11-03) |
| **Phase 2 overall** | **VERIFIED**; waiting for the student's review |
| Phase 3: outbox relay, idempotent consumer, crash demos | **VERIFIED** (2026-12-08) |
| Phase 4: fraud rules, Redis velocity | **VERIFIED** (2026-12-08); see the log. Defaults stay above any legal amount, so Phases 1–2 behaviour is unchanged unless thresholds are lowered |
| Phase 5: ops and security | PLANNED (runtime DB role **VERIFIED**, ADR 0011) |
| Phase 6: benchmarks, Kubernetes | PLANNED |

### Phase 1 acceptance (DESIGN §12)

- [x] `./gradlew build` on the JDK 21 toolchain: 62 specs, 0 failed, 0 skipped
- [x] Every `org.eclipse.jetty*` module at 9.4.58 (dependency report)
- [x] Compose: PostgreSQL 18.6 and Redis 8.10.3 healthy
- [x] Flyway migrates a clean database; re-run is a no-op (`MigrationSpec`, smoke test)
- [x] jOOQ classes generated from the migrated schema and used by queries (`MigrationSpec`)
- [x] `/health/live` 200; `/health/ready` 200, 503 within 2 s without PG, 200 with `redis: DOWN` (`HealthApiSpec`)
- [x] `Money` / `TransferAmount` / `SupportedCurrencies` unit specs
- [x] Docs: OpenAPI v0 (drift-checked), threat model, ADRs 0001–0007, README, test matrix

### Phase 2 acceptance (DESIGN §12)

- [x] Concurrent duplicates: 50 threads → 1 payment, 1 entry, identical responses (`TransferConcurrencySpec`)
- [x] No overdraft: 20 × 10 on a balance of 100 → 10 POSTED, 10 DECLINED, 0 errors, balance 0 (`TransferConcurrencySpec`)
- [x] No deadlock leaks: opposite-direction transfers all post (`TransferConcurrencySpec`)
- [x] Same key, different payload → 422, original unchanged (`IdempotencyApiSpec`)
- [x] Invalid amounts (0, −1, max + 1, 1.5, "10", 2^63) → 400, nothing persisted (`TransferApiSpec`, `FundingApiSpec`)
- [x] Rollback: fault after postings, before commit → nothing persisted; the same key then posts once (`TransferAtomicitySpec`)
- [x] DB guards against direct SQL (`LedgerGuardsSpec`, `MigrationSpec`)
- [x] Property runs: 50 seeds × 200 operations; model == database; I5–I9 hold (`LedgerModelSpec`)
- [x] Reversal: mirroring entry, POSTED → REVERSED, a second reversal rejected (`ReversalApiSpec`)

## Phase 2 review (for the student)

Phase 2 is complete and every acceptance item has evidence. Before Phase 3, please go through:

1. **Your rationale, in your own words**, for D1 (Spark), D2 (single-transaction idempotency), D3 (ordered
   row locks), D4 (201 + DECLINED), D7 (decline uncovered reversals; FROZEN allowed), D9 (auth in Phase 2)
   and D11 (PostgreSQL 18). D8 is recorded. Each ADR ends with two explain-back questions.
2. **Accept or reject** ADR 0002 (jOOQ codegen from a real PostgreSQL) and ADR 0004 (money as `long`
   minor units); both are still Proposed. For ADR 0004 you proposed to accept, pending final confirmation.
3. **Confirm or change Claude's choices** made inside the approved plan. Each slice's log entry lists them;
   the ones with the widest effect:
   - 404 (not 400) for ids that aren't UUIDs; operators can't read customer accounts.
   - Idempotency stores only completed operations, and stores the response as text so replays are exact.
   - When several decline reasons apply, the source account's problem is reported.
   - The reversing operator is recorded on the payment (`reversed_by`, V6).
   - No jqwik: a seeded generator with step-level checks instead (DESIGN §11).
4. **Fill in the "can explain?" column** of the authorship table below.
5. **D10** is recorded in ADR 0012 (in-process queue). Your own rationale is still pending. A Redis Stream can replace `OutboxTransport` later.

## Current known gaps

- `Main` itself (command dispatch, connection setup) has no specs; each change is smoke-tested against
  Compose. Slice 2a found and fixed a real bug there that way (`migrate` with `DB_POOL_SIZE=1`).
  `create-caller`'s logic is covered by `CreateCallerCommandSpec`.
- `create-caller` prints the new key on stdout (logs go to stderr). Don't run it where stdout is
  collected as logs, such as a Kubernetes Job. A `--key-file` option is planned for Phase 5 (T24).
- `InvariantChecker` now also checks I12: a POSTED or REVERSED payment's entry has two postings that
  move exactly the payment's amount from source to destination. It still does not check that every
  POSTED payment has been delivered; that would fail every spec that does not run the relay.
  `OutboxCrashSpec` checks delivery and a single consumer effect after recovery.
- A customer can learn whether an account id exists by sending a transfer to it (T25, accepted: ids are
  random UUIDs).
- Fraud screening is on (Phase 4). Default thresholds sit above any legal transfer, so they do not change existing outcomes until a deployment lowers them.
- Every funding locks the SYSTEM account first (its id sorts lowest), so fundings serialize on that
  row. Acceptable for an operator action; measure in Phase 6.
- `LedgerModelSpec` runs one operation at a time; concurrency is covered by the concurrency specs, not
  the model. A seed replays exactly only with the same generator code. The spec adds about 40 s to the suite.
- Idempotency snapshots expire after 7 days and `purge-idempotency` deletes them (V8). Scheduling the
  command (cron now, Kubernetes CronJob in Phase 6) is still open. `TxRunner` retries aren't logged or
  counted (metrics in Phase 5).
- Account reads are owner-only, operators included, as the contract says. Revisit if operator tooling
  needs to read balances.
- Concurrency is proven at the service level only so far (two threads per direction on two
  accounts). The API-level specs (duplicates, overdraft races, hot account) come in Slice 2d.
- A reversal the receiver can't cover leaves no record anywhere (ADR 0010): tracking such cases needs a
  dispute or case record, not in scope.
- Fundings record their operator, key, account and amount on an append-only `fundings` row (V8).
  Reversals record theirs on the payment (`reversed_by`). Every new journal entry records `actor_id`
  (V11); FUNDING entries from before V11 stay NULL on the journal. A read-only operator query for
  fundings by actor is follow-up. Correlation ids and a fuller audit log are still Phase 5 (T7).
- Each entry costs three balance-trigger checks at commit (one per posting, one for the entry). Fine
  at this scale; measure in Phase 6.
- The dev-only DB password default in `AppConfig` must become required outside local dev (Phase 5).
- Four Jetty 9.4 advisories have no fixed 9.4 release on Maven Central. They are accepted in `osv-scanner.toml` until 2027-04-01. The lasting fix is another HTTP layer (ADR 0001).
- The OpenAPI contract is checked for route drift and basic structure but not linted as a whole.
  Account-read and error responses are checked against its schemas by `ContractSchemas`, a small
  validator for the keywords the contract uses; health responses aren't.
- `HttpApiStartupSpec` and `OpenApiContractSpec` build `HttpApi` with null dependencies because they
  never call a route. If `HttpApi` grows further, give it narrower dependencies.
- Its LAN-address check skips automatically on machines without a non-loopback IPv4 (some CI containers).
- Lettuce logs a macOS-only Netty DNS warning (`MacOSDnsServerAddressStreamProvider`). Harmless on Linux/containers.
- The old PostgreSQL 17 volume `payments-lab_pgdata` still exists (synthetic data, unreadable by 18). Remove with `docker volume rm payments-lab_pgdata` if unwanted.

## Log

### 2027-01-01 · Pinned tools, scans and one Jetty advisory closed off (#20)

**`test` 282 run and `integrationTest` 515 run, 0 failed, 0 skipped.** Run on local PostgreSQL 18 and Redis 8 without Docker, so the pinned images and the workflows are first run by CI.

- Actions are pinned by commit id, images by digest, Gradle downloads by SHA-256. With one checksum changed by hand, `compileTestGroovy` stopped with "Dependency verification failed" and named the library.
- OSV-Scanner was chosen over OWASP Dependency-Check: it needs no API key and no local database. It reads the runtime classpath that `runtimeDependencyList` writes. It fails on every finding that is not in `osv-scanner.toml`, whatever its severity.
- Baseline: four advisories, all in Jetty 9.4.58, with no fixed 9.4 release on Maven Central. Three do not apply here. CVE-2026-2332 (request smuggling through chunked bodies) does, so the API closes the connection after every chunked request. The new `ErrorResponsesApiSpec` feature failed before the change because the connection stayed open.
- `ContractSchemasSpec` used a statement line without `transferId`, which is required since #31. The sample now has it.

### 2027-01-01 · Transfer ids on statements (#31)

**AccountApiSpec and OpenApiContractSpec, all passed.**

`GET /v1/accounts/{accountId}/entries` returns `transferId` on TRANSFER and REVERSAL lines and null on FUNDING. The ledger module still does not read payments: the API makes one lookup for the page.

- Proposed, open for the owner: the receiver sees the id too, although `GET /v1/transfers/{transferId}` stays 404 for them. The id is random and says nothing else.

### 2027-01-01 · Operator account lifecycle with zero-balance close and audit trail (#23)

**AccountStatusSpec, AccountLifecycleApiSpec, MigrationSpec, RuntimeRoleSpec, LedgerGuardsSpec, InvariantCheckerSpec, OpenApiContractSpec, AuthApiSpec, LedgerServiceSpec, ReversalApiSpec, FundingApiSpec, TransferApiSpec, IdempotencyApiSpec and LedgerModelSpec (seed 17) VERIFIED.** This work is proposed, not decided.

V14 adds CHECKs so CLOSED needs a zero balance and SYSTEM stays ACTIVE, plus append-only `account_status_events`. Operators change status through `POST /v1/admin/accounts/{accountId}/status`. The account row is locked with `FOR NO KEY UPDATE`. The reason is stored, not logged, and not put in the outbox. Proposed: response includes `previousStatus` and `reason`. Run `check-invariants` before migrating a database that already has CLOSED rows with money.

- Red: `test --tests '*AccountStatusSpec'` failed to compile (`AccountStatus` missing).
- Green: those specs listed above, all passed. LedgerModelSpec seed 17 passed.
- Added after a review: status events have their own sequence. Ordered by transaction time, a change that had to wait for the account lock came before the change it waited for, and I15 reported a healthy account.

### 2027-01-01 · API key lifecycle: revoke, rotate, last_used_at, optional expiry (#18)

**ApiKeyCommandOptionsSpec, ApiKeyLifecycleApiSpec, ApiKeysMigrationSpec, AuthApiSpec, CreateCallerCommandSpec, RuntimeRoleSpec, FraudUpgradeSpec, OpenApiContractSpec and MigrationSpec VERIFIED.** This work is proposed, not decided.

V13 adds `api_keys` and copies one row per caller. Authentication reads only that table. Revoked, expired and unknown keys share the same 401. `rotate-key`, `revoke-key`, `revoke-caller` and `list-keys` run as the schema owner. `payments_app` can select keys and update only `last_used_at`. Proposed: default grace 24 hours, maximum 720; `last_used_at` at most once a minute, best-effort. `callers.api_key_hash` stays for one release. An older program beside this one would still accept a revoked key.

- Red: `test --tests '*ApiKeyCommandOptionsSpec'` failed to compile (`RotateKeyCommand` missing).
- Green: `test --tests '*ApiKeyCommandOptionsSpec' integrationTest --tests '*ApiKeyLifecycleApiSpec' --tests '*ApiKeysMigrationSpec' --tests '*AuthApiSpec' --tests '*CreateCallerCommandSpec' --tests '*RuntimeRoleSpec'`, all passed. Also FraudUpgradeSpec, UpgradeEvidenceSpec, JournalActorMigrationSpec, IdempotencyPurgeSpec, OpenApiContractSpec and MigrationSpec, all passed.

### 2027-01-01 · Request ids, JSON logs and Prometheus metrics (#22)

**RequestIdsSpec, LogbackJsonSpec, ObservabilityApiSpec, AuthApiSpec, TransferApiSpec, AccountApiSpec, ErrorResponsesApiSpec, PoolExhaustionApiSpec, OpenApiContractSpec and CreateCallerCommandSpec VERIFIED.** This work is proposed, not decided.

Every HTTP answer now carries `X-Request-Id`. A missing or unsafe value is replaced with a UUIDv4 and is never echoed or logged. Problem bodies use the same id as `correlationId`. Logs are JSON on stderr with MDC `requestId`, `callerId`, `httpMethod` and `route`. `GET /metrics` is public, matching OpenAPI `security: []` and "Internal network only"; labels are route templates, never ids. Proposed: Micrometer 1.15.12 and logstash-logback-encoder 8.1 (Jackson 2, Logback 1.6). Encoder 9.0 needs Jackson 3, so it was not used. `LOG_FORMAT=plain` was not added.

- Red: `test --tests '*RequestIdsSpec'`, 13 tests, 13 failed (`RequestIds` missing). `integrationTest --tests '*ObservabilityApiSpec'`, 10 tests, 10 failed (no `X-Request-Id`, `/metrics` 404).
- Green: those specs plus the related API specs, all passed. Full run: `test integrationTest`, unit 251 / 0 failed / 0 skipped, integration 464 / 0 failed / 0 skipped.

Review of that change, same day. Four things were wrong and are fixed, each with a spec:

- A transfer was counted inside its transaction, so a commit that failed and was retried counted a transfer that never existed, up to three times. Outcomes are now counted once, after the commit, in `HttpApi.executeTransfer` and `Idempotency.execute`. Red: 3 counted instead of 0.
- Each scrape ran three counts over `outbox_events`, for anyone who could reach the port and before the runtime user check (ADR 0011). Now one query covers the three gauges, its answer is kept for ten seconds, and the gate is asked first. Unknown is NaN, not 0.
- The HTTP method went into a label as the client sent it, so made-up methods created series without limit. Unknown methods now share `OTHER`.
- The spec for the JSON logs only searched `logback.xml` for words. It now encodes an event and parses the line.

Not measured yet from DESIGN §12: fraud decisions per rule, outbox age and delivery retries. Full run after the review: unit 256 / 0 failed / 0 skipped, integration 466 / 0 failed / 0 skipped, on a local PostgreSQL 18.7 without Docker.

### 2026-12-31 · Persist operator review attribution and note (#28)

**FraudApiSpec, RuntimeRoleSpec, MigrationSpec, TransferApiSpec, ReversalApiSpec and OpenApiContractSpec VERIFIED.** This work is proposed, not decided.

V12 stores `reviewed_by`, `reviewed_at`, `review_decision` (`APPROVE` or `DECLINE`, matching the API) and `review_note`. A trigger writes them once. Operators see them; customers do not. The note is not logged and not put in an event.

- Red: `integrationTest --tests '*FraudApiSpec' --tests '*RuntimeRoleSpec'`, 28 tests, 2 failed. Review responses had no `reviewedBy`; `reviewed_by` did not exist.
- Green: those specs plus MigrationSpec, TransferApiSpec, ReversalApiSpec and OpenApiContractSpec, all passed.

### 2026-12-31 · Extend invariant checks and check-invariants (#24)

**InvariantCheckerSpec, CheckInvariantsCommandSpec, MaintenanceCommandsSpec, FraudUpgradeSpec and JournalActorMigrationSpec VERIFIED.** This work is proposed, not decided.

I12 already checked posted amounts. Added the reversal-link check, I13 for missing outbox events, a per-currency trial balance, `--json`, and a REPEATABLE READ READ ONLY snapshot for the command. CLOSED is a status, but accounts can be closed with a balance today, so that check was left out.

- Red: `integrationTest --tests '*InvariantCheckerSpec' --tests '*CheckInvariantsCommandSpec'`, 16 tests, 6 failed. I12b and I13 were not reported; `trialBalance` and the `--json` command signature were missing.
- Green: those specs plus MaintenanceCommandsSpec, FraudUpgradeSpec and JournalActorMigrationSpec, all passed. Upgrade fixtures now insert the outbox rows I13 requires.

### 2026-12-31 · Fail fast Redis reconnects in RedisVelocityStore (#29)

**RedisVelocityStoreSpec, RedisVelocitySpec and FraudOutageSpec VERIFIED.** This work is proposed, not decided.

The connection field is volatile. Connect runs outside the monitor. A failed connect starts a wait from 200 ms up to 2 s on the injected clock; other callers fail fast and the transfer goes to REVIEW. After Redis is back, the same process reconnects.

- Red: `test --tests '*RedisVelocityStoreSpec'`, 3 tests, 2 failed. Ten concurrent blackhole calls took 6476 ms; ten calls after a failure took 6001 ms.
- Green: `test --tests '*RedisVelocityStoreSpec' integrationTest --tests '*RedisVelocitySpec' --tests '*FraudOutageSpec'`, all passed.

### 2026-12-31 · Reject control characters in optional request text (#30)

**RequestBodySpec, TransferApiSpec and FraudApiSpec VERIFIED.** This work is proposed, not decided.

`RequestBody.optionalText` now rejects U+0000 and the other C0 controls plus DEL. Tab, line feed and carriage return stay allowed, as they were. A rejected body is 400 with a field error, stores nothing, and does not consume the idempotency key.

- Red: `test --tests '*RequestBodySpec'`, 52 tests, 4 failed. NUL, bell, unit separator and DEL were accepted.
- Green: `test --tests '*RequestBodySpec' integrationTest --tests '*TransferApiSpec' --tests '*FraudApiSpec' --tests '*OpenApiContractSpec'`, RequestBodySpec 52 passed, TransferApiSpec and FraudApiSpec including the new NUL cases passed, OpenApiContractSpec 3 passed.

The API red run was not captured: Gradle stopped after the unit failures.

### 2026-12-31 · Count only POSTED payments as known destinations (#27)

**FraudApiSpec VERIFIED.** This work is proposed, not decided. The owner has not written a rationale.

`FraudScreen` now treats a destination as known only when a payment from that source to that destination is `POSTED`. A prior `REVIEW_REQUIRED`, `DECLINED` or `REVERSED` row does not. Proposed, still open for the owner: a payment that was reversed later does not keep the destination known.

- Red: `integrationTest --tests '*FraudApiSpec'` with the new cases, 12 tests, 4 failed. Later transfers posted after REVIEW_REQUIRED, insufficient-funds DECLINED, operator DECLINE, and REVERSED.
- Green: same command, 12 tests, 0 failed.

The existing `payments_source_created_idx` is `(source_account_id, created_at)`. No new index was added.

### 2026-12-29 · Cover remaining statement cursor spellings

**Unit specs VERIFIED on the isolated route. HTTP spec VERIFIED in CI.** This work is
AI-proposed. The student has not decided it and has not written a rationale.

The decoder in `8e7b95d` already required a round trip to the emitted string. The unit spec
still missed three inputs that Java's URL decoder accepts and that the pager never emits: a
noncanonical last character when the payload leaves 4 unused bits (`djE6MR`), a truncated
canonical cursor (`djE6ND`, which decoded as posting 4), and a padded noncanonical spelling
(`djE6NDJ=`). Those three rows were added to `EntryCursorSpec`. `AccountApiSpec` gained one
HTTP feature: a padded cursor gets `400 VALIDATION_FAILED` naming `cursor`. A control read of
the same statement must return 200 first.

- Isolated Gradle project in `build/cursor-tmp`, JDK 21, Gradle 9.8.2, `--no-daemon`. Docker
  was not available (`docker` not on PATH; Testcontainers found no environment). Regular
  `.\gradlew.bat --no-daemon test` and `integrationTest --tests '*AccountApiSpec'` both failed
  at `:generateJooq` with `Could not find a valid Docker environment`.
- With the round-trip check in place, `EntryCursorSpec` passed 25/25.
- With the check of `8e7b95d` taken out, Spock reported `25 tests completed, 6 failed`. The
  six failures were the three cases from `8e7b95d` plus the three new rows. Each failed with
  `WrongExceptionThrownError`: no `IllegalArgumentException`. The check was then restored
  byte-identical to `HEAD` (`git diff` empty).
- After restore, the seven isolated specs totalled 95 tests, 0 failures, 0 errors, 0 skips:
  `EntryCursorSpec` 25, `EntryKindSpec` 9, `JournalEntryRequestSpec` 14, `MoneySpec` 8,
  `SupportedCurrenciesSpec` 8, `TransferAmountSpec` 10, `PaymentStatusSpec` 21.
- A review of `3eef35c..HEAD` found no production bug that a new failing test could confirm.
  Round trip held for posting ids 1 through 5000 and for longer ids up to `Long.MAX_VALUE`.
  Run `./gradlew build` with Docker before integrating, including the new HTTP feature.
- After joining `main` at `7ddec63`, the same seven isolated specs totalled 96 tests, 0 failures, 0 errors, 0 skips
  (`main` added one `JournalEntryRequestSpec` case).
- CI ran the full suites with Docker on `a68e8f8`: 227 unit and 430 integration cases passed, none failed or
  skipped. They include the new `AccountApiSpec` feature for a padded cursor.

### 2026-12-26 · Accept only statement cursors the API emits

**VERIFIED locally for the isolated specs.** The previous decoder accepted padded strings
and alternate spellings of the last character. The statement API only emits the unpadded
form. A decoded posting ID must round-trip to that exact string. Existing valid pages keep
their IDs. This change is AI-proposed. The student has not decided it and has not written
a rationale. Phase 2 review remains open.

- Before the change, Spock reported `22 tests completed, 3 failed` in `EntryCursorSpec`.
  Each additional example expected an exception that the old decoder did not raise.
- After the change, `EntryCursorSpec` passed 22/22. Across seven specs covering the cursor,
  amounts, journal rules and payment states, XML results totalled 92 tests, zero failures,
  errors or skips. Used JDK 21, Gradle 9.8.2 and the pinned Spock and Groovy versions.
- The temporary Gradle project pointed directly at the source and spec files. It needed
  no database. Docker was unavailable for the regular jOOQ generation step. Run
  `./gradlew build` with Docker before integrating, including the HTTP and model tests.

### 2026-12-23 · Review fix for #15, round 2: no journal, no verdict

Review finding (High): a missing `journal_entries` counted as "does not own". A non-superuser migration
login started as `serve` before V2 passed the check, the gate cached it, and after that login migrated
it was served as the table owner without `ALLOW_PRIVILEGED_DB_USER`.

- `RuntimeDbUser` now keeps the check pending while `public.journal_entries` does not exist (a superuser
  is still refused at once; the override still lets any user start). README and ADR 0011 also say how
  to create `payments_app` in place on a database with data, instead of deleting the volume.
- **Verified here** (integration specs against a local PostgreSQL 16.16 standing in for the CI
  container; CI uses 18): new `RuntimeRoleSpec` feature: serve as a non-superuser schema owner on an
  empty database, readiness 503 and the log says the journal does not exist; migrate as that login;
  the next probe refuses it, `/v1` 503, nothing stored. Without the fix it fails (readiness 200 before
  migration). With the fix all 13 `RuntimeRoleSpec` features pass.
- `HealthApiSpec` started `serve` on a container nobody had migrated and expected readiness 200. An
  unmigrated database is now (correctly) unready, so its setup runs `migrate` first, like a real
  deployment. Its assertions are unchanged.
### 2026-12-23 · Review fixes for #13, round 3: a purged reversal key

Review finding (High): purge deleted every expired snapshot, but only transfers, fundings and openings
have a permanent backstop. After purge one operator could reverse posted A with key K, then reverse
posted B with the same K (also through a V7 writer, which only consults the snapshot).

- `IdempotencyPurge` now deletes only `PURGEABLE` operations (`account.create`, `funding.create`,
  `transfer.create`). Every other snapshot is kept, so a later operation without a backstop is kept by
  default. AI-proposed: the smaller safe design (keep the snapshots) instead of a new durable key table.
- V8 (not merged, edited in place) also records by id, in append-only `fundings_without_key`, the
  FUNDING entries no snapshot names (written outside the API). #21's I11 uses that list instead of a
  date, because once a snapshot is purged nothing else tells such an entry from a lost `fundings` row.
- **Verified here** (integration, local PostgreSQL 16.16): `ReversalApiSpec` "after purge one
  operator's reversal key still cannot reverse a second transfer …": K on B is 422 before and after
  purge, the V7 claim as `payments_app` inserts nothing, B's status, entries, balances and events are
  unchanged, and an independent key still reverses B. Without the fix the reversal after purge is 201.

### 2026-12-23 · Review fixes for #13, round 2: rollback after purge, disable during a batch

Review findings (both High): (1) after a purge, a server older than V8 claims the purged key again and
credits twice (it writes no `fundings` row and answers retries from the snapshot only); disabling first
did not help. (2) `run` checked the gate once, so a batch could still delete after `disable` returned.

- V8 (not merged, edited in place) adds `idempotency_key_not_expired`, a deferred constraint trigger on
  `idempotency_keys` inserts, the same pattern as V4's `idempotency_keys_have_response`. At commit it
  refuses (23505) a snapshot whose key already has a `fundings` row or an account opening for another
  resource. This version's writers look the backstop up first and roll back with 409, so they never
  reach it; a first use and a normal replay are unaffected. AI-proposed: make the old writer safe
  rather than refuse it outright, so a rollback keeps serving new keys.
- `IdempotencyPurge.run` runs each batch in its own transaction, which first locks the gate row
  `FOR SHARE` and stops if it is gone. `disable`'s DELETE therefore waits for a running batch.
- **Verified here** (integration specs, local PostgreSQL 16.16): four new `IdempotencyPurgeSpec`
  features. Two replay the V7 server's own statements (captured from PostgreSQL's statement log while
  #15's FundingApiSpec and AccountCreationApiSpec ran) as `payments_app` on a database at V8: fund or
  open under K, purge, retry K. Without the V8 check both retries commit (second credit, second
  account); with it the commit is refused and balance and accounts are unchanged. Two use new fault
  points: disable between batches → 1 deleted, 2 kept (3 deleted before the fix); disable during a
  batch is seen waiting on the lock (did not wait before the fix). All 11 features pass.

### 2026-12-23 · Review fixes for #16, round 2: no leaked leases, bounded queue

Review findings: (Medium) each failed consumption left its lease in `InProcessOutboxQueue` for good,
and the ready queue was unbounded; (Low) `OutboxDeliveryApiSpec` could see the effect before the
relay committed `PUBLISHED`.

- `OutboxConsumer` releases the lease when recording or applying fails before its commit; recovery
  redelivers the `PUBLISHED` row from SQL. C5 (the explicit crash point after commit) still keeps
  its lease, so the in-process duplicate demo is unchanged.
- The queue holds at most 1,000 messages (`InProcessOutboxQueue(capacity)`). Full means
  `QueueFullException`; the relay rolls back that row's savepoint and ends the batch, so the rest
  stay `PENDING` with no attempt counted (no path to `DEAD` from a slow consumer).
- `OutboxDeliveryApiSpec` waits for the effect and `PUBLISHED` together.
- **Verified here** (local PostgreSQL 16.16): new `OutboxRelaySpec` features: queue of 2, three
  pending rows → 2 published, the third `PENDING` with 0 attempts, published on the next pass (round 1:
  3 handled); a trigger fails the first five `event_deliveries` inserts while the live worker runs →
  effect once, 0 leases, 0 queued (round 1: 5 leases). New unit `InProcessOutboxQueueSpec` (2).
  `OutboxCrashSpec` (C1–C6 and the kill -9 restart) and `OutboxDeliveryApiSpec` pass.

### 2026-12-24 · Review fixes for #14, round 5: superuser only, and the upgrade rehearsed

Review findings (Medium, README only): (1) the terminate query in step 2 had no `backend_type`
filter, so an owner without superuser hit `permission denied` on an autovacuum worker or another
role's session and the whole query stopped; (2) `CREATE ROLE` in step 4 needs `CREATEROLE`, which an
owner with only `CREATEDB` lacks; (3) steps 5 and 6 did not name `DB_MIGRATION_PASSWORD`, and step 6
named neither migration variable, so `check-invariants` connected as the runtime role.

- The variant for an owner without superuser is gone: the section says once that every SQL step runs
  as a superuser. That settles (1) and (2) at their cause. Decided by the review coordinator, not
  the owner; listed for the owner.
- The terminate query has the same `backend_type = 'client backend'` filter as the session check.
- Steps 5 and 6 give the whole command with `DB_URL`, `DB_MIGRATION_USER` and
  `DB_MIGRATION_PASSWORD`; the variable table lists `check-invariants` for the migration user (the
  code already used it: `Main.withMaintenanceDb`).
- A lost session: "drop the copy and go on from step 3" now holds only before step 8; between the two
  renames, run the second rename and drop nothing. Step 8 says `DB_URL` names `payments` again (it
  said "as before", which was the copy in steps 5 and 6). `CREATE ROLE` ends with `;`.
- **Rehearsed here** (local PostgreSQL 16 from `apt-get download`, 127.0.0.1 only, superuser
  `payments`; `main` and this build from `installDist`; `./gradlew run` for steps 5 and 6). A script
  took every command from this README section; only the `…` placeholders were filled in. Synthetic
  data from `main`: three callers, two accounts, a funding, two transfers, a reversal.
  - Pass 1 (rollback): a forgotten superuser session on `payments` was ended by the terminate query
    ("terminating connection due to administrator command"); both checks passed (`f`, no rows); a
    superuser could not connect ("not currently accepting connections"). Copy, `pg_dump` of the copy,
    `payments_app` created, `migrate` on the copy (V7 to V10, exit 0), `check-invariants` (exit 0).
    Step 7: copy dropped and `payments` opened again: still schema 6, the same counts; `main` served,
    read the balance (4000) and posted a new transfer.
  - Pass 2 (switch): lock, copy, migrate and check again (all as above); the first rename in one
    session, then a new session: `\l` (run as `psql -l`) showed `payments_before_upgrade` and
    `payments_upgrade`, and a client could not connect to `payments` ("does not exist"). The second
    rename: `payments` open, `payments_before_upgrade` locked, the same counts as the locked
    database. This build as `payments_app`: readiness 200, a transfer `POSTED`, a funding 201,
    `check-invariants` exit 0, schema 10.
  - An earlier run whose data also had a FUNDING entry written outside the API (no snapshot): step 6
    failed with I11 for that entry, and step 7 left `payments` at schema 6 with the same counts. This
    build has no exemption for such an entry; that is #21's part.
  - Not rehearsed: a role that is not a superuser, other PostgreSQL versions, a database of real
    size, servers behind a load balancer, restoring the dump on another server.

### 2026-12-24 · Review fixes for #14, round 4: lock the database during the upgrade

Review finding (High): the restore rule could still lose an acknowledged write. Nothing stopped a
new session between the fingerprint check and `pg_restore`, and the fingerprint could stay equal
after writes (a purge's delete and a new account cancel out; outbox and other tables were not in it).

- README "Upgrading a database that has data": the fingerprint is gone. Step 2 locks the database
  with `ALTER DATABASE … ALLOW_CONNECTIONS false`, ends the open sessions and checks both; `migrate`
  and `check-invariants` run on a copy (`CREATE DATABASE … TEMPLATE`), which is also what `pg_dump`
  backs up. A rollback drops the copy and opens the locked database again, so nothing is restored
  over it; going forward renames the copy into place while the old database stays locked. The text
  says who can run it, what to do after a lost session, and why `CONNECTION LIMIT` or
  `REVOKE CONNECT` would not stop `main`'s server (it logs in as the table owner, a superuser in
  Compose). AI-proposed; listed for the owner. No code, migration or test changed.
- Checked against the PostgreSQL documentation (versions 16, 18 and current): `ALLOW_CONNECTIONS`
  ("no one can connect", existing sessions stay until ended), `CONNECTION LIMIT` (not enforced for
  superusers), `CREATE DATABASE … TEMPLATE` (fails while the source has other sessions; does not copy
  database-level grants or settings), rename and `pg_terminate_backend` rights, `pg_hba.conf` (needs
  file access and a reload; not used).
- **Not rehearsed:** no PostgreSQL was available offline on this machine for this round.

### 2026-12-23 · Review fixes for #14, round 3: foreign holds, review keys, one upgrade procedure

Review findings (High): (1) approving a held payment posted it without checking that its recorded
caller owns the source; a hold imported from before screening could debit another owner. (2) A review
key, like a reversal key, had no record after purge. (3) The cutover text was not one procedure and
did not stop every writer.

- `TransferService.review` checks ownership before an approval posts; otherwise
  `HoldSourceNotOwnedException` → 422 `INVALID_ACCOUNT_COMBINATION`, the payment stays held, and a
  decline still works. AI-proposed: refuse and keep the hold rather than decline it automatically.
- Review keys: #13's purge keeps every snapshot outside `PURGEABLE`, so nothing changes in code here.
- README "Upgrading a database that has data" is now one procedure from `main` to this build: stop
  every writer and check `pg_stat_activity`, record a write fingerprint, back up, create the role,
  `migrate`, `check-invariants` (new command), restore only if the fingerprint is unchanged, then start
  this build without traffic and check readiness. Fix forward after that.
- **Verified here** (integration, local PostgreSQL 16.16): `FraudUpgradeSpec` foreign hold (without the
  check the approval is 200 and bob loses 300); `FraudApiSpec` review key across purge (without #13's
  purge filter the approval after purge is 200); `MaintenanceCommandsSpec` `check-invariants`.

### 2026-12-23 · Review fixes for #14, round 2: held payments, cutover, contract

Review findings: (High) V10 still failed on a schema-valid V9 database holding a `REVIEW_REQUIRED`
payment (V5 allows one; V10 marked it `UNSCREENED` and then required `REVIEW` for that status);
(Medium) the cutover was undocumented: a pre-V10 server's transfers fail with `23502` once V10 runs;
(Low) the review POST missed 411/413 in `openapi.yaml`, and a comment credited `payments_one_per_key`
to V8 (V5 created it).

- A held payment from before screening stays `REVIEW_REQUIRED` and becomes `UNSCREENED` like every
  other old row. `payments_review_was_screened_review` now reads "held means screened REVIEW, or older
  than screening". No screening evidence is made up, no money moves at upgrade, and an operator
  settles it with the existing review endpoint (approval re-checks funds; events say `UNSCREENED`).
  New rows still cannot claim `UNSCREENED` (insert trigger). AI-proposed; listed for the owner.
- README "Upgrading a database that has data": drain old writers, back up, `migrate`, start the V10
  build; V10 is forward-only, and going back means the pre-V10 backup.
- `openapi.yaml` lists 411 and 413 on `POST /v1/admin/reviews/{transferId}`; comment fixed.
- **Verified here** (local PostgreSQL 16.16): new `FraudUpgradeSpec` feature: a V9 database with two
  held payments migrates; both stay held and `UNSCREENED`; as `payments_app` one approval posts
  (balances 700/300) and one decline is `RISK_DECLINED`; events say `UNSCREENED`; `InvariantChecker`
  clean. With the old constraint the migration fails (`23514`). `FraudApiSpec` (6) and
  `OpenApiContractSpec` (3) pass.

### 2026-12-24 · Review fixes for #21, round 5: superuser only, and the V11 upgrade rehearsed

Review findings (Medium, README only): the same two as #14 round 5 (the terminate query and
`CREATE ROLE` for an owner without superuser), and step 6 ran `check-invariants` without
`DB_MIGRATION_USER` and `DB_MIGRATION_PASSWORD`, so it connected as `payments_app` and failed with
`permission denied` on `fundings_without_key`, which would have rolled back a healthy upgrade.

- README "Upgrading a database that has data" takes #14's round-5 text: every SQL step as a
  superuser (decided by the review coordinator, not the owner; listed for the owner), the terminate
  query filtered to client backends, the whole command with the three variables in steps 5 and 6,
  the lost session between the two renames, `DB_URL` naming `payments` again in step 8. The V11
  parts are as in round 4. The variable table lists `check-invariants` for the migration user.
- **Rehearsed here**, the same way as #14 round 5 (local PostgreSQL 16, superuser `payments`, every
  command taken from this README section by a script; `./gradlew run` for steps 5 and 6). The
  synthetic data from `main` also had one FUNDING entry written outside the API (no snapshot).
  - Pass 1 (rollback): the forgotten superuser session was ended, both checks passed, a superuser
    could not connect; copy, `pg_dump` of the copy, `payments_app` created, `migrate` on the copy (V7
    to V11, exit 0), `check-invariants` (exit 0: V8 listed the outside entry in
    `fundings_without_key`). Step 7 left `payments` at schema 6 with the same counts; `main` served
    and posted again.
  - Pass 2 (switch): lock, copy, migrate and check again; the first rename, a new session (`\l` as
    `psql -l`: `payments_before_upgrade` and `payments_upgrade`; `payments` "does not exist"), the
    second rename. The new `payments` had the locked database's counts. This build as
    `payments_app`: readiness 200, a transfer `POSTED`, a funding 201, `check-invariants` exit 0,
    schema 11; `fundings_without_key` holds the one outside entry, `journal_entries_without_actor`
    two entries, as many as the old fundings (one through the API, one outside it).
  - Not rehearsed: a role that is not a superuser, other PostgreSQL versions, a database of real
    size, servers behind a load balancer, restoring the dump on another server.

### 2026-12-24 · Review fixes for #21, round 4: the same database lock

Review finding (High): the same restore gap as #14 (no lock between the fingerprint check and
`pg_restore`, and a fingerprint that could stay equal after writes).

- README "Upgrading a database that has data" takes #14's round-4 procedure word for word: lock with
  `ALLOW_CONNECTIONS false`, migrate and check a copy, roll back by opening the locked database again,
  go forward by renaming the copy into place. Only the parts about V11 differ (the target version,
  what V8, V10 and V11 do to existing rows, the I11 and I9b note, and why an older build cannot
  post). AI-proposed. No code, migration or test changed.
- The README no longer says the procedure was rehearsed: the rehearsal above (round 3) covered the
  fingerprint and `pg_restore` procedure. **Not rehearsed:** no PostgreSQL was available offline on
  this machine for this round.

### 2026-12-23 · Review fixes for #21, round 3: evidence instead of dates, one upgrade procedure

Review findings (High): (1) I11 exempted every FUNDING entry older than V8's install time and I9b
every entry older than V11's, so a lost `fundings` row, a backdated entry, another session time zone
(`installed_on` has no zone) or missing history went unseen. (2) A V7 writer's funding on V8 failed
I11 forever while purge stayed off. (3) The rollback text offered a restore after traffic and a
constraint-drop shortcut.

- V8 (in #13) lists by id the FUNDING entries no snapshot names (`fundings_without_key`). V11 first
  rebuilds the backstops of snapshots an older server left (as `enable-idempotency-purge` does), then
  lists by id the entries left without an actor (`journal_entries_without_actor`). Both lists are
  append-only. I11 and I9b exempt only those ids; if a list is missing they report it and exempt
  nothing. I9b also reports a missing actor constraint. AI-proposed.
- README: one procedure from `main` to this build (V7–V11 in one `migrate`); restore only while the
  write fingerprint is unchanged; the constraint-drop shortcut is gone.
- **Verified here** (integration, local PostgreSQL 16.16): `UpgradeEvidenceSpec`, six features (lost
  matched row before and after V11, backdated entries, zones UTC−12/UTC+14 and deleted history rows,
  missing evidence, a V7 writer's late funding). All six fail on the round-2 checker and V11.
- **Rehearsed here** (local PostgreSQL 16.16, the `main` build and this build from `installDist`): a
  V6 database written through `main`'s API (two accounts, a funding, two transfers, a reversal) plus a
  funding written outside the API; README steps 1–5 (no other session, fingerprint, `pg_dump`, role,
  `migrate` to 11, `check-invariants` exit 0, one id in each list as expected); a restore at step 6
  (fingerprint unchanged, `pg_restore`, schema back at 6, the `main` build serves alice's balance 4000);
  steps 1–7 again, this build ready (200) as `payments_app`, a transfer POSTED and a funding 201,
  `check-invariants` exit 0, and the fingerprint moved, so step 6 would now refuse a restore.

### 2026-12-23 · Review fixes for #21, round 2: purge fixtures on V11, I11 history, cutover

Review findings: (High) four `IdempotencyPurgeSpec` cases failed in setup on V11 (actor-less journal
inserts, 23514); (Medium) a pre-V11 build cannot post once V11 runs, and the cutover was not
written down; (Medium) a FUNDING entry written outside the API before V8 (no snapshot) migrated into
a permanent I11 violation; (Low) no test that an actor-less funding between V7 and V11 is not I9b;
V11's comment on old fundings was stale.

- The `fundings` guard fixture names its actor. The older-server feature now runs on a database
  migrated to V8 only, writes with the V7 server's captured SQL as `payments_app`, then upgrades to
  the latest version before this version's retry is refused; it ends with the whole invariant list.
  Assertions are unchanged; two were added (balance 800, invariants clean).
- I11 exempts a FUNDING entry that has no `fundings` row and was created before V8 was installed
  (such an entry never had a key; its operator is unknown and its actor stays NULL). Every funding
  since V8 still needs exactly one row. AI-proposed; listed for the owner.
- README "Upgrading a database that has data": V11 cutover (drain, back up, migrate, start V11
  builds), forward-only, and a stopgap for an unavoidable rollback (drop the actor constraint; I9b
  lists what the old build posts).
- **Verified here** (local PostgreSQL 16.16): `IdempotencyPurgeSpec` 11/11 (round 1 on V11: 4 failed in
  setup); `JournalActorMigrationSpec` 2/2: a V6 database with an API funding (snapshot), an outside
  funding (none), a transfer and a reversal migrates with an empty invariant list; with the old I11
  query it reports I11 for the outside funding; the V7–V11 funding feature reports I9b with a V7
  cutoff. `InvariantCheckerSpec` 10/10 (a post-V8 FUNDING without a row is still I11).

### 2026-12-23 · #21 rebased on the review fixes

The migration is now V11. `InvariantChecker` I9b compares against V11's install time (it was V7), so
entries written between V7 and V11 are not reported. I9b reads `flyway_schema_history`, which
`payments_app` cannot read (#15), so the checker runs as the migration user, as every spec does.
`FundingService.fund(tx, accountId, amount, operatorId, key)` carries both #13's key and #21's actor
(the operator); the old overload that used the account's owner is gone, and its callers (including
#12's `PoolExhaustionApiSpec` fixture) name an actor. I11 (#13), I12 (#16) and I9b (#21) are all kept.
An approved review posts the transfer entry with the customer who asked for it as the actor, the
same rule V11 uses to back-fill transfers; `FraudApiSpec` checks it. AI-proposed: the approving
operator is not on the entry (review stores no reviewer yet). Not done: V11 could back-fill old
FUNDING actors from #13's `fundings.operator_id`; they stay NULL as #21 intended.

- **Verified here:** `./gradlew test` → 219 run / 0 failed; integration specs compile. Against a
  local PostgreSQL 18.7: a V6 database with a funding, a transfer and its reversal migrated through
  V11 (transfer and reversal actors back-filled, funding NULL, payment `UNSCREENED`, four append-only
  triggers enabled, I9b clean); an entry without an actor was refused; `payments_app` was refused
  `flyway_schema_history`. Through `App.start` as `payments_app`, an approved review's entry named
  the customer and a reversal named the operator; `InvariantChecker` reported nothing.
- **IMPLEMENTED, runs in CI:** `JournalActorMigrationSpec`, the new `FundingApiSpec`, `InvariantCheckerSpec`,
  `LedgerGuardsSpec`, `LedgerServiceSpec` features and the `FraudApiSpec` actor check.

### 2026-12-22 · Journal actor attribution (issue #19)

Every new FUNDING, TRANSFER and REVERSAL entry stores the authenticated caller in `journal_entries.actor_id`
(V11; V7 before the stack was renumbered), so a funding stays attributable after the 7-day idempotency snapshot is purged. Transfers and
reversals already named their caller on the payment; V11 back-fills those journal rows. Pre-V11 FUNDING
rows stay NULL. The API response shapes are unchanged.

- Tests first: `FundingApiSpec`, `TransferApiSpec` and `ReversalApiSpec` queried `actor_id` and failed
  with `column "actor_id" does not exist` (3 failed).
- Then `./gradlew build`: `test` 199 run / 0 failed / 0 skipped; `integrationTest` 352 run / 0 failed /
  0 skipped.

### 2026-12-23 · Review fixes for #14: populated upgrade and review grants

Rebased on #16. The migration is now V10 and the ADR is 0013 (0011 is #15's runtime role, 0012 is
#16's transport). The expiry check before screening (#13) is kept: `create` still answers a purged
key with 409 before the rules or Redis are consulted, and the `payments_one_per_key` backstop moved
into `store()`.

- **High:** V10 added three NOT NULL columns with no default or backfill, so one existing payment
  failed the migration. V10 now adds them nullable, marks older payments `UNSCREENED` (ruleset
  `none`, no reasons), then sets NOT NULL. A trigger refuses an INSERT that claims `UNSCREENED`, so
  new payments must carry a real decision. `TransferService` treats a stored `UNSCREENED` as "no
  decision": reversing an older payment works and its event says `fraudOutcome: UNSCREENED` with a
  null ruleset. AI-proposed: an explicit marker value rather than leaving the columns nullable.
- **High (on integration):** review updates `decline_reason` and `journal_entry_id`, which #15's V7
  did not grant. V10 grants both to `payments_app`. `FraudApiSpec` now runs as `payments_app` (it
  asserts so), so its approve, decline and approve-without-funds features cover both decisions
  under the runtime role.
- **Verified here:** `./gradlew test` → 218 run / 0 failed. Against a local PostgreSQL 18.7: #14's
  original V10 on a V9 database with payments failed (`column "fraud_ruleset" … contains null
  values`); the new V10 migrated it, both old rows became `UNSCREENED`, an `UNSCREENED` insert and an
  insert without a decision were refused, and `payments_app` could update the two review columns but
  not `fraud_outcome`. With #14's original V10, that `payments_app` update was refused (`permission
  denied for table payments`). Through `App.start` as `payments_app`: the old POSTED payment
  reversed (201, event `UNSCREENED`), two new transfers went to REVIEW with Redis down, one approve
  (POSTED) and one decline (RISK_DECLINED) succeeded, and `InvariantChecker` reported nothing.
- **IMPLEMENTED, runs in CI:** `FraudUpgradeSpec` (new) and the `FraudApiSpec` review features as
  `payments_app` (they need the Testcontainers database, so they were not run here).

### 2026-12-23 · Review fixes for #16: lost handoff and a real delivery path

Rebased on #13. The migration is now V9 and the ADR is 0012 (0011 is #15's runtime role).

- **High:** the relay marked a row PUBLISHED before the consumer had persisted anything, so a kill in
  that gap lost the only copy (the in-process queue). `OutboxRelay.recoverUnconsumed` puts PUBLISHED
  rows with no `processed_events` row back to PENDING after a grace period. New crash point C6 in
  `CrashDemo` and `scripts/outbox-crash.sh` stops exactly there, with an asynchronous handoff.
- **Medium:** a normal server had no delivery path. `serve` now runs `OutboxWorker` (relay and
  consumer threads, recovery on start and every 30 s), gated on the runtime-user check.
  `OUTBOX_RELAY_ENABLED=false` turns it off; specs using the 10-argument `AppConfig` leave it off.
  V9 grants `payments_app` the relay's column updates and the consumer tables. An idle relay logs
  at debug only. AI-proposed: the worker runs inside `serve` rather than as a separate command.
- **Verified here:** `./gradlew test` → 213 run / 0 failed (new `AppConfigSpec` feature). `serve`
  against a local PostgreSQL 18.7 as `payments_app`: a seeded PUBLISHED row with no consumer effect
  was put back and delivered once at startup; a transfer posted through the API was published and
  applied once (1 delivery, 1 effect each).
- **IMPLEMENTED, runs in CI:** `OutboxCrashSpec` C6 (kill row and restarted-worker feature) and
  `OutboxDeliveryApiSpec` (they need the Testcontainers database, so they were not run here).

### 2026-12-08 · Phase 3: outbox relay, consumer, crash demos (issue #6)

D10 is an in-process queue (ADR 0012). The student's own rationale is still pending. A Redis Stream
can replace `OutboxTransport` later; the outbox tables would not change. Delivery is at-least-once.
The consumer dedupes by `event_id`. This is not exactly-once.

**What was built**
- V9 (V7 before the stack was renumbered): `processed_events`, `event_deliveries`, `consumer_effects`.
- `OutboxRelay` locks up to 100 due rows with `FOR UPDATE SKIP LOCKED`, publishes, then marks
  `PUBLISHED`. A transport failure sets `available_at` to `min(2^attempts seconds, 5 minutes)` ±20%
  and marks the row `DEAD` after 8 attempts. Each pass logs backlog, oldest pending age, and the
  dead count (`OutboxRelay.snapshot`).
- `OutboxConsumer` records every handoff, then inserts `processed_events` with `ON CONFLICT DO NOTHING`
  in the same transaction as the effect.
- `InvariantChecker` reports a POSTED or REVERSED payment whose entry does not move exactly its amount (I12).
- `scripts/outbox-crash.sh` reaches C1–C5 and sends `kill -9`. `OutboxCrashSpec` runs that script.

**Verification**
- First full `./gradlew test integrationTest`: `test` 206 run / 0 failed / 0 skipped. `integrationTest`
  359 run / 1 failed / 0 skipped. The failure was `OutboxCrashSpec` C3: with `set -e`, the script
  treated the killed child as a failed command and exited before printing that the kill had happened.
  The other integration specs in that run passed, including `TransferApiSpec` and `ReversalApiSpec`,
  which run the new I12 check on real payments.
- After the script ignores that kill status: `./gradlew integrationTest --tests io.paymentslab.outbox.OutboxCrashSpec`
  → 8 run / 0 failed / 0 skipped, BUILD SUCCESSFUL in 12 s. C1–C5 each die under `kill -9`. C1 leaves
  nothing. C2 leaves the committed row. C3–C5 recover to one consumer effect. C4 and C5 also show a
  second delivery in the in-process faults (the queue is still alive there; `kill -9` drops it).

### 2026-12-23 · Review fixes for #13: purge race, roles and upgrade window

Rebased on #15. The migration is now V8 (V7 is #15's grants).

- **High (race):** a duplicate whose snapshot the purge deleted between the conflicting claim and the
  read got a 500. `Idempotency` now claims again when the snapshot is gone (at most 3 times); the work
  then meets the permanent backstop and answers `409 IDEMPOTENCY_KEY_EXPIRED`. Fault point
  `idempotency.after-conflict` lets a spec run the purge in that gap.
- **High (roles, with #15):** `purge-idempotency` connected as the runtime user, which cannot delete
  snapshots. It and the new enable/disable commands now connect as `DB_MIGRATION_USER` (as
  `create-caller` does). V8 grants `payments_app` `SELECT, INSERT` on `fundings`. AI-proposed: the
  migration user rather than a new dedicated maintenance role, to avoid a third cluster role.
- **High (upgrade):** a server older than V8 records a funding only in its snapshot. Purge is now off
  until `enable-idempotency-purge` (table `idempotency_purge_gate`), which first rebuilds missing
  `fundings` rows and opening keys from the snapshots. Each purge batch also rebuilds the backstops
  of the rows it deletes, in the same statement. `disable-idempotency-purge` before any rollback.
- **Verified here:** `./gradlew test` → 204 run / 0 failed; integration specs compile. Against a
  local PostgreSQL 18.7: purge refused while disabled; enable rebuilt 1 legacy funding; a later
  legacy funding was rebuilt by the purge batch (2 deleted, 2 `fundings` rows); its retry threw
  `IdempotencyKeyExpiredException`; `payments_app` funded (fundings grant) and was refused the purge
  (permission denied); the purge-in-the-gap duplicate ended in `IdempotencyKeyExpiredException`. A
  populated V6 database migrated to V8 with the funding backfilled.
- **IMPLEMENTED, runs in CI:** the new `IdempotencyApiSpec`, `IdempotencyPurgeSpec` and
  `MaintenanceCommandsSpec` features (no Docker here).

### 2026-12-08 · Idempotency expiry is safe to purge (issue #10)

V8 (V7 before the stack was renumbered) adds an append-only `fundings` row (operator, key, account, amount) and
`accounts.opening_idempotency_key`. Both are backfilled from snapshots that still exist.
After `purge-idempotency` deletes an expired snapshot, a retry is `409 IDEMPOTENCY_KEY_EXPIRED`
and does not move money again. Transfers and account opening also send `Location`. The TTL stays
7 days; making it configurable (`IDEMPOTENCY_TTL_HOURS`) and scheduling the command are still open.

**Verification:** `./gradlew test` BUILD SUCCESSFUL (198 run / 0 failed / 0 skipped).
`./gradlew integrationTest` BUILD SUCCESSFUL in 57 s (356 run / 0 failed / 0 errors), including
`IdempotencyApiSpec` (purged funding, transfer and account opening, plus 20 concurrent expired
funding retries), `IdempotencyPurgeSpec` (batches, second run, 42501, V6→V8 backfill) and
`InvariantCheckerSpec`.

### 2026-12-23 · Review fix for #15: privilege check gates database traffic

Review finding (High): when PostgreSQL was down at startup, `serve` skipped the only privilege check, so
the owner could be served once the pool reconnected, without `ALLOW_PRIVILEGED_DB_USER`.

- `RuntimeDbUserGate` holds the check's result. A refused user still fails startup. A database that
  cannot be queried leaves the gate closed: liveness answers, readiness and every `/v1` request
  (authentication included) get 503 `DEPENDENCY_UNAVAILABLE`, and the next probe or request reruns the
  check. Passed once, it stays open; refused after recovery, it stays closed and logs the user's name.
- ADR 0011's decision text and the test matrix describe the new behaviour.
- **Verified here:** `./gradlew test` → 204 run / 0 failed (new `RuntimeDbUserGateSpec`: 4 features).
  Smoke run against a local PostgreSQL 18.7 started after the app: as the superuser, `/health/live`
  200 throughout; after recovery `/health/ready` and `/v1/accounts/{id}` stayed 503 and the log
  showed `database traffic blocked: refusing to serve as database user postgres`. As `payments_app`,
  `/v1` answered 401 for an unknown key after recovery (traffic allowed).
- **IMPLEMENTED, runs in CI:** two `RuntimeRoleSpec` features drive the same sequence through a TCP
  relay in front of the test container (owner refused after recovery, nothing stored; `payments_app`
  served). Not run here: no Docker on this machine.

### 2026-12-08 · Request body limits and `Error`s (issue #11)

Specified in GitHub issue #11. POST bodies are limited from `Content-Length` before the body is read, and `Error`s that Spark does not catch become the generic 500.

- `HttpApi` rejects a POST under `/v1` whose `Content-Length` is missing (`411 LENGTH_REQUIRED`) or above 16 KiB (`413 CONTENT_TOO_LARGE`, `Connection: close`). The check runs before authentication and never reads the stream, so Spark does not buffer the body. A body of exactly 16 KiB is still parsed.
- Every route and both `/v1` filters run inside a wrapper that turns `StackOverflowError`, `LinkageError` and `AssertionError` into `IllegalStateException`, which the existing `Exception` mapper logs under a correlation id and answers as problem+json `INTERNAL`. `OutOfMemoryError` and every other `VirtualMachineError` are not caught: wrapping them can hide a JVM that can no longer build a response.
- Header size is left at Jetty 9.4's default (an oversized header is 431). Spark's embedded server makes `HttpConfiguration` awkward to reach (ADR 0001).
- Contract: `LENGTH_REQUIRED` and `CONTENT_TOO_LARGE` are on `Problem.code`, and the four implemented POST operations document 411 and 413. T10 and T16 in the threat model, and the test matrix, record the specs.
- **Verified:** `./gradlew check` → BUILD SUCCESSFUL in 1 min 1 s. `test` 198 run / 0 failed / 0 skipped; `integrationTest` 351 run / 0 failed / 0 skipped. New `ErrorResponsesApiSpec` features: 413 stores nothing, chunked POST is 411, exactly 16 KiB is 400 rather than 413, and a `StackOverflowError` at `transfer.before-commit` is a generic 500 whose body has no stack text while the log has the error under the correlation id. `OpenApiContractSpec` passed. Removing the wrapper from `POST /v1/transfers` made that `StackOverflowError` feature fail; the wrapper was put back before the green run above.

### 2026-12-08 · Pool exhaustion returns 503 DEPENDENCY_UNAVAILABLE

Requested in GitHub issue #8. Hikari's 1 s acquire timeout (the pool is exhausted, or PostgreSQL
didn't answer) was a generic 500. It is now `503 DEPENDENCY_UNAVAILABLE` with `Retry-After: 1`.
Other SQL failures stay 500. A transfer that was only waiting still posts once a connection is free,
and a duplicate of that transfer replays.

- **Red:** `./gradlew integrationTest --tests '*PoolExhaustionApiSpec'` → 1 failed.
  `response.statusCode() == 503` was 500. BUILD FAILED in 28 s.
- **Green:** `./gradlew integrationTest --tests '*PoolExhaustionApiSpec' --tests '*ErrorResponsesApiSpec'`
  → `PoolExhaustionApiSpec` passed; `ErrorResponsesApiSpec` 3 passed (unknown routes still 404, an
  unexpected SQL error still 500 with a correlation id). BUILD SUCCESSFUL in 10 s.

### 2026-12-08 · Phase 4: fraud rules and Redis velocity (issue #7)

Ruleset `v1` screens each transfer after the idempotency key is held and before any account lock.
`APPROVE`, `REVIEW` and `DECLINE` are stored on the payment with the reason codes (`V10`). The most
severe outcome wins. REVIEW and a risk DECLINE write a payment and an outbox event and no journal
entry. `POST /v1/admin/reviews/{id}` approves (re-checking funds) or declines. Velocity is one Lua
script: window `(now−w, now]`, member `SHA-256(caller, key)`, `ZADD NX`. ADR 0013 records D5
(Redis down → at least REVIEW, readiness stays open) and D6 (distinct attempts, including declines).
Default thresholds sit above any legal transfer amount, so existing outcomes do not change until
they are lowered. `docs/fraud-rules.md` describes the rules and what a later learned model would
have to keep separate.

**Verified here:**
- `FraudRulesSpec`: 5 passed.
- `AppConfigSpec`: passed (config still redacts the database password).
- `RedisVelocitySpec`: 4 passed (excluded edge, included edge, same key once, 32 concurrent attempts).
- `FraudApiSpec`: 6 passed (review, risk decline, approve + replay, decline and uncovered approve, auth and 404, logs).
- `FraudOutageSpec`: 1 passed (Redis stopped → REVIEW, no journal entry, ready stays 200).
- Regression: `OpenApiContractSpec`, `TransferApiSpec`, `TransferAtomicitySpec`, `TransferConcurrencySpec`, `ReversalApiSpec` passed.
- `LedgerModelSpec`: 50 seeds × 200 operations, plus the coverage feature, passed (BUILD SUCCESSFUL in 37s).

### 2026-11-04 · MIT license (student's decision)

- Asked whether to add an MIT license like the one in their `matchday-hub`, the student said yes and chose to
  put it on its own branch, `chore/mit-license`. `LICENSE` has that file's exact text and copyright line.
- No application code or spec changed, so the build wasn't rerun.

### 2026-11-04 · Published to GitHub (student's request)

The student asked to push everything to a public GitHub repository, named in the format they usually use.

- **Name:** `ledger-sentinel-ai`. Claude read the format from the student's account: their five newest
  repositories of their own use lowercase words joined by hyphens, and all five of their own repositories
  in their local projects folder have the same words as the folder, here `ledger_sentinel_ai`. The code
  keeps the working name `payments-lab`.
- **Checked before publishing:** 142 files, with no build output, logs or local settings. A pattern scan
  found no tokens, private keys or API keys. The only password is the documented local-only Compose
  default. No personal email address or home-directory path.
- **Corrected for public readers:** the README's first sentence described the outbox and fraud screening
  as if they were finished. It now separates what is verified from what is planned, and says nothing uses
  AI or ML yet, because the name could suggest otherwise.
- No application code or spec changed.
- **Verified after publishing:** the page answers without a login (HTTP 200); GitHub reports it PUBLIC with
  default branch `main`; GitHub's HEAD equals the local commit; 142 files. A fresh anonymous clone, with no
  build output in it, built from scratch: `./gradlew clean build --warning-mode all` → BUILD SUCCESSFUL in
  2 min 17 s. `test` 198 run / 0 failed / 0 skipped; `integrationTest` 347 run / 0 failed / 0 skipped. No
  Gradle deprecation notices, and the build changed no tracked file.

### 2026-11-03 · Phase 2 review, round 1: money and the ledger's shape (student)

- The student wrote their own rationale for D8 and their position on ADR 0004 (accept, pending final
  confirmation). Both are copied word for word into the decision log; ADR 0004 stays Proposed until confirmed.
- Their debit/credit explanation of a transfer is recorded under the matching question in ADR 0005.

### 2026-11-03 · Slice 2f: model-based runs (AI-assisted implementation)

The student asked to start Slice 2f, the last slice of Phase 2.

**What was built (test code only; no production code changed)**
- `LedgerModel`: the expected behaviour in plain maps (balances, statuses, owners, payments, stored keys),
  with the rules written independently of the code: role, validation, idempotency, then business rules.
- `ModelRun`: a world of one operator and three customers with two accounts each, then seeded random
  operations through the real API: fundings, valid and invalid transfers, exact retries, reused keys (an
  operator's key also moves between fundings and reversals), reversals, account status changes (by SQL) and
  reads. Every answer is checked as it arrives; a disagreement names the seed, the step, the expected and
  actual answers, the last 12 steps and the replay command. Every random choice comes from the seed and the
  model's state, never from server-generated ids, so a seed replays exactly.
- `LedgerModelSpec`: seeds 1–50 × 200 operations. After each seed: balances, statuses, payment statuses,
  new rows (entries, events, payments, keys) and the SYSTEM account must match the model, and
  `InvariantChecker` must report nothing. A coverage feature requires 21 kinds of answer to occur.
  Replay: `-PmodelSeeds=17`; explore: `-PmodelRandomSeeds=200` (wired in `build.gradle.kts`).
- Also: `IdempotencyApiSpec` feature "a key belongs to one operation", which closes the 2c gap now that
  operators have two POST operations; `TransferApiSpec` boundary feature.

**Red evidence.** A model test of existing behaviour can't start red: its first run agreed with the system
(50 seeds, 10,000 operations, 41 s). So the red step is three injected bugs, run against **all**
integration specs (each file restored byte-identical, confirmed with `cmp`):
- Swapped the order of a transfer's postings, so the destination is checked first → **only the model
  noticed**: 38 of 50 seeds; every other spec passed. First failure: seed 1, step 102, expected DECLINED
  (INSUFFICIENT_FUNDS) but got ACCOUNT_NOT_ACTIVE; the trace showed the destination frozen at step 95.
- Dropped the operation from the idempotency key's scope → 32 seeds (seed 1, step 28: an operator's funding
  key reused for a reversal got 422 "key reused" instead of running), plus the new explicit feature.
- An off-by-one in the overdraft check (`< 0` → `< -1`) → **only 1 of 50 seeds** noticed, and no other
  spec at all: uniform amounts almost never land exactly on the edge. At seed 26, step 168, an account
  holding 9.70 sent 9.71; the database CHECK refused the overdraft and the client got a 500.
  Fix: the generator now aims at the boundary on purpose (exactly the balance; one cent more), and
  `TransferApiSpec` gained a deterministic boundary feature. Rerun: 49 of 50 seeds plus that feature caught it.

**Coverage of the default seeds** (final generator): every one of the 21 required kinds occurred, for
example 141 exact-balance transfers posted and 167 one-cent-over transfers declined, alongside hundreds of
each of POSTED, both decline reasons, reversals, 409s, replays and reused keys. The full tally is printed
in the spec's output.

**Choices Claude made** (for the student to confirm or change):
- Through the API rather than the services, so routes, validation and idempotency are part of what agrees
  with the model.
- Fixed seeds 1–50 by default, so CI is repeatable; random seeds on demand.
- No jqwik (no new dependency); the trade-off is no automatic shrinking of a failing sequence.
- Status changes happen by SQL, because there's no API for them.

**Final verification (Phase 2 exit):** `./gradlew clean build --warning-mode all` → BUILD SUCCESSFUL in
1 min 20 s. `test` 198 run / 0 failed / 0 skipped; `integrationTest` 347 run / 0 failed / 0 skipped. No
Gradle deprecation warnings. The only operations still planned in `openapi.yaml` are reviews (Phase 4) and
metrics (Phase 5).

**What this proves:** across 10,000 random operations, including retries, reused keys, reversals and
frozen or closed accounts, every API answer matched an independent model, and the ledger's balances and
invariants agreed with it afterwards. The test can be trusted because it was shown to catch injected bugs,
including one that no other spec catches.

### 2026-11-03 · Slice 2e: reversals (AI-assisted implementation)

The student asked to start Slice 2e, built to their D7 decision (ADR 0010).

**Specs first**
- Unit: `EntryKindSpec` (which account statuses each kind of entry may touch).
- Integration: `ReversalApiSpec` (new, 18 runs); 5 reversal features in `LedgerServiceSpec`; an I9
  mirror feature in `InvariantCheckerSpec`; a reversal fault feature in `TransferAtomicitySpec`.
- Contract: the reversal operation lost `x-status: planned`, gained a 400 response and the
  `INSUFFICIENT_FUNDS` code, and documents that it takes no body.

**Red run** (`./gradlew test integrationTest --continue`; every earlier spec stayed green):
- Unit: 198 run / 9 failed, the new `EntryKindSpec` runs, on the stub.
- Integration: 294 run / 26 failed. The new `LedgerServiceSpec` features hit the stub (5); every
  `ReversalApiSpec` run got 404 from the missing route (18); the reversal fault never fired;
  `OpenApiContractSpec` reported the documented reversal as missing.
- **The checker gap was real:** a balanced reversal for the wrong amount, written with plain SQL that
  keeps every balance consistent, produced no violation at all.
- No vacuous passes this time: the 404 feature carries a control from the start.

**Green run**
- First attempt: 1 failure, in my test, not the product. Ten threads read one parsed response at once;
  Groovy's `JsonSlurper` builds its maps lazily and isn't thread-safe, so the transfer id came back
  `null` and one thread hit an NPE inside the map. `ApiClient.json` now parses eagerly
  (`JsonSlurperClassic`).
- Then: `test` 198 run / 0 failed; `integrationTest` 294 run / 0 failed / 0 skipped. Ten concurrent
  reversals: one 201 and nine 409 in 0.07 s. The race between a reversal and the receiver's own
  spending: in each of 20 rounds exactly one got the money; both orders occurred (the spend won 19 times).

**Mutation checks** (each file restored byte-identical, confirmed with `cmp`)
- Let every kind of entry post to FROZEN accounts → only "a posting to an account that isn't ACTIVE is
  refused" failed: transfers still require ACTIVE.
- Removed the payment row lock → only the ten-reversal feature failed. Money still moved once, because
  the ledger's balance check refused the nine losers, but they got 422 `INSUFFICIENT_FUNDS` instead of
  409. The lock is what makes the answer right; the balance check and `UNIQUE (reverses_id)` are backstops.
- Skipped the state-machine check → 3 features failed (DECLINED reversal, second reversal, concurrency).

**Smoke test** (Compose, PostgreSQL 18.6, via `installDist`)
- `migrate` applied V6 ("now at version 6").
- Reversal → 201 REVERSED; same key → replayed; another key → 409 `INVALID_STATE_TRANSITION`; customer →
  403; reversal after the receiver spent the money → 422 `INSUFFICIENT_FUNDS`.
- Alice's statement shows the REVERSAL line; balances add up (alice 50.00, bob 20.00).
- Database: payments `REVERSED by the operator, POSTED`; outbox `transfer.posted, transfer.reversed`;
  the I9 mirror query finds 0 violations across everything stored in Compose; I6/I7: 0.
- SIGTERM → 143; no key in the server's output. Compose stopped afterwards.

**Choices Claude made inside the approved plan** (for the student to confirm or change):
- The reversal is built from the original entry's postings (`LedgerService.reverse`), not from the
  payment's fields, so it can only ever be an exact mirror.
- V6 records the reversing operator on the payment (`reversed_by`). The plan didn't ask for it, but who
  moved money back belongs on the record (T7).
- A reversal takes no body: empty or `{}`; anything else (such as an amount) is refused, not ignored.
- 409 for "not POSTED any more" is checked under the payment's row lock, before touching the ledger.

**Final verification:** `./gradlew clean build --warning-mode all` → BUILD SUCCESSFUL in 41 s.
`test` 198 run / 0 failed / 0 skipped; `integrationTest` 294 run / 0 failed / 0 skipped. No Gradle
deprecation warnings.

**What this proves:** a mistaken transfer can be undone without editing history, exactly once, by an
operator only, and never by overdrawing the receiver. Concurrent reversals and a reversal racing the
receiver's spending always end with one clear winner. The checker now catches a "correction" that
doesn't exactly undo the original.

### 2026-11-03 · Decision D7 (student)

- After Claude explained the options (decline, allow a negative balance, platform absorbs the loss) and
  the frozen-account question, the student chose through a prompt: **decline** a reversal the receiver
  can't cover, and **allow reversals into FROZEN accounts** (never CLOSED). Both match Claude's proposals.
  No note was attached, so the rationale is pending.
- Written up as ADR 0010 (Accepted). The `openapi.yaml` reversal description now points to it. No code changed.

### 2026-10-30 · Slice 2d: transfers and concurrency (AI-assisted implementation)

**Decision D4 (student):** chose "201 + DECLINED" from a prompt; no reasoning attached, so the
rationale is pending. Recorded as ADR 0009, Accepted. Its key consequence: a decline is a stored
outcome, so the same key replays DECLINED even after a top-up, and trying again needs a new key.

**Specs first** (4 new spec classes, 2 extended)
- Unit: `PaymentStatusSpec`; `RequestBodySpec` gained optional text (`reference`).
- Integration: `TransferApiSpec`, `TransferAtomicitySpec`, `TransferConcurrencySpec`, `DatabaseSpec`.
  The plan's four concurrency specs became one class with four features (shared app and database).
- Test support: `ArmedFaults` (arm a named point; the next pass throws once). `App.start(config, faults)`
  wires it in; production uses `FaultInjector.NONE`.
- Contract: the two transfer operations lost `x-status: planned`; `createTransfer` gained 403.

**Red run** (`./gradlew test integrationTest --continue`):
- Unit: 189 run / 30 failed: `PaymentStatusSpec` 21/21 and the 9 new `RequestBodySpec` runs, all on stubs.
- Integration: 269 run / 27 failed. 13 hit `relation "payments" does not exist` (no V5 yet), the others
  got 404s (no routes); `DatabaseSpec`'s real feature failed because the message still quoted the row
  ("Failing row contains"), while its control passed, as a control should; `OpenApiContractSpec`
  reported the two transfer operations as documented but missing.
- **Found another vacuous pass:** "the creator and operators can read a transfer" passed with no
  transfer route: the POST and every GET returned the same 404 body, which compared equal. The feature
  now requires a 201 first; rerun: `TransferApiSpec` 21 / 21 failed.

**Green run:** first attempt. `test` 189 run / 0 failed; `integrationTest` 269 run / 0 failed / 0 skipped.
- Timings: 50 duplicates 0.20 s; 20 racing debits 0.19 s; 100 opposite-direction transfers 0.58 s;
  100 concurrent transfers into one account 0.68 s. A deadlock costs at least PostgreSQL's 1 s
  `deadlock_timeout`, so the opposite-direction run had none, rather than retried ones.
- The only ERROR lines are the deliberate ones (2b's 500 and the injected fault). No key and no
  reference in any captured log.

**Mutation checks** (each file restored byte-identical, confirmed with `cmp`)
- Checked only that the source exists, not that the caller owns it → only "a source owned by someone
  else" failed.
- Let `InsufficientFundsException` escape instead of recording DECLINED → the race, the decline and the
  "final for its key" features failed (3 of 26).
- Removed the outbox write → the happy path, the decline and the atomicity features failed.

**Smoke test** (Compose, PostgreSQL 18.6, via `installDist`)
- `migrate` applied V5 ("now at version 5"). Created an operator and two customers; opened two accounts
  through the API; funded Alice 50.00.
- Transfer 20.00 → 201 POSTED (with its reference); same key → replayed POSTED; 99.00 → 201
  DECLINED(INSUFFICIENT_FUNDS); Bob using Alice's account → 404. GET as Alice, operator, Bob → 200, 200, 404.
  Balances 30.00 and 20.00.
- Database: payments `POSTED entry, DECLINED(INSUFFICIENT_FUNDS) no-entry`; outbox `transfer.posted`
  and `transfer.declined`, both PENDING, neither payload with a reference. I6/I7: 0 violations.
- SIGTERM → 143; no key or reference in the server's output. Compose stopped afterwards.

**Conventions Claude chose inside the approved plan** (for the student to confirm or change):
- Transfers are customer-only (operators get 403). A transfer is readable by its creator and by operators.
- Not owning the source and an unknown destination give the same 404 (T25 documents what a destination
  probe still reveals).
- Ledger order decides which reason is reported when several apply: the source is checked first.
- The outbox event leaves out the free-text reference. Event types `transfer.posted` and `transfer.declined`.
- PgJDBC `logServerErrorDetail=false` on the app pool, so constraint errors can't quote rows into logs.
- Deferred to Phase 4: the approve-all fraud stub (it would be untested dead code).
- `Entry.transferId` still isn't returned in statements.

**Final verification:** `./gradlew clean build --warning-mode all` → BUILD SUCCESSFUL in 39 s.
`test` 189 run / 0 failed / 0 skipped; `integrationTest` 269 run / 0 failed / 0 skipped. No Gradle
deprecation warnings.

**What this proves:** a transfer either commits completely (payment, entry, postings, balances, outbox
event and idempotency record) or leaves nothing. Concurrent debits can't overdraw an account, and the
losers get a clean DECLINED rather than an error. Duplicates move money once. Opposite transfers don't
deadlock. Nobody can move money out of an account they don't own.

### 2026-10-30 · Slice 2c: idempotency, account opening, fundings (AI-assisted implementation)

The student asked to start Slice 2c.

**R3 first** (the plan said to stop if PostgreSQL behaved differently from ADR 0007's assumption):
- `IdempotencyProtocolSpec`: plain SQL on two connections, no application code.
- Red: 5 run / 5 failed, all with `relation "idempotency_keys" does not exist`.
- Wrote V4 (`idempotency_keys`, plus a deferred constraint trigger that refuses to commit a key row
  without its response). Green: 5/5; `MigrationSpec` still 13/13.
- What PostgreSQL did, as assumed:
  - The duplicate INSERT waited; `pg_stat_activity` showed `wait_event_type = Lock`. After the first
    transaction committed, the duplicate inserted 0 rows and its next statement read the committed response.
  - After a rollback, the duplicate inserted the row and owned the key.
  - With `lock_timeout = 200ms`, it failed with 55P03 after about 0.2 s.
  - The same key text for another caller or another operation didn't wait.
  - Committing a key row without a response failed with 23514.
- **R3 retired.** No surprise, so the slice continued.

**Specs first** (6 more spec classes)
- Unit: `RequestFingerprintSpec`, `RequestBodySpec`.
- Integration: `TxRunnerSpec`, `IdempotencyApiSpec`, `AccountCreationApiSpec`, `FundingApiSpec`.
- New `Concurrency` helper (extracted from `LedgerServiceSpec`, which now uses it).
- Contract: removed `x-status: planned` from the two POSTs; added the `ACCOUNT_NOT_ACTIVE` code.

**Red run** (`./gradlew test integrationTest --continue`):
- Unit: 156 run / 41 failed, all on the stubs. `RequestFingerprintSpec` reported 5 rather than 8 runs
  because its data-driven feature failed while building its data.
- Integration: 241 run / 47 failed. The API specs got 404s (no routes yet); `TxRunnerSpec` hit its stub;
  3 mid-flight features hit the fingerprint stub; `OpenApiContractSpec` reported the two documented
  POSTs as missing.
- **Found a vacuous pass:** "funding an account that doesn't exist → 404" passed with no route at all,
  because Spark's catch-all 404 is deliberately the same body. Added a control (a successful funding
  through the same route) and reran: `FundingApiSpec` 14 / 14 failed.

**Green run:** the first attempt didn't compile (rewriting `ApiException` had dropped `internal()`).
After restoring it: `test` 159 run / 0 failed; `integrationTest` 241 run / 0 failed / 0 skipped.
- Timings: the 409 came after 2.03 s (`lock_timeout`); the real deadlock resolved in 1.04 s (PostgreSQL's
  1 s `deadlock_timeout`, then one retry); 20 concurrent duplicates took 34 ms.
- No key in any log or report; the only ERROR line is 2b's deliberate 500.

**Mutation checks** (each file restored byte-identical, confirmed with `cmp`)
- Skipped the payload-hash comparison on replay → only "different payload → 422" failed.
- Removed `ON CONFLICT DO NOTHING` from the key insert → 7 of 16 `IdempotencyApiSpec` features failed:
  every kind of repeat (sequential, rewritten, concurrent, mid-flight).
- Removed the operator role check from fundings → only "a customer can't fund" failed.

**Smoke test** (Compose, PostgreSQL 18.6, via `installDist`)
- `migrate` applied V4 ("now at version 4"). Created an operator and a customer with `create-caller`.
- Customer `POST /v1/accounts` → 201. Operator funded 25.00 → 201. Same key with the fields reordered →
  `Idempotent-Replayed: true` and a byte-identical body. Same key with 30.00 → 422
  `IDEMPOTENCY_KEY_REUSED`. Customer funding → 403. No key header → 400 `IDEMPOTENCY_KEY_MISSING`.
- Balance 2500; statement shows one FUNDING of 2500.
- `idempotency_keys` held only the two completed operations (201s, kept 7 days); the refusals left nothing.
- I6/I7 queries: 0 violations. SIGTERM → 143. No key in the server's output. Compose stopped afterwards.

**Conventions Claude chose inside the approved plan** (for the student to confirm or change):
- `response_body` is `text`, not the DESIGN draft's `jsonb`, so replays are byte-for-byte (jsonb reorders keys).
- Only completed operations are stored. Every refusal rolls back, key included: after an account is
  unfrozen, the same key funds it.
- Funding a frozen or closed account → 422 `ACCOUNT_NOT_ACTIVE` (a new code). Funding the SYSTEM account
  → 422 `INVALID_ACCOUNT_COMBINATION`. An unknown account → 404 (operators aren't owner-scoped).
- Operators can't open accounts (403); customers can't fund (403).
- A missing `Idempotency-Key` has its own code; a malformed one is listed with the body's field errors.
- Operation names `account.create` and `funding.create`; the operation is part of the fingerprint too.
- Fingerprint = SHA-256 over 4-byte length + UTF-8 bytes per part (length −1 for absent).

**Final verification:** `./gradlew clean build --warning-mode all` → BUILD SUCCESSFUL in 34 s.
`test` 159 run / 0 failed / 0 skipped; `integrationTest` 241 run / 0 failed / 0 skipped. No Gradle
deprecation warnings.

**What this proves:** a POST runs at most once per caller and key, even with 20 copies arriving
together or a copy arriving mid-flight. A repeat gets the exact original response; a different request
under the same key is refused; nothing half-finished is ever visible; and a failure leaves the key free.
Deadlocks and lock timeouts are retried a bounded number of times. Only operators move money in, and
unexpected JSON fields are refused rather than ignored.

### 2026-10-30 · Slice 2b: API keys and account reads (AI-assisted implementation)

The student asked to start Slice 2b. Before that, the project moved out of the app's temporary
session folder into its own folder; a clean build there was green before any change (52 + 51 specs).

**Specs first** (8 new spec classes plus a self-test for new test support)
- Unit: `ApiKeysSpec`, `BearerTokenSpec`, `EntryCursorSpec`, `CreateCallerOptionsSpec`.
- Integration, starting the whole app on a template-copy database: `AuthApiSpec`, `AccountApiSpec`,
  `ErrorResponsesApiSpec`, `CreateCallerCommandSpec`.
- Test support: `CallerFixtures` (callers with real keys, inserted and hashed in test code so the API
  specs don't rely on what they test), `LogCapture` (Logback list appender that can lower our loggers
  to TRACE), `ContractSchemas` (checks response bodies against `openapi.yaml` and treats undeclared
  fields as violations) with `ContractSchemasSpec`, and `ApiClient`.
- Contract: removed `x-status: planned` from the two account reads before implementing them.

**Red run** (`./gradlew test integrationTest --continue`; all 103 earlier specs stayed green):
- Unit: 115 run / 63 failed, exactly the 63 new runs, all on the stubs' `UnsupportedOperationException`.
- Integration: 189 run / 125 failed: 124 of the 138 new runs, plus `OpenApiContractSpec`'s
  "documented but not implemented: GET /v1/accounts/{accountId}, GET …/entries".
  - `AuthApiSpec` 88 / 85: 81 of the 401 checks got Spark's default 404 (no filter, no routes);
    valid keys got 404; the log feature counted 0 "authentication failed" lines.
  - `AccountApiSpec` 26 / 26 (Spark's HTML 404 instead of JSON); `ErrorResponsesApiSpec` 3 / 3
    (`text/html` 404s); `CreateCallerCommandSpec` 10 / 10 (stubs).
  - Passed as expected: `ContractSchemasSpec` 11/11 (test support, including 9 cases that must be
    rejected), the two "health stays public" runs, and the sanity check on the coverage list.

**Green run:** first attempt. `test` 115 run / 0 failed; `integrationTest` 189 run / 0 failed / 0 skipped.
No API key appears in any captured log or report; the only ERROR line is the deliberate 500.

**Mutation checks** (each file restored byte-identical, confirmed with `cmp`)
- Removed the ownership condition from `AccountQueries.findOwned` → exactly the 3 BOLA rows failed
  (another customer, an operator, the SYSTEM account); the other 23 passed.
- Narrowed the auth filter from `/v1/*` to `/v1/accounts/:accountId` → 72 failures: the 8 operations
  it no longer covered × 9 credential variants.
- Changed the page condition from `<` to `<=` → exactly the 3 pagination features failed.

**Smoke test** (Compose, PostgreSQL 18.6, via `installDist`)
- **Found:** Logback's console appender wrote to stdout, so `create-caller`'s stdout mixed log lines
  with the key. No log line contained the key, but a script reading stdout picked up the caller id
  twice. Logs now go to stderr. Rerun: stdout is exactly 3 lines with the key last; stderr has the
  log lines and no key.
- `psql` confirmed the stored hash equals `shasum -a 256` of the printed key.
- Taken name → exit 1 ("already exists"); `--role ADMIN` → exit 2 with the usage line.
- Server on 127.0.0.1:18080: no key → 401 problem; owner → 200 with id, currency, status,
  `balanceMinor` 0 and `createdAt`; statement → `{"items":[],"nextCursor":null}`; unknown id and
  SYSTEM account → 404; SIGTERM → exit 143; nothing on stdout; no key in any output. Compose stopped afterwards.

**Conventions Claude chose inside the approved plan** (for the student to confirm or change):
- A path id that isn't a canonical UUID gets the same 404 as an unknown id (not 400).
- Account reads are owner-only for operators too, as the contract says.
- Every 401 has the same body and `WWW-Authenticate: Bearer realm="payments-lab"`. Malformed keys are
  rejected before any hashing or query.
- Problem `type` is `about:blank`; clients branch on `code`. A 400 lists every bad parameter.
- Query parameters are validated before ownership, so a bad request gets the same 400 whether or not
  the caller owns the account.
- Cursor = base64url of `v1:<posting id>`, unsigned (ownership is still checked on every page).
- Failed authentications are logged at DEBUG with the reason and raw URI, never the header.

**Final verification:** `./gradlew clean build --warning-mode all` → BUILD SUCCESSFUL in 35 s.
`test` 115 run / 0 failed / 0 skipped; `integrationTest` 189 run / 0 failed / 0 skipped. No Gradle
deprecation warnings.

**What this proves:** every `/v1` route, including ones not written yet, needs a valid key, and every
kind of failure looks the same. A customer reads only their own accounts, and "not yours" can't be told
apart from "doesn't exist". Statements page without duplicates or gaps, even while postings arrive.
Errors never show internals. Keys are shown once, stored only as hashes, and never logged.

**Note for reviewers:** Spock prints every sub-expression of a failed condition, so a failing API spec
can print a synthetic test key. The specs keep requests that carry keys outside conditions where practical.

### 2026-10-29 · Slice 2a: ledger core (AI-assisted implementation)

The student approved the Phase 2 plan and asked to start Slice 2a.

**Test infrastructure**
- `TestDatabases`: one PostgreSQL 18 container per test JVM; a template database migrated once;
  each spec (or feature) gets `CREATE DATABASE … TEMPLATE payments_template`, dropped when closed.
  `MigrationSpec` (on an empty database) and `DatabaseVersionSpec` moved onto it and stayed green.
- First attempt failed: the template pool had one connection and Flyway needs two (timed out after 30 s). Raised to three.

**Red run** (`./gradlew test integrationTest --continue`): all 62 Phase 1 specs still green; the new
specs ran 41 features, 37 failed:
- `JournalEntryRequestSpec` 14 run / 11 failed: the stub had no validation. The 3 "accepts" cases passed, as expected.
- `LedgerGuardsSpec` 14 / 13: the red V2 had tables but no guards, so unbalanced entries, wrong
  currencies, zero postings, double reversals and history edits were all accepted. The positive control
  passed; `DELETE FROM journal_entries` failed with a foreign-key error instead of the guard's 42501.
- `LedgerServiceSpec` 7 / 7 and `InvariantCheckerSpec` 6 / 6: stubbed methods, and triggers that didn't exist yet.

**Green run:** 103 run, 0 failed.

**Mutation check (lock ordering):** changed `lockAccounts` to lock one account per statement in
posting order. "postings in opposite directions never deadlock" failed with PostgreSQL
`ERROR: deadlock detected … while locking tuple`; the other 6 features still passed. Restored
byte-identical (`cmp`); 7/7 pass.

**Latent Phase 1 bug, fixed:** `payments-lab migrate` ran Flyway through the app's pool, so
`DB_POOL_SIZE=1` (which `AppConfig` allows) broke it. Reproduced against Compose: exit 1 after ~1 s,
`Connection is not available … (total=1, active=1)`, schema still v1. Flyway now opens its own
connections; the same command then applied V2 and V3 ("now at version v3"). No spec covers `Main`;
verified by hand as described.

**Final verification**
- `./gradlew clean build --warning-mode all` → BUILD SUCCESSFUL in 36 s. `test` 52 run / 0 failed /
  0 skipped; `integrationTest` 51 run / 0 failed / 0 skipped. No Gradle deprecation warnings.
- Compose (PostgreSQL 18.6): the existing v1 database upgraded to v3; SYSTEM funding account present
  with balance 0; the I6 and I7 queries return no rows; readiness 200; SIGTERM clean.

**What this proves:** the database itself refuses unbalanced or currency-mismatched entries, zero
postings, a second reversal, and any UPDATE, DELETE or TRUNCATE of ledger history. The service refuses
overdrafts, unknown or frozen accounts and overflows *before writing anything*, leaving the caller's
transaction usable. Opposite-direction postings don't deadlock. The checker detects each kind of damage
it claims to (I5–I9).

### 2026-10-29 · Decisions D2, D3, D8, D9 (student)

- Chosen through a multiple-choice prompt: D2 single transaction, D3 ordered row locks, D8 signed
  amounts, D9 minimal auth in Phase 2. All four match Claude's proposals. No reasoning was attached,
  so the rationale column says "pending" until the student writes it in their own words.
- ADRs 0005–0007 moved from Proposed to Accepted; ADR 0008 (auth timing) added.
- Wrote `docs/phase-2-plan.md`. It reorders the DESIGN §12 slices so idempotency exists before any
  POST endpoint ships. No code changed.

### 2026-10-29 · Slice 1.2: rest of Phase 1 (AI-assisted implementation)

**PostgreSQL 18 (D11, decided by the student)**
- Red: `DatabaseVersionSpec` on `postgres:17-alpine` → jOOQ's public
  `SQLDialect.POSTGRES.supportsDatabaseVersion(17, 11, "17.11")` returned `false`. `ComposeConsistencySpec` passed (both files still said 17).
- Changed only `gradle.properties` to `postgres:18-alpine` → `DatabaseVersionSpec` passed (forced with `--rerun`);
  `ComposeConsistencySpec` failed: Compose `postgres:17-alpine` vs build `postgres:18-alpine`.
- `docker image inspect postgres:18-alpine` → `PGDATA=/var/lib/postgresql/18/docker`, volume `/var/lib/postgresql`.
  Compose now mounts a new `pg18data` volume there. The old volume was left in place, not deleted.
- After updating Compose: all 47 specs passed.

**Bind address and startup failure**
- `AppConfigSpec` red: 10 run, 7 failed (no loopback default, override ignored, blanks not defaulted,
  no range checks). The 3 that passed covered existing behaviour: non-integer rejection and password redaction.
- `HttpApiStartupSpec` red, attempt 1 (bind address ignored): the bind feature failed because the LAN
  address accepted connections. The port-taken feature failed with "no exception was thrown":
  on macOS, binding `0.0.0.0:P` succeeds while `127.0.0.1:P` is taken, so Spark's exit path was never reached.
- Red, attempt 2 (bind address implemented, Spark's default handler kept): the bind feature passed;
  port-taken → `Process 'Gradle Test Executor 25' finished with non-zero exit value 100`. Spark's `System.exit(100)` killed the test JVM.
- Green: the handler records the failure; `start()` stops the server and throws
  `IllegalStateException("HTTP server failed to start on 127.0.0.1:<port>")`. Both features pass; `AppConfigSpec` 10/10.

**OpenAPI v0 with a drift guard**
- Red, before `docs/api/openapi.yaml` existed: `implemented - operations(false)` → `extra: [GET /health/live, GET /health/ready]`; building-blocks feature failed.
- Green after writing the contract: 3/3.
- Mutation check: removing `x-status: planned` from `/metrics` made "every documented operation not
  marked planned is implemented" fail with `extra: [GET /metrics]`; the file was restored
  byte-identical (`cmp`) and the spec passed again.
- **Build bug found by that check:** the first mutation run was skipped as UP-TO-DATE because
  `openapi.yaml` and `docker-compose.yml` weren't declared as Test task inputs. Both are now declared.

**Docs:** threat model (T1–T22, each with status), test matrix, ADRs 0003 (PostgreSQL 18, accepted),
0004 (money, proposed), 0005 (signed postings, proposed, D8), 0006 (row locks, proposed, D3),
0007 (idempotency, proposed, D2). README config table and doc index. DESIGN updated for PostgreSQL 18
and the new `403 FORBIDDEN` code.

**Final verification**
- `./gradlew clean build --warning-mode all` → BUILD SUCCESSFUL in 35 s. JUnit reports:
  `test` 38 run / 0 failed / 0 skipped; `integrationTest` 24 run / 0 failed / 0 skipped. No Gradle deprecation warnings.
- Smoke test against Compose (PostgreSQL 18.6, Redis 8.10.3) via `installDist`:
  - `payments-lab migrate` → "applied 1 migration(s); schema now at version 1" (fresh `pg18data` volume).
  - `GET /health/ready` → `{"status":"UP","checks":{"postgres":"UP","redis":"UP"}}` HTTP 200.
  - `lsof` → the only listening socket is `127.0.0.1:8080`.
  - jOOQ logged "Database version is supported by dialect SQLDialect.POSTGRES: 18.6"; 0 "Version mismatch" lines.
  - SIGTERM → "Spark shutting down … done", exit code 143.
- Image digest: `postgres:18-alpine` = `postgres@sha256:10a5c69a…edadfb5` (18.6). Redis digest unchanged.

### 2026-10-29 · Slice 1.1: walking skeleton (AI-assisted implementation)

**Environment changes (approved by the student)**
- `brew install openjdk@21 gradle` → OpenJDK 21.0.13, Gradle 9.8.2. **Side effect:** Gradle's
  Homebrew dependency upgraded the default `openjdk` from 25.0.1 to 27.0.1 (`java -version` on PATH is now 27).
- Started Docker Desktop (`open -a Docker`); server 29.2.1.
- Port clashes found and avoided: a native PostgreSQL 15 listens on 5432 and another project's
  container `fff-redis` holds 6379. Compose uses `127.0.0.1:55432` and `127.0.0.1:56379`. Nothing
  belonging to other projects was touched.

**Red run (specs written first, implementation stubbed)**
- A first attempt never ran any specs: dependency download failed with a DNS error after stalling
  ~1 h, most likely while the machine slept between turns. The retry ran normally.
- `./gradlew test integrationTest --continue` → **unit 26 run / 25 failed; integration 18 run / 14 failed.**
  Causes checked: 24 × `UnsupportedOperationException` (stubs), 1 missing null check, HealthApiSpec
  404s (no routes yet), MigrationSpec "no exception thrown" (no CHECK constraints yet). The 5 that
  passed were expected: the max-amount constant, migrate, migrate re-run, round-trip with defaults,
  negative SYSTEM balance allowed.

**Green run and checks**
- `./gradlew test integrationTest --continue` → **44 run, 44 passed**; `./gradlew clean build` → 25 s, 44 passed.
- Second `./gradlew compileJava` → `generateJooq UP-TO-DATE`.
- Dependency report: every `org.eclipse.jetty*` module at `9.4.58.v20250814` (`9.4.48.v20220622 -> 9.4.58.v20250814` for Spark's requests).
- Removed the deprecated `by tasks.registering` syntax → 0 deprecation warnings.
- Smoke test (PostgreSQL 17.11, Redis 8.10.3): migrate applied V1, then 0 on re-run; ready and live 200;
  SIGTERM clean (exit 143); config log shows `dbPassword=***`. Fixed a log bug: a no-op migrate printed `version null`.
- Digests used: `postgres:17-alpine` `sha256:266d3c25…6c917e7b`, `redis:8-alpine` `sha256:21090af9…ae2883537`.

### 2026-10-29 · Phase 0: design proposal (AI-assisted)

- Checked for existing work: the session folder was empty, and none of `~/code ~/projects ~/dev ~/src
  ~/IdeaProjects ~/workspace ~/git ~/repos ~/Developer` exist. Nothing to preserve.
- Toolchain at the time: OpenJDK 25.0.1 only, Docker daemon not running, no Gradle/Maven/k6/kind;
  kubectl 1.34.1 and psql 15.17 present. Machine: Apple M1 Pro, 10 cores, 16 GB, macOS 26.6.2.
- Compatibility evidence (DESIGN §2): spark-core 2.9.4 lastUpdated 2022-07-10, POM pins Jetty 9.4.48 / Java 1.8;
  jetty.org lists 9.4.58 as EOL; jooq.org lists OSS 3.20/3.21 as Java 21+; Spock 2.5 notes "tested … on Java 25 LTS";
  Testcontainers 2.0.2 "Set default docker API version to 1.44".

## Decision log

"Proposed by" is who suggested the option; "Decided by" is filled in only by the student, with their
own rationale.

| # | Decision | ADR | Proposed by | Proposal | Decided by | Student's rationale |
|---|---|---|---|---|---|---|
| D1 | Web framework | 0001 | Claude | Keep SparkJava + Jetty 9.4.58 pin | **Student, 2026-10-29: keep SparkJava** | *(to write)* |
| D2 | Idempotency protocol | 0007 | Claude | Single transaction | **Student, 2026-10-29: single transaction** | *(pending: explain-back)* |
| D3 | Concurrency control | 0006 | Claude | READ COMMITTED + ordered `FOR NO KEY UPDATE` | **Student, 2026-10-29: ordered row locks** | *(pending: explain-back)* |
| D4 | Decline over HTTP | 0009 | Claude | 201 + `status=DECLINED` | **Student, 2026-10-30: 201 + DECLINED** | *(pending: explain-back)* |
| D5 | Redis outage | 0013 | DESIGN §15 | Non-gating readiness; route velocity-dependent decisions to REVIEW | Recorded with Phase 4, 2026-12-08 | See ADR 0013. Owner confirmation still open. |
| D6 | Velocity counts | 0013 | DESIGN §15 | Distinct attempts per (caller, key), including declines | Recorded with Phase 4, 2026-12-08 | See ADR 0013. Owner confirmation still open. |
| D7 | Reversal of spent funds | 0010 | Claude | Decline; operator-only; reversals may post to FROZEN (not CLOSED) accounts | **Student, 2026-11-03: decline; FROZEN allowed** | *(pending: explain-back)* |
| D8 | Posting sign convention | 0005 | Claude | Signed amounts, credit positive | **Student, 2026-10-29: signed amounts** | "Signed amounts directly express balance changes and make the balancing rule simple: all postings for an entry must sum to zero. A separate DEBIT/CREDIT column would require translating that direction into a sign when calculating balances." (2026-11-03) |
| D9 | Auth timing | 0008 | Claude | Minimal API-key auth in Phase 2 | **Student, 2026-10-29: minimal auth in Phase 2** | *(pending: explain-back)* |
| D10 | Phase 3 transport | 0012 | — | In-process queue. A broker would keep a handed-off message; this queue does not, and the outbox row is what `kill -9` recovers from | Recorded in ADR 0012 so Phase 3 could be built. Student's rationale still pending | |
| D11 | PostgreSQL major version | 0003 | Claude | Move to 18 | **Student, 2026-10-29: switch to PG 18** | *(to write)* |
| — | jOOQ codegen approach | 0002 | Claude | Generate from a real PostgreSQL container | — | |
| — | Money representation | 0004 | Claude | `long` minor units, checked arithmetic | **Student, 2026-11-03: proposes to accept, pending final confirmation** | "A long stores cents exactly and keeps arithmetic simple for this single-currency system. double can introduce rounding errors; BigDecimal is exact but adds scale and rounding-policy complexity we don't currently need. Checked arithmetic prevents silent overflow." (2026-11-03) |
| — | License | — | Claude (asked, noting the student's `matchday-hub` uses MIT) | MIT | **Student, 2026-11-04: MIT** | *(none given)* |

### 2026-12-08 · Runtime role `payments_app` (issue #9, ADR 0011)

The API was connecting as Compose's `payments` user, a superuser and the owner of every ledger table,
so it could disable the append-only triggers. V7 grants `payments_app` only the statements the
application runs. The role is created outside Flyway. `serve` uses `DB_USER` (default `payments_app`)
and refuses a superuser or the owner of `journal_entries` unless `ALLOW_PRIVILEGED_DB_USER=true`.
`migrate` and `create-caller` use `DB_MIGRATION_USER`, falling back to `DB_USER`.

**Green run:** `./gradlew build` → BUILD SUCCESSFUL in 1m 17s. `test` 200 run / 0 failed / 0 skipped;
`integrationTest` 357 run / 0 failed / 0 skipped. `RuntimeRoleSpec`: the eight forbidden statements
return SQLSTATE 42501 (`permission denied` or `must be owner`, not the append-only trigger); a
funding, a transfer, a reversal and an account opening succeed as `payments_app` and
`InvariantChecker` reports nothing; `serve` refuses the table owner and starts it when
`ALLOW_PRIVILEGED_DB_USER=true`.

A separate red run of `RuntimeRoleSpec` before the grants was not captured.

**Compose smoke:** `docker compose up -d --wait`, then `migrate` with `DB_MIGRATION_USER=payments` applied 7 migrations (schema version 7). `serve` with the default `DB_USER` logged `dbUser=payments_app` and `dbPassword=***`, and `GET /health/ready` returned 200. `serve` with `DB_USER=payments` exited 1: `refusing to serve as database user payments`. `create-caller` with the migration user created a caller; the key was printed on stdout only.

## Authorship

Everything below was written by Claude. The last column is for the student's own assessment.

| Item | Student can explain? |
|---|---|
| `docs/DESIGN.md`, threat model, test matrix | — |
| ADRs 0001–0008, ADR 0011, ADR 0012 | — |
| Build (`build.gradle.kts`, version catalog, codegen task, declared test inputs) | — |
| `money` package and its specs | — |
| V1 migration, `MigrationSpec`, `DatabaseVersionSpec`, `ComposeConsistencySpec` | — |
| `AppConfig` and `AppConfigSpec` | — |
| `HttpApi` (bind address, startup-failure handling, routes), `HttpApiStartupSpec` | — |
| Health: `RedisPinger`, `HealthService`, `HealthApiSpec` | — |
| OpenAPI v0 and `OpenApiContractSpec` | — |
| Test infrastructure: `TestDatabases`, `TestDatabase`, `LedgerFixtures` | — |
| V2 journal migration (guards, triggers) and V3 funding-account seed | — |
| `ledger` package: `JournalEntryRequest`, `LedgerService`, `FundingService`, `InvariantChecker`, refusal exceptions | — |
| `JournalEntryRequestSpec`, `LedgerGuardsSpec`, `LedgerServiceSpec`, `InvariantCheckerSpec` | — |
| `migrate` fix (Flyway's own connections) | — |
| Auth: `ApiKeys`, `BearerToken`, `Callers`, `Caller`, `CallerRole`, the `/v1` auth filter | — |
| `HttpApi` account routes and error handling (`ApiException`, `Problem`), `EntryCursor`, `ledger.AccountQueries` | — |
| `create-caller` (`CreateCallerCommand`, `Main` wiring); logs moved to stderr | — |
| Slice 2b specs: `ApiKeysSpec`, `BearerTokenSpec`, `EntryCursorSpec`, `CreateCallerOptionsSpec`, `AuthApiSpec`, `AccountApiSpec`, `ErrorResponsesApiSpec`, `CreateCallerCommandSpec` | — |
| Test support: `ApiClient`, `CallerFixtures`, `LogCapture`, `ContractSchemas` and `ContractSchemasSpec` | — |
| V4 `idempotency_keys` (deferred "has a response" trigger) and `IdempotencyProtocolSpec` (R3) | — |
| `payments`: `Idempotency`, `RequestFingerprint`; `platform.TxRunner`; `ledger.AccountOpening` | — |
| `HttpApi` POST routes, role checks, `RequestBody`, `CanonicalUuid` | — |
| Slice 2c specs: `RequestFingerprintSpec`, `RequestBodySpec`, `TxRunnerSpec`, `IdempotencyApiSpec`, `AccountCreationApiSpec`, `FundingApiSpec`; `Concurrency` helper | — |
| ADR 0009 (D4 write-up; the decision itself is the student's) | — |
| ADR 0010 (D7 write-up; the decision itself is the student's) | — |
| V5 `payments` and `outbox_events`; `TransferService`, `PaymentStatus`, `OutboxWriter`, `FaultInjector`; transfer routes; `logServerErrorDetail` | — |
| Slice 2d specs: `PaymentStatusSpec`, `TransferApiSpec`, `TransferAtomicitySpec`, `TransferConcurrencySpec`, `DatabaseSpec`; `ArmedFaults` | — |
| `LedgerService.reverse`, `EntryKind.allowsPostingTo`, the I9 mirror check, `TransferService.reverse`, V6 `reversed_by`, the reversal route | — |
| Slice 2e specs: `EntryKindSpec`, `ReversalApiSpec`, reversal features in `LedgerServiceSpec`, `InvariantCheckerSpec`, `TransferAtomicitySpec` | — |
| Slice 2f: `LedgerModel`, `ModelRun`, `LedgerModelSpec`; the per-operation key and boundary features | — |
| Runtime role: V7 grants, `DbRoles`, `RuntimeDbUser`, `RuntimeRoleSpec`, ADR 0011 | — |
| Phase 3: V9 consumer tables; `OutboxRelay`, `OutboxConsumer`, `InProcessOutboxQueue`, `CrashDemo`; I12 amount check; `scripts/outbox-crash.sh` | — |
| Phase 3 specs: `OutboxBackoffSpec`, `OutboxRelaySpec`, `OutboxCrashSpec` | — |
