-- Names at the Matrix homeserver (roadmap B15; docs/architecture.md, "One account").

-- The Matrix name (the localpart of `@anna:example.org`) of every account that signed in at the
-- homeserver. A Matrix id can never be given to someone else: the homeserver refuses the name of
-- a deactivated user, and other people's rooms still show it. So the name outlives the account,
-- without saying whose it was, and a later account with the same username gets another one.
-- Deleting an account clears `account_id` in the same transaction; a row without an account and
-- without `erased_at` is one the homeserver has yet to erase.
CREATE TABLE chat_names (
    localpart  VARCHAR(64) NOT NULL PRIMARY KEY,
    account_id VARCHAR(36) UNIQUE REFERENCES accounts (id) ON DELETE SET NULL,
    created_at BIGINT      NOT NULL,
    erased_at  BIGINT
);
