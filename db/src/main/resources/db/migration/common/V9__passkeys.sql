-- Passkeys (WebAuthn) as a second way to sign in (roadmap B11; docs/architecture.md,
-- "Authentication and devices").

-- A passkey of an account: the authenticator's credential id (base64url, up to 1023 bytes, so
-- it is looked up by its SHA-256 in hex), its public key as the COSE key the authenticator gave
-- (base64url) with its algorithm, the signature counter of the last use, and whether it is
-- synced between the user's devices (the backup state flag). No attestation and no model of the
-- authenticator (AAGUID) are kept: signing in needs neither. The user handle the authenticator
-- holds is the account's id, so it needs no column.
CREATE TABLE passkeys (
    id              VARCHAR(36)   NOT NULL PRIMARY KEY,
    account_id      VARCHAR(36)   NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    credential_hash VARCHAR(64)   NOT NULL UNIQUE,
    credential_id   VARCHAR(1400) NOT NULL,
    public_key      TEXT          NOT NULL,
    algorithm       INTEGER       NOT NULL,
    sign_count      BIGINT        NOT NULL,
    synced          BOOLEAN       NOT NULL,
    name            VARCHAR(64)   NOT NULL,
    created_at      BIGINT        NOT NULL,
    last_used_on    VARCHAR(10)
);
CREATE INDEX passkeys_account ON passkeys (account_id);
