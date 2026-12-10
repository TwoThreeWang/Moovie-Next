package relay

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/gin-gonic/gin"

	"moovie/internal/auth"
)

func TestAllowed(t *testing.T) {
	for address, want := range map[string]bool{
		"8.8.8.8": true, "2606:4700::1111": true, "198.18.6.150": true, // 最后一个是代理软件 fake-ip 的假地址
		"127.0.0.1": false, "10.1.2.3": false, "172.16.0.1": false, "192.168.1.18": false, "169.254.169.254": false,
		"100.64.0.1": false, "0.0.0.0": false, "::1": false, "fd00::1": false, "fe80::1": false, "::ffff:127.0.0.1": false, "224.0.0.1": false,
	} {
		if got := allowed(netip.MustParseAddr(address)); got != want {
			t.Errorf("%s: 应该是 %v，实际 %v", address, want, got)
		}
	}
}

func TestFetch(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api.php/provide/vod/":
			w.Header().Set("Content-Type", "text/html; charset=utf-8") // 很多资源站把 JSON 标成 text/html
			w.Write([]byte(`{"list":[{"vod_name":"雾港"}]}`))
		case "/video.m3u8":
			w.Write([]byte("#EXTM3U\n#EXT-X-VERSION:3\n"))
		case "/poster.jpg":
			w.Header().Set("Content-Type", "image/jpeg")
			w.Write([]byte("jpeg"))
		case "/big":
			w.Write([]byte(strings.Repeat("x", maxBody+10)))
		case "/jump":
			http.Redirect(w, r, "/api.php/provide/vod/", http.StatusFound)
		}
	}))
	defer server.Close()
	ctx := context.Background()

	open := newRelay(true)
	status, contentType, body, _, err := open.fetch(ctx, server.URL+"/jump")
	if err != nil || status != 200 || !strings.Contains(string(body), "雾港") || !strings.Contains(contentType, "text/html") {
		t.Fatalf("应该取到查询结果（跟随跳转）: %d %q %v", status, body, err)
	}
	for path, want := range map[string]error{"/video.m3u8": errNotText, "/poster.jpg": errNotText, "/big": errTooLarge} {
		if _, _, _, _, err := open.fetch(ctx, server.URL+path); !errors.Is(err, want) {
			t.Errorf("%s 应该被拒绝（%v），实际 %v", path, want, err)
		}
	}

	// 正式的转发器不让访问本机：测试服务器就在 127.0.0.1 上。
	if _, _, _, _, err := New().fetch(ctx, server.URL+"/api.php/provide/vod/"); !errors.Is(err, ErrBlocked) {
		t.Errorf("本机地址应该被拦下，实际 %v", err)
	}
}

func serveRelayReq(r *Relay, path string, headers map[string]string) *httptest.ResponseRecorder {
	gin.SetMode(gin.TestMode)
	router := gin.New()
	router.GET("/api/relay", func(c *gin.Context) {
		c.Set("user", &auth.User{ID: 1})
		r.serve(c)
	})
	req := httptest.NewRequest(http.MethodGet, path, nil)
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	return rec
}

func serveRelay(r *Relay, rawURL string) *httptest.ResponseRecorder {
	return serveRelayReq(r, "/api/relay?url="+url.QueryEscape(rawURL), nil)
}

func TestCacheHitAndSHA256Key(t *testing.T) {
	var hits atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.Write([]byte(`{"ok":true}`))
	}))
	defer server.Close()

	now := time.Now()
	r := newRelay(true)
	r.now = func() time.Time { return now }

	target := server.URL + "/vod?wd=secret-query"
	rec1 := serveRelay(r, target)
	if rec1.Code != http.StatusOK || rec1.Body.String() != `{"ok":true}` {
		t.Fatalf("首次请求失败: %d %q", rec1.Code, rec1.Body.String())
	}
	if rec1.Header().Get("Cache-Control") != "no-store" || rec1.Header().Get("Content-Security-Policy") == "" {
		t.Fatalf("安全响应头缺失: %+v", rec1.Header())
	}

	// 占满所有并发槽位：命中缓存时不能等待槽位。
	for range cap(r.slots) {
		r.slots <- struct{}{}
	}
	defer func() {
		for range cap(r.slots) {
			<-r.slots
		}
	}()

	rec2 := serveRelay(r, target)
	if rec2.Code != http.StatusOK || rec2.Body.String() != `{"ok":true}` {
		t.Fatalf("缓存命中请求失败: %d %q", rec2.Code, rec2.Body.String())
	}
	if hits.Load() != 1 {
		t.Fatalf("缓存命中应只请求一次上游，实际 %d", hits.Load())
	}

	// 缓存键只能是 sha256，不能出现明文 URL。
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.cache) != 1 {
		t.Fatalf("期望缓存 1 条，实际 %d", len(r.cache))
	}
	for k := range r.cache {
		if k != hashURL(target) || len(k) != 64 || strings.Contains(k, "secret-query") || strings.Contains(k, "http") {
			t.Fatalf("缓存键不应暴露明文 URL: %q", k)
		}
	}
}

