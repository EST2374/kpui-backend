-- Shared spaces (roadmap B7): members with roles and invitations to join.

-- When a member joined: erasure hands a shared space to the member who has been in it longest
-- when its owner goes.
ALTER TABLE space_members ADD COLUMN joined_at BIGINT NOT NULL DEFAULT 0;

-- An invitation to a shared space: a random token the owner passes on (a link, a QR code), kept
-- only as its SHA-256 like every other token. Used once, then deleted; unused ones go after
-- they expire.
CREATE TABLE space_invitations (
    id         VARCHAR(36) NOT NULL PRIMARY KEY,
    space_id   VARCHAR(36) NOT NULL REFERENCES spaces (id) ON DELETE CASCADE,
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    role       VARCHAR(16) NOT NULL,
    created_by VARCHAR(36) REFERENCES accounts (id) ON DELETE SET NULL,
    created_at BIGINT      NOT NULL,
    expires_at BIGINT      NOT NULL
);
CREATE INDEX space_invitations_space ON space_invitations (space_id);
CREATE INDEX space_invitations_expires ON space_invitations (expires_at);
