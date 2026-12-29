package app

// 电视版（tv/ 目录）：扫码配对，以及电视用凭证调用的 /api/tv/ 接口。设计见 tv/README.md 第 4 节。
//
// 电视不用网站的登录 Cookie，也不过 CSRF 校验：配对成功后拿到一个凭证，每次请求放在 Authorization 头里。
// 手机确认页走网站的登录状态和 CSRF。

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/x509"
	"encoding/base64"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/gin-gonic/gin"

	"moovie/internal/auth"
	"moovie/internal/httpx"
	"moovie/internal/relay"
	"moovie/internal/tvapi"
	"moovie/internal/vault"
)

const tvMaxBody = 64 << 10

// tvRoutes 注册电视相关的路由。site 是带登录状态和 CSRF 的页面组（介绍页），member 要求登录（手机确认页）。
func (a *App) tvRoutes(router *gin.Engine, site, member gin.IRouter, sourceRelay *relay.Relay) {
	router.GET(tvDownloadPrefix+":version", a.tvDownload)
	router.HEAD(tvDownloadPrefix+":version", a.tvDownload)
	site.GET("/tv/app", a.tvAppPage)
	member.GET("/tv", a.tvPairPage)
	member.POST("/settings/tv/revoke", a.tvRevokeAll)
	codes := member.Group("", httpx.RateLimit(a.tvCodes))
	codes.GET("/api/tv/pair/:code", a.tvPairInfo)
	codes.POST("/api/tv/pair/:code/confirm", a.tvPairConfirm)

	api := router.Group("/api/tv", noStore, limitBody(tvMaxBody))
	api.POST("/pair", httpx.RateLimit(a.tvPairs), a.tvPairStart)
	api.POST("/pair/claim", httpx.RateLimit(a.tvPolls), a.tvPairClaim)
	api.GET("/version", a.tvVersionAPI)
	api.GET("/login-options", func(c *gin.Context) { c.JSON(200, gin.H{"wechat": a.accounts.WechatEnabled()}) })
	a.accounts.RegisterTVWechat(api, func(ctx context.Context, user *auth.User, device string) (string, error) {
		return a.TV.Issue(ctx, user.ID, user.SessionEpoch, device)
	})
	authed := api.Group("", a.tvAuth, httpx.RateLimit(a.tvCalls))
	authed.GET("/me", a.tvMe)
	authed.POST("/logout", a.tvLogout)
	a.tvDataRoutes(authed)
	vault.NewHandler(a.Vault).RegisterAccountHistory(authed.Group("/account-data"))
	sourceRelay.RegisterAuthenticated(api.Group("", a.tvAuth))
	// 静默补全豆瓣资料（tv/README.md 第 5 节）：和浏览器插件用同一套领任务、交结果的处理，只是凭证换成电视的
	authed.GET("/ext/tasks", a.extTasks)
	authed.POST("/ext/tasks/report", a.extReport)
	authed.POST("/ext/douban/subject", limitBody(extMaxBody), a.extSubject)
}

func noStore(c *gin.Context) { c.Header("Cache-Control", "no-store"); c.Next() }

func limitBody(n int64) gin.HandlerFunc {
	return func(c *gin.Context) {
		c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, n)
		c.Next()
	}
}

// validTVKey 检查电视交来的公钥是不是 base64 编码的 P-256 公钥（SPKI）。手机要用它做 ECDH。
func validTVKey(key string) bool {
	if len(key) > 200 {
		return false
	}
	der, err := base64.StdEncoding.DecodeString(key)
	if err != nil {
		return false
	}
	parsed, err := x509.ParsePKIXPublicKey(der)
	if err != nil {
		return false
	}
	ec, ok := parsed.(*ecdsa.PublicKey)
	return ok && ec.Curve == elliptic.P256()
}