func TestSingleflightCoalesceAndCancelIsolation(t *testing.T) {
	var hits atomic.Int32
	started := make(chan struct{})
	release := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if hits.Add(1) == 1 {
			close(started)
			<-release
		}
		w.Write([]byte(`{"coalesced":true}`))
	}))
	defer server.Close()

	r := newRelay(true)
	target := server.URL + "/vod"

	ctx1, cancel1 := context.WithCancel(context.Background())
	var wg sync.WaitGroup
	var ok1 bool
	wg.Add(1)
	go func() {
		defer wg.Done()
		_, ok1 = r.lookupOrFetch(ctx1, target, false)
	}()

	<-started

	const others = 4
	results := make([]relayResult, others)
	oks := make([]bool, others)
	for i := range others {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			results[idx], oks[idx] = r.lookupOrFetch(context.Background(), target, false)
		}(i)
	}

	// 让出调度确保其他请求进入 singleflight，再取消第一个调用方。
	time.Sleep(20 * time.Millisecond)
	cancel1()
	close(release)
	wg.Wait()

	if ok1 {
		t.Fatalf("已取消的调用方不应拿到结果")
	}
	for i := range others {
		if !oks[i] || results[i].err != nil || string(results[i].body) != `{"coalesced":true}` {
			t.Fatalf("并发调用 %d 失败: ok=%v res=%+v", i, oks[i], results[i])
		}
	}
	if hits.Load() != 1 {
		t.Fatalf("singleflight 应合并为 1 次上游请求，实际 %d", hits.Load())
	}
}

func TestNoNegativeCacheOnErrorsAndQueueTimeout(t *testing.T) {
	var ok503 atomic.Bool
	var hits503, hits403, hits404, hits429, hitsErr, hitsQueued atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/503":
			hits503.Add(1)
			if !ok503.Load() {
				http.Error(w, "upstream down", http.StatusServiceUnavailable)
				return
			}
			w.Write([]byte(`{"recovered":true}`))
		case "/403":
			hits403.Add(1)
			http.Error(w, "forbidden", http.StatusForbidden)
		case "/404":
			hits404.Add(1)
			http.Error(w, "missing", http.StatusNotFound)
		case "/429":
			hits429.Add(1)
			http.Error(w, "slow down", http.StatusTooManyRequests)
		case "/bad":
			hitsErr.Add(1)
			w.Header().Set("Content-Type", "image/png")
			w.Write([]byte("png"))
		case "/queued":
			hitsQueued.Add(1)
			w.Write([]byte(`{"ok":true}`))
		}
	}))
	defer server.Close()

	r := newRelay(true)

	// 503 不写负缓存，上游恢复后下一次普通请求立即成功
	if rec := serveRelay(r, server.URL+"/503"); rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("期望 503，实际 %d", rec.Code)
	}
	ok503.Store(true)
	if rec := serveRelay(r, server.URL+"/503"); rec.Code != http.StatusOK || rec.Body.String() != `{"recovered":true}` {
		t.Fatalf("503 不应写负缓存，恢复后应立即成功: %d %q", rec.Code, rec.Body.String())
	}
	if hits503.Load() != 2 {
		t.Fatalf("期望请求上游 2 次，实际 %d", hits503.Load())
	}

	for _, tc := range []struct {
		path string
		code int
		hits *atomic.Int32
	}{
		{"/403", http.StatusForbidden, &hits403},
		{"/404", http.StatusNotFound, &hits404},
		{"/bad", http.StatusUnsupportedMediaType, &hitsErr},
		{"/429", http.StatusTooManyRequests, &hits429},
	} {
		for range 2 {
			if rec := serveRelay(r, server.URL+tc.path); rec.Code != tc.code {
				t.Fatalf("%s 期望 %d，实际 %d", tc.path, tc.code, rec.Code)
			}
		}
		if tc.hits.Load() != 2 {
			t.Fatalf("%s 不应被负缓存，实际请求上游 %d 次", tc.path, tc.hits.Load())
		}
	}

	// 排队超时（504）不写负缓存，释放槽位后下一次请求立即成功
	r.flightTimeout = 30 * time.Millisecond
	for range cap(r.slots) {
		r.slots <- struct{}{}
	}
	recTimeout := serveRelay(r, server.URL+"/queued")
	for range cap(r.slots) {
		<-r.slots
	}
	if recTimeout.Code != http.StatusGatewayTimeout {
		t.Fatalf("排队超时期望 504，实际 %d", recTimeout.Code)
	}
	r.flightTimeout = timeout
	if rec := serveRelay(r, server.URL+"/queued"); rec.Code != http.StatusOK || rec.Body.String() != `{"ok":true}` {
		t.Fatalf("排队超时不应写负缓存，释放槽位后应立即成功: %d %q", rec.Code, rec.Body.String())
	}
	if hitsQueued.Load() != 1 {
		t.Fatalf("释放槽位后应命中上游 1 次，实际 %d", hitsQueued.Load())
	}
}

