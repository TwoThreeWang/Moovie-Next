package app_test

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"moovie/internal/config"
	"moovie/internal/media"
)

// TestTVPairingAndData 走一遍完整流程：电视开会话 → 手机（登录的浏览器）确认 → 电视拿凭证 → 用凭证读首页、详情、搜索、存进度。
func TestTVPairingAndData(t *testing.T) {
	s := newSite(t)
	s.register("alice")
	tv := s.browser() // 电视：没有 Cookie
	id := s.seedMedia("35000001", "雾港", "tv", media.Patch{"episode_count": 12, "countries": []string{"中国大陆"}})

	key, _ := ecdh.P256().GenerateKey(rand.Reader)
	der, _ := x509.MarshalPKIXPublicKey(key.PublicKey())
	body, _ := json.Marshal(map[string]string{"key": base64.StdEncoding.EncodeToString(der), "device": "客厅的盒子"})
	r := s.do(tv, http.MethodPost, "/api/tv/pair", bytes.NewReader(body), map[string]string{"Content-Type": "application/json"})
	var started struct{ Code, Poll, Path string }
	if r.status != http.StatusOK || json.Unmarshal([]byte(r.body), &started) != nil || len(started.Code) != 6 {
		t.Fatalf("开配对会话: %d %s", r.status, r.body)
	}
	claim := func() reply {
		return s.do(tv, http.MethodPost, "/api/tv/pair/claim", nil, map[string]string{"Authorization": "Bearer " + started.Poll})
	}
	if r := claim(); r.status != http.StatusAccepted || !strings.Contains(r.body, "pending") {
		t.Fatalf("没扫码时应该是 pending: %d %s", r.status, r.body)
	}
	// 没登录的浏览器不能查配对码
	if r := s.do(s.browser(), http.MethodGet, "/api/tv/pair/"+started.Code, nil, map[string]string{"Accept": "application/json"}); r.status == http.StatusOK {
		t.Fatalf("没登录也能查到配对会话: %d", r.status)
	}
	if r := s.get(started.Path); r.status != http.StatusOK || !strings.Contains(r.body, "连接电视") {
		t.Fatalf("确认页: %d", r.status)
	}
	if r := s.do(s.client, http.MethodGet, "/api/tv/pair/"+started.Code, nil, map[string]string{"Accept": "application/json"}); r.status != http.StatusOK || !strings.Contains(r.body, "客厅的盒子") {
		t.Fatalf("手机查配对会话: %d %s", r.status, r.body)
	}
	if r := claim(); r.status != http.StatusAccepted || !strings.Contains(r.body, "scanned") {
		t.Fatalf("扫码后应该是 scanned: %d %s", r.status, r.body)
	}
	confirm := []byte(`{"sealed":"v1.AAA.BBB.CCC"}`)
	if r := s.do(s.client, http.MethodPost, "/api/tv/pair/"+started.Code+"/confirm", bytes.NewReader(confirm),
		map[string]string{"Content-Type": "application/json", "X-CSRF-Token": s.csrf(s.client)}); r.status != http.StatusOK {
		t.Fatalf("手机确认: %d %s", r.status, r.body)
	}
	r = claim()
	var done struct {
		Token, Sealed string
		User          struct{ Name string }
	}
	if r.status != http.StatusOK || json.Unmarshal([]byte(r.body), &done) != nil || done.Token == "" || done.Sealed != "v1.AAA.BBB.CCC" || done.User.Name != "alice" {
		t.Fatalf("电视拿凭证: %d %s", r.status, r.body)
	}
	if r := claim(); r.status != http.StatusGone {
		t.Fatalf("凭证只能领一次: %d", r.status)
	}

	auth := map[string]string{"Authorization": "Bearer " + done.Token, "Content-Type": "application/json"}
	call := func(method, path string, body []byte) reply {
		var reader io.Reader
		if body != nil {
			reader = bytes.NewReader(body)
		}
		return s.do(tv, method, path, reader, auth)
	}
	if r := s.do(tv, http.MethodGet, "/api/tv/home", nil, nil); r.status != http.StatusUnauthorized {
		t.Fatalf("没有凭证应该 401: %d", r.status)
	}
	if r := call(http.MethodGet, "/api/tv/me", nil); r.status != http.StatusOK || !strings.Contains(r.body, "alice") {
		t.Fatalf("/api/tv/me: %d %s", r.status, r.body)
	}
	// 电视的订阅读取和查询中转都要求有效的电视凭证，并沿用内网拦截。
	for _, endpoint := range []string{"/api/tv/relay", "/api/tv/subscription/read"} {
		path := endpoint + "?url=" + url.QueryEscape(s.server.URL+"/healthz")
		if r := s.do(tv, http.MethodGet, path, nil, nil); r.status != http.StatusUnauthorized {
			t.Fatalf("%s 无凭证: %d", endpoint, r.status)
		}
		if r := call(http.MethodGet, path, nil); r.status != http.StatusForbidden {
			t.Fatalf("%s 内网地址: %d %s", endpoint, r.status, r.body)
		}
	}
	position := []byte(fmt.Sprintf(`{"items":[{"media_id":%d,"season":1,"episode":3,"position":600,"duration":2700,"at":%d}]}`, id, time.Now().UnixMilli()))
	if r := call(http.MethodPost, "/api/tv/positions", position); r.status != http.StatusOK {
		t.Fatalf("存进度: %d %s", r.status, r.body)
	}
	r = call(http.MethodGet, "/api/tv/home", nil)
	if r.status != http.StatusOK || !strings.Contains(r.body, `"continue":[{`) || !strings.Contains(r.body, "雾港") || !strings.Contains(r.body, `"episode":3`) {
		t.Fatalf("首页应该有继续观看: %d %.600s", r.status, r.body)
	}
	r = call(http.MethodGet, fmt.Sprintf("/api/tv/media/%d", id), nil)
	if r.status != http.StatusOK || !strings.Contains(r.body, `"episode_count":12`) || !strings.Contains(r.body, `"position":600`) || !strings.Contains(r.body, `"douban_id":"35000001"`) {
		t.Fatalf("详情: %d %.600s", r.status, r.body)
	}
	if r := call(http.MethodGet, "/api/tv/search?q="+url.QueryEscape("雾港"), nil); r.status != http.StatusOK || !strings.Contains(r.body, "雾港") {
		t.Fatalf("搜索: %d %.300s", r.status, r.body)
	}
	for _, part := range []string{"resume", "today", "charts", "foryou", "lists"} {
		r := call(http.MethodGet, "/api/tv/home?part="+part, nil)
		var data struct {
			Part   string
			Resume []json.RawMessage `json:"continue"`
			Rows   []struct{ Key string }
			Lists  []json.RawMessage
		}
		if r.status != 200 || json.Unmarshal([]byte(r.body), &data) != nil || data.Part != part ||
			(len(data.Resume) > 0) != (part == "resume") || (part != "lists" && len(data.Lists) > 0) {
			t.Fatalf("首页分区 %s: %d %.400s", part, r.status, r.body)
		}
		for _, row := range data.Rows {
			want := "charts"
			if row.Key == "today" || row.Key == "foryou" {
				want = row.Key
			}
			if part != want {
				t.Errorf("%s 返回了 %s", part, row.Key)
			}
		}
	}
	if r := call(http.MethodGet, "/api/tv/home?part=unknown", nil); r.status != 400 {
		t.Fatal("未知首页分区")
	}
	if r := call(http.MethodGet, fmt.Sprintf("/api/tv/media/%d?part=positions", id), nil); r.status != 200 || !strings.Contains(r.body, `"position":600`) || strings.Contains(r.body, `"units"`) {
		t.Fatalf("增量进度: %s", r.body)
	}
	if r := call(http.MethodGet, "/api/tv/search?fast=1&q="+url.QueryEscape("雾港"), nil); r.status != 200 || !strings.Contains(r.body, `"fast":true`) || !strings.Contains(r.body, "雾港") {
		t.Fatalf("快速搜索: %s", r.body)
	}
	// 发现页：按类型、类别筛选，返回可选的类别；筛不到时是空列表
	if r := call(http.MethodGet, "/api/tv/discover?type=tv&genre="+url.QueryEscape("悬疑")+"&sort=rating", nil); r.status != http.StatusOK ||
		!strings.Contains(r.body, "雾港") || !strings.Contains(r.body, `"genres":[`) || !strings.Contains(r.body, `"more":false`) {
		t.Fatalf("发现: %d %.400s", r.status, r.body)
	}
	if r := call(http.MethodGet, "/api/tv/discover?type=movie", nil); r.status != http.StatusOK || strings.Contains(r.body, "雾港") {
		t.Fatalf("发现页按类型筛选: %d %.300s", r.status, r.body)
	}
	if r := call(http.MethodGet, "/api/tv/discover?type=tv&country="+url.QueryEscape("中国大陆")+"&decade=2020", nil); r.status != http.StatusOK ||
		!strings.Contains(r.body, "雾港") || !strings.Contains(r.body, `"countries":[`) || !strings.Contains(r.body, `"periods":[`) {
		t.Fatalf("电视发现页地区和年代筛选: %d %.500s", r.status, r.body)
	}
	if r := call(http.MethodGet, "/api/tv/discover?type=tv&country="+url.QueryEscape("中国大陆")+"&decade=2010", nil); r.status != http.StatusOK || strings.Contains(r.body, "雾港") {
		t.Fatalf("电视发现页年代不符: %d %.300s", r.status, r.body)
	}
	if r := call(http.MethodGet, "/api/tv/discover?type=nope", nil); r.status != http.StatusBadRequest {
		t.Fatalf("类型不对应该 400: %d", r.status)
	}
	if r := call(http.MethodGet, "/api/tv/library?kind=wish", nil); r.status != http.StatusOK || !strings.Contains(r.body, `"items":[`) {
		t.Fatalf("想看列表: %d %.300s", r.status, r.body)
	}
	if r := call(http.MethodGet, "/api/tv/library?kind=history", nil); r.status != http.StatusOK || !strings.Contains(r.body, "雾港") {
		t.Fatalf("观看历史: %d %.300s", r.status, r.body)
	}
	if r := call(http.MethodGet, "/api/tv/library?kind=favlists", nil); r.status != http.StatusOK || !strings.Contains(r.body, `"lists":[`) {
		t.Fatalf("收藏片单(空): %d %.300s", r.status, r.body)
	}
	if r := call(http.MethodGet, "/api/tv/library?kind=lists", nil); r.status != http.StatusOK || !strings.Contains(r.body, `"lists":[`) {
		t.Fatalf("片单广场: %d %.300s", r.status, r.body)
	}
	if r := call(http.MethodGet, "/api/tv/library?kind=bad", nil); r.status != http.StatusBadRequest {
		t.Fatalf("非法 library kind 应该 400: %d", r.status)
	}
	if r := call(http.MethodDelete, fmt.Sprintf("/api/tv/positions/%d", id), nil); r.status != http.StatusNoContent {
		t.Fatalf("删除进度: %d %s", r.status, r.body)
	}
	// 同一部剧的另一季：详情里列出各季
	second := s.seedMedia("35000002", "雾港 第二季", "tv", media.Patch{"season": 2, "series_key": "雾港"})
	if _, err := s.app.Pool.Exec(context.Background(), `UPDATE media SET series_key = '雾港' WHERE id = $1`, id); err != nil {
		t.Fatal(err)
	}
	r = call(http.MethodGet, fmt.Sprintf("/api/tv/media/%d", id), nil)
	if !strings.Contains(r.body, fmt.Sprintf(`"id":%d,"season":2`, second)) {
		t.Errorf("详情应该列出第二季: %.800s", r.body)
	}
	// 补全豆瓣资料、广告投票：电视凭证能用插件那一套接口
	if r := call(http.MethodGet, "/api/tv/ext/tasks?limit=3", nil); r.status != http.StatusOK || !strings.Contains(r.body, `"tasks"`) {
		t.Errorf("领任务: %d %s", r.status, r.body)
	}
	vote := []byte(`{"fingerprint":"` + strings.Repeat("ab", 32) + `","vote":"confirm"}`)
	if r := call(http.MethodPost, "/api/tv/ad-fingerprints/vote", vote); r.status != http.StatusNoContent {
		t.Errorf("广告投票: %d %s", r.status, r.body)
	}
	if r := s.get("/settings"); !strings.Contains(r.body, "客厅的盒子") {
		t.Error("设置页应该列出登录着的电视")
	}
	// 放在设置页断言之后，避免 s.register("bob") 覆盖 s.client 里 alice 的网页登录会话。
	s.register("bob")
	var aliceID, bobID int64
	if err := s.app.Pool.QueryRow(context.Background(), `SELECT id FROM users WHERE username = 'alice'`).Scan(&aliceID); err != nil {
		t.Fatal(err)
	}
	if err := s.app.Pool.QueryRow(context.Background(), `SELECT id FROM users WHERE username = 'bob'`).Scan(&bobID); err != nil {
		t.Fatal(err)
	}
	var favListID int64
	if err := s.app.Pool.QueryRow(context.Background(), `
INSERT INTO collections (owner_user_id, slug, title, description, status, published_at)
VALUES ($1, 'bob-picks', '鲍勃片单', '精选悬疑作品', 'published', now()) RETURNING id`, bobID).Scan(&favListID); err != nil {
		t.Fatal(err)
	}
	if _, err := s.app.Pool.Exec(context.Background(), `INSERT INTO collection_items (collection_id, media_id, position) VALUES ($1, $2, 1)`, favListID, id); err != nil {
		t.Fatal(err)
	}
	if err := s.app.Collections.SetFavorite(context.Background(), favListID, aliceID, true); err != nil {
		t.Fatal(err)
	}
	if r := call(http.MethodGet, "/api/tv/library?kind=favlists", nil); r.status != http.StatusOK ||
		!strings.Contains(r.body, `"slug":"bob-picks"`) || !strings.Contains(r.body, `"author":"bob"`) ||
		!strings.Contains(r.body, `"count":1`) || !strings.Contains(r.body, `"covers":[`) {
		t.Fatalf("收藏片单(有数据): %d %.500s", r.status, r.body)
	}
	var secondListID int64
	if err := s.app.Pool.QueryRow(context.Background(), `
INSERT INTO collections (owner_user_id, slug, title, status, published_at)
VALUES ($1, 'bob-next', '第二个片单', 'published', now()) RETURNING id`, bobID).Scan(&secondListID); err != nil {
		t.Fatal(err)
	}
	if err := s.app.Collections.SetFavorite(context.Background(), secondListID, aliceID, true); err != nil {
		t.Fatal(err)
	}
	for _, kind := range []string{"favlists", "lists"} {
		first := call(http.MethodGet, "/api/tv/library?kind="+kind+"&limit=1", nil)
		second := call(http.MethodGet, "/api/tv/library?kind="+kind+"&limit=1&offset=1", nil)
		if first.status != http.StatusOK || !strings.Contains(first.body, `"more":true`) || !strings.Contains(first.body, `"slug":"bob-next"`) ||
			second.status != http.StatusOK || !strings.Contains(second.body, `"more":false`) || !strings.Contains(second.body, `"slug":"bob-picks"`) {
			t.Fatalf("片单分页 %s: %d %s / %d %s", kind, first.status, first.body, second.status, second.body)
		}
	}
	if err := s.app.Collections.RecordView(context.Background(), "bob-picks", aliceID, time.Now().UTC(), []byte("tv-viewer")); err != nil {
		t.Fatal(err)
	}
	// 与网页端使用相同的近七天热度排序，并在每张片单卡中返回简介。
	firstHot := call(http.MethodGet, "/api/tv/library?kind=lists&sort=hot&limit=1", nil)
	secondHot := call(http.MethodGet, "/api/tv/library?kind=lists&sort=hot&limit=1&offset=1", nil)
	if firstHot.status != http.StatusOK || !strings.Contains(firstHot.body, `"slug":"bob-picks"`) ||
		!strings.Contains(firstHot.body, `"description":"精选悬疑作品"`) || !strings.Contains(firstHot.body, `"sort":"hot"`) ||
		!strings.Contains(firstHot.body, `"more":true`) || secondHot.status != http.StatusOK ||
		!strings.Contains(secondHot.body, `"slug":"bob-next"`) || !strings.Contains(secondHot.body, `"more":false`) {
		t.Fatalf("电视片单热门分页: %d %s / %d %s", firstHot.status, firstHot.body, secondHot.status, secondHot.body)
	}
	if _, err := s.app.Pool.Exec(context.Background(), `INSERT INTO user_movies (user_id, media_id, status) VALUES ($1, $2, 'wish'), ($1, $3, 'wish')`, aliceID, id, second); err != nil {
		t.Fatal(err)
	}
	progressAt := time.Now().UnixMilli()
	progress := []byte(fmt.Sprintf(`{"items":[{"media_id":%d,"season":1,"episode":1,"position":60,"duration":1200,"at":%d},{"media_id":%d,"season":2,"episode":1,"position":90,"duration":1200,"at":%d}]}`, id, progressAt-1000, second, progressAt))
	if r := call(http.MethodPost, "/api/tv/positions", progress); r.status != http.StatusOK {
		t.Fatalf("准备历史分页: %d %s", r.status, r.body)
	}
	for _, kind := range []string{"wish", "history"} {
		for i, want := range []int64{second, id} {
			r := call(http.MethodGet, fmt.Sprintf("/api/tv/library?kind=%s&limit=1&offset=%d", kind, i), nil)
			var page struct {
				Items, Continue []struct{ ID int64 }
				More            bool
			}
			if r.status != http.StatusOK || json.Unmarshal([]byte(r.body), &page) != nil {
				t.Fatalf("个人库分页 %s: %d %s", kind, r.status, r.body)
			}
			items := page.Items
			if kind == "history" {
				items = page.Continue
			}
			if len(items) != 1 || items[0].ID != want || page.More != (i == 0) {
				t.Fatalf("个人库分页结果 %s: %s", kind, r.body)
			}
		}
	}
	for _, offset := range []string{"3001", "-1", "9223372036854775808", "bad"} {
		if r := call(http.MethodGet, "/api/tv/library?kind=wish&offset="+offset, nil); r.status != http.StatusBadRequest {
			t.Fatalf("非法个人库 offset=%s: %d %s", offset, r.status, r.body)
		}
	}
	if r := call(http.MethodGet, "/api/tv/library?kind=wish&offset=3000", nil); r.status != http.StatusOK || !strings.Contains(r.body, `"more":false`) {
		t.Fatalf("个人库最大 offset: %d %s", r.status, r.body)
	}
	if _, err := s.app.Pool.Exec(context.Background(), `
WITH added AS (
  INSERT INTO media (title, year) SELECT '分页测试作品 ' || n, 2025 FROM generate_series(1, 3020) n RETURNING id
)
INSERT INTO user_movies (user_id, media_id, status) SELECT $1, id, 'wish' FROM added`, aliceID); err != nil {
		t.Fatal(err)
	}
	var boundary, last struct {
		Items []struct{ ID int64 }
		More  bool
	}
	for i, offset := range []int{2990, 3000} {
		r := call(http.MethodGet, fmt.Sprintf("/api/tv/library?kind=wish&limit=30&offset=%d", offset), nil)
		page := &boundary
		if i == 1 {
			page = &last
		}
		if r.status != http.StatusOK || json.Unmarshal([]byte(r.body), page) != nil {
			t.Fatalf("个人库边界分页: %d %.500s", r.status, r.body)
		}
	}
	if len(boundary.Items) != 10 || !boundary.More || len(last.Items) != 22 || last.More || boundary.Items[9].ID == last.Items[0].ID {
		t.Fatalf("边界页应正好推进到 offset=3000: %d/%t, %d/%t", len(boundary.Items), boundary.More, len(last.Items), last.More)
	}
	if r := call(http.MethodPost, "/api/tv/logout", nil); r.status != http.StatusOK {
		t.Fatalf("退出: %d", r.status)
	}
	if r := call(http.MethodGet, "/api/tv/me", nil); r.status != http.StatusUnauthorized {
		t.Fatalf("退出后凭证应该失效: %d", r.status)
	}
}

