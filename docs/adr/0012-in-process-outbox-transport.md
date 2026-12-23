# ADR 0012: The outbox relay hands messages to an in-process queue

- **Status:** Accepted for Phase 3 (issue #6). The student's own rationale is still pending.
- **Date:** 2026-12-08

## Context

Phase 2 writes `outbox_events` in the same transaction as the payment (I13) and leaves them
`PENDING`. Phase 3 has to publish those rows, retry with backoff, and let a consumer apply each
event once. D10 chooses the transport: a Redis Stream, or a queue inside the process. DESIGN §10
recommended a Redis Stream because a broker keeps a message that the publisher has already handed
off. Redis in this project is advisory and is never the source of truth for whether money moved (A7).

## Decision

The relay publishes to an in-process queue (`InProcessOutboxQueue`, behind `OutboxTransport`).

- The relay locks due rows with `FOR UPDATE SKIP LOCKED`, hands each message to the transport, then
  marks the row `PUBLISHED`. A transport failure increments `attempts`, sets `available_at` to
  `min(2^attempts seconds, 5 minutes)` ±20% jitter, and marks the row `DEAD` after 8 attempts.
- The consumer records every handoff in `event_deliveries`. It inserts `processed_events(event_id)`
  with `ON CONFLICT DO NOTHING` in the same transaction as `consumer_effects`.
- A crash after the handoff and before the mark leaves the row `PENDING`. The queue dies with the
  process. Recovery publishes the row again. The consumer dedupes.
- A crash after the mark and before the consumer commits (crash point C6) leaves a `PUBLISHED` row
  whose only message died with the queue. `OutboxRelay.recoverUnconsumed` puts `PUBLISHED` rows
  with no `processed_events` row back to `PENDING` once they are older than a grace period (30 s
  in `serve`). A merely slow message is then delivered twice, and the consumer dedupes it.
- Memory stays bounded. The queue holds at most 1,000 messages; when it is full the relay stops the
  batch and leaves the remaining rows `PENDING` without counting an attempt (back-pressure, not a
  failure), so a slow consumer backs work up in the table. A consumption that fails before its
  commit releases its lease instead of keeping it; the row is still `PUBLISHED` without a
  `processed_events` row, so recovery redelivers it from PostgreSQL.
- `serve` runs the delivery path itself: `OutboxWorker` (one relay thread, one consumer thread)
  starts with the app, recovers on start and every grace period, and waits for the runtime-user
  check (ADR 0011). `OUTBOX_RELAY_ENABLED=false` turns it off. V9 grants the runtime role the
  relay's column updates and the consumer tables.

This is at-least-once delivery with an idempotent consumer. It is not end-to-end exactly-once.
Event order across aggregates is not guaranteed.

## Consequences

- `kill -9` drops any message that lived only in the queue. The outbox row is the copy that
  survives. A Redis Stream would also survive a crash that happens after a durable `XADD` and
  before the row is marked, which this queue cannot show. Replacing the transport does not require
  a schema change.
- Backlog, the age of the oldest `PENDING` row, and the `DEAD` count are logged on each pass
  (`OutboxRelay.snapshot`). Prometheus metrics stay in Phase 5.
- `serve` delivers events by default. Specs that build `AppConfig` with the 10-argument
  constructor leave the worker off, so the Phase 2 API specs do not race a background publisher;
  `OutboxDeliveryApiSpec` turns it on and checks delivery through `App.start`.
- The relay reads the consumer's `processed_events` to recover. That couples them, which is
  acceptable while both live in one process; a broker would replace this check.

## What a broker boundary would add

A broker that stores the message before the process marks the row lets C4 be shown while the
publisher is dead and the message is still waiting somewhere other than PostgreSQL. Here, C4 and
C5 are shown two ways: an in-process fault that keeps the queue alive (so the duplicate is still
in memory), and `kill -9` (the queue is gone, the row is still `PENDING` or the effect has already
committed, and recovery applies the effect once).
