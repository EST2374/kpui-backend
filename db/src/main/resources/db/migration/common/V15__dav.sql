-- Contacts over CardDAV (roadmap B13; docs/architecture.md, "Contacts and calendar").
--
-- Both tables are derived from the entities, in the transaction that writes them, so that the
-- server can find what a DAV address names without reading every payload.

-- Where an entity is for a DAV client: its container (an address book's id, or the name of the
-- collection for the address books themselves), its name in there (the last part of its address),
-- and the UID of its vCard. No row for deleted or encrypted entities.
CREATE TABLE dav_resources (
    space_id     VARCHAR(36)  NOT NULL,
    entity_id    VARCHAR(36)  NOT NULL,
    container_id VARCHAR(48)  NOT NULL,
    name         VARCHAR(255) NOT NULL,
    uid          VARCHAR(255),
    PRIMARY KEY (space_id, entity_id),
    FOREIGN KEY (space_id, entity_id) REFERENCES entities (space_id, id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX dav_resources_name ON dav_resources (space_id, container_id, name);
CREATE INDEX dav_resources_uid ON dav_resources (space_id, container_id, uid);

-- The names that are gone from a container, deleted or moved to another one, with the revision
-- at which they went: a tombstone has neither its name nor its container any more. Kept as long
-- as the space's tombstones.
CREATE TABLE dav_removed (
    space_id     VARCHAR(36)  NOT NULL REFERENCES spaces (id) ON DELETE CASCADE,
    container_id VARCHAR(48)  NOT NULL,
    name         VARCHAR(255) NOT NULL,
    rev          BIGINT       NOT NULL,
    PRIMARY KEY (space_id, container_id, name)
);
