package auth

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/jackc/pgx/v5"
	"golang.org/x/crypto/bcrypt"
	"moovie/internal/db"
	"moovie/internal/httpx"
)

const wechatCookie = "mv_wechat"
const wechatTrustCookie = "mv_wechat_device"
const wechatFinishTTL = 10 * time.Minute

type wechatLogin struct {
	base, key    string
	client       *http.Client
	mu           sync.Mutex
	flows        map[string]*wechatFlow
	createLimit  *httpx.Limiter
	browserLimit *httpx.Limiter
	finishLimit  *httpx.Limiter
}

type wechatFlow struct {
	mu                                       sync.Mutex
	ticket, appid, openid, purpose, redirect string
	flowRef                                  string
	owner                                    int64
	expires                                  time.Time
	nextPoll                                 time.Time
	attempts                                 int
	trustedUser                              int64
	trustedVersion                           int64
	trustedSalt                              string
}

type wechatResponse struct {
	Code    string `json:"code"`
	Ticket  string `json:"ticket"`
	QRURL   string `json:"qr_url"`
	Expires int    `json:"expires_in"`
	AppID   string `json:"appid"`
	OpenID  string `json:"openid"`
	Status  string `json:"status"`
}

func (h *Handler) ConfigureWechat(base, key string) {
	u, err := url.Parse(base)
	if err != nil || u.Host == "" || (u.Scheme != "https" && !(u.Scheme == "http" && (u.Hostname() == "localhost" || u.Hostname() == "127.0.0.1"))) || u.User != nil || u.RawQuery != "" || u.Fragment != "" || key == "" {
		return
	}
	h.wechat = &wechatLogin{base: strings.TrimRight(base, "/"), key: key, flows: make(map[string]*wechatFlow), client: &http.Client{Timeout: 8 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}, createLimit: httpx.NewLimiter(8, time.Minute), browserLimit: httpx.NewLimiter(6, time.Minute), finishLimit: httpx.NewLimiter(30, time.Minute)}
}

func (h *Handler) WechatEnabled() bool { return h != nil && h.wechat != nil }

func (w *wechatLogin) call(ctx context.Context, action, ticket string) (wechatResponse, error) {
	var result wechatResponse
	var body []byte
	if ticket != "" {
		body, _ = json.Marshal(map[string]string{"ticket": ticket})
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, w.base+"/api/login/"+action, bytes.NewReader(body))
	if err != nil {
		return result, err
	}
	req.Header.Set("Authorization", "Bearer "+w.key)
	req.Header.Set("Content-Type", "application/json")
	res, err := w.client.Do(req)
	if err != nil {
		return result, err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return result, fmt.Errorf("wechat status %d", res.StatusCode)
	}
	err = json.NewDecoder(io.LimitReader(res.Body, 16384)).Decode(&result)
	return result, err
}

func (h *Handler) pinWechatApp(ctx context.Context, appid string) error {
	if appid == "" || len(appid) > 128 {
		return errors.New("invalid appid")
	}
	var pinned string
	err := h.users.db.QueryRow(ctx, `INSERT INTO wechat_identity (appid) VALUES ($1) ON CONFLICT (id) DO UPDATE SET appid=wechat_identity.appid RETURNING appid`, appid).Scan(&pinned)
	if err == nil && pinned != appid {
		return errors.New("wechat appid changed")
	}
	return err
}

func (h *Handler) registerWechat(router gin.IRouter) {
	if !h.WechatEnabled() {
		return
	}
	router.GET("/auth/wechat", h.wechatPage)
	router.POST("/auth/wechat/create", httpx.RateLimit(h.wechat.createLimit), h.wechatCreate)
	router.POST("/auth/wechat/check", h.wechatCheck)
	router.POST("/auth/wechat/finish", httpx.RateLimit(h.wechat.finishLimit), h.wechatFinish)
	router.POST("/settings/wechat/unbind", Require(), httpx.RateLimit(h.login), h.wechatUnbind)
}

