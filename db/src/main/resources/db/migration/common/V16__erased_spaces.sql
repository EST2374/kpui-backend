-- Spaces whose bytes are still to be deleted from the blob store (docs/PRIVACY.md, rule 6).

-- Deleting a space writes its id here in the same transaction, and the row goes once the store
-- has deleted the space's files and photos. The store is outside the database: it may not answer
-- at that moment, or the server may stop in between, and without the row nothing would know of the
-- bytes any more. The retention job works off what is left. No foreign key: the space is gone.
CREATE TABLE erased_spaces (
    space_id  VARCHAR(36) NOT NULL PRIMARY KEY,
    erased_at BIGINT      NOT NULL
);