func TestOversizedResponseNotCachedAndLRU(t *testing.T) {
	var bigHits atomic.Int32
	bigBody := strings.Repeat("a", maxCacheBody+1024)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/oversize" {
			bigHits.Add(1)
			w.Write([]byte(bigBody))
			return
		}
		w.Write([]byte(r.URL.Path))
	}))
	defer server.Close()

	r := newRelay(true)
	rec1 := serveRelay(r, server.URL+"/oversize")
	rec2 := serveRelay(r, server.URL+"/oversize")
	if rec1.Code != http.StatusOK || rec2.Code != http.StatusOK || len(rec1.Body.Bytes()) != len(bigBody) {
		t.Fatalf("超大响应应正常透传: %d/%d len=%d", rec1.Code, rec2.Code, len(rec1.Body.Bytes()))
	}
	if bigHits.Load() != 2 {
		t.Fatalf("超过 %d 字节的响应不应入缓存，实际请求 %d 次", maxCacheBody, bigHits.Load())
	}

	// 验证 LRU 条数上限驱逐。
	for i := range maxCacheEntries + 5 {
		if res, ok := r.lookupOrFetch(context.Background(), fmt.Sprintf("%s/item/%d", server.URL, i), false); !ok || res.err != nil {
			t.Fatalf("item %d 失败: ok=%v err=%v", i, ok, res.err)
		}
	}
	r.mu.Lock()
	cachedCount := len(r.cache)
	r.mu.Unlock()
	if cachedCount > maxCacheEntries {
		t.Fatalf("缓存条数应受限于 %d，实际 %d", maxCacheEntries, cachedCount)
	}
}

