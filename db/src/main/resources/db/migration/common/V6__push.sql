-- Push endpoints (roadmap B10; docs/architecture.md, "Notifications").

-- The endpoint a device's UnifiedPush distributor gave it, where the server posts a message
-- when something the device syncs changed while it was not listening. One per device session,
-- gone with it. `p256dh` and `auth` are the device's public key and shared secret for message
-- encryption (RFC 8291, base64url); NULL for a device without them, which gets the same
-- content-free message in plain. `failing_since` is set while the endpoint does not take
-- messages; the retention job deletes one that has failed for too long.
CREATE TABLE push_subscriptions (
    session_id    VARCHAR(36)   NOT NULL PRIMARY KEY REFERENCES sessions (id) ON DELETE CASCADE,
    endpoint      VARCHAR(2048) NOT NULL,
    p256dh        VARCHAR(100),
    auth          VARCHAR(32),
    created_at    BIGINT        NOT NULL,
    updated_at    BIGINT        NOT NULL,
    failing_since BIGINT
);
