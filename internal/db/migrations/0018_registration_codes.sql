-- 只保留每个邮箱最近一次注册验证码的摘要。
CREATE TABLE registration_codes (
    recipient text PRIMARY KEY,
    digest text NOT NULL,
    expires_at timestamptz NOT NULL,
    attempts_left smallint NOT NULL DEFAULT 5 CHECK (attempts_left BETWEEN 0 AND 5)
);
