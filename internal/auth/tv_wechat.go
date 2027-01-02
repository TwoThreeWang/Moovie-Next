package auth

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"moovie/internal/httpx"
)

// RegisterTVWechat uses the same verified WeChat identity service as web login,
// but gives the requesting TV a one-time bearer secret and never creates accounts.
func (h *Handler) RegisterTVWechat(router gin.IRouter, issue func(context.Context, *User, string) (string, error)) {
	if !h.WechatEnabled() {
		return
	}
	w := h.wechat
	router.POST("/wechat/start", httpx.RateLimit(w.createLimit), func(c *gin.Context) {
		c.Header("Cache-Control", "no-store")
		c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 4096)
		var body struct {
			Device string `json:"device"`
		}
		if c.ShouldBindJSON(&body) != nil {
			wechatError(c, 400, "请求格式不正确")
			return
		}
		result, err := h.createWechatTicket(c.Request.Context())
		if err != nil {
			wechatError(c, 503, "微信服务暂时不可用")
			return
		}
		var secret [32]byte
		if _, err = rand.Read(secret[:]); err != nil {
			wechatError(c, 503, "请重试")
			return
		}
		id := base64.RawURLEncoding.EncodeToString(secret[:])
		w.mu.Lock()
		for key, flow := range w.flows {
			if flow.mu.TryLock() {
				if !time.Now().Before(flow.expires) {
					delete(w.flows, key)
				}
				flow.mu.Unlock()
			}
		}
		if len(w.flows) >= 10000 {
			w.mu.Unlock()
			wechatError(c, 503, "请稍后重试")
			return
		}
		Audit(c).FlowRef = AuditRef(result.Ticket)
		w.flows[id] = &wechatFlow{flowRef: AuditRef(result.Ticket), ticket: result.Ticket, appid: result.AppID, purpose: "tv", redirect: body.Device, expires: time.Now().Add(time.Duration(result.Expires) * time.Second)}
		w.mu.Unlock()
		c.JSON(200, gin.H{"poll": id, "code": result.Code, "qr_url": result.QRURL, "expires_in": result.Expires})
	})
	router.POST("/wechat/claim", httpx.RateLimit(httpx.NewLimiter(60, time.Minute)), func(c *gin.Context) {
		c.Header("Cache-Control", "no-store")
		id, _ := strings.CutPrefix(c.GetHeader("Authorization"), "Bearer ")
		w.mu.Lock()
		flow := w.flows[id]
		w.mu.Unlock()
		if flow == nil {
			wechatError(c, 410, "登录码已过期")
			return
		}
		flow.mu.Lock()
		Audit(c).FlowRef = flow.flowRef
		defer flow.mu.Unlock()
		if flow.purpose != "tv" || !time.Now().Before(flow.expires) {
			wechatError(c, 410, "登录码已过期")
			return
		}
		status, err := h.verifyWechatFlow(c.Request.Context(), flow)
		if err != nil {
			wechatError(c, 503, err.Error())
			return
		}
		if status == "pending" {
			c.JSON(202, gin.H{"status": "pending"})
			return
		}
		if status == "expired" {
			wechatError(c, 410, "登录码已过期")
			return
		}
		user, err := h.users.ByOpenID(c.Request.Context(), flow.openid)
		Audit(c).Target(user)
		if errors.Is(err, ErrNotFound) {
			flow.expires = time.Time{}
			wechatError(c, 403, "此微信尚未绑定账号，请先在网页绑定")
			return
		}
		if err != nil {
			wechatError(c, 503, "账号查询失败")
			return
		}
		if user.Banned() {
			flow.expires = time.Time{}
			wechatError(c, 403, "账号已被限制")
			return
		}
		token, err := issue(c.Request.Context(), user, flow.redirect)
		if err != nil {
			wechatError(c, 503, "登录失败，请重试")
			return
		}
		flow.expires = time.Time{}
		Audit(c).IssuedSessionRef = AuditRef(token)
		c.JSON(200, gin.H{"token": token, "user": gin.H{"id": user.ID, "name": user.Username}})
	})
}