// tvPairStart 电视开一个配对会话。回应里的 path 是手机要打开的站内地址，电视用自己连着的站点地址拼成二维码。
func (a *App) tvPairStart(c *gin.Context) {
	var body struct {
		Key    string `json:"key"`
		Device string `json:"device"`
	}
	if err := c.ShouldBindJSON(&body); err != nil || (body.Key != "" && !validTVKey(body.Key)) {
		httpx.Error(c, http.StatusBadRequest, "配对请求格式不正确")
		return
	}
	code, poll, expires, err := a.TV.CreatePairing(c.Request.Context(), body.Key, body.Device)
	if err != nil {
		a.fail(c, err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"code": code, "poll": poll, "path": "/tv?code=" + code, "expires_in": int(time.Until(expires).Seconds())})
}

// tvPairClaim 电视轮询配对结果：还没确认回 202（status 为 pending 或 scanned）；确认了回凭证和手机加密的订阅配置；过期回 410（电视重新开一个）。
func (a *App) tvPairClaim(c *gin.Context) {
	poll, _ := strings.CutPrefix(c.GetHeader("Authorization"), "Bearer ")
	ctx := c.Request.Context()
	claimed, err := a.TV.Claim(ctx, poll, func(userID int64, epoch int) (bool, error) {
		user, err := a.Users.ByID(ctx, userID)
		if errors.Is(err, auth.ErrNotFound) {
			return false, nil
		}
		if err != nil {
			return false, err
		}
		return user.SessionEpoch == epoch && !user.Banned(), nil
	})
	switch {
	case errors.Is(err, tvapi.ErrPending):
		c.JSON(http.StatusAccepted, gin.H{"status": "pending"})
	case errors.Is(err, tvapi.ErrScanned):
		c.JSON(http.StatusAccepted, gin.H{"status": "scanned"})
	case errors.Is(err, tvapi.ErrNoPairing):
		httpx.Error(c, http.StatusGone, "配对码已过期，请重新开始")
	case err != nil:
		a.fail(c, err)
	default:
		user, err := a.Users.ByID(ctx, claimed.UserID)
		if err != nil {
			a.fail(c, err)
			return
		}
		auth.Audit(c).Target(user)
		auth.Audit(c).IssuedSessionRef = auth.AuditRef(claimed.Token)
		c.JSON(http.StatusOK, gin.H{"token": claimed.Token, "sealed": claimed.Sealed, "user": gin.H{"id": user.ID, "name": user.Username}})
	}
}

// tvPairPage 是手机上的确认页：二维码打开时带着 code，也可以手动输入。加密和提交都在页面脚本里。
func (a *App) tvPairPage(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	a.render.Page(c, http.StatusOK, "tv_pair.html", gin.H{
		"Title": "连接电视", "Nav": "me", "Scripts": []string{"pages/tv-pair.js"}, "SEO": SEO{NoIndex: true},
		"Code": tvapi.NormalizeCode(c.Query("code")),
	})
}

// tvPairInfo 返回配对会话的电视名称和公钥，手机拿公钥加密订阅地址。
func (a *App) tvPairInfo(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	code := tvapi.NormalizeCode(c.Param("code"))
	pairing, err := a.TV.PairingByCode(c.Request.Context(), code, true)
	if code == "" || errors.Is(err, tvapi.ErrNoPairing) {
		httpx.Error(c, http.StatusNotFound, "没找到这个配对码，可能输错了或者已经过期，请看电视上最新的码")
		return
	}
	if err != nil {
		a.fail(c, err)
		return
	}
	if pairing.Confirmed {
		httpx.Error(c, http.StatusConflict, "这个配对码已经确认过了")
		return
	}
	c.JSON(http.StatusOK, gin.H{"device": pairing.Device, "key": pairing.TVKey, "expires_in": int(time.Until(pairing.ExpiresAt).Seconds())})
}

