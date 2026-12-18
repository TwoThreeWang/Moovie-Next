package app_test

import (
	"context"
	"net/url"
	"strings"
	"testing"
)

func TestRegistrationCodeLimits(t *testing.T) {
	s := newSite(t)
	email := "signup@example.com"
	send := func() string {
		t.Helper()
		if r := s.form("/auth/register", url.Values{"email": {email}}); r.status != 200 {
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
	send := func() string {
		post("/auth/register", url.Values{"email": {email}}, 200)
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
	if r := s.form("/auth/register", url.Values{"email": {email}}); r.status != 200 {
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
