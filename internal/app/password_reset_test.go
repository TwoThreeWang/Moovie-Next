package app_test

import (
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"testing"
)

func TestBannedPasswordReset(t *testing.T) {
	s := newSite(t)
	s.register("viewer")
	s.client = s.browser()
	const email = "viewer@example.com"
	forgot := func() reply {
		return s.form("/auth/forgot", url.Values{"email": {email}})
	}
	if _, err := s.app.Pool.Exec(t.Context(), "UPDATE mail_log SET created_at=now()-interval '5 minutes'"); err != nil {
		t.Fatal(err)
	}
	mustContain(t, forgot(), "重置密码的链接已经发过去了")
	message, _ := s.mail.Last(email)
	link := regexp.MustCompile(`/auth/reset\?t=\S+`).FindString(message.Text)
	if link == "" {
		t.Fatal("缺少重置链接")
	}
	before, err := s.app.Users.ByEmail(t.Context(), email)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.app.Users.SetRestriction(t.Context(), before.ID, "ban", nil, "test"); err != nil {
		t.Fatal(err)
	}
	if _, err := s.app.Pool.Exec(t.Context(), "UPDATE mail_log SET created_at=now()-interval '5 minutes'"); err != nil {
		t.Fatal(err)
	}
	sent := s.mail.Count()
	r := forgot()
	mustContain(t, r, "重置密码的链接已经发过去了")
	if r.status != http.StatusOK || s.mail.Count() != sent {
		t.Errorf("封禁后申请重置：状态 %d，发信 %d", r.status, s.mail.Count()-sent)
	}
	if r := s.get(link); r.status != http.StatusBadRequest {
		t.Errorf("封禁后打开旧链接：%d", r.status)
	}
	token, _ := url.QueryUnescape(strings.TrimPrefix(link, "/auth/reset?t="))
	if r := s.form("/auth/reset", url.Values{"t": {token}, "password": {"new-password-123"}}); r.status != http.StatusBadRequest {
		t.Errorf("封禁后提交旧链接：%d", r.status)
	}
	after, err := s.app.Users.ByID(t.Context(), before.ID)
	if err != nil || after.PasswordHash != before.PasswordHash || after.SessionEpoch != before.SessionEpoch+1 {
		t.Fatal("封禁后密码或会话版本异常")
	}
}
