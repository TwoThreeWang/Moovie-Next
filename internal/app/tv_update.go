package app

// 电视版的自动更新（tv/README.md 3.2 第 7 条）：盒子上一般没有应用商店，电视自己检查新版本、下载安装包、调起系统安装器。
//
// 发新版时把安装包放到能下载的地方，再改 TV_VERSION_FILE 指向的 JSON 文件（默认 data/tv-version.json），不用重启：
//
//	{"version_code": 12, "version_name": "0.2.0", "apk_url": "https://.../moovie-tv-0.2.0.apk",
//	 "sha256": "安装包的 SHA-256（十六进制）", "min_version_code": 0, "notes": "这一版改了什么"}
//
// min_version_code 是还能用的最低版本：比它低的电视会显示「需要升级」，不升级不能继续用（接口改了、旧版有严重问题时才填）。
// 文件不存在时返回空对象，电视当作没有更新。

import (
	"encoding/json"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/gin-gonic/gin"
)

type tvVersion struct {
	VersionCode    int    `json:"version_code"`
	VersionName    string `json:"version_name"`
	APKURL         string `json:"apk_url"`
	SHA256         string `json:"sha256"`
	MinVersionCode int    `json:"min_version_code"`
	Notes          string `json:"notes"`
}

type tvVersionCache struct {
	mu      sync.Mutex
	value   *tvVersion
	modTime time.Time
}

// readTVVersion 读版本说明：每次只看一下文件的修改时间（很便宜），变了才重新读。格式不对时当作没有（记一条日志）。
func (a *App) readTVVersion() *tvVersion {
	cache := &a.tvVersion
	cache.mu.Lock()
	defer cache.mu.Unlock()
	info, err := os.Stat(a.Config.TVVersionFile)
	if err != nil {
		cache.value, cache.modTime = nil, time.Time{}
		return nil
	}
	if info.ModTime().Equal(cache.modTime) {
		return cache.value
	}
	cache.modTime = info.ModTime()
	body, err := os.ReadFile(a.Config.TVVersionFile)
	var v tvVersion
	if err == nil {
		err = json.Unmarshal(body, &v)
	}
	if err != nil || v.VersionCode <= 0 || !strings.HasPrefix(v.APKURL, "https://") || len(v.SHA256) != 64 {
		a.Log.Warn("电视版本说明文件格式不对，当作没有更新", "file", a.Config.TVVersionFile, "error", err)
		cache.value = nil
		return nil
	}
	v.SHA256 = strings.ToLower(v.SHA256)
	cache.value = &v
	return &v
}

// tvVersionAPI 不用登录：扫码页上也要能提示升级。
func (a *App) tvVersionAPI(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	if v := a.readTVVersion(); v != nil {
		c.JSON(http.StatusOK, v)
		return
	}
	c.JSON(http.StatusOK, gin.H{})
}
