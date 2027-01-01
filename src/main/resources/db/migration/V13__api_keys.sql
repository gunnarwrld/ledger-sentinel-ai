-- API keys live in their own table so a caller can hold more than one key during rotation.
-- callers.api_key_hash stays for one release (expand/contract). An older program running beside
-- this one still authenticates against callers.api_key_hash and would still accept a revoked key.

CREATE TABLE api_keys (
  id            uuid PRIMARY KEY,
  caller_id     uuid NOT NULL REFERENCES callers (id),
  key_hash      bytea NOT NULL UNIQUE,
  created_at    timestamptz NOT NULL DEFAULT now(),
  expires_at    timestamptz,
  revoked_at    timestamptz,
  last_used_at  timestamptz
);

CREATE INDEX api_keys_caller_idx ON api_keys (caller_id);

INSERT INTO api_keys (id, caller_id, key_hash, created_at)
SELECT gen_random_uuid(), id, api_key_hash, created_at
FROM callers;

-- Runtime authenticates and may bump last_used_at. Rotate, revoke and create stay on the owner.
GRANT SELECT ON api_keys TO ${appRole};
GRANT UPDATE (last_used_at) ON api_keys TO ${appRole};