func TestFreshBypassAndUpstreamNoStore(t *testing.T) {
	var noStoreHits atomic.Int32
	var mode atomic.Int32 // 0: v1, 1: 500, 2: v2, 3: no-store
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/nostore" {
			n := noStoreHits.Add(1)
			w.Header().Set("Cache-Control", "private, no-store, max-age=0")
			if n == 1 {
				http.Error(w, "err", http.StatusInternalServerError)
				return
			}
			w.Write([]byte(fmt.Sprintf(`{"n":%d}`, n)))
			return
		}
		switch mode.Load() {
		case 0:
			w.Write([]byte(`{"v":1}`))
		case 1:
			http.Error(w, "down", http.StatusInternalServerError)
		case 2:
			w.Write([]byte(`{"v":2}`))
		case 3:
			w.Header().Set("Cache-Control", "no-store")
			w.Write([]byte(`{"v":3}`))
		}
	}))
	defer server.Close()

	r := newRelay(true)
	target := server.URL + "/vod"

	// 1. 首次命中正缓存 v1；上游换成 v2 后普通请求仍命中缓存，fresh=1 强制绕过并刷新缓存
	if rec := serveRelay(r, target); rec.Code != 200 || rec.Body.String() != `{"v":1}` {
		t.Fatalf("首次请求失败: %d %q", rec.Code, rec.Body.String())
	}
	mode.Store(2)
	if rec := serveRelay(r, target); rec.Code != 200 || rec.Body.String() != `{"v":1}` {
		t.Fatalf("普通请求应命中缓存: %d %q", rec.Code, rec.Body.String())
	}
	if rec := serveRelayReq(r, "/api/relay?fresh=1&url="+url.QueryEscape(target), nil); rec.Code != 200 || rec.Body.String() != `{"v":2}` {
		t.Fatalf("fresh=1 应绕过正缓存拿到 v2: %d %q", rec.Code, rec.Body.String())
	}
	if rec := serveRelay(r, target); rec.Code != 200 || rec.Body.String() != `{"v":2}` {
		t.Fatalf("fresh=1 后后续普通请求应命中刷新后的 v2: %d %q", rec.Code, rec.Body.String())
	}

	// 2. 500 不写入负缓存，上游恢复后下一次普通请求立即成功并刷新正缓存
	target2 := server.URL + "/vod2"
	mode.Store(1)
	if rec := serveRelay(r, target2); rec.Code != http.StatusInternalServerError {
		t.Fatalf("期望 500，实际 %d", rec.Code)
	}
	mode.Store(2)
	if rec := serveRelay(r, target2); rec.Code != 200 || rec.Body.String() != `{"v":2}` {
		t.Fatalf("500 不应写入负缓存，上游恢复后普通请求应立即拿到 v2: %d %q", rec.Code, rec.Body.String())
	}

	// 3. fresh 时若上游返回 Cache-Control: no-store，应清掉旧缓存且不写入新缓存
	mode.Store(3)
	if rec := serveRelayReq(r, "/api/relay?fresh=1&url="+url.QueryEscape(target), nil); rec.Code != 200 || rec.Body.String() != `{"v":3}` {
		t.Fatalf("fresh=1 应拿到 v3: %d %q", rec.Code, rec.Body.String())
	}
	mode.Store(2)
	if rec := serveRelay(r, target); rec.Code != 200 || rec.Body.String() != `{"v":2}` {
		t.Fatalf("no-store 响应不应入缓存，且应已清除旧 v2 缓存后重新请求上游: %d %q", rec.Code, rec.Body.String())
	}

	// 4. 上游返回 Cache-Control: no-store 时，500 和 200 均不缓存
	noStoreTarget := server.URL + "/nostore"
	if rec := serveRelay(r, noStoreTarget); rec.Code != http.StatusInternalServerError {
		t.Fatalf("首次应透传 500，实际 %d", rec.Code)
	}
	if rec := serveRelay(r, noStoreTarget); rec.Code != 200 || rec.Body.String() != `{"n":2}` {
		t.Fatalf("no-store 的 500 不应被负缓存: %d %q", rec.Code, rec.Body.String())
	}
	if rec := serveRelay(r, noStoreTarget); rec.Code != 200 || rec.Body.String() != `{"n":3}` {
		t.Fatalf("no-store 的 200 不应被正缓存: %d %q", rec.Code, rec.Body.String())
	}
	if noStoreHits.Load() != 3 {
		t.Fatalf("no-store 应每次都请求上游，实际 %d", noStoreHits.Load())
	}
}

func TestFreshDoesNotJoinStaleFlight(t *testing.T) {
	var seq atomic.Int32
	started := make(chan struct{})
	release := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := seq.Add(1)
		if n == 1 {
			close(started)
			<-release
			w.Write([]byte(`{"stale":1}`))
			return
		}
		w.Write([]byte(`{"fresh":2}`))
	}))
	defer server.Close()

	r := newRelay(true)
	target := server.URL + "/vod"

	var wg sync.WaitGroup
	var staleRes relayResult
	wg.Add(1)
	go func() {
		defer wg.Done()
		staleRes, _ = r.lookupOrFetch(context.Background(), target, false)
	}()

	<-started
	freshRes, ok := r.lookupOrFetch(context.Background(), target, true)
	if !ok || freshRes.err != nil || string(freshRes.body) != `{"fresh":2}` {
		t.Fatalf("fresh 请求不应被正在进行的普通 singleflight 阻塞或拿到旧值: ok=%v res=%+v", ok, freshRes)
	}
	close(release)
	wg.Wait()
	if string(staleRes.body) != `{"stale":1}` {
		t.Fatalf("普通请求应正常完成: %q", staleRes.body)
	}
}

