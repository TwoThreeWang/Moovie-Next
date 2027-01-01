package app_test

import (
	"context"
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"testing"
	"time"
)

func TestRegistrationCodeLimits(t *testing.T) {
	s := newSite(t)
	email := "signup@example.com"
	invite := s.invite()
	send := func() string {
		t.Helper()
		if r := s.form("/auth/register", url.Values{"invite": {invite}, "email": {email}}); r.status != 200 {
			t.Fatalf("send: %d", r.status)
		}
		return s.mailedCode(email)
	}
	verify := func(code, password string, want int) {
		t.Helper()
		r := s.form("/auth/register/verify", url.Values{"email": {email}, "code": {code}, "password": {password}, "redirect": {"//outside.test"}})
		if r.status != want || want == 303 && r.header.Get("Location") != "/" {
			t.Fatalf("verify: %d, want %d", r.status, want)
		}
	}
	exec := func(sql string) {
		t.Helper()
		if _, err := s.app.Pool.Exec(context.Background(), sql); err != nil {
			t.Fatal(err)
		}
	}
	const advance = `UPDATE mail_log SET created_at=created_at-interval '2 minutes'`
	const password = "password-123"
	first := send()
	if send() != first || s.mail.Count() != 1 {
		t.Fatal("cooldown did not prevent duplicate mail")
	}
	wrong := "000000"
	if first == wrong {
		wrong = "111111"
	}
	for range 5 {
		verify(wrong, password, 400)
	}
	verify(first, password, 400)
	exec(advance)
	second := send()
	exec("UPDATE registration_codes SET expires_at=now()-interval '1 second'")
	verify(second, password, 400)
	exec(advance)
	last := send()
	verify(last, "short", 400)
	verify(last, password, 303)
	verify(last, password, 400)
}

func TestRegistrationResendAndJSON(t *testing.T) {
	s := newSite(t)
	email := "a@example.com"
	post := func(path string, data url.Values, want int) reply {
		t.Helper()
		data.Set("_csrf", s.csrf(s.client))
		r := s.do(s.client, "POST", path, strings.NewReader(data.Encode()), map[string]string{"Accept": "application/json", "Content-Type": "application/x-www-form-urlencoded"})
		if r.status != want {
			t.Fatalf("%s: %d %.150s", path, r.status, r.body)
		}
		return r
	}
	invite := s.invite()
	send := func() string {
		post("/auth/register", url.Values{"invite": {invite}, "email": {email}}, 200)
		return s.mailedCode(email)
	}
	first := send()
	if _, err := s.app.Pool.Exec(context.Background(), `UPDATE mail_log SET created_at=created_at-interval '2 minutes'`); err != nil {
		t.Fatal(err)
	}
	second := send()
	const path = "/auth/register/verify"
	data := url.Values{"email": {"other@example.com"}, "password": {"password-123"}, "code": {second}, "redirect": {"/me"}}
	post(path, data, 400)
	data.Set("email", email)
	if first != second {
		data.Set("code", first)
		post(path, data, 400)
	}
	data.Set("code", second)
	r := post(path, data, 200)
	mustContain(t, r, `"redirect":"/me"`, `"user_id":1`)
	if s.get("/me").status != 200 || s.mail.Count() != 2 {
		t.Fatal("expected signed-in session and only two code emails")
	}
}

func TestRegistrationConcurrentVerify(t *testing.T) {
	s := newSite(t)
	email := "signup@example.com"
	if r := s.form("/auth/register", url.Values{"invite": {s.invite()}, "email": {email}}); r.status != 200 {
		t.Fatal(r.status)
	}
	data := url.Values{"email": {email}, "code": {s.mailedCode(email)}, "password": {"password-123"}, "_csrf": {s.csrf(s.client)}}
	results := make(chan int, 2)
	for range 2 {
		go func() {
			r, err := s.client.PostForm(s.server.URL+"/auth/register/verify", data)
			if err != nil {
				t.Error(err)
				results <- 0
				return
			}
			r.Body.Close()
			results <- r.StatusCode
		}()
	}
	a, b := <-results, <-results
	if min(a, b) != 303 || max(a, b) != 400 {
		t.Fatalf("expected one successful submission and one expired code, got %d and %d", a, b)
	}
}

func TestMailIPRisk(t *testing.T) {
	s := newSite(t)
	ctx := context.Background()
	s.register("first")
	first := s.client
	s.client = s.browser()
	s.register("second")
	second := s.client
	s.client = s.browser()
	register := func(email string) {
		invite := s.invite()
		t.Helper()
		if r := s.form("/auth/register", url.Values{"invite": {invite}, "email": {email}}); r.status != http.StatusOK || !strings.Contains(r.body, "完成注册") {
			t.Fatalf("注册响应: %d", r.status)
		}
	}
	const email = "pending@example.com"
	register(email)
	code := s.mailedCode(email)
	for i := 0; i < 7; i++ {
		register(fmt.Sprintf("test%d@example.com", i))
	}
	register(email)
	register("blocked@example.com")
	if s.mail.Count() != 10 {
		t.Fatalf("实际发信数: %d", s.mail.Count())
	}
	var codes int
	if err := s.app.Pool.QueryRow(ctx, "SELECT count(*) FROM registration_codes").Scan(&codes); err != nil || codes != 8 {
		t.Fatalf("注册验证码数: %d, %v", codes, err)
	}
	if r := s.form("/auth/register/verify", url.Values{"email": {email}, "code": {code}, "password": {"password-123"}}); r.status != http.StatusSeeOther {
		t.Fatal("被拦截的重发覆盖了原验证码")
	}
	change := func(client *http.Client) {
		t.Helper()
		s.client = client
		if r := s.form("/settings/email", url.Values{"email": {"target@example.com"}}); !strings.Contains(r.header.Get("Location"), "notice=email_sent") {
			t.Fatalf("换绑响应: %d %s", r.status, r.header.Get("Location"))
		}
	}
	change(first)
	for range 4 {
		change(second)
	}
	if r := s.get("/me"); r.status != http.StatusOK {
		t.Fatal("不同账号的拦截次数被合并")
	}
	change(second)
	user, err := s.app.Users.ByEmail(ctx, "second@example.com")
	if err != nil || !user.Banned() || time.Until(*user.RestrictedUntil) < 7*24*time.Hour-time.Minute || s.get("/me").status != http.StatusFound {
		t.Fatal("未封禁七天或会话仍有效")
	}
	s.client = first
	if s.get("/me").status != http.StatusOK || s.mail.Count() != 10 {
		t.Fatal("误封其他账号或高危 IP 仍在发信")
	}
	if _, err := s.app.Pool.Exec(ctx, "UPDATE mail_ip_limits SET blocked_until=now()-interval '1 second'"); err != nil {
		t.Fatal(err)
	}
	change(first)
	if s.mail.Count() != 10 {
		t.Fatal("封号计数窗口到期错误恢复了发信额度")
	}
	for range 4 {
		change(first)
	}
	if s.get("/me").status != http.StatusOK {
		t.Fatal("新窗口沿用了旧的封号计数")
	}
	if _, err := s.app.Pool.Exec(ctx, "UPDATE mail_log SET created_at=now()-interval '24 hours'"); err != nil {
		t.Fatal(err)
	}
	change(first)
	if s.mail.Count() != 11 {
		t.Fatal("满 24 小时没有恢复发信")
	}
}
