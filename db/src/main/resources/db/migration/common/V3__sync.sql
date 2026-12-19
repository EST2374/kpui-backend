-- The sync engine (roadmap B2; docs/architecture.md, "Sync").

-- Every space counts its changes: `seq` is the number of the last one, and an entity's `rev` is
-- the `seq` of its last change. `purged_seq` is the highest `rev` of a purged tombstone: a sync
-- token below it may have missed a deletion, so it gets a reset.
ALTER TABLE spaces ADD COLUMN seq BIGINT NOT NULL DEFAULT 0;
ALTER TABLE spaces ADD COLUMN purged_seq BIGINT NOT NULL DEFAULT 0;

-- One row per item of a collection in a space, in its latest state. A deletion keeps the row as
-- a tombstone (`deleted`, no payload) until it is purged, so that every device learns of it.
CREATE TABLE entities (
    space_id          VARCHAR(36)  NOT NULL REFERENCES spaces (id) ON DELETE CASCADE,
    id                VARCHAR(36)  NOT NULL,
    collection        VARCHAR(48)  NOT NULL,
    rev               BIGINT       NOT NULL,
    deleted           BOOLEAN      NOT NULL,
    -- `json` or `e2ee-v1`; NULL for a tombstone.
    payload_format    VARCHAR(16),
    key_id            VARCHAR(128),
    -- The payload as JSON text: an object for `json`, a string of ciphertext for `e2ee-v1`.
    payload           TEXT,
    updated_at        BIGINT       NOT NULL,
    -- The device session that changed it last; no foreign key, since sessions are purged.
    updated_by_device VARCHAR(36),
    PRIMARY KEY (space_id, id)
);
-- Pulls read a space's entities in `rev` order from a position.
CREATE INDEX entities_space_rev ON entities (space_id, rev);

-- The results of applied and rejected mutations per device, so that a retry after a lost answer
-- returns the first result instead of applying twice. Kept 30 days (the retention job of B5).
CREATE TABLE mutation_results (
    session_id  VARCHAR(36) NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    mutation_id VARCHAR(36) NOT NULL,
    result      TEXT        NOT NULL,
    created_at  BIGINT      NOT NULL,
    PRIMARY KEY (session_id, mutation_id)
);
CREATE INDEX mutation_results_created ON mutation_results (created_at);
