package app_test

import (
	"net/http"
	"net/url"
	"strings"
	"testing"
)

func TestSecurityAudit(t *testing.T) {
	s := newSite(t)
	s.register("evan")
	ctx := t.Context()
	pool := s.app.Pool
	check := func(query string, want int) {
		t.Helper()
		var count int
		if err := pool.QueryRow(ctx, "SELECT count(*) FROM security_audit WHERE "+query).Scan(&count); err != nil {
			t.Fatal(err)
		}
		if count != want {
			t.Fatalf("%s: got %d, want %d", query, count, want)
		}
	}
	check("event='registration.verify' AND target_user_id=1 AND issued_session_ref<>''", 1)
	s.form("/auth/logout", url.Values{})
	s.form("/auth/login", url.Values{"email": {"evan@example.com"}, "password": {"wrong-secret"}})
	check("event='password.login' AND target_user_id=1 AND actor_id IS NULL AND result='denied' AND status=401", 1)
	s.form("/auth/login", url.Values{"email": {"evan@example.com"}, "password": {"password-123"}})
	s.form("/api/feedback", url.Values{"kind": {"bug"}, "content": {"sensitive-text"}})
	s.form("/admin/feedback/1", url.Values{"reply": {"private-reply"}})
	s.form("/admin/feedback/1", url.Values{"action": {"close"}})
	check(`object_id=1 AND actor_id=1 AND actor_role='admin' AND result='success'
		AND event IN ('feedback.create','admin.feedback.reply','admin.feedback.close')
		AND session_ref=(SELECT issued_session_ref FROM security_audit WHERE event='password.login' AND result='success')`, 3)
	check("event='admin.feedback.close' AND target_user_id=1", 1)
	s.form("/admin/users/1/role", url.Values{"role": {"user"}})
	check("status=303 AND target_user_id=1 AND result='denied' AND reason='self_change'", 1)
	s.do(s.client, http.MethodPost, "/admin/users/3/role?token=hidden-value", nil, map[string]string{
		"CF-Ray": "test-ray", "User-Agent": "audit-client", "X-Forwarded-For": "203.0.113.8",
	})
	check(`status=403 AND actor_id=1 AND target_user_id=3 AND result='denied'
		AND client_ip=peer_ip AND cf_ray='test-ray' AND user_agent='audit-client'`, 1)
	s.form("/settings/password", url.Values{"current": {"wrong-secret"}, "password": {"new-secret"}})
	check("event='password.change' AND result='denied' AND reason='password_wrong'", 1)
	s.get("/admin/secret-probe?password=hidden-value")
	check("event='admin.unmatched' AND status=404", 1)
	s.get("/admin")
	check("event='admin.view' AND actor_id=1 AND route='/admin'", 1)
	s.get("/me")
	check("true", 13)
	if _, err := pool.Exec(ctx, "UPDATE users SET session_epoch=session_epoch+1 WHERE id=1"); err != nil {
		t.Fatal(err)
	}
	if r := s.get("/admin"); r.status != http.StatusFound {
		t.Fatalf("旧会话应被拒绝: %d", r.status)
	}
	check(`event='admin.view' AND actor_id IS NULL AND result='denied' AND reason='login_required'
		AND session_ref=(SELECT issued_session_ref FROM security_audit WHERE event='password.login' AND result='success')`, 1)
	var data string
	if err := pool.QueryRow(ctx, "SELECT json_agg(a)::text FROM security_audit a").Scan(&data); err != nil {
		t.Fatal(err)
	}
	for _, secret := range []string{"evan@example.com", "wrong-secret", "password-123", "sensitive-text",
		"private-reply", "hidden-value", "new-secret", "secret-probe", `"` + s.mailedCode("evan@example.com") + `"`} {
		if strings.Contains(data, secret) {
			t.Fatal("敏感字段进入了安全审计")
		}
	}
	u, _ := url.Parse(s.server.URL)
	for _, cookie := range s.client.Jar.Cookies(u) {
		if cookie.Value != "" && strings.Contains(data, cookie.Value) {
			t.Fatalf("不应记录 %s 凭证", cookie.Name)
		}
	}
}
