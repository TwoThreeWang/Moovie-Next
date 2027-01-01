package app_test

import (
	"fmt"
	"net/url"
	"regexp"
	"strings"
	"testing"
)

func TestInviteRegistration(t *testing.T) {
	s := newSite(t)
	s.register("admin")
	admin := s.client
	const path = "/admin/users/1/invitations"
	issue := func() string {
		s.client = admin
		r := s.form(path, url.Values{"action": {"issue"}})
		match := regexp.MustCompile(`readonly value="([A-Z2-7]+)"`).FindStringSubmatch(r.body)
		if len(match) != 2 || !strings.Contains(r.header.Get("Cache-Control"), "no-store") {
			t.Fatalf("手动发码失败: %d %.300s", r.status, r.body)
		}
		return match[1]
	}
	one, two := issue(), issue()
	s.client = s.browser()
	send := func(email, code string, want int) {
		t.Helper()
		if r := s.form("/auth/register", url.Values{"email": {email}, "invite": {code}}); r.status != want {
			t.Fatalf("发信: %d, want %d %.300s", r.status, want, r.body)
		}
	}
	const email = "guest@example.com"
	send(email, "", 400)
	send(email, "invalid", 400)
	send(email, one, 200)
	send("other@example.com", one, 400)
	for range 2 {
		if _, err := s.app.Pool.Exec(t.Context(), "UPDATE mail_log SET created_at=now()-interval '2 minutes'"); err != nil {
			t.Fatal(err)
		}
		send(email, one, 200)
	}
	send(email, one, 400)
	if s.mail.Count() != 4 {
		t.Fatal("发信次数超限")
	}
	verify := func(email string, want int) {
		t.Helper()
		r := s.form("/auth/register/verify", url.Values{"email": {email}, "code": {s.mailedCode(email)}, "password": {"password-123"}})
		if r.status != want {
			t.Fatalf("注册: %d, want %d", r.status, want)
		}
	}
	verify(email, 303)
	s.client = s.browser()
	send("other@example.com", one, 400)
	send("other@example.com", two, 200)
	guest := s.client
	s.client = admin
	mustContain(t, s.get("/admin/users/2/invitations"), "#1 admin", "#2 guest", "已绑定")
	if r := s.form("/admin/users/2/invitations", url.Values{"action": {"confirm"}}); r.status != 303 {
		t.Fatal(r.status)
	}
	mustContain(t, s.get(path), "发码已暂停", "已撤销")
	s.client = guest
	verify("other@example.com", 400)
	send("other@example.com", two, 400)
}

func TestInviteQuota(t *testing.T) {
	s := newSite(t)
	s.register("admin")
	const page = "/settings/invitations"
	mustContain(t, s.get(page), "还可发 0 个")
	if r := s.form(page, url.Values{}); !strings.Contains(r.body, "额度不足") {
		t.Fatal("未观看账号可以发码")
	}
	exec := func(query string) {
		t.Helper()
		if _, err := s.app.Pool.Exec(t.Context(), query); err != nil {
			t.Fatal(err)
		}
	}
	beat := func(seconds int) {
		t.Helper()
		if r := s.json("POST", "/api/invitations/watch", map[string]int{"seconds": seconds}); r.status != 204 {
			t.Fatal(r.status)
		}
	}
	beat(60)
	exec("UPDATE invitation_watch SET last_beat=now()-interval '60 seconds'")
	beat(60)
	beat(60)
	mustContain(t, s.get(page), "累计 60 秒")
	exec("UPDATE users SET created_at=now()-interval '31 days'")
	exec("DELETE FROM invitation_watch")
	for _, tier := range []struct{ days, seconds, remaining int }{{3, 3600, 1}, {5, 4320, 3}, {8, 5400, 5}} {
		_, err := s.app.Pool.Exec(t.Context(), `INSERT INTO invitation_watch(user_id,day,seconds,last_beat)
SELECT 1,(now() AT TIME ZONE 'Asia/Shanghai')::date-n,$2,now() FROM generate_series(0,$1::int-1) n
ON CONFLICT(user_id,day) DO UPDATE SET seconds=excluded.seconds`, tier.days, tier.seconds)
		if err != nil {
			t.Fatal(err)
		}
		mustContain(t, s.get(page), fmt.Sprintf("还可发 %d 个", tier.remaining))
	}
	for range 5 {
		mustContain(t, s.form(page, url.Values{}), "请复制邀请码")
	}
	mustContain(t, s.form(page, url.Values{}), "额度不足")
}