func (h *Handler) wechatPage(c *gin.Context) {
	purpose := c.Query("purpose")
	if purpose != "bind" && purpose != "reset" {
		purpose = "login"
	}
	if purpose == "bind" && Current(c) == nil {
		c.Redirect(http.StatusSeeOther, "/auth/login?redirect=/settings")
		return
	}
	if purpose == "login" && Current(c) != nil {
		c.Redirect(http.StatusSeeOther, SafeRedirect(c.Query("redirect")))
		return
	}
	h.page(c, http.StatusOK, "wechat.html", gin.H{"Title": "微信登录", "Purpose": purpose, "Redirect": SafeRedirect(c.Query("redirect")), "Scripts": []string{"pages/wechat.js"}})
}

func wechatError(c *gin.Context, status int, message string) { c.JSON(status, gin.H{"error": message}) }

// createWechatTicket is shared by browser and television login. It accepts a QR
// response only from the configured, pinned WeChat identity service.
func (h *Handler) createWechatTicket(ctx context.Context) (wechatResponse, error) {
	result, err := h.wechat.call(ctx, "create", "")
	qr, qrErr := url.Parse(result.QRURL)
	if err != nil || qrErr != nil || qr.Host == "" || (qr.Scheme != "https" && !(qr.Scheme == "http" && (qr.Hostname() == "localhost" || qr.Hostname() == "127.0.0.1"))) || len(result.Code) != 6 || strings.Trim(result.Code, "0123456789") != "" || len(result.Ticket) != 64 || result.Expires < 1 || result.Expires > 600 || h.pinWechatApp(ctx, result.AppID) != nil {
		return wechatResponse{}, errors.New("微信服务暂时不可用")
	}
	return result, nil
}

// verifyWechatFlow polls the upstream once while the caller owns the flow lock.
func (h *Handler) verifyWechatFlow(ctx context.Context, flow *wechatFlow) (string, error) {
	if flow.openid != "" {
		return "verified", nil
	}
	if time.Now().Before(flow.nextPoll) {
		return "pending", nil
	}
	flow.nextPoll = time.Now().Add(2 * time.Second)
	result, err := h.wechat.call(ctx, "check", flow.ticket)
	if err != nil {
		return "", errors.New("微信服务连接失败，请稍后重试")
	}
	switch result.Status {
	case "pending":
		return "pending", nil
	case "expired":
		flow.expires = time.Time{}
		return "expired", nil
	case "success":
		if result.AppID != flow.appid || result.OpenID == "" || len(result.OpenID) > 256 {
			flow.expires = time.Time{}
			return "", errors.New("微信身份验证失败")
		}
		flow.openid = result.OpenID
		flow.ticket = ""
		flow.expires = time.Now().Add(wechatFinishTTL)
		return "verified", nil
	default:
		return "", errors.New("微信服务响应异常")
	}
}

func (h *Handler) wechatCreate(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 4096)
	var body struct{ Purpose, Redirect string }
	if c.ShouldBindJSON(&body) != nil {
		wechatError(c, 400, "请求格式不正确")
		return
	}
	if body.Purpose != "login" && body.Purpose != "bind" && body.Purpose != "reset" {
		wechatError(c, 400, "请求格式不正确")
		return
	}
	Audit(c).Event = "wechat.create." + body.Purpose
	if !h.wechat.browserLimit.Allow(AuditRef(httpx.CSRFToken(c))) {
		Audit(c).Reason = "wechat_browser_limit"
		wechatError(c, http.StatusTooManyRequests, "申请登录码过于频繁，请稍后再试")
		return
	}
	var owner int64
	if body.Purpose == "bind" {
		if Current(c) == nil {
			wechatError(c, 401, "请先登录原账号")
			return
		}
		owner = Current(c).ID
	}
	result, err := h.createWechatTicket(c.Request.Context())
	if err != nil {
		wechatError(c, 503, "微信服务暂时不可用，请稍后重试")
		return
	}
	var secret [32]byte
	if _, err := rand.Read(secret[:]); err != nil {
		wechatError(c, 503, "请稍后重试")
		return
	}
	id := base64.RawURLEncoding.EncodeToString(secret[:])
	w := h.wechat
	w.mu.Lock()
	// 只有当前浏览器的 Cookie 能领取结果，换码时旧流程立即作废。
	if old, err := c.Cookie(wechatCookie); err == nil {
		delete(w.flows, old)
	}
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
	w.flows[id] = &wechatFlow{flowRef: AuditRef(result.Ticket), ticket: result.Ticket, appid: result.AppID, purpose: body.Purpose, redirect: SafeRedirect(body.Redirect), owner: owner, expires: time.Now().Add(time.Duration(result.Expires) * time.Second)}
	w.mu.Unlock()
	Audit(c).FlowRef = AuditRef(result.Ticket)
	http.SetCookie(c.Writer, &http.Cookie{Name: wechatCookie, Value: id, Path: "/auth/wechat", HttpOnly: true, Secure: isHTTPS(c), SameSite: http.SameSiteStrictMode, MaxAge: result.Expires + int(wechatFinishTTL.Seconds())})
	c.JSON(200, gin.H{"code": result.Code, "qr_url": result.QRURL, "expires_in": result.Expires})
}

