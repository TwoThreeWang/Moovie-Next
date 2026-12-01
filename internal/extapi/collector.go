package extapi

import (
	"context"
	"fmt"
	"sort"
	"time"
)

// 插件和电视帮忙补全豆瓣资料的统计，给后台概览的「资料采集」看：各端有没有来领任务、领到了几部、
// 交来的资料采用了没有、用的什么版本。出了问题（比如电视一部也交不上来）能看出卡在哪一步。

// 交来资料的途径，记在 media_contributions.source 和 collector_stats.source 里。
const (
	SourceExt  = "ext"  // 插件领了任务、去豆瓣详情接口取的
	SourceTV   = "tv"   // 电视领了任务取的
	SourcePage = "page" // 插件从用户打开的豆瓣网页上摘的
)

// 计数项。
const (
	MetricTasks    = "tasks"     // 来领任务的次数
	MetricEmpty    = "empty"     // 领到空的次数
	MetricOwn      = "own"       // 给出的用户自己标记过的作品
	MetricLent     = "lent"      // 从服务器队列里借出的作品
	MetricApplied  = "applied"   // 交来的资料写进了作品库
	MetricConflict = "conflict"  // 和已有资料对不上，没采用
	MetricInvalid  = "invalid"   // 格式不对、编号对不上、资料不合理
	MetricHidden   = "hidden"    // 作品已隐藏、是短剧或豆瓣上没有，没采用
	MetricLimited  = "limited"   // 这个用户今天交得太多，没采用
	MetricNotFound = "not_found" // 豆瓣上没有这个条目（客户端报的，或者交来的是空回答）

	// 下面几项是客户端在豆瓣那边碰到、自己跳过或停下的，资料不会交上来，靠客户端每批做完报一次（/tasks/report）。
	MetricRestricted      = "restricted"       // 要登录才能看（403 need_permission），跳过
	MetricFailed          = "failed"           // 豆瓣的其他错误（单个 403、5xx、回答看不懂），跳过
	MetricThrottled       = "throttled"        // 被豆瓣限流，整批停下、暂停几个小时（按批数）
	MetricPermissionPause = "permission_pause" // 短时间里好几部都要登录，歇半小时（按批数）
)

// collectorKeep 是按天的计数保留多久。
const collectorKeep = 60 * 24 * time.Hour

// Count 给今天某个途径的几项计数各加上对应的数，不大于 0 的不记。
// 按计数项的名字排好序再写：同一天同一途径的几行，所有请求都按同一个顺序加锁，并发时不会互相等成死锁。
func (s *Store) Count(ctx context.Context, source string, counts map[string]int) error {
	metrics := make([]string, 0, len(counts))
	for metric, n := range counts {
		if n > 0 {
			metrics = append(metrics, metric)
		}
	}
	if len(metrics) == 0 {
		return nil
	}
	sort.Strings(metrics)
	values := make([]int64, len(metrics))
	for i, metric := range metrics {
		values[i] = int64(counts[metric])
	}
	_, err := s.pool.Exec(ctx, `INSERT INTO collector_stats (day, source, metric, count)
SELECT current_date, $1, metric, n FROM unnest($2::text[], $3::bigint[]) WITH ORDINALITY AS t(metric, n, i) ORDER BY i
ON CONFLICT (day, source, metric) DO UPDATE SET count = collector_stats.count + EXCLUDED.count`, source, metrics, values)
	return err
}

// Counts 是一个途径各项计数在今天和最近 7 天（含今天）的合计。
type Counts struct {
	Today map[string]int64
	Week  map[string]int64
}

// CollectorStats 返回各途径的计数，键是途径。
func (s *Store) CollectorStats(ctx context.Context) (map[string]Counts, error) {
	rows, err := s.pool.Query(ctx, `SELECT source, metric, coalesce(sum(count) FILTER (WHERE day = current_date), 0)::bigint, sum(count)::bigint
FROM collector_stats WHERE day > current_date - 7 GROUP BY source, metric`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := map[string]Counts{}
	for rows.Next() {
		var source, metric string
		var today, week int64
		if err := rows.Scan(&source, &metric, &today, &week); err != nil {
			return nil, err
		}
		counts, ok := result[source]
		if !ok {
			counts = Counts{Today: map[string]int64{}, Week: map[string]int64{}}
			result[source] = counts
		}
		counts.Today[metric], counts.Week[metric] = today, week
	}
	return result, rows.Err()
}

// Client 是帮忙补资料的一类客户端，对应一张凭证表。
type Client string

const (
	ClientExt Client = "extension_tokens"
	ClientTV  Client = "tv_tokens"
)

func (c Client) table() (string, error) {
	switch c {
	case ClientExt, ClientTV:
		return string(c), nil
	}
	return "", fmt.Errorf("不认识的客户端 %q", string(c))
}

// TouchTasks 记下这个凭证的设备刚来领过补全任务。
func (s *Store) TouchTasks(ctx context.Context, client Client, token string) error {
	table, err := client.table()
	if err != nil {
		return err
	}
	_, err = s.pool.Exec(ctx, `UPDATE `+table+` SET tasks_at = now() WHERE token_hash = $1`, hashToken(token))
	return err
}

// VersionCount 是用某个版本的设备有几个。Version 为空表示还不报版本的旧版。
type VersionCount struct {
	Version string
	Devices int
}

// ClientStats 是一类客户端最近 1 小时、24 小时来领过任务的设备数，和最近 7 天用过的设备各是什么版本。
type ClientStats struct {
	Fetching1h  int
	Fetching24h int
	Versions    []VersionCount
}

// ClientStats 返回一类客户端的领任务和版本情况。
func (s *Store) ClientStats(ctx context.Context, client Client) (ClientStats, error) {
	var st ClientStats
	table, err := client.table()
	if err != nil {
		return st, err
	}
	if err := s.pool.QueryRow(ctx, `SELECT count(*) FILTER (WHERE tasks_at >= now() - interval '1 hour'),
  count(*) FILTER (WHERE tasks_at >= now() - interval '1 day') FROM `+table).Scan(&st.Fetching1h, &st.Fetching24h); err != nil {
		return st, err
	}
	rows, err := s.pool.Query(ctx, `SELECT version, count(*) FROM `+table+`
WHERE last_used_at >= now() - interval '7 days' GROUP BY version ORDER BY count(*) DESC, version DESC LIMIT 8`)
	if err != nil {
		return st, err
	}
	defer rows.Close()
	for rows.Next() {
		var item VersionCount
		if err := rows.Scan(&item.Version, &item.Devices); err != nil {
			return st, err
		}
		st.Versions = append(st.Versions, item)
	}
	return st, rows.Err()
}