func TestTVVersion(t *testing.T) {
	file := filepath.Join(t.TempDir(), "tv-version.json")
	s := newSiteWith(t, nil, func(cfg *config.Config) { cfg.TVVersionFile = file })
	if r := s.get("/api/tv/version"); r.status != http.StatusOK || strings.TrimSpace(r.body) != "{}" {
		t.Fatalf("没有版本文件时应该返回空对象: %d %s", r.status, r.body)
	}
	// 介绍页不用登录；没有安装包时显示「即将推出」
	if r := s.get("/tv/app"); r.status != http.StatusOK || !strings.Contains(r.body, "即将推出") || !strings.Contains(r.body, "用 U 盘安装") {
		t.Fatalf("电视版介绍页: %d %.300s", r.status, r.body)
	}
	body := `{"version_code":12,"version_name":"0.2.0","apk_url":"https://example.com/tv.apk","sha256":"` + strings.Repeat("A", 64) + `","min_version_code":3,"notes":"修了一些问题"}`
	if err := os.WriteFile(file, []byte(body), 0o644); err != nil {
		t.Fatal(err)
	}
	r := s.get("/api/tv/version")
	if r.status != http.StatusOK || !strings.Contains(r.body, `"version_code":12`) || !strings.Contains(r.body, strings.Repeat("a", 64)) || !strings.Contains(r.body, `"min_version_code":3`) {
		t.Fatalf("版本说明: %d %s", r.status, r.body)
	}
	page := s.get("/tv/app")
	mustContain(t, page, `href="https://example.com/tv.apk"`, "0.2.0", "电视版更新记录", "v0.4.2", "搜索结果显示片名", "卡顿时才提醒换线", "v0.4.1", "v0.4.0", "修了一些问题")
	mustContain(t, page, "v0.5.0", "发现页新增地区和年代筛选", "我的个人片库", "继续观看直接续播", "画面比例和优先软解", "弱网下保留首页和进度")
	mustContain(t, page, "v0.5.1", "独立片单广场", "片单卡片改版", "返回时恢复焦点", "弱网下继续浏览片单", "低内存盒子的图片优化")
	if strings.Contains(page.body, "即将推出") {
		t.Fatalf("已有安装包时不应显示即将推出: %.300s", page.body)
	}
}
