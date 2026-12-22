-- Device verification (roadmap B12; docs/architecture.md, "End-to-end encryption"): signatures
-- that devices make over each other's public keys, so that a device wraps a space key only
-- for keys someone it trusts has vouched for. The server stores and hands them out; whom to
-- trust is decided on the devices.

-- The recovery key's second half: an Ed25519 public key, with which the holder of the recovery
-- secret vouches for a new device. NULL for recovery keys set before this.
ALTER TABLE recovery_keys ADD COLUMN signing_key VARCHAR(64);

-- One signature: the signer (a device, or an account's recovery key) vouches for the subject's
-- public keys (a device's, or an account's recovery key). Subject and signer are named by kind
-- and id as envelopes' recipients are, so they cannot be foreign keys; the two account columns
-- are, so that erasing an account removes what was signed about it and by it. Signatures of
-- keys that are gone (a purged session) are removed by the retention job.
CREATE TABLE key_signatures (
    subject_kind    VARCHAR(16)  NOT NULL,
    subject_id      VARCHAR(36)  NOT NULL,
    signer_kind     VARCHAR(16)  NOT NULL,
    signer_id       VARCHAR(36)  NOT NULL,
    subject_account VARCHAR(36)  NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    signer_account  VARCHAR(36)  NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    -- Ed25519, 64 bytes in base64url.
    signature       VARCHAR(128) NOT NULL,
    created_at      BIGINT       NOT NULL,
    PRIMARY KEY (subject_kind, subject_id, signer_kind, signer_id)
);
CREATE INDEX key_signatures_subject_account ON key_signatures (subject_account);
CREATE INDEX key_signatures_signer_account ON key_signatures (signer_account);
