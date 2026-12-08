# ADR 0011: When Redis is down, velocity-dependent screening routes to REVIEW

- **Status:** Accepted for Phase 4 (D5 and D6). Readiness stays non-gating, as Phase 1 already shipped.
- **Date:** 2026-12-08

## Context

Fraud screening counts attempts in Redis. Redis is advisory: PostgreSQL still decides whether money
moved. DESIGN §15 offered three outage policies (fail open, fail closed, route to REVIEW) and
recommended not gating readiness, and routing velocity-dependent decisions to REVIEW. D6 asked
whether a velocity counter includes declined attempts or only posted payments.

## Decision

**D5.** `/health/ready` does not look at Redis. If the velocity script cannot run (timeout, connection
refused, Redis stopped), the transfer is not failed. The attempt and 24 h sum rules are not evaluated
from a guessed count of zero. The decision is at least REVIEW, with reason `VELOCITY_UNAVAILABLE`,
unless a stricter rule already DECLINEs. Amount and new-destination rules still run, because they
read PostgreSQL and the request, not Redis. The Redis command timeout stays 500 ms so a brownout
cannot hold a database connection (threat T14).

**D6.** The counter counts distinct attempts, including ones that later decline or sit in review.
The Redis member is `SHA-256(caller id, idempotency key)`, inserted with `ZADD NX`, so a retry of
the same key counts once (invariant I14). A declined attempt therefore counts against the next one.

## Consequences

- A Redis outage produces REVIEW_REQUIRED payments and no journal entries. An operator approves or
  declines them later; approval re-checks funds.
- Availability is kept for transfers that do not depend on velocity, at the cost of holding more
  payments for review while Redis is down. Fail-open would post those transfers with no velocity
  check. Fail-closed would turn a Redis blip into errors and stuck idempotency keys.
- Threshold numbers are configuration. The defaults sit above any legal transfer amount, so a
  deployment opts in by lowering them. They are not written to logs.
