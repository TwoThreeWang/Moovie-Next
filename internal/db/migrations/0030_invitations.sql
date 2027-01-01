-- 邀请关系保留账号编号，便于注销后追查。只保存邀请码和收件地址的摘要。
ALTER TABLE users ADD COLUMN invites_suspended boolean NOT NULL DEFAULT false;
CREATE TABLE invitations (
    id bigserial PRIMARY KEY,
    inviter_id bigint NOT NULL,
    code_hash text NOT NULL UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL DEFAULT now() + interval '168 hours',
    recipient_hash text,
    sends smallint NOT NULL DEFAULT 0 CHECK (sends BETWEEN 0 AND 3),
    revoked_at timestamptz,
    invitee_id bigint UNIQUE,
    used_at timestamptz
);
CREATE INDEX invitations_owner_idx ON invitations (inviter_id, created_at DESC);
ALTER TABLE registration_codes ADD COLUMN invitation_id bigint REFERENCES invitations(id);

-- 北京时间按日累计，所有设备共用最后一次上报时间。
CREATE TABLE invitation_watch (
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    day date NOT NULL,
    seconds integer NOT NULL DEFAULT 0,
    last_beat timestamptz NOT NULL,
    PRIMARY KEY (user_id, day)
);