func TestStaleFlightDoesNotOverwriteFreshOrNoStore(t *testing.T) {
	var seq atomic.Int32
	started1 := make(chan struct{})
	release1 := make(chan struct{})
	started2 := make(chan struct{})
	release2 := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/a":
			if seq.Add(1) == 1 {
				close(started1)
				<-release1
				w.Write([]byte(`{"stale":1}`))
				return
			}
			w.Write([]byte(`{"fresh":2}`))
		case "/b":
			switch seq.Add(1) {
			case 1:
				w.Write([]byte(`{"cached":0}`))
			case 2:
				close(started2)
				<-release2
				w.Write([]byte(`{"stale":1}`))
			case 3:
				w.Header().Set("Cache-Control", "no-store")
				w.Write([]byte(`{"nostore":2}`))
			default:
				w.Write([]byte(`{"after":3}`))
			}
		}
	}))
	defer server.Close()

	r := newRelay(true)

	// 场景 1：旧普通请求挂起，fresh=1 先写入新值，旧请求随后落盘不得覆盖 fresh 结果
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		r.lookupOrFetch(context.Background(), server.URL+"/a", false)
	}()
	<-started1
	freshRes, ok := r.lookupOrFetch(context.Background(), server.URL+"/a", true)
	if !ok || string(freshRes.body) != `{"fresh":2}` {
		t.Fatalf("fresh 请求失败: ok=%v res=%+v", ok, freshRes)
	}
	close(release1)
	wg.Wait()
	after, ok := r.lookupOrFetch(context.Background(), server.URL+"/a", false)
	if !ok || string(after.body) != `{"fresh":2}` {
		t.Fatalf("旧请求回写覆盖了 fresh 缓存: %q", after.body)
	}

	// 场景 2：fresh=1 返回 no-store 清空旧缓存后，旧普通请求回写不得把缓存填回
	seq.Store(0)
	if rec := serveRelay(r, server.URL+"/b"); string(rec.Body.Bytes()) != `{"cached":0}` {
		t.Fatalf("预热缓存失败: %q", rec.Body.String())
	}
	// 让缓存过期以触发非 fresh 请求
	r.mu.Lock()
	r.removeElem(r.cache[hashURL(server.URL+"/b")])
	r.mu.Unlock()

	wg.Add(1)
	go func() {
		defer wg.Done()
		r.lookupOrFetch(context.Background(), server.URL+"/b", false)
	}()
	<-started2
	if rec := serveRelayReq(r, "/api/relay?fresh=1&url="+url.QueryEscape(server.URL+"/b"), nil); rec.Body.String() != `{"nostore":2}` {
		t.Fatalf("fresh no-store 请求失败: %q", rec.Body.String())
	}
	close(release2)
	wg.Wait()
	if rec := serveRelay(r, server.URL+"/b"); rec.Body.String() != `{"after":3}` {
		t.Fatalf("no-store 清空后被旧请求填回缓存: %q", rec.Body.String())
	}
}

func TestUpstreamCacheControlDirectives(t *testing.T) {
	hits := map[string]*atomic.Int32{
		"/private":         {},
		"/no-cache":        {},
		"/must-revalidate": {},
		"/max-age-0":       {},
		"/s-maxage-0":      {},
		"/pragma":          {},
		"/max-age-2":       {},
		"/s-maxage-2":      {},
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := hits[r.URL.Path].Add(1)
		switch r.URL.Path {
		case "/private":
			w.Header().Set("Cache-Control", "private")
		case "/no-cache":
			w.Header().Set("Cache-Control", "no-cache")
		case "/must-revalidate":
			w.Header().Set("Cache-Control", "must-revalidate")
		case "/max-age-0":
			w.Header().Set("Cache-Control", "public, max-age=0")
		case "/s-maxage-0":
			w.Header().Set("Cache-Control", "public, s-maxage=0")
		case "/pragma":
			w.Header().Set("Pragma", "no-cache")
		case "/max-age-2":
			w.Header().Set("Cache-Control", "public, max-age=2")
		case "/s-maxage-2":
			w.Header().Set("Cache-Control", "public, s-maxage=2, max-age=60")
		}
		w.Write([]byte(fmt.Sprintf(`{"n":%d}`, n)))
	}))
	defer server.Close()

	now := time.Now()
	r := newRelay(true)
	r.now = func() time.Time { return now }

	for _, path := range []string{"/private", "/no-cache", "/must-revalidate", "/max-age-0", "/s-maxage-0", "/pragma"} {
		rec1 := serveRelay(r, server.URL+path)
		rec2 := serveRelay(r, server.URL+path)
		if rec1.Body.String() != `{"n":1}` || rec2.Body.String() != `{"n":2}` || hits[path].Load() != 2 {
			t.Fatalf("%s 不应命中缓存: rec1=%q rec2=%q hits=%d", path, rec1.Body.String(), rec2.Body.String(), hits[path].Load())
		}
	}

	for _, path := range []string{"/max-age-2", "/s-maxage-2"} {
		rec1 := serveRelay(r, server.URL+path)
		rec2 := serveRelay(r, server.URL+path)
		if rec1.Body.String() != `{"n":1}` || rec2.Body.String() != `{"n":1}` || hits[path].Load() != 1 {
			t.Fatalf("%s 2 秒内应命中缓存: rec1=%q rec2=%q hits=%d", path, rec1.Body.String(), rec2.Body.String(), hits[path].Load())
		}
	}
	now = now.Add(3 * time.Second)
	for _, path := range []string{"/max-age-2", "/s-maxage-2"} {
		rec3 := serveRelay(r, server.URL+path)
		if rec3.Body.String() != `{"n":2}` || hits[path].Load() != 2 {
			t.Fatalf("%s 超过上游 TTL 后应失效重查: rec3=%q hits=%d", path, rec3.Body.String(), hits[path].Load())
		}
	}
}

