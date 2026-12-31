-- When a refresh token was exchanged is kept as the day only, as `sessions.last_seen_on` is
-- (docs/PRIVACY.md, rule 1): the server writes the start of the day (UTC) now, and this rounds what
-- it wrote before. A device refreshes about once an hour while it is in use, so the exact times
-- were a record of when that was. Only the retention job reads the column.
UPDATE used_refresh_tokens SET used_at = used_at - (used_at % 86400000);
