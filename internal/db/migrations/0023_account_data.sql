-- NULL means an existing account has not yet migrated its encrypted data.
ALTER TABLE users ADD COLUMN subscription_url text;
ALTER TABLE users ALTER COLUMN subscription_url SET DEFAULT '';
CREATE TABLE account_history (
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    rid bytea NOT NULL CHECK (octet_length(rid) = 32),
    server_version bigint NOT NULL DEFAULT nextval('private_history_version_seq'),
    data jsonb,
    PRIMARY KEY (user_id, rid)
);
CREATE INDEX account_history_sync_idx ON account_history (user_id, server_version);

-- Temporary mapping for local browser records that still use their old ID.
CREATE TABLE account_history_legacy_ids (
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    legacy_rid bytea NOT NULL CHECK (octet_length(legacy_rid)=32),
    rid bytea NOT NULL CHECK (octet_length(rid)=32),
    PRIMARY KEY (user_id,legacy_rid)
);
