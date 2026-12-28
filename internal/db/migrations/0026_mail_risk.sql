CREATE TABLE mail_ip_limits (
    ip_hash text PRIMARY KEY,
    tokens double precision NOT NULL DEFAULT 10,
    updated_at timestamptz NOT NULL DEFAULT now(),
    blocked_until timestamptz
);

CREATE TABLE mail_ip_hits (
    ip_hash text NOT NULL REFERENCES mail_ip_limits(ip_hash) ON DELETE CASCADE,
    user_id bigint NOT NULL,
    blocked_until timestamptz NOT NULL,
    hits integer NOT NULL,
    PRIMARY KEY (ip_hash, user_id)
);
