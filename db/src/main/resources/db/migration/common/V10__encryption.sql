-- End-to-end encryption, the server's part (roadmap B12; docs/architecture.md, "End-to-end
-- encryption"). The server stores public keys and wrapped space keys and never sees a secret:
-- every key is made, wrapped and unwrapped on the devices.

-- The key a space's payloads and blobs are encrypted with now; NULL while the space is plaintext.
-- Once set, the space takes only encrypted payloads.
ALTER TABLE spaces ADD COLUMN key_id VARCHAR(128);

-- A device's public keys: X25519 to wrap space keys for it, Ed25519 to sign (base64url, 32
-- bytes each). Set once; they go with the session.
CREATE TABLE device_keys (
    session_id     VARCHAR(36) NOT NULL PRIMARY KEY REFERENCES sessions (id) ON DELETE CASCADE,
    account_id     VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    encryption_key VARCHAR(64) NOT NULL,
    signing_key    VARCHAR(64) NOT NULL,
    created_at     BIGINT      NOT NULL
);
CREATE INDEX device_keys_account ON device_keys (account_id);

-- The public half of an account's recovery key, whose secret the user wrote down; devices wrap
-- space keys for it, so that a new device can recover them without any other device.
CREATE TABLE recovery_keys (
    account_id VARCHAR(36) NOT NULL PRIMARY KEY REFERENCES accounts (id) ON DELETE CASCADE,
    public_key VARCHAR(64) NOT NULL,
    created_at BIGINT      NOT NULL
);

-- Every key a space has had, so that old entities stay readable after a rotation.
CREATE TABLE space_keys (
    space_id          VARCHAR(36)  NOT NULL REFERENCES spaces (id) ON DELETE CASCADE,
    key_id            VARCHAR(128) NOT NULL,
    created_at        BIGINT       NOT NULL,
    -- No foreign key: sessions are purged, the key stays.
    created_by_device VARCHAR(36),
    PRIMARY KEY (space_id, key_id)
);

-- A space key wrapped for one recipient: a device (its session id) or an account's recovery
-- key (the account's id). The wrapped key is opaque to the server.
CREATE TABLE key_envelopes (
    space_id       VARCHAR(36)  NOT NULL,
    key_id         VARCHAR(128) NOT NULL,
    recipient_kind VARCHAR(16)  NOT NULL,
    recipient_id   VARCHAR(36)  NOT NULL,
    wrapped        TEXT         NOT NULL,
    by_device      VARCHAR(36),
    created_at     BIGINT       NOT NULL,
    PRIMARY KEY (space_id, key_id, recipient_kind, recipient_id),
    FOREIGN KEY (space_id, key_id) REFERENCES space_keys (space_id, key_id) ON DELETE CASCADE
);
CREATE INDEX key_envelopes_recipient ON key_envelopes (recipient_kind, recipient_id);
