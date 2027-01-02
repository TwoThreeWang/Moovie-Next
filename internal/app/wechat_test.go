package app_test

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"moovie/internal/auth"
	"moovie/internal/config"
)

func TestWechatAccountFlow(t *testing.T) {
	var mu sync.Mutex
	var nextOpenID = "new-wechat"
	var tickets = map[string]string{}
	var issued int
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		if r.Header.Get("Authorization") != "Bearer test-key" {
			w.WriteHeader(401)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/api/login/create":
			issued++
			ticket := fmt.Sprintf("%064d", issued)
			tickets[ticket] = nextOpenID
			json.NewEncoder(w).Encode(map[string]any{"code": "001234", "ticket": ticket, "qr_url": "https://example.com/qr.png", "expires_in": 120, "appid": "wx-fixed"})
		case "/api/login/check":
			var body struct{ Ticket string }
			json.NewDecoder(r.Body).Decode(&body)
			id, ok := tickets[body.Ticket]
			delete(tickets, body.Ticket)
			if !ok {
				json.NewEncoder(w).Encode(map[string]string{"status": "expired"})
				return
			}
			json.NewEncoder(w).Encode(map[string]string{"status": "success", "appid": "wx-fixed", "openid": id})
		default:
			w.WriteHeader(404)
		}
	}))
	defer upstream.Close()
	s := newSiteWith(t, nil, func(c *config.Config) { c.WechatURL = upstream.URL; c.WechatAPIKey = "test-key" })
	if r := s.get("/auth/login"); r.status != 200 || !strings.Contains(r.body, "微信登录") {
		t.Fatal(r.status, r.body)
	}
	if r := s.get("/auth/wechat"); r.status != 200 || !strings.Contains(r.body, "data-wechat") {
		t.Fatal(r.status, r.body)
	}
	begin := func(purpose, id string) {
		t.Helper()
		mu.Lock()
		nextOpenID = id
		mu.Unlock()
		r := s.json("POST", "/auth/wechat/create", map[string]string{"purpose": purpose, "redirect": "/me"})
		if r.status != 200 || !strings.Contains(r.body, "001234") || strings.Contains(r.body, "ticket") {
			t.Fatalf("create: %d %s", r.status, r.body)
		}
	}
	check := func() map[string]any {
		t.Helper()
		r := s.json("POST", "/auth/wechat/check", nil)
		if r.status != 200 {
			t.Fatalf("check: %d %s", r.status, r.body)
		}
		var result map[string]any
		json.Unmarshal([]byte(r.body), &result)
		if result["status"] != "verified" {
			t.Fatal(result)
		}
		return result
	}
	finish := func(body map[string]any, want int) map[string]any {
		t.Helper()
		r := s.json("POST", "/auth/wechat/finish", body)
		if r.status != want {
			t.Fatalf("finish: %d want %d %s", r.status, want, r.body)
		}
		var result map[string]any
		json.Unmarshal([]byte(r.body), &result)
		return result
	}
	logout := func() {
		t.Helper()
		if r := s.form("/auth/logout", url.Values{}); r.status != 303 {
			t.Fatal(r.status)
		}
	}
	// New user: no session on verification, explicit registration, unique NULL email.
	begin("login", "new-wechat")
	if d := check(); d["linked"] != false {
		t.Fatal(d)
	}
	if r := s.get("/settings"); r.status != 302 {
		t.Fatal("verification signed in before password", r.status)
	}
	userID := finish(map[string]any{"action": "register", "password": "password-123"}, 200)["user_id"]
	var flowEvents int
	err := s.app.Pool.QueryRow(t.Context(), `SELECT count(DISTINCT event) FROM security_audit
		WHERE flow_ref = $2 AND flow_ref=(SELECT flow_ref FROM security_audit
		    WHERE event='wechat.register' AND target_user_id=$1 AND issued_session_ref<>'')
		AND event IN ('wechat.create.login','wechat.verify','wechat.register') AND result='success'`,
		int64(userID.(float64)), auth.AuditRef(fmt.Sprintf("%064d", 1))).Scan(&flowEvents)
	if err != nil || flowEvents != 3 {
		t.Fatalf("微信申请、验证和完成登录应能关联: %d %v", flowEvents, err)
	}
	if r := s.get("/settings"); r.status != 200 || !strings.Contains(r.body, "已绑定") {
		t.Fatal(r.status, r.body)
	}
	if _, err := s.app.Pool.Exec(t.Context(), `UPDATE users SET subscription_url=NULL WHERE id=$1`, int64(userID.(float64))); err != nil {
		t.Fatal(err)
	}
	salt := base64.StdEncoding.EncodeToString(make([]byte, 16))
	blob := base64.StdEncoding.EncodeToString(make([]byte, 64))
	if r := s.json("PUT", "/api/keyring", map[string]any{"salt": salt, "blob": blob, "iterations": 310000, "base": 0}); r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	logout()
	begin("login", "new-wechat")
	if d := check(); d["trusted"] != true || d["salt"] != salt || d["keyring"] == nil {
		t.Fatal(d)
	}
	if r := s.get("/settings"); r.status != 302 {
		t.Fatal("免密恢复数据前不应签发登录会话", r.status)
	}
	finish(map[string]any{"action": "trusted", "salt": salt}, 400)
	// 另一个设备更新配置后，已恢复的旧版本不能用于完成免密登录。
	if _, err := s.app.Pool.Exec(t.Context(), `UPDATE keyrings SET version=version+1 WHERE user_id=$1`, int64(userID.(float64))); err != nil {
		t.Fatal(err)
	}
	finish(map[string]any{"action": "trusted", "salt": salt, "version": 1}, 400)
	if r := s.get("/settings"); r.status != 302 {
		t.Fatal("旧密文不能用于登录", r.status)
	}
	if d := check()["keyring"].(map[string]any); d["version"] != float64(2) {
		t.Fatal(d)
	}
	if got := finish(map[string]any{"action": "trusted", "salt": salt, "version": 2}, 200)["user_id"]; got != userID {
		t.Fatal(got, userID)
	}
	logout()
	s.client = s.browser()
	begin("login", "new-wechat")
	if d := check(); d["trusted"] != false || d["keyring"] != nil {
		t.Fatal(d)
	}
	finish(map[string]any{"action": "trusted", "salt": salt, "version": 2}, 400)
	finish(map[string]any{"action": "unlock", "password": "wrong"}, 400)
	finish(map[string]any{"action": "unlock", "password": "password-123"}, 200)
	logout()
	// Reset with current encrypted configuration rewrapped in the same transaction.
	begin("reset", "new-wechat")
	d := check()
	if d["keyring"] == nil {
		t.Fatal(d)
	}
	newSalt := base64.StdEncoding.EncodeToString([]byte("new-salt-1234567"))
	finish(map[string]any{"action": "reset", "password": "new-password-123", "keyring": map[string]any{"salt": newSalt, "blob": blob, "iterations": 310000, "base": d["keyring"].(map[string]any)["version"]}}, 200)
	if r := s.get("/api/keyring"); r.status != 200 || !strings.Contains(r.body, newSalt) {
		t.Fatal(r.status, r.body)
	}
	logout()
	begin("login", "new-wechat")
	check()
	finish(map[string]any{"action": "unlock", "password": "password-123"}, 400)
	finish(map[string]any{"action": "unlock", "password": "new-password-123"}, 200)
	logout()
	s.client = s.browser()
	// Existing email user keeps the same id when binding through the login page.
	s.register("existing")
	existingID, _ := s.app.Users.ByEmail(t.Context(), "existing@example.com")
	logout()
	begin("login", "existing-wechat")
	if d := check(); d["linked"] != false {
		t.Fatal(d)
	}
	if got := finish(map[string]any{"action": "bind", "email": "existing@example.com", "password": "password-123"}, 200)["user_id"]; got != float64(existingID.ID) {
		t.Fatal(got, existingID.ID)
	}
	if r := s.form("/settings/wechat/unbind", url.Values{"password": {"password-123"}}); r.status != 303 {
		t.Fatal(r.status, r.body)
	}
	begin("bind", "existing-wechat")
	check()
	finish(map[string]any{"action": "bind", "password": "password-123"}, 200)
	if r := s.get("/settings?saved=wechat"); r.status != 200 || !strings.Contains(r.body, "微信绑定成功") || !strings.Contains(r.body, "wechat-success") {
		t.Fatal(r.status)
	}
	logout()
	s.client = s.browser()
	begin("login", "second-wechat")
	check()
	finish(map[string]any{"action": "register", "password": "password-123"}, 200)
	var count int
	if err := s.app.Pool.QueryRow(t.Context(), `SELECT count(*) FROM users WHERE email IS NULL`).Scan(&count); err != nil || count != 2 {
		t.Fatal(count, err)
	}
	// 新浏览器无法解密时，允许只重置密码并保留密文，且不能立即获得正式登录会话。
	s = newSiteWith(t, nil, func(c *config.Config) {
		c.WechatURL = upstream.URL
		c.WechatAPIKey = "test-key"
	})
	begin("reset", "new-wechat")
	check()
	if d := finish(map[string]any{"action": "reset", "password": "recovery-password"}, 200); d["recovery_required"] != true {
		t.Fatal(d)
	}
	if r := s.get("/settings"); r.status != 302 {
		t.Fatal("应先恢复加密数据", r.status)
	}
	begin("login", "new-wechat")
	check()
	finish(map[string]any{"action": "unlock", "password": "recovery-password"}, 200)
	if r := s.get("/api/keyring"); r.status != 200 || !strings.Contains(r.body, newSalt) {
		t.Fatal("原密文未保留", r.status, r.body)
	}
	logout()
	begin("reset", "new-wechat")
	check()
	finish(map[string]any{"action": "reset", "password": "another-password", "discard": true}, 200)
	if r := s.get("/api/keyring"); r.status != 404 {
		t.Fatal("用户明确确认后应允许重新初始化密钥", r.status, r.body)
	}
	// 绑定别人已使用的微信时应立即拒绝，封禁状态也不能泄露。
	if _, err := s.app.Pool.Exec(t.Context(), `INSERT INTO keyrings (user_id,salt,iterations,blob) VALUES ($1,$2,310000,$3)`,
		existingID.ID, make([]byte, 16), make([]byte, 64)); err != nil {
		t.Fatal(err)
	}
	begin("bind", "existing-wechat")
	conflict := s.json("POST", "/auth/wechat/check", nil)
	if conflict.status != 409 || !strings.Contains(conflict.body, "此微信已绑定其他账号") {
		t.Fatal(conflict.status, conflict.body)
	}
	var conflictBody map[string]any
	if err := json.Unmarshal([]byte(conflict.body), &conflictBody); err != nil || len(conflictBody) != 1 {
		t.Fatal("绑定冲突响应泄露账号资料", conflict.body)
	}
	finish(map[string]any{"action": "bind", "password": "another-password"}, 410)
	until := time.Now().Add(time.Hour)
	if err := s.app.Users.SetRestriction(t.Context(), existingID.ID, "ban", &until, "private-restriction-reason"); err != nil {
		t.Fatal(err)
	}
	begin("bind", "existing-wechat")
	banned := s.json("POST", "/auth/wechat/check", nil)
	if banned.status != conflict.status || banned.body != conflict.body {
		t.Fatal("绑定冲突不能泄露封禁状态或其他账号信息", banned.status, banned.body)
	}
	begin("bind", "race-wechat")
	if d := check(); len(d) != 2 {
		t.Fatal("绑定模式不应返回任何账号信息", d)
	}
	if _, err := s.app.Pool.Exec(t.Context(), `UPDATE users SET openid='race-wechat' WHERE id=$1`, existingID.ID); err != nil {
		t.Fatal(err)
	}
	if d := finish(map[string]any{"action": "bind", "password": "another-password"}, 409); len(d) != 1 || d["error"] != "此微信已绑定其他账号，请使用其他微信" {
		t.Fatal(d)
	}
	if r := s.json("POST", "/auth/wechat/create", map[string]string{"purpose": "login"}); r.status != 429 {
		t.Fatalf("同一浏览器第七次申请应限流：%d", r.status)
	}
}

