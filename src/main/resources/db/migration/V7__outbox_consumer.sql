-- Consumer inbox for the outbox relay (I13). Delivery is at-least-once: a crash can hand the
-- same event over more than once. processed_events makes the effect happen once.
-- event_deliveries counts every handoff, including redeliveries, so a crash demo can tell
-- "delivered at least once" from "applied exactly once".

CREATE TABLE processed_events (
  event_id     uuid PRIMARY KEY,
  processed_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE event_deliveries (
  id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  event_id     uuid NOT NULL,
  delivered_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX event_deliveries_event_idx ON event_deliveries (event_id);

-- The consumer's effect, written in the same transaction as processed_events.
CREATE TABLE consumer_effects (
  event_id     uuid PRIMARY KEY,
  aggregate_id uuid NOT NULL,
  event_type   text NOT NULL,
  applied_at   timestamptz NOT NULL DEFAULT now()
);
