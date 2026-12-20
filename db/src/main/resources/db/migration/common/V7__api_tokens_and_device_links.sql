-- API tokens and adding a device by QR code (roadmap B11; docs/architecture.md,
-- "Authentication and devices").

-- An API token is a session of its own kind: its id is the token's id in the API, its access
-- token is the API token (refresh_hash holds a placeholder that is never a token's hash), and
-- access_expires_at = refresh_expires_at is its expiry. So everything that refers to sessions
-- (remembered mutation results, the device that changed an entity) works for scripts too, and
-- revoking, retention and erasure treat it like a device. `scopes` lists what it may do,
-- separated by spaces; NULL for devices, which may do everything.
ALTER TABLE sessions ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'device';
ALTER TABLE sessions ADD COLUMN scopes VARCHAR(200);

-- A code that a signed-in device shows as a QR code and a new device trades for a session of
-- the same account, once, within minutes. Only the code's SHA-256 is kept.
CREATE TABLE device_links (
    code_hash  VARCHAR(64) NOT NULL PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    created_by VARCHAR(36) NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    created_at BIGINT      NOT NULL,
    expires_at BIGINT      NOT NULL
);
CREATE INDEX device_links_account ON device_links (account_id);