func (h *Handler) getWechatFlow(c *gin.Context) (*wechatFlow, bool) {
	id, err := c.Cookie(wechatCookie)
	if err != nil {
		return nil, false
	}
	h.wechat.mu.Lock()
	flow := h.wechat.flows[id]
	h.wechat.mu.Unlock()
	if flow == nil {
		return nil, false
	}
	flow.mu.Lock()
	Audit(c).FlowRef = flow.flowRef
	if flow.purpose == "tv" || !time.Now().Before(flow.expires) || (flow.owner != 0 && (Current(c) == nil || Current(c).ID != flow.owner)) {
		flow.mu.Unlock()
		return nil, false
	}
	return flow, true
}

func (h *Handler) wechatCheck(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	flow, ok := h.getWechatFlow(c)
	if !ok {
		Audit(c).Reason = "expired"
		c.JSON(200, gin.H{"status": "expired"})
		return
	}
	defer flow.mu.Unlock()
	status, err := h.verifyWechatFlow(c.Request.Context(), flow)
	if err != nil {
		wechatError(c, 503, err.Error())
		return
	}
	if status != "verified" {
		if status == "pending" {
			Audit(c).Event = ""
		} else {
			Audit(c).Reason = "expired"
		}
		c.JSON(200, gin.H{"status": status})
		return
	}
	user, err := h.users.ByOpenID(c.Request.Context(), flow.openid)
	Audit(c).Target(user)
	if err != nil && !errors.Is(err, ErrNotFound) {
		wechatError(c, 503, "账号查询失败，请重试")
		return
	}
	if flow.purpose == "bind" {
		if user != nil && user.ID != flow.owner {
			flow.expires = time.Time{}
			wechatError(c, 409, "此微信已绑定其他账号，请使用其他微信")
			return
		}
		// 绑定只需要确认微信可以绑定到当前账号，无需读取账号的加密配置。
		c.JSON(200, gin.H{"status": "verified", "purpose": flow.purpose})
		return
	}
	if user != nil && user.Banned() {
		wechatError(c, 403, "账号"+user.RestrictionText())
		return
	}
	response := gin.H{"status": "verified", "purpose": flow.purpose, "linked": user != nil}
	if user != nil {
		response["user_id"] = user.ID
		var migrated bool
		if err := h.users.db.QueryRow(c.Request.Context(), `SELECT subscription_url IS NOT NULL FROM users WHERE id=$1`, user.ID).Scan(&migrated); err != nil {
			wechatError(c, 503, "账号配置查询失败")
			return
		}
		response["migrated"] = migrated
		if migrated {
			c.JSON(200, response)
			return
		}
		trusted := flow.purpose == "login" && h.wechatTrusted(c, user)
		response["trusted"] = trusted
		var salt, blob []byte
		var iterations int
		var version int64
		err = h.users.db.QueryRow(c.Request.Context(), `SELECT salt, blob, iterations, version FROM keyrings WHERE user_id=$1`, user.ID).Scan(&salt, &blob, &iterations, &version)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			wechatError(c, 503, "账号配置查询失败")
			return
		}
		response["salt"] = base64.StdEncoding.EncodeToString(salt)
		if err == nil && (trusted || flow.purpose == "reset") {
			response["keyring"] = gin.H{"salt": response["salt"], "blob": base64.StdEncoding.EncodeToString(blob), "iterations": iterations, "version": version}
		}
		if err == nil && trusted {
			flow.trustedUser, flow.trustedVersion, flow.trustedSalt = user.ID, version, base64.StdEncoding.EncodeToString(salt)
		}
	}
	c.JSON(200, response)
}

