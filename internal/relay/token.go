package relay

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"

	"moovie/internal/auth"
)

// 边缘转发的通行证。
//
// 配置了 RELAY_EDGE_SECRET 时，Cloudflare 边缘的 Worker（edge/relay）会先接住 /api/relay，
// 在离用户最近的机房直接去资源站取，不再绕到源站。Worker 查不了数据库，没法判断访客有没有登录，
// 所以源站在处理转发请求时顺带发一个通行证 Cookie：用户 ID、到期时间和登录凭证的摘要，用两边共享的密钥签名。
// Worker 只认签名对、没过期、并且和这次请求带的登录凭证对得上的通行证；不对时把请求原样交回源站，
// 源站照常检查登录并补发通行证。绑定登录凭证是为了让退出登录（凭证被清掉）、换账号（凭证变了）后，
// 旧通行证马上失效。
//
// 格式：<用户 ID>.<到期的 Unix 秒数>.<凭证摘要>.<签名>。凭证摘要是 SHA-256(登录凭证) 前 12 字节的 base64url；
// 签名是 HMAC-SHA256(密钥, tokenContext + 前三段用点连起来) 的 base64url（都不补等号）。
// Worker 那边的校验在 edge/relay/src/relay.js，两边的格式要一致。
const (
	tokenCookie   = "mv_relay"
	tokenLifetime = 6 * time.Hour
	tokenContext  = "moovie-relay-v2\n"
)

func sessionTag(session string) string {
	sum := sha256.Sum256([]byte(session))
	return base64.RawURLEncoding.EncodeToString(sum[:12])
}

func signToken(secret []byte, userID int64, session string, expires time.Time) string {
	payload := strconv.FormatInt(userID, 10) + "." + strconv.FormatInt(expires.Unix(), 10) + "." + sessionTag(session)
	return payload + "." + tokenSignature(secret, payload)
}

func tokenSignature(secret []byte, payload string) string {
	mac := hmac.New(sha256.New, secret)
	mac.Write([]byte(tokenContext + payload))
	return base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

// tokenExpiry 校验通行证属于这个用户和这份登录凭证、签名正确，返回到期时间。不对时 ok 为 false。
func tokenExpiry(secret []byte, value string, userID int64, session string) (expires time.Time, ok bool) {
	parts := strings.Split(value, ".")
	if len(parts) != 4 || parts[2] != sessionTag(session) ||
		!hmac.Equal([]byte(parts[3]), []byte(tokenSignature(secret, strings.Join(parts[:3], ".")))) {
		return time.Time{}, false
	}
	id, idErr := strconv.ParseInt(parts[0], 10, 64)
	unix, atErr := strconv.ParseInt(parts[1], 10, 64)
	if idErr != nil || atErr != nil || id != userID {
		return time.Time{}, false
	}
	return time.Unix(unix, 0), true
}

// issueToken 在通行证缺失、不属于当前用户或登录凭证、或者剩下不到一半有效期时补发。
// 只发给 /api/relay 这一个路径，页面脚本读不到（HttpOnly），也不会随别的请求发出去。
func (r *Relay) issueToken(c *gin.Context, userID int64) {
	session, _ := c.Cookie(auth.SessionCookie)
	if len(r.secret) == 0 || session == "" {
		return
	}
	now := time.Now()
	if value, err := c.Cookie(tokenCookie); err == nil {
		if expires, ok := tokenExpiry(r.secret, value, userID, session); ok && expires.Sub(now) > tokenLifetime/2 {
			return
		}
	}
	http.SetCookie(c.Writer, &http.Cookie{
		Name: tokenCookie, Value: signToken(r.secret, userID, session, now.Add(tokenLifetime)), Path: "/api/relay",
		MaxAge: int(tokenLifetime.Seconds()), HttpOnly: true, SameSite: http.SameSiteStrictMode,
		Secure: c.Request.TLS != nil || c.GetHeader("X-Forwarded-Proto") == "https",
	})
}
