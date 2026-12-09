package app_test

import (
	"compress/gzip"
	"context"
	"io"
	"io/fs"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"

	"moovie/internal/ads"
	"moovie/internal/config"
	"moovie/internal/media"
	"moovie/web"
)

func TestAssetVersionStableAndImmutableScripts(t *testing.T) {
	s1 := newSite(t)
	s2 := newSite(t)

	home1 := s1.get("/")
	home2 := s2.get("/")
	reBodyV := regexp.MustCompile(`<body\b[^>]*\bdata-v="([0-9a-f]{16})"`)
	m1 := reBodyV.FindStringSubmatch(home1.body)
	m2 := reBodyV.FindStringSubmatch(home2.body)
	if m1 == nil || m2 == nil {
		t.Fatalf("body should contain 16-char data-v attribute, got status %d/%d", home1.status, home2.status)
	}
	assetV := m1[1]
	if m2[1] != assetV {
		t.Fatalf("assetV should stay identical across App restarts: %q vs %q", assetV, m2[1])
	}
	mustContain(t, home1, "/static/vendor/htmx-1.9.10.min.js", "/static/js/app.js?v="+assetV)

	sw := s1.get("/sw.js")
	if sw.status != http.StatusOK || !strings.Contains(sw.body, "const STATIC_V = '"+assetV+"';") || !strings.Contains(sw.body, "const DEV = false;") {
		t.Fatalf("/sw.js should inject content hash %q and DEV=false: status=%d", assetV, sw.status)
	}

	for _, path := range []string{"/static/js/hls.min.js", "/static/js/focus.js"} {
		res := s1.get(path + "?v=" + assetV)
		if res.status != http.StatusOK {
			t.Fatalf("%s?v=%s status=%d", path, assetV, res.status)
		}
		if got := res.header.Get("Cache-Control"); got != "public, max-age=31536000, immutable" {
			t.Errorf("%s?v=%s Cache-Control=%q, want immutable", path, assetV, got)
		}

		old := s1.get(path + "?v=old-version")
		if old.status != http.StatusOK {
			t.Fatalf("%s?v=old-version status=%d", path, old.status)
		}
		if got := old.header.Get("Cache-Control"); got != "no-cache" || strings.Contains(got, "immutable") {
			t.Errorf("%s?v=old-version Cache-Control=%q, must be no-cache without immutable", path, got)
		}

		bare := s1.get(path)
		if bare.status != http.StatusOK || bare.header.Get("Cache-Control") != "no-cache" {
			t.Errorf("%s without v Cache-Control=%q, want no-cache", path, bare.header.Get("Cache-Control"))
		}
	}
}

