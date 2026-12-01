package app

import (
	"context"
	"fmt"
	"strings"
	"unicode"

	"github.com/gin-gonic/gin"

	"moovie/internal/extapi"
)

// 插件和电视帮忙补全豆瓣资料（tv/README.md 第 5 节、docs/extension.md）的计数和后台概览上的「资料采集」。

// clientVersion 取插件或电视在请求头 X-Moovie-Version 里报的版本。只认常见字符，最长 40 个字符，不像版本号的当没报。
func clientVersion(c *gin.Context) string {
	version := strings.TrimSpace(c.GetHeader("X-Moovie-Version"))
	if len(version) > 40 {
		return ""
	}
	for _, r := range version {
		if r > unicode.MaxASCII || !(unicode.IsLetter(r) || unicode.IsDigit(r) || strings.ContainsRune("._-+() ", r)) {
			return ""
		}
	}
	return version
}

// collectorSource 是这次请求从哪儿来：电视的接口带着电视凭证，其余是插件。
func collectorSource(c *gin.Context) string {
	if c.GetString("tvToken") != "" {
		return extapi.SourceTV
	}
	return extapi.SourceExt
}

// collectorCount 记一项计数。计数失败不影响请求本身，只记进错误里。
func (a *App) collectorCount(c *gin.Context, source, metric string, n int) {
	if err := a.Ext.Count(c.Request.Context(), source, map[string]int{metric: n}); err != nil {
		c.Error(err)
	}
}

// collectorTasks 记下一次领任务：哪台设备来领过、给了几部自己标记的、借出几部。
func (a *App) collectorTasks(c *gin.Context, source string, own, lent int) {
	ctx := c.Request.Context()
	client, token := extapi.ClientExt, c.GetString("extToken")
	if source == extapi.SourceTV {
		client, token = extapi.ClientTV, c.GetString("tvToken")
	}
	if err := a.Ext.TouchTasks(ctx, client, token); err != nil {
		c.Error(err)
	}
	empty := 0
	if own+lent == 0 {
		empty = 1
	}
	counts := map[string]int{extapi.MetricTasks: 1, extapi.MetricEmpty: empty, extapi.MetricOwn: own, extapi.MetricLent: lent}
	if err := a.Ext.Count(ctx, source, counts); err != nil {
		c.Error(err)
	}
}

// collectorRow 是后台概览「资料采集」表格的一行，数字都已经排成「今天 / 7 天」。
type collectorRow struct {
	Label    string
	Fetching string // 最近 1 小时 / 24 小时来领过任务的设备
	Tasks    string // 领任务的次数，括号里是领到空的
	Given    string // 给出的作品：自己标记的 + 借出的
	Applied  string
	Rejected string // 交上来但没采用的，按原因
	Douban   string // 客户端在豆瓣那边碰到、没交上来的，按原因（客户端报的）
	Versions string // 最近 7 天用过的设备的版本
}

// collectorRows 汇总插件、电视和豆瓣网页三种途径的采集情况。
func (a *App) collectorRows(ctx context.Context) ([]collectorRow, error) {
	stats, err := a.Ext.CollectorStats(ctx)
	if err != nil {
		return nil, err
	}
	pair := func(counts extapi.Counts, metrics ...string) string {
		var today, week int64
		for _, metric := range metrics {
			today += counts.Today[metric]
			week += counts.Week[metric]
		}
		return fmt.Sprintf("%d / %d", today, week)
	}
	type labeled struct{ metric, label string }
	reasons := func(counts extapi.Counts, items ...labeled) string {
		parts := []string{}
		for _, item := range items {
			if week := counts.Week[item.metric]; week > 0 {
				parts = append(parts, fmt.Sprintf("%s %d/%d", item.label, counts.Today[item.metric], week))
			}
		}
		if len(parts) == 0 {
			return "—"
		}
		return strings.Join(parts, " · ")
	}
	rejected := func(counts extapi.Counts) string {
		return reasons(counts, labeled{extapi.MetricConflict, "对不上"}, labeled{extapi.MetricInvalid, "格式不对"},
			labeled{extapi.MetricHidden, "已隐藏"}, labeled{extapi.MetricLimited, "超额"})
	}
	douban := func(counts extapi.Counts) string {
		return reasons(counts, labeled{extapi.MetricNotFound, "豆瓣没有"}, labeled{extapi.MetricRestricted, "要登录"},
			labeled{extapi.MetricFailed, "出错"}, labeled{extapi.MetricThrottled, "限流停下（批）"},
			labeled{extapi.MetricPermissionPause, "要登录太多歇了（批）"})
	}
	rows := []collectorRow{}
	for _, item := range []struct {
		source, label, legacy string
		client                extapi.Client
	}{
		{extapi.SourceExt, "插件", "1.0.0", extapi.ClientExt},
		{extapi.SourceTV, "电视", "旧版", extapi.ClientTV},
		{extapi.SourcePage, "豆瓣网页（插件）", "", ""},
	} {
		counts := stats[item.source]
		if counts.Today == nil {
			counts = extapi.Counts{Today: map[string]int64{}, Week: map[string]int64{}}
		}
		row := collectorRow{Label: item.label, Applied: pair(counts, extapi.MetricApplied), Rejected: rejected(counts),
			Douban: douban(counts), Fetching: "—", Tasks: "—", Given: "—", Versions: "—"}
		if item.client != "" {
			clients, err := a.Ext.ClientStats(ctx, item.client)
			if err != nil {
				return nil, err
			}
			row.Fetching = fmt.Sprintf("%d / %d", clients.Fetching1h, clients.Fetching24h)
			row.Tasks = fmt.Sprintf("%s（空 %s）", pair(counts, extapi.MetricTasks), pair(counts, extapi.MetricEmpty))
			row.Given = fmt.Sprintf("%s（借出 %s）", pair(counts, extapi.MetricOwn, extapi.MetricLent), pair(counts, extapi.MetricLent))
			versions := []string{}
			for _, v := range clients.Versions {
				name := v.Version
				if name == "" {
					name = item.legacy
				}
				versions = append(versions, fmt.Sprintf("%s × %d", name, v.Devices))
			}
			if len(versions) > 0 {
				row.Versions = strings.Join(versions, "，")
			}
		}
		rows = append(rows, row)
	}
	return rows, nil
}
