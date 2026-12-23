package app_test

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/url"
	"strings"
	"testing"
)

func TestAccountDataMigration(t *testing.T) {
	s := newSite(t)
	s.register("evan")
	admin := s.client
	oldURL := "https://example.com/old.json"
	newURL := "https://example.com/new.json"
	s.client = s.browser()
	s.register("lin")
	lin := s.client
	if _, err := s.app.Pool.Exec(t.Context(), `UPDATE users SET subscription_url=NULL WHERE id=2`); err != nil {
		t.Fatal(err)
	}
	mustContain(t, s.get("/api/account-data"), `"migrated":false`, `"subscription":null`)
	mustContain(t, s.get("/settings"), `id="account-recovery-form"`, "修复播放源同步")
	// Existing TV can remain authenticated while the web migration is pending.
	start := s.json(http.MethodPost, "/api/tv/pair", map[string]any{"device": "电视"})
	if start.status != 200 {
		t.Fatal(start.status, start.body)
	}
	var pair map[string]any
	json.Unmarshal([]byte(start.body), &pair)
	if r := s.json(http.MethodPost, "/api/tv/pair/"+pair["code"].(string)+"/confirm", map[string]any{"sealed": ""}); r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	claim := s.do(s.browser(), http.MethodPost, "/api/tv/pair/claim", nil, map[string]string{"Authorization": "Bearer " + pair["poll"].(string)})
	var result map[string]any
	if claim.status != 200 {
		t.Fatal(claim.status, claim.body)
	}
	json.Unmarshal([]byte(claim.body), &result)
	tvHeader := map[string]string{"Authorization": "Bearer " + result["token"].(string)}
	tvMe := func() reply { return s.do(s.browser(), http.MethodGet, "/api/tv/me", nil, tvHeader) }
	mustContain(t, tvMe(), `"subscription_migrated":false`)
	salt := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{1}, 16))
	blob := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{2}, 64))
	if r := s.json(http.MethodPut, "/api/keyring", map[string]any{"salt": salt, "blob": blob, "iterations": 310000, "base": 0}); r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	oldRID := strings.Repeat("ab", 32)
	newRID := strings.Repeat("cd", 32)
	history := s.json(http.MethodPut, "/api/private-history/"+oldRID, map[string]any{"blob": blob, "base": 0})
	var historyResult map[string]any
	json.Unmarshal([]byte(history.body), &historyResult)
	if history.status != 200 {
		t.Fatal(history.status, history.body)
	}
	version := historyResult["version"]
	data := map[string]any{"title": "未收录电影", "at": 123456, "pos": 45, "source": "abc", "vodId": "123"}
	migrate := func(version any) reply {
		return s.json(http.MethodPost, "/api/account-data/migrate", map[string]any{"subscription": oldURL, "keyring_version": 1, "records": []map[string]any{{"legacy_rid": oldRID, "version": version, "rid": newRID, "data": data}}, "local": []any{}})
	}
	if r := migrate(0); r.status != 409 {
		t.Fatalf("不完整快照不能迁移: %d %s", r.status, r.body)
	}
	if r := migrate(version); r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	// Migrating restores the account's original subscription and TV can read it.
	mustContain(t, s.get("/api/account-data"), `"migrated":true`, oldURL)
	mustContain(t, tvMe(), `"subscription_migrated":true`, oldURL)
	if strings.Contains(s.get("/settings").body, `id="account-recovery-form"`) {
		t.Fatal("迁移完成后隐藏旧账号恢复入口")
	}
	mustContain(t, s.get("/api/account-data/history"), "未收录电影", `"vodId":"123"`)
	mustContain(t, s.get("/api/account-data/history/legacy-ids"), oldRID, newRID)
	// Both clients read and write the same account history, including tombstones.
	tvPath := "/api/tv/account-data/history"
	mustContain(t, s.do(s.browser(), http.MethodGet, tvPath, nil, tvHeader), "未收录电影")
	if r := s.do(s.browser(), http.MethodGet, tvPath, nil, nil); r.status != 401 {
		t.Fatal(r.status, r.body)
	}
	tvRID := strings.Repeat("ef", 32)
	tvHeader["Content-Type"] = "application/json"
	tvWrite := s.do(s.browser(), http.MethodPut, tvPath+"/"+tvRID, strings.NewReader(`{"data":{"title":"电视未收录电影","at":123457,"pos":90},"base":0}`), tvHeader)
	if tvWrite.status != 200 {
		t.Fatal(tvWrite.status, tvWrite.body)
	}
	mustContain(t, s.get("/api/account-data/history"), "电视未收录电影")
	var tvVersion map[string]any
	json.Unmarshal([]byte(tvWrite.body), &tvVersion)
	if r := s.json(http.MethodPut, "/api/account-data/history/"+tvRID, map[string]any{"data": nil, "base": tvVersion["version"]}); r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	mustContain(t, s.do(s.browser(), http.MethodGet, tvPath, nil, tvHeader), tvRID, `"data":null`)

	mustContain(t, s.get("/settings/export.json"), "未收录电影", "position_seconds", "vodId")
	mustContain(t, s.get("/api/private-history"), blob)
	if r := s.json(http.MethodPut, "/api/private-history/"+oldRID, map[string]any{"blob": blob, "base": version}); r.status != 409 {
		t.Fatal(r.status, r.body)
	}
	if r := s.json(http.MethodPut, "/api/account-data/subscription", map[string]string{"url": newURL}); r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	mustContain(t, tvMe(), `"subscription_migrated":true`, newURL)
	if r := s.json(http.MethodPut, "/api/account-data/subscription", map[string]string{"url": ""}); r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	if r := migrate(version); r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	mustContain(t, tvMe(), `"subscription_migrated":true`, `"subscription":""`)
	s.client = admin
	if r := s.get("/admin/subscriptions"); r.status != http.StatusNotFound {
		t.Fatal("订阅批量替换入口应已删除", r.status)
	}
	if strings.Contains(s.get("/api/account-data/history").body, "未收录电影") {
		t.Fatal("历史不能跨账号读取")
	}
	s.client = lin
	// New account-data mode is independent of the legacy keyring when changing a password.
	r := s.form("/settings/password", url.Values{"current": {"password-123"}, "password": {"new-password-123"}})
	if r.status != 303 || strings.Contains(r.header.Get("Location"), "error=") {
		t.Fatal(r.status, r.header.Get("Location"))
	}
	if r := tvMe(); r.status != 401 {
		t.Fatal("修改密码应使现有 TV 凭证失效", r.status)
	}
}

