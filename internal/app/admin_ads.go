package app

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"mime"
	"net/http"
	"net/url"
	"path"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gin-gonic/gin"

	"moovie/internal/ads"
	"moovie/internal/auth"
	"moovie/internal/httpx"
)

const (
	maxCardImageBytes  = ads.MaxImageBytes
	cardImageCacheTTL  = 5 * time.Minute
	cardImageFailTTL   = time.Minute
	cardImageFetchWait = 10 * time.Second
)

// 仅在展示 ExoClick 横幅的页面允许广告脚本和广告商的 HTTPS 框架素材。
func allowExoclickAds(c *gin.Context) {
	policy := c.Writer.Header().Get("Content-Security-Policy")
	policy = strings.Replace(policy, "script-src 'self'", "script-src 'self' https://a.magsrv.com", 1)
	c.Header("Content-Security-Policy", policy+"; frame-src 'self' https:")
	c.Next()
}

// sideCardView 为模板补充经过站内中性路径代理后的图片地址，避开广告拦截插件对类名和图片 URL 的过滤。
type sideCardView struct {
	ads.Ad
	Src string
}

func sideCardViews(list []ads.Ad) []sideCardView {
	if len(list) == 0 {
		return nil
	}
	out := make([]sideCardView, len(list))
	for i, ad := range list {
		out[i] = sideCardView{Ad: ad, Src: sideCardSrc(ad)}
	}
	return out
}

func sideCardSrc(ad ads.Ad) string {
	if ad.Kind != "image" || ad.ImageURL == "" {
		return ""
	}
	if strings.HasPrefix(ad.ImageURL, "https://") || strings.HasPrefix(ad.ImageURL, "/static/") || ads.IsManagedImage(ad.ImageURL) {
		return "/media-img/" + strconv.FormatInt(ad.ID, 10) + "?v=" + sideCardVersion(ad.ImageURL)
	}
	return ad.ImageURL
}

func sideCardVersion(raw string) string {
	sum := sha256.Sum256([]byte(raw))
	return hex.EncodeToString(sum[:4])
}

type cachedCardImage struct {
	data        []byte
	contentType string
	expires     time.Time
	failed      bool
}

type cardImageCache struct {
	mu    sync.Mutex
	items map[string]cachedCardImage
}

func newCardImageCache() *cardImageCache {
	return &cardImageCache{items: map[string]cachedCardImage{}}
}

// adminAds 是广告设置页：播放页弹幕下方、详情页信息下方共用的广告位，可以有多条，竖着往下排，每条高 60px。
func (a *App) adminAds(c *gin.Context) {
	a.renderAdminAds(c, nil, ads.Ad{Slot: ads.Sidebar, Kind: "image", Enabled: true}, "", 0)
}

// renderAdminAds 显示广告列表和添加表单。表单填错时 errorFor 是出错的那条（0 表示新加的那条），
// 那一条显示刚填的内容和错误，别的照常。
func (a *App) renderAdminAds(c *gin.Context, edited *ads.Ad, draft ads.Ad, message string, errorFor int64) {
	list, err := a.Ads.List(c.Request.Context(), ads.Sidebar)
	if err != nil {
		a.fail(c, err)
		return
	}
	views := sideCardViews(list)
	images, err := a.Ads.ListImages(c.Request.Context())
	if err != nil {
		a.fail(c, err)
		return
	}
	if edited != nil {
		for i := range views {
			if views[i].ID == edited.ID {
				views[i] = sideCardView{Ad: *edited}
				if strings.HasPrefix(edited.ImageURL, "https://") || strings.HasPrefix(edited.ImageURL, "/") {
					views[i].Src = edited.ImageURL
				}
			}
		}
	}
	community := a.communitySettings(c.Request.Context())
	a.adminPage(c, "admin_ads.html", "广告", "ads", gin.H{"Ads": views, "Images": images, "Draft": draft, "Community": community, "Error": message, "ErrorFor": errorFor,
		"Scripts": []string{"pages/admin-ads.js"}})
}

