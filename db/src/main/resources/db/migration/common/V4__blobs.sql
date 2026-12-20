-- Blobs and their uploads (roadmap B6; docs/architecture.md, "Blobs, files and photos").

-- A blob is a file's bytes in a space, named by the SHA-256 of those bytes (lowercase hex). The
-- bytes are in the blob store (the file system or S3), not here. Within a space the same bytes
-- are stored once; across spaces never shared, so that nobody learns whether another account
-- has a file. `unreferenced_since` is set while no entity refers to the blob: a new upload, or
-- one whose last entity was deleted. The retention job deletes it after a grace period.
CREATE TABLE blobs (
    space_id           VARCHAR(36) NOT NULL REFERENCES spaces (id) ON DELETE CASCADE,
    hash               VARCHAR(64) NOT NULL,
    size               BIGINT      NOT NULL,
    created_at         BIGINT      NOT NULL,
    unreferenced_since BIGINT,
    PRIMARY KEY (space_id, hash)
);
CREATE INDEX blobs_unreferenced ON blobs (unreferenced_since);

-- The blobs an entity refers to (its `blob_refs`), for counting references. The foreign key to
-- `blobs` has no cascade: a blob cannot be deleted while an entity refers to it, so a push that
-- races the retention job fails instead of leaving a reference to nothing.
CREATE TABLE entity_blobs (
    space_id  VARCHAR(36) NOT NULL,
    entity_id VARCHAR(36) NOT NULL,
    hash      VARCHAR(64) NOT NULL,
    PRIMARY KEY (space_id, entity_id, hash),
    FOREIGN KEY (space_id, entity_id) REFERENCES entities (space_id, id) ON DELETE CASCADE,
    FOREIGN KEY (space_id, hash) REFERENCES blobs (space_id, hash)
);
CREATE INDEX entity_blobs_blob ON entity_blobs (space_id, hash);

-- The same references as the entity carries them, space-separated, so that a pull reads them
-- with the entity instead of with a second query; NULL when there are none.
ALTER TABLE entities ADD COLUMN blob_refs TEXT;

-- An upload in progress. Its bytes so far are a file in the server's data directory (whose
-- length is the offset); one upload per blob and space, so that two devices sending the same
-- file share it. `size` counts against the space owner's quota until the upload ends.
CREATE TABLE uploads (
    id         VARCHAR(36) NOT NULL PRIMARY KEY,
    space_id   VARCHAR(36) NOT NULL REFERENCES spaces (id) ON DELETE CASCADE,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    hash       VARCHAR(64) NOT NULL,
    size       BIGINT      NOT NULL,
    created_at BIGINT      NOT NULL,
    expires_at BIGINT      NOT NULL,
    UNIQUE (space_id, hash)
);
CREATE INDEX uploads_expires ON uploads (expires_at);
