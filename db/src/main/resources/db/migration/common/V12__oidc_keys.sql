-- The OpenID Connect provider's signing keys (roadmap B15; docs/architecture.md, "One account").

-- The RSA keys the server signs ID tokens with. The newest signs; older ones stay until the
-- tokens they signed have run out and are then removed by the retention job. `kid` is the
-- key's JWK thumbprint (RFC 7638), `private_key` its PKCS #8 form and `public_key` its X.509
-- form, both in base64. The private key is in the database, as the push key is, so that a
-- backup restores a server that the homeserver still trusts.
CREATE TABLE oidc_keys (
    kid         VARCHAR(43) NOT NULL PRIMARY KEY,
    private_key TEXT        NOT NULL,
    public_key  TEXT        NOT NULL,
    created_at  BIGINT      NOT NULL
);
