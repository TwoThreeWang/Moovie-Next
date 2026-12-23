// Package relay 替浏览器转发播放源的查询请求。
//
// 浏览器直接查资源站时，大多数资源站没有给跨域许可，请求会被浏览器拦下；HTTP 的接口在 HTTPS 页面里也访问不了。
// 这时浏览器改走 GET /api/relay?url=…，由服务器去取，原样把文本交回。只转发文本（JSON、XML），
// 不转发视频、播放清单和图片；只有登录用户能用，按用户限流；服务器自己的内网地址一律不让访问。
package relay

import (
	"container/list"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/gin-gonic/gin"

	"moovie/internal/auth"
	"moovie/internal/httpx"
)

const (
	maxBody         = 2 << 20   // 资源站一页的查询结果一般几十 KB
	maxCacheBody    = 512 << 10 // 只缓存 512KB 以内的正常响应，避免大包占满内存
	maxCacheEntries = 1024
	maxCacheBytes   = 32 << 20
	positiveTTL     = 5 * time.Minute
	timeout         = 8 * time.Second
	concurrent      = 64 // 同时最多转发这么多个请求，再多的排队
)

// ErrBlocked 表示目标地址是内网、本机这类不允许访问的地址。
var ErrBlocked = errors.New("不允许访问这个地址")

// blockedPrefixes 是 netip 自带判断之外，还不能访问的网段。
// 198.18.0.0/15 不拦：Clash、mihomo 这类代理软件的 fake-ip 模式把所有域名都解析到这个网段，
// 拦了的话在这种网络环境里所有转发都会失败；这个网段本身不会有内网服务。
var blockedPrefixes = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"), // 运营商级 NAT
	netip.MustParsePrefix("192.0.0.0/24"),
	netip.MustParsePrefix("64:ff9b::/96"), // NAT64，可能绕到内网
}

// allowed 判断一个 IP 能不能访问：只允许公网单播地址。
func allowed(ip netip.Addr) bool {
	ip = ip.Unmap()
	if !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.IsLoopback() || ip.IsLinkLocalUnicast() {
		return false
	}
	for _, prefix := range blockedPrefixes {
		if prefix.Contains(ip) {
			return false
		}
	}
	return true
}

// Relay 是转发器。
type Relay struct {
	client        *http.Client
	slots         chan struct{}
	limiter       *httpx.Limiter
	flightTimeout time.Duration

	mu         sync.Mutex
	cache      map[string]*list.Element
	lru        *list.List
	cacheBytes int
	now        func() time.Time
	flights    map[flightKey]*relayFlight
}

type flightKey struct {
	key   string
	fresh bool
}

type relayFlight struct {
	waiters int
	cancel  context.CancelFunc
	done    chan struct{}
	res     relayResult
}

type relayResult struct {
	status      int
	contentType string
	body        []byte
	err         error
}

type cacheEntry struct {
	key     string
	result  relayResult
	expires time.Time
}

// New 创建转发器。检查放在建立连接的那一刻（拿到真正要连的 IP 之后），
// 域名解析出内网地址、或者跳转到内网地址，都会被拦下。
func New() *Relay { return newRelay(false) }

func newRelay(allowPrivate bool) *Relay {
	dialer := &net.Dialer{Timeout: 5 * time.Second, Control: func(_, address string, _ syscall.RawConn) error {
		if allowPrivate {
			return nil
		}
		host, _, err := net.SplitHostPort(address)
		if err != nil {
			return ErrBlocked
		}
		ip, err := netip.ParseAddr(host)
		if err != nil || !allowed(ip) {
			return ErrBlocked
		}
		return nil
	}}
	transport := &http.Transport{
		DialContext: dialer.DialContext, Proxy: nil, ForceAttemptHTTP2: true,
		MaxIdleConns: 100, MaxIdleConnsPerHost: 4, IdleConnTimeout: 60 * time.Second, TLSHandshakeTimeout: 5 * time.Second,
		ResponseHeaderTimeout: timeout,
	}
	client := &http.Client{Transport: transport, Timeout: timeout, CheckRedirect: func(request *http.Request, via []*http.Request) error {
		if len(via) >= 3 {
			return errors.New("跳转次数太多")
		}
		if request.URL.Scheme != "http" && request.URL.Scheme != "https" {
			return ErrBlocked
		}
		return nil
	}}
	return &Relay{
		client:        client,
		slots:         make(chan struct{}, concurrent),
		limiter:       httpx.NewLimiter(300, time.Minute),
		flightTimeout: timeout,
		cache:         map[string]*list.Element{},
		lru:           list.New(),
		now:           time.Now,
		flights:       map[flightKey]*relayFlight{},
	}
}

// Register 挂载路由。要登录：游客用不到播放源，也免得被人当成公共代理。
func (r *Relay) Register(router gin.IRouter) {
	r.RegisterAuthenticated(router.Group("/api", auth.Require()))
}