func (h *Handler) trustWechatBrowser(c *gin.Context, u *User) {
	if !h.WechatEnabled() {
		return
	}
	expires := strconv.FormatInt(time.Now().Add(365*24*time.Hour).Unix(), 10)
	id, epoch := strconv.FormatInt(u.ID, 10), strconv.Itoa(u.SessionEpoch)
	value := strings.Join([]string{id, epoch, expires, h.sign("wechat-device", id, epoch, expires)}, ".")
	http.SetCookie(c.Writer, &http.Cookie{Name: wechatTrustCookie, Value: value, Path: "/", HttpOnly: true, Secure: isHTTPS(c), SameSite: http.SameSiteStrictMode, MaxAge: 365 * 24 * 3600})
}

func (h *Handler) wechatTrusted(c *gin.Context, u *User) bool {
	cookie, err := c.Cookie(wechatTrustCookie)
	if err != nil {
		return false
	}
	parts := strings.Split(cookie, ".")
	if len(parts) != 4 {
		return false
	}
	expiry, err := strconv.ParseInt(parts[2], 10, 64)
	return err == nil && expiry > time.Now().Unix() && parts[0] == strconv.FormatInt(u.ID, 10) && parts[1] == strconv.Itoa(u.SessionEpoch) && hmac.Equal([]byte(parts[3]), []byte(h.sign("wechat-device", parts[0], parts[1], parts[2])))
}

func (s *Store) ByOpenID(ctx context.Context, id string) (*User, error) {
	return scanUser(s.db.QueryRow(ctx, `SELECT `+userColumns+` FROM users WHERE openid=$1`, id))
}

func (s *Store) createWechat(ctx context.Context, openid, hash string) (*User, error) {
	for range 6 {
		user, err := scanUser(s.db.QueryRow(ctx, `INSERT INTO users (openid,username,password_hash,role) VALUES ($1,$2,$3,CASE WHEN EXISTS (SELECT 1 FROM users) THEN 'user' ELSE 'admin' END) ON CONFLICT DO NOTHING RETURNING `+userColumns, openid, "影迷_"+randomDigits(8), hash))
		if !errors.Is(err, ErrNotFound) {
			return user, err
		}
		if _, err = s.ByOpenID(ctx, openid); err == nil {
			return nil, ErrTaken
		}
	}
	return nil, ErrTaken
}

func (s *Store) bindWechat(ctx context.Context, user *User, openid string) error {
	tag, err := s.db.Exec(ctx, `UPDATE users SET openid=$2 WHERE id=$1 AND session_epoch=$3 AND (openid IS NULL OR openid=$2)`, user.ID, openid, user.SessionEpoch)
	if db.IsUniqueViolation(err) || (err == nil && tag.RowsAffected() != 1) {
		return ErrTaken
	}
	return err
}

func passwordOK(u *User, password string) bool {
	hash := dummyHash
	if u != nil {
		hash = []byte(u.PasswordHash)
	}
	return bcrypt.CompareHashAndPassword(hash, []byte(password)) == nil && u != nil
}

