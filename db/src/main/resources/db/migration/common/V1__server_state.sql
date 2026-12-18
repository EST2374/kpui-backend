-- What the server knows about itself, as named values. The first is the epoch: a random id made
-- when the database is created and replaced when a backup is restored, so that clients whose
-- sync tokens came from before the restore start over (docs/architecture.md, "Pulling changes").
CREATE TABLE server_state (
    name  VARCHAR(64)  NOT NULL PRIMARY KEY,
    value VARCHAR(256) NOT NULL
);