func TestCancelledSoleWaiterDoesNotAcquireSlotOrFetchUpstream(t *testing.T) {
	var hits atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		w.Write([]byte(`{"ok":true}`))
	}))
	defer server.Close()

	r := newRelay(true)
	for range cap(r.slots) {
		r.slots <- struct{}{}
	}
	slotsReleased := false
	defer func() {
		if !slotsReleased {
			for range cap(r.slots) {
				<-r.slots
			}
		}
	}()

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan bool, 1)
	go func() {
		_, ok := r.lookupOrFetch(ctx, server.URL+"/queued", false)
		done <- ok
	}()

	// 等 goroutine 进入等槽位状态，再取消唯一等待方
	time.Sleep(20 * time.Millisecond)
	cancel()
	if ok := <-done; ok {
		t.Fatalf("已取消的调用不应返回成功")
	}

	// 释放所有槽位并稍等，确认被取消的任务不会再去占槽位并请求上游
	for range cap(r.slots) {
		<-r.slots
	}
	slotsReleased = true
	time.Sleep(30 * time.Millisecond)
	if hits.Load() != 0 {
		t.Fatalf("唯一等待方已取消，不应再请求上游，实际 %d", hits.Load())
	}
}

func TestConcurrentFreshRequestsSuccessAndUpdateCache(t *testing.T) {
	var seq atomic.Int32
	started := make(chan struct{})
	release := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch seq.Add(1) {
		case 1:
			w.Write([]byte(`{"v":1}`))
		case 2:
			close(started)
			<-release
			w.Write([]byte(`{"v":2}`))
		default:
			w.Write([]byte(`{"v":3}`))
		}
	}))
	defer server.Close()

	r := newRelay(true)
	target := server.URL + "/vod"

	// 预热旧缓存 v1
	if res, ok := r.lookupOrFetch(context.Background(), target, false); !ok || string(res.body) != `{"v":1}` {
		t.Fatalf("预热缓存失败: ok=%v res=%+v", ok, res)
	}

	// 并发发起两个 fresh=1 请求，均应成功并合并到同一次回源且写入新缓存 v2
	var wg sync.WaitGroup
	results := make([]relayResult, 2)
	oks := make([]bool, 2)
	wg.Add(1)
	go func() {
		defer wg.Done()
		results[0], oks[0] = r.lookupOrFetch(context.Background(), target, true)
	}()
	<-started
	wg.Add(1)
	go func() {
		defer wg.Done()
		results[1], oks[1] = r.lookupOrFetch(context.Background(), target, true)
	}()
	time.Sleep(20 * time.Millisecond)
	close(release)
	wg.Wait()

	for i := range 2 {
		if !oks[i] || results[i].err != nil || string(results[i].body) != `{"v":2}` {
			t.Fatalf("并发 fresh=1 请求 %d 失败: ok=%v res=%+v", i, oks[i], results[i])
		}
	}
	if seq.Load() != 2 {
		t.Fatalf("并发 fresh=1 应合并为 1 次回源（总计 2 次），实际 %d", seq.Load())
	}

	// 后续普通请求应直接命中已更新的缓存 v2
	after, ok := r.lookupOrFetch(context.Background(), target, false)
	if !ok || string(after.body) != `{"v":2}` || seq.Load() != 2 {
		t.Fatalf("并发 fresh=1 写入缓存失败: ok=%v body=%q hits=%d", ok, after.body, seq.Load())
	}
}
