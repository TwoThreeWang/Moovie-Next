package app

import (
	"io"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
)

const tvDownloadPrefix = "/tv/download/"

// 对应 .github/workflows/tv-android.yml 的标签和附件命名规则。
var tvReleaseVersion = regexp.MustCompile(`^[0-9]+\.[0-9]+\.[0-9]+$`)

// GitHub 会把 Release 请求重定向到带临时签名的附件地址。只在服务端跟随跳转。
func tvAssetRedirect(req *http.Request, via []*http.Request) error {
	if len(via) <= 3 && req.URL.Scheme == "https" && req.URL.User == nil {
		switch req.URL.Host {
		case "release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com":
			return nil
		}
	}
	return http.ErrUseLastResponse
}

// tvDownload 只代理本仓库指定版本的 APK。网页和电视仍按 tv-version.json 的 apk_url 下载。
func (a *App) tvDownload(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	version := c.Param("version")
	if len(version) > 48 || !tvReleaseVersion.MatchString(version) {
		c.Status(http.StatusBadRequest)
		return
	}
	filename := "moovie-tv-" + version + ".apk"
	target := "https://github.com/TwoThreeWang/Moovie-Next/releases/download/tv-v" + version + "/" + filename
	req, err := http.NewRequestWithContext(c.Request.Context(), c.Request.Method, target, nil)
	if err != nil {
		c.Status(http.StatusInternalServerError)
		return
	}
	req.Header.Set("Accept-Encoding", "identity")
	if r := c.GetHeader("Range"); r != "" && req.Method == http.MethodGet {
		// 只转发单段续传请求，避免把 multipart 响应当成 APK。
		if !strings.HasPrefix(r, "bytes=") || strings.Contains(r, ",") {
			c.Status(http.StatusBadRequest)
			return
		}
		req.Header.Set("Range", r)
		if validator := c.GetHeader("If-Range"); validator != "" {
			req.Header.Set("If-Range", validator)
		}
	}

	client := http.Client{Transport: a.httpClient.Transport, Timeout: 10 * time.Minute, CheckRedirect: tvAssetRedirect}
	resp, err := client.Do(req)
	if err != nil {
		c.Status(http.StatusBadGateway)
		return
	}
	defer resp.Body.Close()
	switch resp.StatusCode {
	case http.StatusNotFound, http.StatusRequestedRangeNotSatisfiable:
		c.Header("Content-Range", resp.Header.Get("Content-Range"))
		c.Status(resp.StatusCode)
		return
	case http.StatusOK, http.StatusPartialContent:
	default:
		c.Status(http.StatusBadGateway)
		return
	}

	const apkType = "application/vnd.android.package-archive"
	mediaType, _, _ := strings.Cut(resp.Header.Get("Content-Type"), ";")
	if mediaType != apkType && mediaType != "application/octet-stream" {
		c.Status(http.StatusBadGateway)
		return
	}
	for _, name := range []string{"Accept-Ranges", "Content-Range", "ETag", "Last-Modified"} {
		c.Header(name, resp.Header.Get(name))
	}
	if resp.ContentLength >= 0 {
		c.Header("Content-Length", strconv.FormatInt(resp.ContentLength, 10))
		c.Header("Cache-Control", "public, max-age=86400, no-transform")
	}
	c.Header("Content-Type", apkType)
	c.Header("Content-Disposition", `attachment; filename="`+filename+`"`)
	c.Status(resp.StatusCode)
	if req.Method == http.MethodGet {
		if _, err := io.Copy(c.Writer, resp.Body); err != nil && c.Request.Context().Err() == nil {
			a.Log.Warn("电视安装包传输中断", "version", version, "error", err)
		}
	}
}