func TestInviteConcurrentBinding(t *testing.T) {
	s := newSite(t)
	code := s.invite()
	const path = "/auth/register"
	results := make(chan int, 2)
	for _, email := range []string{"a@example.com", "b@example.com"} {
		client := s.browser()
		values := url.Values{"_csrf": {s.csrf(client)}, "email": {email}, "invite": {code}}
		go func() {
			r := s.do(client, "POST", path, strings.NewReader(values.Encode()), map[string]string{"Content-Type": "application/x-www-form-urlencoded"})
			results <- r.status
		}()
	}
	first, second := <-results, <-results
	if min(first, second) != 200 || max(first, second) != 400 || s.mail.Count() != 1 {
		t.Fatalf("同一邀请码并发绑定: %d %d, 发信 %d 次", first, second, s.mail.Count())
	}
	if _, err := s.app.Pool.Exec(t.Context(), "UPDATE invitations SET expires_at=now()-interval '1 second'"); err != nil {
		t.Fatal(err)
	}
	for _, email := range []string{"a@example.com", "b@example.com"} {
		if _, ok := s.mail.Last(email); ok {
			r := s.form("/auth/register/verify", url.Values{"email": {email}, "code": {s.mailedCode(email)}, "password": {"password-123"}})
			if r.status != 400 {
				t.Fatal("过期码仍可注册")
			}
		}
	}
}

func TestInviteDeletedNode(t *testing.T) {
	s := newSite(t)
	s.register("admin")
	s.register("guest")
	s.register("child")
	_, err := s.app.Pool.Exec(t.Context(), "UPDATE invitations SET inviter_id=2 WHERE invitee_id=3")
	if err != nil {
		t.Fatal(err)
	}
	if err := s.app.Users.Delete(t.Context(), 2); err != nil {
		t.Fatal(err)
	}
	s.form("/auth/logout", url.Values{})
	s.form("/auth/login", url.Values{"email": {"admin@example.com"}, "password": {"password-123"}})
	r := s.get("/admin/users/2/invitations")
	mustContain(t, r, "#2 已注销", "#3 child")
	if strings.Contains(r.body, "手动发码") || strings.Contains(r.body, "恢复发码") {
		t.Fatal("注销账号仍有发码操作")
	}
	if r := s.get("/admin/users/999/invitations"); r.status != 404 {
		t.Fatalf("未知账号: %d", r.status)
	}
}

func TestInviteLegacyVerification(t *testing.T) {
	s := newSite(t)
	const email = "pending@example.com"
	if r := s.form("/auth/register", url.Values{"email": {email}, "invite": {s.invite()}}); r.status != 200 {
		t.Fatal(r.status)
	}
	if _, err := s.app.Pool.Exec(t.Context(), "UPDATE registration_codes SET invitation_id=NULL"); err != nil {
		t.Fatal(err)
	}
	r := s.form("/auth/register/verify", url.Values{"email": {email}, "code": {s.mailedCode(email)}, "password": {"password-123"}})
	if r.status != 400 {
		t.Fatal(r.status)
	}
	mustContain(t, r, "注册规则已更新", "重新获取验证码", "name=\"invite\"")
}

func TestInviteWatchWindow(t *testing.T) {
	s := newSite(t)
	s.register("admin")
	for _, seconds := range []int{0, 65, 75, 76} {
		if _, err := s.app.Pool.Exec(t.Context(), "UPDATE invitation_watch SET last_beat=now()-interval '74 seconds'"); err != nil {
			t.Fatal(err)
		}
		want := 204
		if seconds > 75 {
			want = 400
		}
		if r := s.json("POST", "/api/invitations/watch", map[string]int{"seconds": seconds}); r.status != want {
			t.Fatalf("%d 秒: %d", seconds, r.status)
		}
	}
	mustContain(t, s.get("/settings/invitations"), "累计 139 秒")
}
