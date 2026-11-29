-- 电视版（tv/ 目录，见 tv/README.md 第 4 节）。

-- 电视的登录凭证。电视不输密码：在电视上显示二维码和 6 位码，用已登录的手机确认后，电视换到这个凭证。
-- 和插件凭证一样只存哈希；session_epoch 是签发时账号的密码版本，改密码、被封禁后一起失效。
CREATE TABLE tv_tokens (
    id            bigserial PRIMARY KEY,
    user_id       bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    token_hash    bytea NOT NULL UNIQUE,
    session_epoch integer NOT NULL,
    device        text NOT NULL DEFAULT '',
    created_at    timestamptz NOT NULL DEFAULT now(),
    last_used_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX tv_tokens_user_idx ON tv_tokens (user_id);

-- 配对会话，几分钟就过期。
-- code：电视上显示的 6 位数字，手机扫码或手动输入；poll_hash：电视轮询用的随机密钥的哈希，只有发起配对的那台电视知道。
-- tv_key：电视临时生成的公钥（P-256，SPKI，base64）。手机用它把订阅地址加密成 sealed，服务器只转交密文，看不到订阅地址。
-- scanned_at：手机打开了确认页（电视上显示「已扫码，请在手机上确认」）。
-- 手机确认后填上 user_id、session_epoch、sealed；电视下次轮询时才签发凭证，同时删掉这条会话，凭证明文不落库。
CREATE TABLE tv_pairings (
    id            bigserial PRIMARY KEY,
    code          text NOT NULL UNIQUE,
    poll_hash     bytea NOT NULL UNIQUE,
    tv_key        text NOT NULL,
    device        text NOT NULL DEFAULT '',
    user_id       bigint REFERENCES users(id) ON DELETE CASCADE,
    session_epoch integer,
    sealed        text,
    scanned_at    timestamptz,
    created_at    timestamptz NOT NULL DEFAULT now(),
    expires_at    timestamptz NOT NULL
);
CREATE INDEX tv_pairings_expires_idx ON tv_pairings (expires_at);