// RegisterAuthenticated shares the same limiter, cache and upstream connection pool with TV.
func (r *Relay) RegisterAuthenticated(router gin.IRouter) {
	router.GET("/relay", r.serve)
	router.GET("/subscription/read", r.serveSubscription)
}

func hashURL(raw string) string {
	sum := sha256.Sum256([]byte(raw))
	return hex.EncodeToString(sum[:])
}

func (r *Relay) removeElem(elem *list.Element) {
	entry := elem.Value.(*cacheEntry)
	r.lru.Remove(elem)
	delete(r.cache, entry.key)
	r.cacheBytes -= len(entry.result.body)
}

func (r *Relay) getCacheLocked(key string) (relayResult, bool) {
	elem, ok := r.cache[key]
	if !ok {
		return relayResult{}, false
	}
	entry := elem.Value.(*cacheEntry)
	if !r.now().Before(entry.expires) {
		r.removeElem(elem)
		return relayResult{}, false
	}
	r.lru.MoveToFront(elem)
	return entry.result, true
}

func (r *Relay) setCacheLocked(key string, res relayResult, ttl time.Duration) {
	if elem, ok := r.cache[key]; ok {
		r.removeElem(elem)
	}
	entry := &cacheEntry{key: key, result: res, expires: r.now().Add(ttl)}
	r.cache[key] = r.lru.PushFront(entry)
	r.cacheBytes += len(res.body)
	for r.lru.Len() > maxCacheEntries || r.cacheBytes > maxCacheBytes {
		r.removeElem(r.lru.Back())
	}
}

func hasCacheDirective(values []string, targets ...string) bool {
	for _, value := range values {
		for _, part := range strings.Split(value, ",") {
			token := strings.TrimSpace(strings.SplitN(part, "=", 2)[0])
			for _, target := range targets {
				if strings.EqualFold(token, target) {
					return true
				}
			}
		}
	}
	return false
}

func parseCachePolicy(h http.Header) time.Duration {
	ttl, hasMax := positiveTTL, false
	for _, value := range h.Values("Cache-Control") {
		for _, part := range strings.Split(value, ",") {
			k, v, hasVal := strings.Cut(part, "=")
			switch strings.ToLower(strings.TrimSpace(k)) {
			case "no-store", "no-cache", "private", "must-revalidate", "proxy-revalidate":
				return 0
			case "s-maxage", "max-age":
				if hasVal {
					if sec, err := strconv.Atoi(strings.Trim(strings.TrimSpace(v), `"`)); err == nil {
						hasMax = true
						ttl = min(ttl, time.Duration(sec)*time.Second)
					}
				}
			}
		}
	}
	if ttl <= 0 || (!hasMax && hasCacheDirective(h.Values("Pragma"), "no-cache")) {
		return 0
	}
	return ttl
}

func (r *Relay) lookupOrFetch(ctx context.Context, target string, fresh bool) (relayResult, bool) {
	if ctx.Err() != nil {
		return relayResult{}, false
	}
	key := hashURL(target)

	r.mu.Lock()
	if !fresh {
		if res, ok := r.getCacheLocked(key); ok {
			r.mu.Unlock()
			return res, true
		}
	} else {
		delete(r.flights, flightKey{key: key, fresh: false})
	}
	fk := flightKey{key: key, fresh: fresh}
	f := r.flights[fk]
	if f == nil && !fresh {
		if ff := r.flights[flightKey{key: key, fresh: true}]; ff != nil {
			fk = flightKey{key: key, fresh: true}
			f = ff
		}
	}
	if f == nil {
		flightCtx, cancel := context.WithTimeout(context.Background(), r.flightTimeout)
		f = &relayFlight{cancel: cancel, done: make(chan struct{})}
		r.flights[fk] = f
		go r.runFlight(f, fk, flightCtx, target)
	}
	f.waiters++
	r.mu.Unlock()

	select {
	case <-f.done:
		return f.res, true
	case <-ctx.Done():
		r.mu.Lock()
		f.waiters--
		if f.waiters == 0 {
			if r.flights[fk] == f {
				delete(r.flights, fk)
			}
			f.cancel()
		}
		r.mu.Unlock()
		return relayResult{}, false
	}
}

func (r *Relay) runFlight(f *relayFlight, fk flightKey, flightCtx context.Context, target string) {
	defer f.cancel()
	defer close(f.done)

	select {
	case r.slots <- struct{}{}:
		defer func() { <-r.slots }()
	case <-flightCtx.Done():
		f.res = relayResult{err: flightCtx.Err()}
		r.finishFlight(f, fk, 0)
		return
	}
	if err := flightCtx.Err(); err != nil {
		f.res = relayResult{err: err}
		r.finishFlight(f, fk, 0)
		return
	}

	status, contentType, body, cacheTTL, err := r.fetch(flightCtx, target)
	f.res = relayResult{status: status, contentType: contentType, body: body, err: err}
	r.finishFlight(f, fk, cacheTTL)
}

