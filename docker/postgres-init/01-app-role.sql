-- Cluster-wide runtime role. Init scripts run only on an empty data directory.
-- Password matches DbRoles.LOCAL_APP_PASSWORD and is for local Compose only.
CREATE ROLE payments_app LOGIN PASSWORD 'payments-app-local-only';