func (a *App) adFromForm(c *gin.Context) ads.Ad {
	position, _ := strconv.Atoi(strings.TrimSpace(c.PostForm("position")))
	imageURL := c.PostForm("image_url")
	// 管理员从地址栏复制本站图片的完整地址时，也按站内素材保存和检查引用。
	if parsed, err := url.Parse(strings.TrimSpace(imageURL)); err == nil && parsed.Host != "" && parsed.User == nil &&
		(parsed.Scheme == "https" || parsed.Scheme == "http") && ads.IsManagedImage(path.Clean(parsed.Path)) {
		site, _ := url.Parse(a.Config.SiteURL)
		if strings.EqualFold(parsed.Host, c.Request.Host) || (site != nil && strings.EqualFold(parsed.Host, site.Host)) {
			imageURL = path.Clean(parsed.Path)
		}
	}
	return ads.Ad{
		Slot: ads.Sidebar, Position: position, Enabled: c.PostForm("enabled") == "on", Kind: c.PostForm("kind"),
		ImageURL: imageURL, Text: c.PostForm("text"), Link: c.PostForm("link"),
	}
}

func (a *App) adminAdCreate(c *gin.Context) {
	ad := a.adFromForm(c)
	id, err := a.Ads.Create(c.Request.Context(), ad)
	if err != nil {
		if isAdInputError(err) {
			auth.Audit(c).Reason = "invalid_ad"
			ads.Normalize(&ad)
			a.renderAdminAds(c, nil, ad, err.Error(), 0)
			return
		}
		a.fail(c, err)
		return
	}
	auth.Audit(c).ObjectID = id
	adminBack(c, "/admin/ads", "已添加")
}

