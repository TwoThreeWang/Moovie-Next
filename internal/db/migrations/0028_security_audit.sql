-- 只供数据库排查。保留操作时的身份快照，账号删除不级联清除历史。
CREATE TABLE security_audit (
    id bigserial PRIMARY KEY,
    created_at timestamptz NOT NULL,
    request_id text NOT NULL UNIQUE,
    event text NOT NULL,
    method text NOT NULL,
    route text NOT NULL,
    object_id bigint,
    actor_id bigint,
    actor_role text NOT NULL,
    target_user_id bigint,
    email_hash text NOT NULL,
    session_ref text NOT NULL,
    issued_session_ref text NOT NULL,
    flow_ref text NOT NULL,
    client_ip text NOT NULL,
    peer_ip text NOT NULL,
    host text NOT NULL,
    cf_ray text NOT NULL,
    user_agent text NOT NULL,
    status integer NOT NULL,
    result text NOT NULL,
    reason text NOT NULL,
    duration_ms bigint NOT NULL
);
CREATE INDEX security_audit_time_idx ON security_audit (created_at);
CREATE INDEX security_audit_actor_idx ON security_audit (actor_id, created_at) WHERE actor_id IS NOT NULL;
CREATE INDEX security_audit_target_idx ON security_audit (target_user_id, created_at) WHERE target_user_id IS NOT NULL;
CREATE INDEX security_audit_session_idx ON security_audit (session_ref, created_at) WHERE session_ref <> '';
CREATE INDEX security_audit_issued_idx ON security_audit (issued_session_ref) WHERE issued_session_ref <> '';
CREATE INDEX security_audit_ip_idx ON security_audit (client_ip, created_at);
CREATE INDEX security_audit_flow_idx ON security_audit (flow_ref) WHERE flow_ref <> '';
