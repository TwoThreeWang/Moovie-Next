-- moovie:no-tx
-- 发现页新增地区和年代筛选：大表上使用 CONCURRENTLY 非阻塞建索引。
-- 若中途中断留下 INVALID 索引，先 DROP INDEX 再重新执行迁移。
CREATE INDEX CONCURRENTLY IF NOT EXISTS media_countries_long_idx ON media USING gin (countries)
    WHERE media_type <> 'short' AND NOT hidden;

CREATE INDEX CONCURRENTLY IF NOT EXISTS media_year_idx ON media (year, media_type)
    WHERE NOT hidden;