func TestAccountMigrationDeletionWinsDuplicateRecords(t *testing.T) {
	s := newSite(t)
	s.register("evan")
	if _, err := s.app.Pool.Exec(t.Context(), `UPDATE users SET subscription_url=NULL WHERE id=1`); err != nil {
		t.Fatal(err)
	}
	first := strings.Repeat("12", 32)
	second := strings.Repeat("34", 32)
	normal := strings.Repeat("56", 32)
	old := map[string]any{"title": "旧记录", "at": 100}
	newer := map[string]any{"title": "新记录", "at": 200}
	local := []map[string]any{
		{"rid": first, "data": old}, {"rid": first, "data": nil}, {"rid": first, "data": newer},
		{"rid": second, "data": nil}, {"rid": second, "data": old},
		{"rid": normal, "data": newer}, {"rid": normal, "data": old},
	}
	r := s.json(http.MethodPost, "/api/account-data/migrate", map[string]any{"subscription": "", "keyring_version": 0, "records": []any{}, "local": local})
	if r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	r = s.get("/api/account-data/history")
	var payload struct {
		Items []struct {
			RID  string          `json:"rid"`
			Data json.RawMessage `json:"data"`
		} `json:"items"`
	}
	if r.status != 200 || json.Unmarshal([]byte(r.body), &payload) != nil || len(payload.Items) != 3 {
		t.Fatal(r.status, r.body)
	}
	for _, item := range payload.Items {
		if item.RID == normal {
			if !strings.Contains(string(item.Data), "新记录") {
				t.Fatal(string(item.Data))
			}
		} else if string(item.Data) != "null" {
			t.Fatalf("删除被恢复: %s %s", item.RID, item.Data)
		}
	}
}
