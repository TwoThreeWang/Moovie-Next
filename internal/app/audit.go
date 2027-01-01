package app

import (
	"context"
	"crypto/rand"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"

	"moovie/internal/auth"
)

// 按注册路由选择审计范围。只记录路由模板和独立的数字 ID，避免把
// 配对码、任意路径、查询串、表单或响应内容写进数据库。
var securityPosts = map[string]string{
	"/auth/login":                      "password.login",
	"/auth/logout":                     "logout",
	"/auth/register":                   "registration.request",
	"/auth/register/verify":            "registration.verify",
	"/auth/forgot":                     "password.reset_request",
	"/auth/reset":                      "password.reset",
	"/auth/wechat/create":              "wechat.create",
	"/auth/wechat/check":               "wechat.verify",
	"/auth/wechat/finish":              "wechat.finish",
	"/settings/wechat/unbind":          "wechat.unbind",
	"/settings/invitations":            "invite.issue",
	"/settings/invitations/:id/revoke": "invite.revoke",
	"/settings/email":                  "email.change_request",
	"/settings/password":               "password.change",
	"/settings/username":               "username.change",
	"/settings/delete-account":         "account.delete",
	"/settings/douban/bind":            "douban.bind",
	"/settings/douban/unbind":          "douban.unbind",
	"/extension/connect":               "extension.connect",
	"/api/ext/disconnect":              "extension.disconnect",
	"/api/ext/douban/subject":          "extension.subject",
	"/api/ext/douban/page":             "extension.page",
	"/api/ext/douban/interests":        "extension.interests",
	"/api/ext/mark":                    "extension.mark",
	"/api/ext/collections":             "extension.collection",
	"/api/tv/ext/douban/subject":       "tv.subject",
	"/settings/extension/revoke":       "extension.revoke",
	"/api/tv/pair/:code/confirm":       "tv.confirm",
	"/api/tv/pair/claim":               "tv.claim",
	"/api/tv/wechat/start":             "tv.wechat.start",
	"/api/tv/wechat/claim":             "tv.wechat.claim",
	"/api/tv/logout":                   "tv.logout",
	"/settings/tv/revoke":              "tv.revoke",
	"/api/feedback":                    "feedback.create",
	"/api/feedback/:id/reply":          "feedback.reply",
	"/api/feedback/:id/close":          "feedback.close",
	"/api/comments/:id/remove":         "comment.remove",
}

func securityEvent(c *gin.Context) string {
	route := c.FullPath()
	if route == "/admin" || strings.HasPrefix(route, "/admin/") {
		if c.Request.Method == http.MethodGet {
			return "admin.view"
		}
		return "admin.write"
	}
	if route == "" && strings.HasPrefix(c.Request.URL.Path, "/admin/") {
		return "admin.unmatched"
	}
	switch c.Request.Method {
	case http.MethodPost:
		return securityPosts[route]
	case http.MethodGet:
		switch route {
		case "/auth/email":
			return "email.confirm"
		case "/auth/reset":
			return "password.reset_view"
		case "/settings/export.json", "/settings/export.csv":
			return "account.export"
		}
	case http.MethodDelete:
		if route == "/api/replies/:id" {
			return "reply.delete"
		}
	}
	return ""
}

// 元数据来自外部输入，截断并移除控制字符和非法 UTF-8。
func auditText(value string, limit int) string {
	if len(value) > limit {
		value = value[:limit]
	}
	return strings.Map(func(r rune) rune {
		if r < 32 || r == 127 {
			return -1
		}
		return r
	}, value)
}

func auditResult(status int, reason string) string {
	switch {
	case reason == "partial_delete" || reason == "partial_import":
		return "partial"
	case status >= 500 || reason == "failed" || reason == "delete_failed":
		return "error"
	case status >= 400 || reason != "":
		return "denied"
	default:
		return "success"
	}
}

// 包在恢复中间件外层，权限拒绝、CSRF 失败和处理器异常也有记录。
func (a *App) securityAudit(c *gin.Context) {
	name := securityEvent(c)
	if name == "" {
		c.Next()
		return
	}
	start := time.Now()
	event := auth.Audit(c)
	event.Event = name
	if id, err := strconv.ParseInt(c.Param("id"), 10, 64); err == nil && id > 0 {
		event.ObjectID = id
		if strings.HasPrefix(c.FullPath(), "/admin/users/") {
			event.TargetUserID = id
		}
	}
	c.Next()
	status := c.Writer.Status()
	// 不为等待扫码期间的每一次轮询建记录。
	if (status == http.StatusAccepted && (name == "tv.claim" || name == "tv.wechat.claim")) || event.Event == "" {
		return
	}
	var actorID int64
	var role string
	if user := auth.Current(c); user != nil {
		actorID, role = user.ID, user.Role
	}
	requestID := rand.Text()
	ctx, cancel := context.WithTimeout(context.WithoutCancel(c.Request.Context()), 2*time.Second)
	defer cancel()
	_, err := a.Pool.Exec(ctx, `INSERT INTO security_audit
		(created_at, request_id, event, method, route, object_id, actor_id, actor_role, target_user_id,
		 email_hash, session_ref, issued_session_ref, flow_ref, client_ip, peer_ip, host, cf_ray,
		 user_agent, status, result, reason, duration_ms, douban_ids)
		VALUES ($1,$2,$3,$4,$5,NULLIF($6::bigint,0),NULLIF($7::bigint,0),$8,NULLIF($9::bigint,0),
		        $10,$11,$12,$13,$14,$15,$16,$17,$18,$19,$20,$21,$22,COALESCE($23::text[],'{}'))`,
		start, requestID, event.Event, auditText(c.Request.Method, 16), c.FullPath(), event.ObjectID,
		actorID, role, event.TargetUserID, event.EmailHash, auth.SessionRef(c), event.IssuedSessionRef, event.FlowRef,
		c.ClientIP(), c.RemoteIP(), auditText(c.Request.Host, 255), auditText(c.GetHeader("CF-Ray"), 64),
		auditText(c.Request.UserAgent(), 512), status, auditResult(status, event.Reason), event.Reason,
		time.Since(start).Milliseconds(), event.DoubanIDs)
	if err != nil {
		a.Log.Error("安全审计写入失败", "request_id", requestID, "event", event.Event, "error_type", fmt.Sprintf("%T", err))
	}
}
