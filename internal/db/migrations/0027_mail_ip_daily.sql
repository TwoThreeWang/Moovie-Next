-- 历史记录没有来源 IP，保留原来的发信统计。
ALTER TABLE mail_log ADD COLUMN ip_hash text;

-- 仅保留封号计数窗口，额度直接从 mail_log 计算。
DELETE FROM mail_ip_limits WHERE blocked_until IS NULL;
ALTER TABLE mail_ip_limits
    DROP COLUMN tokens,
    DROP COLUMN updated_at,
    ALTER COLUMN blocked_until SET NOT NULL;