func TestTVWechatLoginExistingOnly(t *testing.T) {
	var mu sync.Mutex
	openID := "unbound"
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		if r.Header.Get("Authorization") != "Bearer test-key" {
			w.WriteHeader(401)
			return
		}
		if r.URL.Path == "/api/login/create" {
			json.NewEncoder(w).Encode(map[string]any{"code": "001234", "ticket": strings.Repeat("a", 64), "qr_url": "https://example.com/qr.png", "expires_in": 120, "appid": "wx-fixed"})
			return
		}
		json.NewEncoder(w).Encode(map[string]any{"status": "success", "appid": "wx-fixed", "openid": openID})
	}))
	defer upstream.Close()
	s := newSiteWith(t, nil, func(c *config.Config) { c.WechatURL = upstream.URL; c.WechatAPIKey = "test-key" })
	s.register("evan")
	if _, err := s.app.Pool.Exec(t.Context(), `UPDATE users SET openid='bound', subscription_url=NULL WHERE id=1`); err != nil {
		t.Fatal(err)
	}
	start := func() string {
		r := s.json("POST", "/api/tv/wechat/start", map[string]string{"device": "电视"})
		if r.status != 200 {
			t.Fatal(r.status, r.body)
		}
		var result map[string]any
		json.Unmarshal([]byte(r.body), &result)
		if strings.Contains(r.body, "ticket") {
			t.Fatal("上游凭证不能暴露")
		}
		return result["poll"].(string)
	}
	claim := func(secret string) reply {
		return s.do(s.browser(), "POST", "/api/tv/wechat/claim", nil, map[string]string{"Authorization": "Bearer " + secret})
	}
	if r := claim(start()); r.status != 403 {
		t.Fatalf("未绑定的微信不能注册电视账号: %d %s", r.status, r.body)
	}
	var count int
	if err := s.app.Pool.QueryRow(t.Context(), `SELECT count(*) FROM users`).Scan(&count); err != nil || count != 1 {
		t.Fatal(count, err)
	}
	mu.Lock()
	openID = "bound"
	mu.Unlock()
	secret := start()
	if r := claim("wrong"); r.status != 410 {
		t.Fatal(r.status)
	}
	r := claim(secret)
	if r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	var result map[string]any
	json.Unmarshal([]byte(r.body), &result)
	token := result["token"].(string)
	tvMe := func() reply {
		return s.do(s.browser(), "GET", "/api/tv/me", nil, map[string]string{"Authorization": "Bearer " + token})
	}
	mustContain(t, tvMe(), `"subscription_migrated":false`, `"subscription":null`)
	// The web account finishes migration after its TV is already signed in.
	if r := s.json("POST", "/api/account-data/migrate", map[string]any{"subscription": "https://example.com/sub.json", "keyring_version": 0, "records": []any{}, "local": []any{}}); r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	mustContain(t, tvMe(), `"subscription_migrated":true`, "https://example.com/sub.json")
	if r := claim(secret); r.status != 410 {
		t.Fatalf("登录授权不能重复领取: %d", r.status)
	}
	// A migrated Web user no longer needs a password or a trusted browser.
	s.client = s.browser()
	if r := s.json("POST", "/auth/wechat/create", map[string]string{"purpose": "login"}); r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	mustContain(t, s.json("POST", "/auth/wechat/check", nil), `"migrated":true`)
	if r := s.json("POST", "/auth/wechat/finish", map[string]string{"action": "login"}); r.status != 200 {
		t.Fatal(r.status, r.body)
	}
	mustContain(t, s.get("/api/account-data"), "https://example.com/sub.json")
}