func (h *Handler) wechatFinish(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 16384)
	flow, ok := h.getWechatFlow(c)
	if !ok {
		wechatError(c, 410, "微信验证已过期，请重新扫码")
		return
	}
	defer flow.mu.Unlock()
	if flow.openid == "" {
		wechatError(c, 400, "请先完成微信验证")
		return
	}
	if flow.attempts >= 8 {
		flow.expires = time.Time{}
		wechatError(c, 410, "尝试次数过多，请重新扫码")
		return
	}
	flow.attempts++
	var body struct {
		Action, Email, Password, Salt string
		Version                       int64
		Discard                       bool
		Keyring                       *PasswordKeyring
	}
	if c.ShouldBindJSON(&body) != nil {
		wechatError(c, 400, "请求格式不正确")
		return
	}
	ctx := c.Request.Context()
	switch body.Action {
	case "login", "trusted", "unlock", "reset", "bind", "register":
		Audit(c).Event = "wechat." + body.Action
	}
	user, err := h.users.ByOpenID(ctx, flow.openid)
	Audit(c).Target(user)
	if err != nil && !errors.Is(err, ErrNotFound) {
		wechatError(c, 503, "账号查询失败，请重试")
		return
	}
	if flow.purpose == "bind" && user != nil && user.ID != flow.owner {
		flow.expires = time.Time{}
		wechatError(c, 409, "此微信已绑定其他账号，请使用其他微信")
		return
	}
	if user != nil && user.Banned() {
		wechatError(c, 403, "账号"+user.RestrictionText())
		return
	}
	fail := func(message string) { wechatError(c, 400, message) }
	verifyPassword := func(user *User) bool {
		key := "wechat:" + AuditRef(flow.openid)
		if h.passwordLimits.allow(key) > 0 {
			Audit(c).Reason = "wechat_password_limit"
			wechatError(c, http.StatusTooManyRequests, "密码验证过于频繁，请稍后再试")
			return false
		}
		if !passwordOK(user, body.Password) {
			fail("邮箱或密码不正确")
			return false
		}
		h.passwordLimits.clear(key)
		return true
	}
	recoveryRequired := false
	switch body.Action {
	case "register":
		if flow.purpose != "login" || user != nil {
			fail("微信已绑定账号，请重新登录")
			return
		}
		if msg := validatePassword(body.Password); msg != "" {
			fail(msg)
			return
		}
		hash, hashErr := bcrypt.GenerateFromPassword([]byte(body.Password), bcrypt.DefaultCost)
		if hashErr != nil {
			fail("设置密码失败")
			return
		}
		user, err = h.users.createWechat(ctx, flow.openid, string(hash))
	case "bind":
		if flow.purpose == "bind" {
			user = Current(c)
		} else if flow.purpose == "login" && user == nil {
			user, err = h.users.ByEmail(ctx, body.Email)
			if err != nil {
				user = nil
			}
		} else {
			fail("请先登录原账号")
			return
		}
		Audit(c).Target(user)
		if !verifyPassword(user) {
			return
		}
		if user.Banned() {
			fail("账号" + user.RestrictionText())
			return
		}
		err = h.users.bindWechat(ctx, user, flow.openid)
	case "unlock":
		if flow.purpose != "login" || user == nil {
			fail("密码不正确")
			return
		}
		if !verifyPassword(user) {
			return
		}
		err = nil
	case "login":
		if flow.purpose != "login" || user == nil {
			fail("微信尚未绑定账号")
			return
		}
		var migrated bool
		err = h.users.db.QueryRow(ctx, `SELECT subscription_url IS NOT NULL FROM users WHERE id=$1`, user.ID).Scan(&migrated)
		if err != nil || !migrated {
			fail("请先恢复旧账号数据")
			return
		}
	case "trusted":
		if flow.purpose != "login" || user == nil || !h.wechatTrusted(c, user) ||
			flow.trustedUser != user.ID || flow.trustedVersion != body.Version || flow.trustedSalt != body.Salt {
			fail("请先输入密码解锁")
			return
		}
		var salt []byte
		var version int64
		err = h.users.db.QueryRow(ctx, `SELECT salt, version FROM keyrings WHERE user_id=$1`, user.ID).Scan(&salt, &version)
		if err != nil || body.Salt != base64.StdEncoding.EncodeToString(salt) || body.Version != version {
			fail("请先输入密码解锁")
			return
		}
	case "reset":
		if flow.purpose != "reset" || user == nil {
			fail("此微信尚未绑定账号")
			return
		}
		if msg := validatePassword(body.Password); msg != "" {
			fail(msg)
			return
		}
		hash, hashErr := bcrypt.GenerateFromPassword([]byte(body.Password), bcrypt.DefaultCost)
		if hashErr != nil {
			fail("设置密码失败")
			return
		}
		// 有原设备密钥时，密码及重新加密的钥匙圈一起提交。否则保留原密文，除非用户明确确认重置。
		if body.Keyring != nil {
			user.SessionEpoch, _, err = h.users.SetPasswordAndKeyring(ctx, user.ID, user.SessionEpoch, string(hash), body.Keyring)
		} else if body.Discard {
			user.SessionEpoch, err = h.users.resetWechatKeyring(ctx, user, string(hash))
		} else {
			err = h.users.db.QueryRow(ctx, `UPDATE users SET password_hash=$2,session_epoch=session_epoch+1 WHERE id=$1 AND session_epoch=$3 AND openid=$4
RETURNING session_epoch, subscription_url IS NULL AND EXISTS(SELECT 1 FROM keyrings WHERE user_id=$1)`, user.ID, string(hash), user.SessionEpoch, user.OpenID).Scan(&user.SessionEpoch, &recoveryRequired)
		}
	default:
		fail("请求格式不正确")
		return
	}
	if errors.Is(err, ErrTaken) {
		wechatError(c, 409, "微信或用户名已被占用，请登录原账号")
		return
	}
	if err != nil || user == nil {
		wechatError(c, 409, "账号状态已变化或操作失败，请重试")
		return
	}
	flow.expires = time.Time{}
	if recoveryRequired {
		Audit(c).Target(user)
		Audit(c).Event = "wechat.reset_recovery_required"
		h.sessions.SignOut(c)
		c.JSON(200, gin.H{"recovery_required": true})
		return
	}
	h.sessions.SignIn(c, user)
	if body.Action != "trusted" {
		h.trustWechatBrowser(c, user)
	}
	redirect := flow.redirect
	if body.Action == "register" {
		if redirect == "/" {
			redirect = registrationRedirect("")
		}
	}
	if flow.purpose == "bind" {
		redirect = "/settings?saved=wechat#account"
	}
	c.JSON(200, gin.H{"user_id": user.ID, "redirect": redirect})
}

