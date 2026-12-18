package mail

import (
	"bytes"
	"net/mail"
	"testing"
	"time"

	"moovie/internal/config"
)

func TestSenderName(t *testing.T) {
	t.Setenv("DATABASE_URL", "postgres://localhost/test")
	t.Setenv("APP_SECRET", "test-secret")
	t.Setenv("SITE_URL", "https://example.com:5200")
	t.Setenv("SITE_NAME", "站点名称")
	t.Setenv("CONTACT_EMAIL", "")
	for _, tt := range []struct{ from, name, wantName, wantAddress string }{
		{"hello@example.com", "影牛 Moovie", "影牛 Moovie", "hello@example.com"},
		{"旧名称 <hello@example.com>", "影牛 Moovie", "影牛 Moovie", "hello@example.com"},
		{"旧名称 <hello@example.com>", "", "旧名称", "hello@example.com"},
		{"hello@example.com", "", "站点名称", "hello@example.com"},
		{"", "影牛 Moovie", "影牛 Moovie", "noreply@example.com"},
		{"", "", "站点名称", "noreply@example.com"},
	} {
		t.Setenv("SMTP_FROM", tt.from)
		t.Setenv("SMTP_FROM_NAME", tt.name)
		cfg, err := config.Load()
		if err != nil {
			t.Fatal(err)
		}
		from := cfg.Sender()
		raw := build(from, Site{}, Message{To: "user@example.org", Subject: "注册验证码"}, time.Now())
		msg, err := mail.ReadMessage(bytes.NewReader(raw))
		if err != nil {
			t.Fatal(err)
		}
		addr, err := mail.ParseAddress(msg.Header.Get("From"))
		if err != nil || addr.Name != tt.wantName || addr.Address != tt.wantAddress {
			t.Errorf("%+v: From=%v, err=%v", tt, addr, err)
		}
		if addressOf(from) != tt.wantAddress || tt.from != "" && cfg.ContactEmail != tt.wantAddress {
			t.Errorf("%+v: incorrect envelope or contact email", tt)
		}
	}
}
