package relay

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"

	"moovie/internal/auth"
)

// 和 edge/relay/test/relay.test.js 里的是同一个例子（密钥 test-secret、登录凭证 test-session）：两边的格式必须一致。
const tokenVector = "42.1800000000.SUPkO8A0yL-Q4cKJ.CREzMA8hVU0W83g6s0fsSjkhW-xzHM_J2N7QLovWAB8"

func TestTokenFormatMatchesWorker(t *testing.T) {
	secret := []byte("test-secret")
	if got := signToken(secret, 42, "test-session", time.Unix(1800000000, 0)); got != tokenVector {
		t.Fatalf("通行证格式变了，Worker 那边会认不出：%s", got)
	}
	if expires, ok := tokenExpiry(secret, tokenVector, 42, "test-session"); !ok || expires.Unix() != 1800000000 {
		t.Fatalf("应该能校验通过: %v %v", expires, ok)
	}
	parts := strings.Split(tokenVector, ".")
	for name, check := range map[string]func() bool{
		"别的用户":   func() bool { _, ok := tokenExpiry(secret, tokenVector, 43, "test-session"); return ok },
		"别的登录凭证": func() bool { _, ok := tokenExpiry(secret, tokenVector, 42, "other-session"); return ok },
		"没有登录凭证": func() bool { _, ok := tokenExpiry(secret, tokenVector, 42, ""); return ok },
		"别的密钥":   func() bool { _, ok := tokenExpiry([]byte("other"), tokenVector, 42, "test-session"); return ok },
		"改了到期": func() bool {
			_, ok := tokenExpiry(secret, strings.Join([]string{parts[0], "1900000000", parts[2], parts[3]}, "."), 42, "test-session")
			return ok
		},
		"少了一段":  func() bool { _, ok := tokenExpiry(secret, strings.Join(parts[:3], "."), 42, "test-session"); return ok },
		"多了一段":  func() bool { _, ok := tokenExpiry(secret, tokenVector+".x", 42, "test-session"); return ok },
		"空的通行证": func() bool { _, ok := tokenExpiry(secret, "", 42, "test-session"); return ok },
	} {
		if check() {
			t.Errorf("%s：不应该校验通过", name)
		}
	}
}

func TestServeIssuesEdgeToken(t *testing.T) {
	gin.SetMode(gin.TestMode)
	request := func(r *Relay, session, token string) *httptest.ResponseRecorder {
		recorder := httptest.NewRecorder()
		c, _ := gin.CreateTestContext(recorder)
		// 目标是本机地址：转发器会拦下（403），通行证和来源标记照样要带上。
		c.Request = httptest.NewRequest(http.MethodGet, "/api/relay?url="+"http%3A%2F%2F127.0.0.1%2Fapi", nil)
		c.Request.Header.Set("X-Forwarded-Proto", "https")
		if session != "" {
			c.Request.AddCookie(&http.Cookie{Name: auth.SessionCookie, Value: session})
		}
		if token != "" {
			c.Request.AddCookie(&http.Cookie{Name: tokenCookie, Value: token})
		}
		c.Set("user", &auth.User{ID: 42})
		r.serve(c)
		return recorder
	}
	issued := func(recorder *httptest.ResponseRecorder) *http.Cookie {
		for _, cookie := range recorder.Result().Cookies() {
			if cookie.Name == tokenCookie {
				return cookie
			}
		}
		return nil
	}

	off := request(New(), "session-a", "")
	if off.Header().Get("X-Relay") != "origin" || issued(off) != nil {
		t.Fatalf("没配密钥时不发通行证，但要标明是源站转发: %v", off.Header())
	}

	edge := New().WithEdgeSecret("test-secret")
	first := request(edge, "session-a", "")
	cookie := issued(first)
	if cookie == nil || cookie.Path != "/api/relay" || !cookie.HttpOnly || !cookie.Secure || cookie.SameSite != http.SameSiteStrictMode {
		t.Fatalf("应该发一个只给 /api/relay、脚本读不到的通行证: %+v", cookie)
	}
	if expires, ok := tokenExpiry([]byte("test-secret"), cookie.Value, 42, "session-a"); !ok || time.Until(expires) < tokenLifetime-time.Minute {
		t.Fatalf("通行证应该绑定这份登录凭证、有效 %v: %v %v", tokenLifetime, expires, ok)
	}
	if again := request(edge, "session-a", cookie.Value); issued(again) != nil {
		t.Error("通行证还很新时不重发")
	}
	if again := request(edge, "session-b", cookie.Value); issued(again) == nil {
		t.Error("重新登录或换了账号（登录凭证变了）应该换新的通行证")
	}
	soon := signToken([]byte("test-secret"), 42, "session-a", time.Now().Add(tokenLifetime/3))
	if again := request(edge, "session-a", soon); issued(again) == nil {
		t.Error("剩下不到一半有效期时应该续发")
	}
	other := signToken([]byte("test-secret"), 7, "session-a", time.Now().Add(tokenLifetime))
	if again := request(edge, "session-a", other); issued(again) == nil {
		t.Error("别人的通行证应该换成自己的")
	}
	if none := request(edge, "", ""); issued(none) != nil {
		t.Error("没有登录凭证 Cookie 时不发通行证")
	}
}