// tvPairConfirm 手机确认连接。sealed 是手机用电视公钥加密的订阅配置，服务器原样转交，看不到内容。
func (a *App) tvPairConfirm(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	var body struct {
		Sealed string `json:"sealed"`
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, tvapi.MaxSealedBytes+1024)
	if err := c.ShouldBindJSON(&body); err != nil || len(body.Sealed) > tvapi.MaxSealedBytes {
		httpx.Error(c, http.StatusBadRequest, "请求格式不正确")
		return
	}
	user := auth.Current(c)
	err := a.TV.Confirm(c.Request.Context(), tvapi.NormalizeCode(c.Param("code")), user.ID, user.SessionEpoch, body.Sealed)
	switch {
	case errors.Is(err, tvapi.ErrNoPairing):
		httpx.Error(c, http.StatusNotFound, "配对码已经过期，请看电视上最新的码")
	case errors.Is(err, tvapi.ErrConfirmed):
		httpx.Error(c, http.StatusConflict, "这个配对码已经确认过了")
	case err != nil:
		a.fail(c, err)
	default:
		c.JSON(http.StatusOK, gin.H{"ok": true})
	}
}

// tvAuth 校验电视凭证，把用户放进请求上下文（auth.Current 照常可用）。
func (a *App) tvAuth(c *gin.Context) {
	token, _ := strings.CutPrefix(c.GetHeader("Authorization"), "Bearer ")
	userID, epoch, err := a.TV.Authenticate(c.Request.Context(), token, clientVersion(c))
	if errors.Is(err, tvapi.ErrNoToken) {
		httpx.Error(c, http.StatusUnauthorized, "电视还没有登录，或者登录已经失效")
		return
	}
	if err != nil {
		a.fail(c, err)
		return
	}
	user, err := a.Users.ByID(c.Request.Context(), userID)
	if errors.Is(err, auth.ErrNotFound) || (err == nil && (user.SessionEpoch != epoch || user.Banned())) {
		httpx.Error(c, http.StatusUnauthorized, "登录已经失效（改过密码，或者账号被限制了），请重新扫码")
		return
	}
	if err != nil {
		a.fail(c, err)
		return
	}
	c.Set("user", user)
	c.Set("tvToken", token)
	c.Next()
}

func (a *App) tvMe(c *gin.Context) {
	user := auth.Current(c)
	sub, err := a.Vault.Subscription(c.Request.Context(), user.ID)
	if err != nil {
		a.fail(c, err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"id": user.ID, "name": user.Username, "ad_skip": user.AdSkipEnabled, "subscription_migrated": sub != nil, "subscription": sub})
}

func (a *App) tvLogout(c *gin.Context) {
	if err := a.TV.Revoke(c.Request.Context(), c.GetString("tvToken")); err != nil {
		a.fail(c, err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"ok": true})
}

// tvRevokeAll 设置页「退出所有电视」：删掉这个账号的全部电视凭证，电视下次开机要重新扫码。
func (a *App) tvRevokeAll(c *gin.Context) {
	if err := a.TV.RevokeAll(c.Request.Context(), auth.Current(c).ID); err != nil {
		c.Error(err)
		settingsDone(c, "tv", "failed")
		return
	}
	settingsDone(c, "tv", "")
}

// tvAppPage 是电视版的介绍和安装教程，谁都能看。下载按钮来自版本说明文件（tv_update.go），没有时显示「即将推出」。
func (a *App) tvAppPage(c *gin.Context) {
	seo := a.pageSEO("/tv/app", a.Config.SiteName+"电视版：装在安卓电视和电视盒子上，手机扫码登录，播放源和观看进度一起同步，自动找片源、跳过广告。支持 Android 6.0 以上，附 U 盘、手机传文件、adb 三种安装方法。")
	seo.Title, seo.Keywords = "电视版 - 安卓电视、电视盒子安装教程", []string{"电视版", "电视盒子", "安卓电视", "TV 版", "APK 下载"}
	data := gin.H{
		"Title": "电视版", "Nav": "me", "Bare": auth.Current(c) == nil, "Scripts": []string{"pages/tv-app.js"}, "SEO": seo,
	}
	if v := a.readTVVersion(); v != nil {
		data["Release"] = v
	}
	if user := auth.Current(c); user != nil {
		devices, err := a.TV.Devices(c.Request.Context(), user.ID)
		if err != nil {
			a.fail(c, err)
			return
		}
		data["TVDevices"] = devices
	}
	a.render.Page(c, http.StatusOK, "tv_app.html", data)
}
