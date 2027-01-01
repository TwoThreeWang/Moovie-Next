package app_test

import (
	"net/http"
	"net/url"
	"strings"
	"testing"
)

func TestSettingsDirectory(t *testing.T) {
	s := newSite(t)
	s.register("viewer")
	page := s.get("/settings")
	mustContain(t, page, "本月还可发 0 个", "安装插件与连接教程", "/settings/invitations")
	for _, section := range []string{"sources", "playback", "tv", "douban", "extension", "account", "profile", "privacy", "data", "homescreen", "danger"} {
		mustContain(t, page, `href="#`+section+`"`, `id="`+section+`"`)
	}
	for _, setting := range []struct{ path, key, section string }{
		{"/settings/public", "public", "privacy"},
		{"/settings/ad-skip", "enabled", "playback"},
	} {
		values := url.Values{"_csrf": {s.csrf(s.client)}, setting.key: {"on"}}
		r := s.do(s.client, http.MethodPost, setting.path, strings.NewReader(values.Encode()), map[string]string{"Accept": "application/json", "Content-Type": "application/x-www-form-urlencoded"})
		if r.status != http.StatusNoContent {
			t.Fatalf("%s: %d", setting.path, r.status)
		}
		mustContain(t, s.get("/settings"), `name="`+setting.key+`" checked`)
		r = s.form(setting.path, url.Values{})
		if r.header.Get("Location") != "/settings?saved="+setting.section+"#"+setting.section {
			t.Fatal(r.header.Get("Location"))
		}
	}
}
