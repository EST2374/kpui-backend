-- Accounts, their device sessions, invites, and the spaces that hold their data (roadmap B1;
-- docs/architecture.md, "Authentication and devices").
--
-- Portable on SQLite and PostgreSQL: ids are UUID strings, times are Unix milliseconds (UTC) in
-- BIGINT columns, days are ISO dates in text. Tokens are kept only as the hex SHA-256 of their
-- value, so a copy of the database signs nobody in.

CREATE TABLE accounts (
    id            VARCHAR(36)  NOT NULL PRIMARY KEY,
    username      VARCHAR(32)  NOT NULL UNIQUE,
    display_name  VARCHAR(64)  NOT NULL,
    -- An Argon2id hash in PHC string form, with its parameters and salt.
    password_hash VARCHAR(255) NOT NULL,
    role          VARCHAR(16)  NOT NULL,
    created_at    BIGINT       NOT NULL
);

-- A space holds synced data and has members (docs/architecture.md, "Sync"). Every account has a
-- personal one from the start; B2 adds the sequence of changes, B7 shared spaces.
CREATE TABLE spaces (
    id         VARCHAR(36)  NOT NULL PRIMARY KEY,
    kind       VARCHAR(16)  NOT NULL,
    name       VARCHAR(200) NOT NULL,
    created_at BIGINT       NOT NULL
);

CREATE TABLE space_members (
    space_id   VARCHAR(36) NOT NULL REFERENCES spaces (id) ON DELETE CASCADE,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    role       VARCHAR(16) NOT NULL,
    PRIMARY KEY (space_id, account_id)
);
CREATE INDEX space_members_account ON space_members (account_id);

-- One session per signed-in device; its id is the device's id in the API. A revoked session
-- stays (without being usable) until the retention job of B5 removes it, so that its tokens
-- answer `auth.session_revoked` instead of looking unknown.
CREATE TABLE sessions (
    id                 VARCHAR(36) NOT NULL PRIMARY KEY,
    account_id         VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    name               VARCHAR(64) NOT NULL,
    platform           VARCHAR(16) NOT NULL,
    created_at         BIGINT      NOT NULL,
    -- The day only (data minimisation, docs/PRIVACY.md rule 1), as YYYY-MM-DD in UTC.
    last_seen_on       VARCHAR(10) NOT NULL,
    access_hash        VARCHAR(64) NOT NULL UNIQUE,
    access_expires_at  BIGINT      NOT NULL,
    refresh_hash       VARCHAR(64) NOT NULL UNIQUE,
    refresh_expires_at BIGINT      NOT NULL,
    revoked_at         BIGINT
);
CREATE INDEX sessions_account ON sessions (account_id);

-- Refresh tokens that were exchanged already. Presenting one again means it was copied, and
-- revokes its session.
CREATE TABLE used_refresh_tokens (
    token_hash VARCHAR(64) NOT NULL PRIMARY KEY,
    session_id VARCHAR(36) NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    used_at    BIGINT      NOT NULL
);

-- Invites to register, made by an admin, and the setup token that makes the first account.
CREATE TABLE invites (
    token_hash VARCHAR(64) NOT NULL PRIMARY KEY,
    -- `invite`, or `setup` for the one printed at the first start.
    purpose    VARCHAR(16) NOT NULL,
    -- The role the new account gets.
    role       VARCHAR(16) NOT NULL,
    created_by VARCHAR(36) REFERENCES accounts (id) ON DELETE SET NULL,
    created_at BIGINT      NOT NULL,
    expires_at BIGINT      NOT NULL,
    used_at    BIGINT
);
