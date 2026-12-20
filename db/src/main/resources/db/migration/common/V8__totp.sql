-- TOTP as a second factor for signing in with a password (roadmap B11; docs/architecture.md,
-- "Authentication and devices").

-- An account's TOTP secret (base32). It must be readable to check codes, so it is not hashed;
-- it is never shown again after setup and never exported. Until `confirmed_at` is set, setup
-- is pending and signing in does not ask for a code. `last_step` is the time step of the last
-- code used, so that a code is good once.
CREATE TABLE totp (
    account_id   VARCHAR(36) NOT NULL PRIMARY KEY REFERENCES accounts (id) ON DELETE CASCADE,
    secret       VARCHAR(64) NOT NULL,
    created_at   BIGINT      NOT NULL,
    confirmed_at BIGINT,
    last_step    BIGINT
);

-- Recovery codes for when the authenticator is lost: SHA-256 hashes, each deleted when used.
CREATE TABLE recovery_codes (
    code_hash  VARCHAR(64) NOT NULL PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    created_at BIGINT      NOT NULL
);
CREATE INDEX recovery_codes_account ON recovery_codes (account_id);