func TestPageServerTimingAndGzipPreservation(t *testing.T) {
	s := newSite(t)
	id1 := s.seedMedia("36000011", "雾港", media.TypeMovie, media.Patch{"genres": []string{"悬疑"}, "rating": 8.5})
	s.seedMedia("36000012", "暗潮", media.TypeMovie, media.Patch{"genres": []string{"悬疑"}, "rating": 8.0})

	// 游客访问详情页：包含 db、detail_group(concurrent)、similar(in_group)、tpl。
	guestDetail := s.get("/m/" + itoa(id1))
	if guestDetail.status != http.StatusOK {
		t.Fatalf("guest detail status=%d", guestDetail.status)
	}
	stGuest := guestDetail.header.Get("Server-Timing")
	for _, metric := range []string{"db;dur=", `detail_group;desc="concurrent";dur=`, `similar;desc="in_group";dur=`, "tpl;dur="} {
		if !strings.Contains(stGuest, metric) {
			t.Errorf("guest detail Server-Timing %q missing %q", stGuest, metric)
		}
	}

	// Gzip 压缩响应也必须保留 Server-Timing（先完成渲染再写头）。
	req, err := http.NewRequest(http.MethodGet, s.server.URL+"/m/"+itoa(id1), nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Accept-Encoding", "gzip")
	resp, err := s.client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.Header.Get("Content-Encoding") != "gzip" {
		t.Fatalf("expected gzip Content-Encoding, got %q", resp.Header.Get("Content-Encoding"))
	}
	stGzip := resp.Header.Get("Server-Timing")
	for _, metric := range []string{"db;dur=", `detail_group;desc="concurrent";dur=`, `similar;desc="in_group";dur=`, "tpl;dur="} {
		if !strings.Contains(stGzip, metric) {
			t.Errorf("gzip detail Server-Timing %q missing %q", stGzip, metric)
		}
	}
	gz, err := gzip.NewReader(resp.Body)
	if err != nil {
		t.Fatalf("gzip reader: %v", err)
	}
	unzipped, _ := io.ReadAll(gz)
	gz.Close()
	if !strings.Contains(string(unzipped), "雾港") {
		t.Errorf("gzipped body missing title")
	}

	// HTMX 相似推荐片段：包含 db、similar、tpl。
	simPartial := s.htmx(http.MethodGet, "/api/htmx/m/"+itoa(id1)+"/similar", nil)
	if simPartial.status != http.StatusOK {
		t.Fatalf("similar partial status=%d", simPartial.status)
	}
	stSim := simPartial.header.Get("Server-Timing")
	for _, metric := range []string{"db;dur=", "similar;dur=", "tpl;dur="} {
		if !strings.Contains(stSim, metric) {
			t.Errorf("similar partial Server-Timing %q missing %q", stSim, metric)
		}
	}

	// 浏览页 /discover：包含 db 和 tpl。
	disc := s.get("/discover")
	if disc.status != http.StatusOK {
		t.Fatalf("/discover status=%d", disc.status)
	}
	stDisc := disc.header.Get("Server-Timing")
	if !strings.Contains(stDisc, "db;dur=") || !strings.Contains(stDisc, "tpl;dur=") {
		t.Errorf("/discover Server-Timing %q missing db or tpl", stDisc)
	}

	// 登录用户访问详情页：包含 db、detail_group、tpl，不触发 similar。
	s.register("evan")
	userDetail := s.get("/m/" + itoa(id1))
	if userDetail.status != http.StatusOK {
		t.Fatalf("user detail status=%d", userDetail.status)
	}
	stUser := userDetail.header.Get("Server-Timing")
	for _, metric := range []string{"db;dur=", `detail_group;desc="concurrent";dur=`, "tpl;dur="} {
		if !strings.Contains(stUser, metric) {
			t.Errorf("user detail Server-Timing %q missing %q", stUser, metric)
		}
	}
	if strings.Contains(stUser, "similar;") {
		t.Errorf("signed-in detail Server-Timing %q should not execute similar", stUser)
	}
}

func TestDetailPageConcurrentQueries(t *testing.T) {
	s := newSite(t)
	s.register("evan")

	// 种子数据：两季同系列剧集、别名、收录片单、短评、相似剧、分集、观看进度和想看标记。
	s1ID := s.seedMedia("36000101", "雾港 第一季", media.TypeTV, media.Patch{
		"season": 1, "episode_count": 2, "genres": []string{"悬疑"}, "rating": 8.6,
	})
	s.seedMedia("36000102", "雾港 第二季", media.TypeTV, media.Patch{
		"season": 2, "episode_count": 2, "genres": []string{"悬疑"}, "rating": 8.8,
	})
	s.seedMedia("36000103", "白夜", media.TypeTV, media.Patch{
		"genres": []string{"悬疑"}, "rating": 8.4,
	})
	ctx := context.Background()
	if _, err := s.app.Pool.Exec(ctx, `INSERT INTO media_aliases (media_id, alias, normalized) VALUES ($1, 'Fog Harbor S1', 'fogharbors1') ON CONFLICT DO NOTHING`, s1ID); err != nil {
		t.Fatal(err)
	}
	if _, err := s.app.Pool.Exec(ctx, `INSERT INTO media_units (media_id, season, episode, title, runtime_minutes) VALUES ($1, 1, 1, '雨夜码头', 45)`, s1ID); err != nil {
		t.Fatal(err)
	}

	// 登录态：标记看过并写短评、发布片单收录、上报播放进度。
	if r := s.htmx(http.MethodPost, "/api/library/"+itoa(s1ID)+"/watched", url.Values{"rating": {"5"}, "comment": {"第一集氛围很好"}}); r.status != http.StatusOK {
		t.Fatalf("mark watched failed: %d %s", r.status, r.body)
	}
	if r := s.json(http.MethodPost, "/api/positions", map[string]any{"items": []map[string]any{
		{"media_id": s1ID, "season": 1, "episode": 1, "position": 120, "duration": 2700, "at": time.Now().UnixMilli()},
	}}); r.status != http.StatusOK {
		t.Fatalf("position failed: %d %s", r.status, r.body)
	}
	s.seedPublishedCollection("high-score-mystery", "高分悬疑推荐", []int64{s1ID}, map[int64]string{s1ID: "必看"})

	// 登录用户详情页：校验并行读取出的进度、系列、分集、片单、别名。
	signedPage := s.get("/m/" + itoa(s1ID))
	if signedPage.status != http.StatusOK {
		t.Fatalf("signed detail failed: %d", signedPage.status)
	}
	mustContain(t, signedPage, "继续播放", "雨夜码头", "雾港 第二季", "高分悬疑推荐", "Fog Harbor S1")

	// 游客访问详情页：校验并行读取出的短评、相似推荐、片单、系列。
	guest := s.browser()
	guestPage := s.do(guest, http.MethodGet, "/m/"+itoa(s1ID), nil, nil)
	if guestPage.status != http.StatusOK {
		t.Fatalf("guest detail failed: %d", guestPage.status)
	}
	mustContain(t, guestPage, "第一集氛围很好", "雾港 第二季", "高分悬疑推荐", "相似推荐", "白夜")
}

func TestDetailPageRequiredFailureDoesNotTriggerViewed(t *testing.T) {
	s := newSite(t)
	s.register("evan")
	ctx := context.Background()

	// 未补全/未同步的作品：一旦调用 Ingest.Viewed 就会写入 jobs 表。
	id, _, err := s.app.Media.EnsureDouban(ctx, "36000999", nil)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.app.Pool.Exec(ctx, `DELETE FROM jobs`); err != nil {
		t.Fatal(err)
	}
	adID, err := s.app.Ads.Create(ctx, ads.Ad{Slot: ads.Sidebar, Position: 1, Enabled: true, Kind: "text", Text: "侧栏广告"})
	if err != nil {
		t.Fatal(err)
	}

	// 让必需查询 Media.Units 失败（修改列名而非改表名，避免 search_path 回退到 public.media_units），模拟 errgroup 取消。
	if _, err := s.app.Pool.Exec(ctx, `ALTER TABLE media_units RENAME COLUMN title TO title_broken`); err != nil {
		t.Fatal(err)
	}
	restored := false
	restore := func() {
		if !restored {
			_, _ = s.app.Pool.Exec(ctx, `ALTER TABLE media_units RENAME COLUMN title_broken TO title`)
			restored = true
		}
	}
	t.Cleanup(restore)

	res := s.get("/m/" + itoa(id))
	if res.status != http.StatusInternalServerError {
		t.Fatalf("必需查询失败时应返回 500，实际 %d", res.status)
	}
	var jobCount int
	if err := s.app.Pool.QueryRow(ctx, `SELECT count(*) FROM jobs WHERE subject = $1`, itoa(id)).Scan(&jobCount); err != nil {
		t.Fatal(err)
	}
	if jobCount != 0 {
		t.Fatalf("必需查询失败时不得调用 Ingest.Viewed 写入补全任务，实际 jobs=%d", jobCount)
	}

	restore()

	// errgroup 取消后，不得把空/失败结果写入 30s 广告缓存。
	if got := s.app.Ads.Current(ctx, ads.Sidebar); len(got) != 1 || got[0].ID != adID {
		t.Fatalf("errgroup 取消后 Ads.Current 缓存被污染: %+v", got)
	}

	// 恢复正常后再次访问详情页，才允许写入补全任务。
	okRes := s.get("/m/" + itoa(id))
	if okRes.status != http.StatusOK {
		t.Fatalf("恢复后详情页应返回 200，实际 %d", okRes.status)
	}
	if err := s.app.Pool.QueryRow(ctx, `SELECT count(*) FROM jobs WHERE subject = $1`, itoa(id)).Scan(&jobCount); err != nil {
		t.Fatal(err)
	}
	if jobCount == 0 {
		t.Fatalf("必需查询全部成功后应由 Ingest.Viewed 写入补全任务")
	}
}

func TestHTMXEmptyAndErrorServerTiming(t *testing.T) {
	s := newSite(t)
	s.register("evan")

	// 无相似作品的条目 -> /api/htmx/m/:id/similar 返回 200 空响应，必须带 Server-Timing。
	soloID := s.seedMedia("36000201", "孤星", media.TypeMovie, media.Patch{"genres": []string{"纪录片"}})
	emptySim := s.htmx(http.MethodGet, "/api/htmx/m/"+itoa(soloID)+"/similar", nil)
	if emptySim.status != http.StatusOK || emptySim.body != "" {
		t.Fatalf("空相似推荐应返回 200 空体，实际 %d %q", emptySim.status, emptySim.body)
	}
	if st := emptySim.header.Get("Server-Timing"); !strings.Contains(st, "db;dur=") || !strings.Contains(st, "similar;dur=") {
		t.Errorf("HTMX 空相似推荐缺少 Server-Timing: %q", st)
	}

	// 空片单行 -> 200 空体 + Cache-Control: no-store + Server-Timing。
	emptyCols := s.htmx(http.MethodGet, "/api/htmx/row/collections", nil)
	if emptyCols.status != http.StatusOK || emptyCols.body != "" || emptyCols.header.Get("Cache-Control") != "no-store" {
		t.Fatalf("空片单行响应异常: %d %q cc=%q", emptyCols.status, emptyCols.body, emptyCols.header.Get("Cache-Control"))
	}
	if st := emptyCols.header.Get("Server-Timing"); !strings.Contains(st, "db;dur=") {
		t.Errorf("HTMX 空片单行缺少 Server-Timing: %q", st)
	}

	// 空搜索词 -> 200 空体 + Server-Timing。
	emptySearch := s.htmx(http.MethodGet, "/api/htmx/search?q=", nil)
	if emptySearch.status != http.StatusOK || emptySearch.body != "" {
		t.Fatalf("空搜索词响应异常: %d %q", emptySearch.status, emptySearch.body)
	}
	if st := emptySearch.header.Get("Server-Timing"); !strings.Contains(st, "app;dur=") {
		t.Errorf("HTMX 空搜索词缺少 Server-Timing: %q", st)
	}

	// 已补全的条目轮询 ready -> 200 + HX-Refresh + Server-Timing。
	readyOK := s.htmx(http.MethodGet, "/api/htmx/m/"+itoa(soloID)+"/ready", nil)
	if readyOK.status != http.StatusOK || readyOK.header.Get("HX-Refresh") != "true" {
		t.Fatalf("readyOK 异常: %d hx=%q", readyOK.status, readyOK.header.Get("HX-Refresh"))
	}
	if st := readyOK.header.Get("Server-Timing"); !strings.Contains(st, "db;dur=") {
		t.Errorf("HTMX ready 200 空体缺少 Server-Timing: %q", st)
	}

	// HTMX 错误响应：404 / 400 均保留原有状态码、Cache-Control 并携带 Server-Timing。
	notFoundSim := s.htmx(http.MethodGet, "/api/htmx/m/999999/similar", nil)
	if notFoundSim.status != http.StatusNotFound || notFoundSim.header.Get("Cache-Control") != "no-store" {
		t.Fatalf("HTMX 404 异常: %d cc=%q", notFoundSim.status, notFoundSim.header.Get("Cache-Control"))
	}
	if st := notFoundSim.header.Get("Server-Timing"); !strings.Contains(st, "db;dur=") {
		t.Errorf("HTMX 404 缺少 Server-Timing: %q", st)
	}

	badIDSim := s.htmx(http.MethodGet, "/api/htmx/m/abc/similar", nil)
	if badIDSim.status != http.StatusBadRequest || badIDSim.header.Get("Cache-Control") != "no-store" {
		t.Fatalf("HTMX 400 异常: %d cc=%q", badIDSim.status, badIDSim.header.Get("Cache-Control"))
	}
	if st := badIDSim.header.Get("Server-Timing"); !strings.Contains(st, "app;dur=") {
		t.Errorf("HTMX 400 缺少 Server-Timing: %q", st)
	}

	badChart := s.htmx(http.MethodGet, "/api/htmx/row/chart/invalid", nil)
	if badChart.status != http.StatusNotFound || badChart.header.Get("Server-Timing") == "" {
		t.Fatalf("HTMX 404 rowChart 异常: %d st=%q", badChart.status, badChart.header.Get("Server-Timing"))
	}

	badDiscover := s.htmx(http.MethodGet, "/api/htmx/discover?type=invalid", nil)
	if badDiscover.status != http.StatusNotFound || badDiscover.header.Get("Server-Timing") == "" {
		t.Fatalf("HTMX 404 discoverMore 异常: %d st=%q", badDiscover.status, badDiscover.header.Get("Server-Timing"))
	}

	readyMissing := s.htmx(http.MethodGet, "/api/htmx/m/999999/ready", nil)
	if readyMissing.status != http.StatusNotFound || !strings.Contains(readyMissing.header.Get("Server-Timing"), "db;dur=") {
		t.Fatalf("HTMX 404 mediaReady 异常: %d st=%q", readyMissing.status, readyMissing.header.Get("Server-Timing"))
	}
}

func TestServerTimingBaselineMetrics(t *testing.T) {
	s := newSite(t)
	s.register("evan")
	s.seedMedia("36000301", "热映电影", media.TypeMovie, media.Patch{"rating": 8.9})

	// 1) 榜单缓存：首次 miss 记 db，再次 hit 记 cache;desc="hit" 且不再记 db。
	miss := s.htmx(http.MethodGet, "/api/htmx/row/chart/movie", nil)
	if miss.status != http.StatusOK {
		t.Fatalf("rowChart miss status=%d", miss.status)
	}
	stMiss := miss.header.Get("Server-Timing")
	if !strings.Contains(stMiss, "db;dur=") || strings.Contains(stMiss, "cache;") {
		t.Errorf("榜单缓存未命中应仅记 db 不记 cache: %q", stMiss)
	}

	hit := s.htmx(http.MethodGet, "/api/htmx/row/chart/movie", nil)
	if hit.status != http.StatusOK {
		t.Fatalf("rowChart hit status=%d", hit.status)
	}
	stHit := hit.header.Get("Server-Timing")
	if !strings.Contains(stHit, `cache;desc="hit";dur=`) || strings.Contains(stHit, "db;") {
		t.Errorf("榜单缓存命中应记 cache;desc=\"hit\" 且不得标为 db: %q", stHit)
	}

	// 2) 搜索：本地 DB 查询记 db，豆瓣探测耗时单独记 discover;desc="douban"。
	s.fake.Suggest["星海奇缘"] = []map[string]any{
		{"id": "36000399", "title": "星海奇缘", "year": "2026", "type": "movie", "url": "https://movie.douban.com/subject/36000399/"},
	}
	searchRes := s.htmx(http.MethodGet, "/api/htmx/search?q="+url.QueryEscape("星海奇缘"), nil)
	if searchRes.status != http.StatusOK {
		t.Fatalf("searchResults status=%d", searchRes.status)
	}
	stSearch := searchRes.header.Get("Server-Timing")
	if !strings.Contains(stSearch, "db;dur=") || !strings.Contains(stSearch, `discover;desc="douban";dur=`) {
		t.Errorf("searchResults 应拆分记录 db 与 discover;desc=\"douban\": %q", stSearch)
	}
}

func TestSWVersionTracksSiteNameWithoutChangingAssetV(t *testing.T) {
	s1 := newSiteWith(t, nil, func(c *config.Config) { c.SiteName = "影牛一号" })
	s2 := newSiteWith(t, nil, func(c *config.Config) { c.SiteName = "影牛二号" })

	reStaticV := regexp.MustCompile(`const STATIC_V = '([^']+)';`)
	reSWV := regexp.MustCompile(`const SW_VERSION = '([^']+)';`)
	reStaticCache := regexp.MustCompile(`const STATIC_CACHE = 'moovie-static-' \+ STATIC_V;`)
	reShellCache := regexp.MustCompile(`const SHELL_CACHE = 'moovie-shell-' \+ SW_VERSION;`)

	sw1 := s1.get("/sw.js")
	sw2 := s2.get("/sw.js")
	if sw1.status != http.StatusOK || sw2.status != http.StatusOK {
		t.Fatalf("/sw.js status=%d/%d", sw1.status, sw2.status)
	}
	sv1 := reStaticV.FindStringSubmatch(sw1.body)
	sv2 := reStaticV.FindStringSubmatch(sw2.body)
	wv1 := reSWV.FindStringSubmatch(sw1.body)
	wv2 := reSWV.FindStringSubmatch(sw2.body)
	if sv1 == nil || sv2 == nil || wv1 == nil || wv2 == nil || !reStaticCache.MatchString(sw1.body) || !reShellCache.MatchString(sw1.body) {
		t.Fatalf("sw.js 模板常量格式不对:\n%s", sw1.body)
	}
	if sv1[1] != sv2[1] {
		t.Fatalf("改站名不得改变静态资产版本号 STATIC_V: %q vs %q", sv1[1], sv2[1])
	}
	if wv1[1] == wv2[1] {
		t.Fatalf("改站名必须改变 SW_VERSION 以触发离线页更新: %q", wv1[1])
	}
	mustContain(t, s1.get("/offline"), "影牛一号")
	mustContain(t, s2.get("/offline"), "影牛二号")
}

func TestDevStaticCachingAndDiskChanges(t *testing.T) {
	tmp := t.TempDir()
	if err := fs.WalkDir(web.Files, ".", func(name string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		target := filepath.Join(tmp, "web", name)
		if d.IsDir() {
			return os.MkdirAll(target, 0o755)
		}
		data, err := fs.ReadFile(web.Files, name)
		if err != nil {
			return err
		}
		return os.WriteFile(target, data, 0o644)
	}); err != nil {
		t.Fatal(err)
	}
	t.Chdir(tmp)

	prodSite := newSite(t)
	devSite := newSiteWith(t, nil, func(c *config.Config) { c.Env = "development" })

	reBodyV := regexp.MustCompile(`data-v="([0-9a-f]{16})"`)
	prodV := reBodyV.FindStringSubmatch(prodSite.get("/").body)[1]
	devV := reBodyV.FindStringSubmatch(devSite.get("/").body)[1]
	if prodV != devV {
		t.Fatalf("磁盘未修改时 Dev 与 Prod 的 assetV 应一致: %q vs %q", prodV, devV)
	}

	// Dev 态即使带匹配的 ?v= 也不发 immutable，且 /sw.js 注入 DEV = true。
	devJS := devSite.get("/static/js/app.js?v=" + devV)
	if devJS.status != http.StatusOK || devJS.header.Get("Cache-Control") != "no-cache" {
		t.Fatalf("Dev 态静态文件不得发 immutable: status=%d cc=%q", devJS.status, devJS.header.Get("Cache-Control"))
	}
	if sw := devSite.get("/sw.js"); sw.status != http.StatusOK || !strings.Contains(sw.body, "const DEV = true;") {
		t.Fatalf("Dev 态 /sw.js 应注入 DEV = true: status=%d", sw.status)
	}
	oldETag := devJS.header.Get("ETag")

	// 修改磁盘静态文件后：不重启直接请求，返回新内容与新 ETag；重启后 assetV 随之变化，且 Prod 嵌入 FS 不受磁盘修改影响。
	appJSPath := filepath.Join(tmp, "web/static/js/app.js")
	orig, err := os.ReadFile(appJSPath)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(appJSPath, append(orig, []byte("\n// dev-hot-edit\n")...), 0o644); err != nil {
		t.Fatal(err)
	}

	reloaded := devSite.do(devSite.client, http.MethodGet, "/static/js/app.js?v="+devV, nil, map[string]string{"If-None-Match": oldETag})
	if reloaded.status != http.StatusOK || !strings.Contains(reloaded.body, "// dev-hot-edit") || reloaded.header.Get("ETag") == oldETag {
		t.Fatalf("Dev 态修改磁盘静态文件后不应命中旧 ETag: status=%d etag=%q (old=%q)", reloaded.status, reloaded.header.Get("ETag"), oldETag)
	}

	devRestarted := newSiteWith(t, nil, func(c *config.Config) { c.Env = "development" })
	devV2 := reBodyV.FindStringSubmatch(devRestarted.get("/").body)[1]
	if devV2 == devV {
		t.Fatalf("Dev 态重启后应基于磁盘文件重新计算 assetV: %q", devV2)
	}

	prodRestarted := newSite(t)
	prodV2 := reBodyV.FindStringSubmatch(prodRestarted.get("/").body)[1]
	if prodV2 != prodV {
		t.Fatalf("Prod 态应始终保持嵌入 FS 哈希不变: %q vs %q", prodV2, prodV)
	}
}