func (a *App) adminAdUpdate(c *gin.Context) {
	id, ok := httpx.ParamID(c, "id")
	if !ok {
		return
	}
	ad := a.adFromForm(c)
	ad.ID = id
	if err := a.Ads.Update(c.Request.Context(), ad); err != nil {
		if isAdInputError(err) {
			auth.Audit(c).Reason = "invalid_ad"
			ads.Normalize(&ad)
			a.renderAdminAds(c, &ad, ads.Ad{Slot: ads.Sidebar, Kind: "image", Enabled: true}, err.Error(), id)
			return
		}
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/ads", "已保存")
}

func (a *App) adminAdDelete(c *gin.Context) {
	id, ok := httpx.ParamID(c, "id")
	if !ok {
		return
	}
	if err := a.Ads.Delete(c.Request.Context(), ads.Sidebar, id); err != nil && !errors.Is(err, ads.ErrNotFound) {
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/ads", "已删除")
}

// isAdInputError 区分"填错了"（给管理员看）和数据库出错（按服务器错误处理）。
func isAdInputError(err error) bool {
	var input *ads.InputError
	return errors.As(err, &input) || errors.Is(err, ads.ErrNotFound)
}

// sidePickImage 用站内中性路径输出侧栏图片，避免浏览器因外链域名或 URL 关键字在网络层拦截图片。
func (a *App) sidePickImage(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	id, err := strconv.ParseInt(c.Param("id"), 10, 64)
	if err != nil || id <= 0 {
		c.Status(http.StatusNotFound)
		return
	}
	ctx := c.Request.Context()
	var found *ads.Ad
	for _, item := range a.Ads.Current(ctx, ads.Sidebar) {
		if item.ID == id {
			copyItem := item
			found = &copyItem
			break
		}
	}
	if found == nil {
		if user := auth.Current(c); user != nil && user.IsAdmin() {
			if list, err := a.Ads.List(ctx, ads.Sidebar); err == nil {
				for _, item := range list {
					if item.ID == id {
						copyItem := item
						found = &copyItem
						break
					}
				}
			}
		}
	}
	if found == nil || found.Kind != "image" || found.ImageURL == "" {
		c.Status(http.StatusNotFound)
		return
	}

	var (
		data        []byte
		contentType string
	)
	switch {
	case ads.IsManagedImage(found.ImageURL):
		data, contentType, err = a.Ads.ReadImage(ctx, found.ImageURL)
		if errors.Is(err, ads.ErrImageNotFound) {
			c.Status(http.StatusNotFound)
			return
		}
		if err != nil {
			a.fail(c, err)
			return
		}
	case strings.HasPrefix(found.ImageURL, "/static/"):
		rel := path.Clean(strings.TrimPrefix(found.ImageURL, "/static/"))
		if rel == "." || rel == ".." || strings.HasPrefix(rel, "../") {
			c.Status(http.StatusNotFound)
			return
		}
		data, err = fs.ReadFile(a.staticFS(), rel)
		if err != nil {
			c.Status(http.StatusNotFound)
			return
		}
		contentType = detectCardImageType(rel, "", data)
	case strings.HasPrefix(found.ImageURL, "https://"):
		data, contentType, err = a.fetchCardImage(ctx, found.ImageURL)
		if err != nil {
			c.Status(http.StatusBadGateway)
			return
		}
	default:
		c.Status(http.StatusNotFound)
		return
	}

	if !strings.HasPrefix(contentType, "image/") {
		c.Status(http.StatusBadGateway)
		return
	}
	c.Header("Content-Type", contentType)
	c.Header("X-Content-Type-Options", "nosniff")
	c.Header("Content-Security-Policy", "default-src 'none'")
	sum := sha256.Sum256(data)
	etag := `"` + hex.EncodeToString(sum[:16]) + `"`
	c.Header("ETag", etag)
	if !found.Visible() {
		c.Header("Cache-Control", "private, no-store")
	} else if c.Query("v") == sideCardVersion(found.ImageURL) {
		c.Header("Cache-Control", "public, max-age=86400")
	} else {
		c.Header("Cache-Control", "public, max-age=300")
	}
	for _, tag := range strings.Split(c.GetHeader("If-None-Match"), ",") {
		if tag = strings.TrimSpace(tag); tag == "*" || strings.TrimPrefix(tag, "W/") == etag {
			c.Status(http.StatusNotModified)
			return
		}
	}
	c.Header("Content-Length", fmt.Sprint(len(data)))
	c.Status(http.StatusOK)
	if c.Request.Method == http.MethodHead {
		return
	}
	_, _ = c.Writer.Write(data)
}

func (a *App) fetchCardImage(ctx context.Context, rawURL string) ([]byte, string, error) {
	now := time.Now()
	a.cardImages.mu.Lock()
	entry, ok := a.cardImages.items[rawURL]
	a.cardImages.mu.Unlock()
	if ok && now.Before(entry.expires) {
		if entry.failed {
			return nil, "", errors.New("image unavailable")
		}
		return entry.data, entry.contentType, nil
	}

	fetchCtx, cancel := context.WithTimeout(ctx, cardImageFetchWait)
	defer cancel()
	req, err := http.NewRequestWithContext(fetchCtx, http.MethodGet, rawURL, nil)
	if err != nil {
		return nil, "", err
	}
	req.Header.Set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
	req.Header.Set("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
	resp, err := a.httpClient.Do(req)
	if err != nil {
		a.cacheCardFailure(rawURL)
		return nil, "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		a.cacheCardFailure(rawURL)
		return nil, "", fmt.Errorf("status %d", resp.StatusCode)
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, maxCardImageBytes+1))
	if err != nil || len(data) == 0 || len(data) > maxCardImageBytes {
		a.cacheCardFailure(rawURL)
		return nil, "", errors.New("invalid image body")
	}
	contentType := detectCardImageType(rawURL, resp.Header.Get("Content-Type"), data)
	if !strings.HasPrefix(contentType, "image/") {
		a.cacheCardFailure(rawURL)
		return nil, "", errors.New("not an image")
	}
	a.cardImages.mu.Lock()
	if len(a.cardImages.items) > 32 {
		a.cardImages.items = map[string]cachedCardImage{}
	}
	a.cardImages.items[rawURL] = cachedCardImage{data: data, contentType: contentType, expires: time.Now().Add(cardImageCacheTTL)}
	a.cardImages.mu.Unlock()
	return data, contentType, nil
}

func (a *App) cacheCardFailure(rawURL string) {
	a.cardImages.mu.Lock()
	if len(a.cardImages.items) > 32 {
		a.cardImages.items = map[string]cachedCardImage{}
	}
	a.cardImages.items[rawURL] = cachedCardImage{failed: true, expires: time.Now().Add(cardImageFailTTL)}
	a.cardImages.mu.Unlock()
}

func detectCardImageType(name, header string, data []byte) string {
	if mediaType, _, err := mime.ParseMediaType(header); err == nil && strings.HasPrefix(mediaType, "image/") {
		return mediaType
	}
	if ext := path.Ext(strings.SplitN(name, "?", 2)[0]); ext != "" {
		if byExt := mime.TypeByExtension(ext); strings.HasPrefix(byExt, "image/") {
			if mediaType, _, err := mime.ParseMediaType(byExt); err == nil {
				return mediaType
			}
		}
	}
	return http.DetectContentType(data)
}
