-- Runtime grants for the application role (ADR 0011). The role is created outside Flyway;
-- ${appRole} is a Flyway placeholder (default payments_app). No DELETE, TRUNCATE, TRIGGER
-- or REFERENCES, and no grant on flyway_schema_history.

REVOKE ALL ON ALL TABLES IN SCHEMA public FROM PUBLIC;

GRANT USAGE ON SCHEMA public TO ${appRole};

GRANT SELECT ON callers TO ${appRole};

GRANT SELECT, INSERT ON accounts, journal_entries, postings, payments, idempotency_keys, outbox_events TO ${appRole};

GRANT UPDATE (balance_minor, updated_at) ON accounts TO ${appRole};
GRANT UPDATE (status, reversal_entry_id, reversed_by, updated_at) ON payments TO ${appRole};
GRANT UPDATE (response_status, response_body, resource_id) ON idempotency_keys TO ${appRole};

-- Identity columns (postings.id, outbox_events.id) draw from sequences the table owner owns.
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO ${appRole};