func (s *Store) resetWechatKeyring(ctx context.Context, u *User, hash string) (int, error) {
	beginner, ok := s.db.(interface {
		Begin(context.Context) (pgx.Tx, error)
	})
	if !ok {
		return 0, ErrPasswordConflict
	}
	tx, err := beginner.Begin(ctx)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback(context.WithoutCancel(ctx))
	var epoch int
	err = tx.QueryRow(ctx, `UPDATE users SET password_hash=$2,session_epoch=session_epoch+1,subscription_url=COALESCE(subscription_url,'') WHERE id=$1 AND session_epoch=$3 RETURNING session_epoch`, u.ID, hash, u.SessionEpoch).Scan(&epoch)
	if err != nil {
		return 0, err
	}
	if _, err = tx.Exec(ctx, `DELETE FROM keyrings WHERE user_id=$1`, u.ID); err != nil {
		return 0, err
	}
	return epoch, tx.Commit(ctx)
}

func (h *Handler) wechatUnbind(c *gin.Context) {
	user := Current(c)
	if !passwordOK(user, c.PostForm("password")) {
		wechatError(c, 400, "密码不正确")
		return
	}
	tag, err := h.users.db.Exec(c.Request.Context(), `UPDATE users SET openid=NULL,session_epoch=session_epoch+1 WHERE id=$1 AND email IS NOT NULL AND email<>'' AND session_epoch=$2`, user.ID, user.SessionEpoch)
	if err != nil || tag.RowsAffected() != 1 {
		wechatError(c, 400, "请先绑定并验证邮箱，或刷新页面重试")
		return
	}
	user.SessionEpoch++
	h.sessions.SignIn(c, user)
	h.trustWechatBrowser(c, user)
	c.Redirect(http.StatusSeeOther, "/settings?saved=wechat_unbound#account")
}
