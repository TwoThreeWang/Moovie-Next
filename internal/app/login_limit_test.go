package app_test

import (
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"testing"

	"moovie/internal/config"
	"moovie/internal/pow"
)

func TestLoginLimits(t *testing.T) {
	issuer := pow.New(6, 0)
	s := newSiteWith(t, issuer, func(c *config.Config) {
		c.TrustedProxies = []string{"127.0.0.1"}
	})
	post := func(ip, email, token string, bits, want int) {
		t.Helper()
		nonce := 0
		for !pow.Solved(pow.Challenge(token), strconv.Itoa(nonce), bits) {
			nonce++
		}
		data := url.Values{"_csrf": {s.csrf(s.client)}, "email": {email}, "password": {"bad-password"},
			"pow_token": {token}, "pow_nonce": {strconv.Itoa(nonce)}}
		r := s.do(s.client, http.MethodPost, "/auth/login", strings.NewReader(data.Encode()), map[string]string{
			"Content-Type": "application/x-www-form-urlencoded", "X-Forwarded-For": ip, "Accept": "application/json",
		})
		if r.status != want {
			t.Fatalf("登录状态 %d，预期 %d", r.status, want)
		}
		if want == 429 && r.header.Get("Retry-After") == "" {
			t.Fatal("缺少重试时间")
		}
	}
	const email = "user@example.com"
	post("192.0.2.1", email, issuer.Issue("login"), 6, 401)
	post("192.0.2.2", email, issuer.Issue("login"), 6, 401)
	post("192.0.2.3", email, issuer.Issue("login"), 6, 400)
	post("192.0.2.4", email, issuer.IssueWithExtra("login", 2), 8, 401)
	post("192.0.2.5", "USER+alias@example.com", issuer.IssueWithExtra("login", 2), 8, 429)
	for _, address := range []string{"one@example.com", "two@example.com"} {
		post("192.0.2.1", address, issuer.Issue("login"), 6, 401)
	}
	post("192.0.2.1", "three@example.com", issuer.Issue("login"), 6, 429)
}
