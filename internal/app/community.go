package app

import (
	"context"
	"net/url"
	"strings"

	"github.com/gin-gonic/gin"

	"moovie/internal/ads"
	"moovie/internal/auth"
)

const (
	settingWeChatGroupQR   = "wechat_group_qr"
	settingWeChatGroupNote = "wechat_group_note"
	settingTGGroupURL      = "tg_group_url"

	defaultTGGroupURL      = "https://t.me/+gkAu28AMZS1lOGY1"
	defaultWeChatGroupNote = "微信扫码加入交流群，一起聊好片、分享片单、反馈问题。"
)

// communitySettings 是后台可配置的交流群入口信息。
type communitySettings struct {
	WeChatQR   string
	WeChatNote string
	TGURL      string
}

func (s communitySettings) NoteOrDefault() string {
	if strings.TrimSpace(s.WeChatNote) != "" {
		return s.WeChatNote
	}
	return defaultWeChatGroupNote
}

func (s communitySettings) HasAny() bool {
	return s.WeChatQR != "" || s.TGURL != ""
}

func (a *App) communitySettings(ctx context.Context) communitySettings {
	out := communitySettings{TGURL: defaultTGGroupURL}
	rows, err := a.Pool.Query(ctx, `SELECT key, value FROM site_settings WHERE key = ANY($1::text[])`,
		[]string{settingWeChatGroupQR, settingWeChatGroupNote, settingTGGroupURL})
	if err != nil {
		return out
	}
	defer rows.Close()
	for rows.Next() {
		var k, v string
		if rows.Scan(&k, &v) != nil {
			continue
		}
		switch k {
		case settingWeChatGroupQR:
			out.WeChatQR = strings.TrimSpace(v)
		case settingWeChatGroupNote:
			out.WeChatNote = strings.TrimSpace(v)
		case settingTGGroupURL:
			out.TGURL = strings.TrimSpace(v)
		}
	}
	return out
}

func validateCommunityURL(raw string, allowLocalImage bool) (string, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return "", nil
	}
	if len(raw) > 2000 {
		return "", errBadInput("链接太长了")
	}
	if allowLocalImage && (ads.IsManagedImage(raw) || strings.HasPrefix(raw, "/static/")) {
		return raw, nil
	}
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Scheme != "https" || parsed.Host == "" {
		if allowLocalImage {
			return "", errBadInput("二维码图片链接必须是 https:// 链接或本站素材库地址")
		}
		return "", errBadInput("群链接必须是 https:// 开头")
	}
	return parsed.String(), nil
}

type badInputError string

func (e badInputError) Error() string { return string(e) }
func errBadInput(msg string) error    { return badInputError(msg) }

func (a *App) adminCommunitySave(c *gin.Context) {
	qr, err := validateCommunityURL(c.PostForm("image_url"), true)
	if err != nil {
		a.renderAdminAdsWithCommunityError(c, err.Error(), c.PostForm("image_url"), c.PostForm("wechat_note"), c.PostForm("tg_url"))
		return
	}
	tg, err := validateCommunityURL(c.PostForm("tg_url"), false)
	if err != nil {
		a.renderAdminAdsWithCommunityError(c, err.Error(), qr, c.PostForm("wechat_note"), c.PostForm("tg_url"))
		return
	}
	note := strings.TrimSpace(c.PostForm("wechat_note"))
	if rs := []rune(note); len(rs) > 120 {
		note = string(rs[:120])
	}
	ctx := c.Request.Context()
	pairs := [][2]string{
		{settingWeChatGroupQR, qr},
		{settingWeChatGroupNote, note},
		{settingTGGroupURL, tg},
	}
	for _, p := range pairs {
		if _, err := a.Pool.Exec(ctx, `INSERT INTO site_settings (key, value, updated_at) VALUES ($1, $2, now())
ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_at = now()`, p[0], p[1]); err != nil {
			a.fail(c, err)
			return
		}
	}
	adminBackTo(c, "/admin/ads", "交流群设置已保存", "community-settings")
}

func (a *App) renderAdminAdsWithCommunityError(c *gin.Context, msg, qr, note, tg string) {
	auth.Audit(c).Reason = "invalid_community"
	list, err := a.Ads.List(c.Request.Context(), ads.Sidebar)
	if err != nil {
		a.fail(c, err)
		return
	}
	images, err := a.Ads.ListImages(c.Request.Context())
	if err != nil {
		a.fail(c, err)
		return
	}
	draft := ads.Ad{Slot: ads.Sidebar, Kind: "image", Enabled: true}
	community := communitySettings{WeChatQR: qr, WeChatNote: note, TGURL: tg}
	a.adminPage(c, "admin_ads.html", "广告", "ads", gin.H{
		"Ads": sideCardViews(list), "Images": images, "Draft": draft,
		"Community": community, "CommunityError": msg,
		"Scripts": []string{"pages/admin-ads.js"},
	})
}

func (a *App) isCommunityImageInUse(ctx context.Context, imageURL string) bool {
	if !ads.IsManagedImage(imageURL) {
		return false
	}
	var current string
	err := a.Pool.QueryRow(ctx, `SELECT value FROM site_settings WHERE key = $1`, settingWeChatGroupQR).Scan(&current)
	return err == nil && current != "" && current == imageURL
}
