# Fraud rules (v1)

Screening runs inside the transfer transaction, after the idempotency key is held and before any
account lock. A replay never reaches the counters. The rule set is `v1`. Every matching rule
contributes a reason code. The most severe outcome wins: `DECLINE`, then `REVIEW`, then `APPROVE`.
The decision, the ruleset version and the reason codes are stored on the payment. Payments written
before V10 are marked `UNSCREENED` (ruleset `none`); new payments cannot use that value. Customers still
see only a coarse `declineReason`. Logs and the outbox carry the decision and the codes, never the
reference, the idempotency key or a balance.

| Rule | Fires when | Outcome |
|---|---|---|
| `AMOUNT_LIMIT` | amount ≥ decline threshold | DECLINE |
| `AMOUNT_THRESHOLD` | amount ≥ review threshold | REVIEW |
| `VELOCITY_WINDOW` | more than N attempts from the source in the last 60 s | REVIEW |
| `DAILY_SUM` | sum of those attempt amounts over 24 h is above the limit | REVIEW |
| `NEW_DESTINATION` | no payment from this source to this destination is POSTED now, amount above X | REVIEW |
| `VELOCITY_UNAVAILABLE` | Redis did not answer | REVIEW |

`REVIEW_REQUIRED` and `DECLINED` payments have no journal entry. `POST /v1/admin/reviews/{id}` lets
an operator approve or decline a review. Approval posts only if the accounts are open and the
balance still covers the amount. The operator id, the time, the decision they sent (`APPROVE` or
`DECLINE`) and the optional note are stored on the payment in the same transaction. The note is
shown to operators only, never logged, and never put in an event.

`NEW_DESTINATION` treats a destination as known only when a payment from that source to that
destination is `POSTED` at screening time. A prior `REVIEW_REQUIRED` or `DECLINED` attempt does
not. A payment that was reversed later is `REVERSED`, so it does not keep the destination known.
That last point is a coordinator proposal for this round and is still open for the owner.

Velocity is one Lua script: trim scores at or below `now − window` (so `now − window` is outside
and `now − window + 1ms` is inside), `ZADD NX`, `ZCARD`, `PEXPIRE`. The same script keeps the 24 h
sum. The clock is injected. See ADR 0013 for the outage policy and what the counter includes.

## A later learned model

The rules above are the whole decision. A learned model would be another input to the same
`Decision`, not a second place that moves money.

- **Data.** Train only on synthetic payments and the reason codes already stored. Do not add free
  text, the `reference`, API keys, or raw idempotency keys to a feature vector.
- **Leakage.** Features must be knowable at screening time. Later status (`POSTED` after an operator
  approves) and any label built from it cannot be a feature. The velocity member stays a hash.
- **Evaluation.** Freeze a ruleset version beside the model version. Report precision and recall on
  a held-out set of synthetic cases, and compare against v1 on the same cases before enabling it.
- **Monitoring.** Count decisions per reason, the share of `VELOCITY_UNAVAILABLE`, and how often
  operators decline a review the model approved. A jump in any of those is a reason to stop using
  the model and leave v1 in place. PostgreSQL remains the source of truth either way.
