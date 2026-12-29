-- 新条目由插件或电视提交时先隐藏，只有服务端核验通过后才允许发布。
ALTER TABLE media ADD COLUMN awaiting_verification boolean NOT NULL DEFAULT false;
ALTER TABLE media ADD CONSTRAINT media_verification_hidden CHECK (NOT awaiting_verification OR hidden);

-- 批量导入一次请求只有一条审计记录。只保留合法的豆瓣编号，拒绝时也可追查。
ALTER TABLE security_audit ADD COLUMN douban_ids text[] NOT NULL DEFAULT '{}';