func (r *Relay) finishFlight(f *relayFlight, fk flightKey, cacheTTL time.Duration) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.flights[fk] != f {
		return
	}
	delete(r.flights, fk)

	res := f.res
	if res.err == nil && res.status == http.StatusOK && len(res.body) <= maxCacheBody && cacheTTL > 0 {
		r.setCacheLocked(fk.key, res, cacheTTL)
	} else if fk.fresh && !errors.Is(res.err, context.Canceled) {
		if elem, ok := r.cache[fk.key]; ok {
			r.removeElem(elem)
		}
	}
}

func (r *Relay) serve(c *gin.Context) { r.serveRequest(c, false) }

func (r *Relay) serveSubscription(c *gin.Context) { r.serveRequest(c, true) }

func (r *Relay) serveRequest(c *gin.Context, parse bool) {
	c.Header("Cache-Control", "no-store")
	user := auth.Current(c)
	if !r.limiter.Allow(strconv.FormatInt(user.ID, 10)) {
		httpx.Error(c, http.StatusTooManyRequests, "查询太频繁，请稍后再试")
		return
	}
	target, err := url.Parse(c.Query("url"))
	if err != nil || (target.Scheme != "http" && target.Scheme != "https") || target.Host == "" || target.User != nil {
		httpx.Error(c, http.StatusBadRequest, "地址不正确")
		return
	}
	fresh := c.Query("fresh") == "1" || hasCacheDirective(c.Request.Header.Values("Cache-Control"), "no-cache", "no-store")
	res, ok := r.lookupOrFetch(c.Request.Context(), target.String(), fresh)
	if !ok {
		return
	}
	switch {
	case errors.Is(res.err, ErrBlocked):
		httpx.Error(c, http.StatusForbidden, ErrBlocked.Error())
		return
	case errors.Is(res.err, context.DeadlineExceeded) || isTimeout(res.err):
		httpx.Error(c, http.StatusGatewayTimeout, "对方响应太慢")
		return
	case errors.Is(res.err, errTooLarge):
		httpx.Error(c, http.StatusRequestEntityTooLarge, res.err.Error())
		return
	case errors.Is(res.err, errNotText):
		httpx.Error(c, http.StatusUnsupportedMediaType, res.err.Error())
		return
	case res.err != nil:
		httpx.Error(c, http.StatusBadGateway, "连不上对方")
		return
	}
	// 上游的 401 是播放源认证失败，不能让电视误判本站登录失效。
	if res.status == http.StatusUnauthorized {
		httpx.Error(c, http.StatusBadGateway, "播放源需要认证")
		return
	}
	if parse {
		if res.status < 200 || res.status >= 300 {
			httpx.Error(c, res.status, "读取订阅失败（HTTP "+strconv.Itoa(res.status)+"）")
			return
		}
		result := parseSubscription(res.body, target)
		if len(result.Sources) == 0 {
			message := "订阅里没有可用的源"
			if len(result.Errors) > 0 {
				message = result.Errors[0]
			}
			httpx.Error(c, http.StatusUnprocessableEntity, message)
			return
		}
		c.JSON(http.StatusOK, result)
		return
	}
	// 一律当纯文本交回：内容是别人网站的，不能让它以本站的身份被当成网页打开。
	charset := "utf-8"
	if _, params, err := mime.ParseMediaType(res.contentType); err == nil && params["charset"] != "" {
		charset = params["charset"]
	}
	c.Header("Content-Type", "text/plain; charset="+charset)
	c.Header("Content-Security-Policy", "sandbox; default-src 'none'")
	c.Header("Cache-Control", "no-store")
	c.Data(res.status, "text/plain; charset="+charset, res.body)
}

var (
	errTooLarge = errors.New("内容太大")
	errNotText  = errors.New("只转发文本，不转发视频和图片")
)

func (r *Relay) fetch(ctx context.Context, target string) (int, string, []byte, time.Duration, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
	if err != nil {
		return 0, "", nil, 0, err
	}
	request.Header.Set("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36")
	request.Header.Set("Accept", "application/json, text/xml, */*;q=0.5")
	response, err := r.client.Do(request) // 拨号时被拦下的，错误链里带着 ErrBlocked
	if err != nil {
		return 0, "", nil, 0, err
	}
	defer response.Body.Close()
	cacheTTL := parseCachePolicy(response.Header)
	contentType := strings.ToLower(response.Header.Get("Content-Type"))
	for _, kind := range []string{"video/", "audio/", "image/", "mpegurl", "octet-stream"} {
		if strings.Contains(contentType, kind) {
			return 0, "", nil, 0, errNotText
		}
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, maxBody+1))
	if err != nil {
		return 0, "", nil, 0, err
	}
	if len(body) > maxBody {
		return 0, "", nil, 0, errTooLarge
	}
	if strings.HasPrefix(strings.TrimSpace(string(body[:min(len(body), 64)])), "#EXTM3U") {
		return 0, "", nil, 0, errNotText
	}
	return response.StatusCode, contentType, body, cacheTTL, nil
}

func isTimeout(err error) bool {
	var netErr net.Error
	return errors.As(err, &netErr) && netErr.Timeout()
}
