ALTER TABLE users ALTER COLUMN email DROP NOT NULL;
ALTER TABLE users ADD COLUMN openid text UNIQUE;
CREATE TABLE wechat_identity (
    id boolean PRIMARY KEY DEFAULT true CHECK (id),
    appid text NOT NULL
);
