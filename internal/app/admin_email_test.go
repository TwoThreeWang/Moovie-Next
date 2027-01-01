package app_test

import (
	"context"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"testing"
)

func TestEmailPolicy(t *testing.T) {
	s := newSite(t)
	s.register("admin")
	admin := s.client
	s.client = s.browser()
	s.register("legacy")
	legacy := s.client
	const pending = "pending@example.com"
	s.client = s.browser()
	if r := s.form("/auth/register", url.Values{"invite": {s.invite()}, "email": {pending}}); r.status != http.StatusOK {
		t.Fatal(r.status)
	}
	code := s.mailedCode(pending)
	s.client = legacy
	if r := s.form("/settings/email", url.Values{"email": {"old@example.com"}}); r.status != http.StatusSeeOther {
		t.Fatal(r.status)
	}
	notice, _ := s.mail.Last("old@example.com")
	link := regexp.MustCompile(`/auth/email\?t=\S+`).FindString(notice.Text)
	if link == "" {
		t.Fatal("缺少换绑链接")
	}
	save := func(domains string) reply {
		return s.form("/admin/email", url.Values{"enabled": {"1"}, "domains": {domains}})
	}
	if r := save("example.org"); r.status != http.StatusForbidden {
		t.Fatal("普通用户可以修改名单")
	}
	s.client = admin
	if r := save(" @EXAMPLE.ORG\r\nqq.com\nexample.org"); r.status != http.StatusSeeOther {
		t.Fatal(r.status)
	}
	mustContain(t, s.get("/admin/email"), "example.org\nqq.com</textarea>", "checked")
	mustContain(t, save(""), "至少填写一个")
	mustContain(t, save("*.example.org"), "第 1 行")
	s.client = s.browser()
	mustContain(t, s.get("/auth/register"), "data-restricted", `data-domains="example.org qq.com"`)
	for _, email := range []string{pending, "new@sub.example.org", "new@other-example.org"} {
		if r := s.form("/auth/register", url.Values{"invite": {s.invite()}, "email": {email}}); r.status != http.StatusBadRequest || !strings.Contains(r.body, "暂不支持") {
			t.Fatalf("名单外地址未拒绝: %s %d", email, r.status)
		}
	}
	if r := s.form("/auth/register/verify", url.Values{"email": {pending}, "code": {code}, "password": {"password-123"}}); r.status != http.StatusBadRequest {
		t.Fatal("旧验证码仍可注册")
	}
	if r := s.get(link); r.status != http.StatusBadRequest || s.mail.Count() != 4 {
		t.Fatal("旧链接生效或多发了邮件")
	}
	if _, err := s.app.Pool.Exec(context.Background(), "UPDATE mail_log SET created_at=now()-interval '2 minutes'"); err != nil {
		t.Fatal(err)
	}
	const address = "legacy@example.com"
	if r := s.form("/auth/forgot", url.Values{"email": {address}}); r.status != http.StatusOK || s.mail.Count() != 5 {
		t.Fatal("老用户无法找回密码")
	}
	if r := s.form("/auth/login", url.Values{"email": {address}, "password": {"password-123"}}); r.status != http.StatusSeeOther {
		t.Fatal("老用户无法登录")
	}
	mustContain(t, s.get("/settings"), "当前邮箱", address, "data-restricted")
	if r := s.form("/settings/email", url.Values{"email": {"new@example.com"}}); !strings.Contains(r.header.Get("Location"), "error=email_domain") || s.mail.Count() != 5 {
		t.Fatal("名单外地址仍可换绑")
	}
	mustContain(t, s.get("/settings?error=email_domain"), `class="email-edit" open`, "暂不支持这个邮箱后缀")
	if r := s.form("/settings/email", url.Values{"email": {"new@EXAMPLE.ORG"}}); !strings.Contains(r.header.Get("Location"), "notice=email_sent") || s.mail.Count() != 6 {
		t.Fatal("名单内地址无法换绑")
	}
	s.client = s.browser()
	const allowed = "allowed@example.org"
	if r := s.form("/auth/register", url.Values{"invite": {s.invite()}, "email": {allowed}}); r.status != http.StatusOK {
		t.Fatal(r.status)
	}
	if r := s.form("/auth/register/verify", url.Values{"email": {allowed}, "code": {s.mailedCode(allowed)}, "password": {"password-123"}}); r.status != http.StatusSeeOther {
		t.Fatal("名单内地址无法注册")
	}
	s.client = admin
	if r := s.form("/admin/email", url.Values{"domains": {"example.org"}}); r.status != http.StatusSeeOther {
		t.Fatal(r.status)
	}
	s.client = s.browser()
	if r := s.form("/auth/register", url.Values{"invite": {s.invite()}, "email": {"new@example.com"}}); r.status != http.StatusOK || s.mail.Count() != 8 {
		t.Fatal("关闭后仍有域名限制")
	}
}
