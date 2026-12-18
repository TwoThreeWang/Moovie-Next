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
	id := s.seedMedia("35000001", "雾港", "tv", media.Patch{"episode_count": 12})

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
	if r := call(http.MethodGet, "/api/tv/discover?type=nope", nil); r.status != http.StatusBadRequest {
		t.Fatalf("类型不对应该 400: %d", r.status)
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
	if strings.Contains(page.body, "即将推出") {
		t.Fatalf("已有安装包时不应显示即将推出: %.300s", page.body)
	}
}
