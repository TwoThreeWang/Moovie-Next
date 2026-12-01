-- 插件和电视帮忙补全豆瓣资料的情况，给后台概览看：资料是哪儿交来的、各端用的什么版本、最近有没有来领任务、交来的被采用了没有。

-- 交来资料的途径：ext 插件取的详情接口、page 插件从用户打开的豆瓣网页上摘的、tv 电视。以前的记录为空。
ALTER TABLE media_contributions ADD COLUMN source text NOT NULL DEFAULT '';

-- 客户端最近一次报的版本（请求头 X-Moovie-Version），和最近一次来领补全任务的时间。
-- 插件 1.0.0、电视 2026-12 之前的版本不报版本，version 为空。
ALTER TABLE extension_tokens ADD COLUMN version text NOT NULL DEFAULT '', ADD COLUMN tasks_at timestamptz;
ALTER TABLE tv_tokens ADD COLUMN version text NOT NULL DEFAULT '', ADD COLUMN tasks_at timestamptz;

-- 按天、按途径计数：领任务的次数、领到空的次数、借出几部、交来的各种结果。只留 60 天。
CREATE TABLE collector_stats (
    day    date   NOT NULL,
    source text   NOT NULL,
    metric text   NOT NULL,
    count  bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (day, source, metric)
);
