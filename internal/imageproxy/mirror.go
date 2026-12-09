package imageproxy

import (
	"context"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"

	"moovie/internal/db"
	"moovie/internal/telegram"
)

// Mirror 把代理过的图片备份到 Telegram，之后优先从 Telegram 取。
// 原图地址失效（豆瓣改了地址、防盗链变严）时图片也还在。
//
// 代理和预生成把已经拿到的文件交给同一个备份器。它逐张上传，遵守 Telegram 的频率限制。
// 待传和上传中的图片最多 32 MiB；重启后由浏览请求或下一次预生成补上。
type Mirror struct {
	db  *db.Pool
	tg  *telegram.Client
	log *slog.Logger
	gap time.Duration // 两次上传的间隔：私聊每秒一条，频道和群每分钟约 20 条

	mu           sync.Mutex
	pending      []upload
	pendingBytes int
	warmPending  int               // 优先项占 pending 的前缀，各自保持入队顺序
	active       map[string][]byte // queued and in-flight, within pendingBytes
	// cooling 记着排过队、或者上传失败过的图片，到期之前不再接收，免得同一张图反复排、反复失败。
	cooling map[[32]byte]time.Time
	wake    chan struct{}
	next    time.Time // 下一次允许上传的时间，只有上传的那个协程读写
}

type upload struct {
	raw, contentType string
	name, fileID     string
	data             []byte
	priority         bool
	ready            func(context.Context) error
}

const (
	maxPendingBytes = 32 << 20
	coolingFor      = time.Hour
	uploadTries     = 3 // 被 Telegram 限流时按它说的时间等，最多试这么多次
)

// Record 是一张图片的备份记录：原图地址对应 Telegram 里的哪个文件。
type Record struct {
	OriginalURL string
	FileID      string
	ContentType string
	Bytes       int
	CreatedAt   time.Time
}

// 两次上传之间的最小间隔。
var (
	uploadGap        = 3200 * time.Millisecond // 频道、群
	privateUploadGap = 1100 * time.Millisecond // 和机器人的私聊
)

// NewMirror 创建备份器，并在后台开始上传。
func NewMirror(q *db.Pool, tg *telegram.Client, log *slog.Logger) *Mirror {
	m := newMirror(q, tg, log)
	go m.loop()
	return m
}

func newMirror(q *db.Pool, tg *telegram.Client, log *slog.Logger) *Mirror {
	gap := uploadGap
	if tg.Private() {
		gap = privateUploadGap
	}
	return &Mirror{db: q, tg: tg, log: log, gap: gap, active: map[string][]byte{}, cooling: map[[32]byte]time.Time{}, wake: make(chan struct{}, 1)}
}

func hashURL(raw string) []byte {
	sum := sha256.Sum256([]byte(raw))
	return sum[:]
}

// Lookup 查一张图片的备份。
func (m *Mirror) Lookup(ctx context.Context, raw string) (Record, bool, error) {
	return lookup(ctx, m.db, raw)
}

func lookup(ctx context.Context, q db.Querier, raw string) (Record, bool, error) {
	var r Record
	err := q.QueryRow(ctx, `SELECT original_url, tg_file_id, content_type, bytes, created_at FROM image_mirrors WHERE url_hash = $1`,
		hashURL(raw)).Scan(&r.OriginalURL, &r.FileID, &r.ContentType, &r.Bytes, &r.CreatedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return Record{}, false, nil
	}
	return r, err == nil, err
}

// Offer 把刚从原图取到、还没备份的图片交给备份器。不会等待：排着的太多就算了。
func (m *Mirror) Offer(raw, contentType string, data []byte, name string) {
	m.offer(upload{raw: raw, contentType: contentType, data: data, name: name})
}

func (m *Mirror) staged(raw string) []byte {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.active[raw]
}

// busy 表示这个键正在排队或上传，或者上传队列已满。和 accepting 不同，刚上传完、还在冷却期的键不算忙。
func (m *Mirror) busy(raw string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.active[raw] != nil || m.pendingBytes >= maxPendingBytes
}

func (m *Mirror) accepting(raw string) bool {
	key := sha256.Sum256([]byte(raw))
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.active[raw] == nil && time.Now().After(m.cooling[key]) && m.pendingBytes < maxPendingBytes
}

func (m *Mirror) offer(item upload) {
	key := sha256.Sum256([]byte(item.raw))
	now := time.Now()
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.active[item.raw] != nil || now.Before(m.cooling[key]) || m.pendingBytes+len(item.data) > maxPendingBytes {
		return
	}
	if len(m.cooling) > 50000 {
		for existing, until := range m.cooling {
			if now.After(until) {
				delete(m.cooling, existing)
			}
		}
	}
	m.active[item.raw] = item.data
	m.cooling[key] = now.Add(coolingFor)
	if item.priority {
		m.pending = slices.Insert(m.pending, m.warmPending, item)
		m.warmPending++
	} else {
		m.pending = append(m.pending, item)
	}
	m.pendingBytes += len(item.data)
	select {
	case m.wake <- struct{}{}:
	default:
	}
}

func (m *Mirror) take() (upload, bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if len(m.pending) == 0 {
		return upload{}, false
	}
	item := m.pending[0]
	if item.priority {
		m.warmPending--
	}
	m.pending[0] = upload{}
	m.pending = m.pending[1:]
	return item, true
}

func (m *Mirror) complete(item upload) {
	m.mu.Lock()
	defer m.mu.Unlock()
	delete(m.active, item.raw)
	m.pendingBytes -= len(item.data)
}

func (m *Mirror) loop() {
	for {
		if !m.drain() {
			<-m.wake
		}
	}
}

// drain 把排着的图片全部上传。返回 false 表示本来就没有要传的。
func (m *Mirror) drain() bool {
	worked := false
	for {
		item, ok := m.take()
		if !ok {
			return worked
		}
		worked = true
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
		stored, err := m.uploadWithRetry(ctx, &item)
		if err == nil && stored && item.ready != nil {
			err = item.ready(ctx)
		}
		if err != nil {
			m.log.Warn("图片备份失败，一小时内不再重试", "error", err)
		}
		cancel()
		m.complete(item)
	}
}

func (m *Mirror) uploadWithRetry(ctx context.Context, item *upload) (bool, error) {
	for try := 1; ; try++ {
		if wait := time.Until(m.next); wait > 0 {
			select {
			case <-time.After(wait):
			case <-ctx.Done():
				return false, ctx.Err()
			}
		}
		stored, err := m.upload(ctx, item)
		var limited *telegram.RetryAfter
		if errors.As(err, &limited) {
			// Do not hold a database connection while waiting on Telegram's limit.
			m.next = time.Now().Add(limited.Wait)
			if try < uploadTries {
				continue
			}
		}
		if err != nil && item.fileID != "" && ctx.Err() == nil {
			// Retry persistence with the returned ID. Do not sendDocument again.
			return m.upload(ctx, item)
		}
		return stored, err
	}
}

// upload makes at most one upload attempt and records its file ID.
func (m *Mirror) upload(ctx context.Context, item *upload) (bool, error) {
	tx, err := m.db.Begin(ctx)
	if err != nil {
		return false, err
	}
	defer tx.Rollback(context.WithoutCancel(ctx))
	// Hold a per-key lock from the final lookup through the upload and commit,
	// including when web and worker run in different instances.
	lock := int64(binary.BigEndian.Uint64(hashURL("moovie-image-upload:" + item.raw)))
	var acquired bool
	if err := tx.QueryRow(ctx, `SELECT pg_try_advisory_xact_lock($1)`, lock).Scan(&acquired); err != nil || !acquired {
		return false, err
	}
	if _, found, err := lookup(ctx, tx, item.raw); err != nil || found {
		return found, err
	}
	if item.fileID == "" {
		m.next = time.Now().Add(m.gap)
		uploaded, err := m.tg.Upload(ctx, item.name, item.contentType, item.data)
		if err != nil {
			return false, err
		}
		item.fileID = uploaded.FileID
	}
	if _, err := tx.Exec(ctx, `INSERT INTO image_mirrors (url_hash, original_url, tg_file_id, content_type, bytes)
VALUES ($1, $2, $3, $4, $5) ON CONFLICT (url_hash) DO NOTHING`, hashURL(item.raw), item.raw, item.fileID, item.contentType, len(item.data)); err != nil {
		return false, err
	}
	err = tx.Commit(ctx)
	return err == nil, err
}

// Open 从 Telegram 读取备份。
func (m *Mirror) Open(ctx context.Context, r Record) (io.ReadCloser, error) {
	return m.tg.Open(ctx, r.FileID)
}

// Counts 返回已经备份的图片数量和总大小。
func (m *Mirror) Counts(ctx context.Context) (count int, bytes int64, err error) {
	err = m.db.QueryRow(ctx, `SELECT count(*), COALESCE(sum(bytes), 0) FROM image_mirrors`).Scan(&count, &bytes)
	return count, bytes, err
}

func extension(contentType string) string {
	switch contentType {
	case "image/png":
		return ".png"
	case "image/webp":
		return ".webp"
	case "image/gif":
		return ".gif"
	case "image/avif":
		return ".avif"
	}
	return ".jpg"
}

func mediaType(contentType string) string {
	if i := strings.IndexByte(contentType, ';'); i >= 0 {
		contentType = contentType[:i]
	}
	return strings.TrimSpace(contentType)
}

// openOrigin 请求原图；不是图片或者状态码不对时返回错误。
func openOrigin(ctx context.Context, client *http.Client, raw string) (*http.Response, error) {
	// 不让允许域名的重定向把请求带到任意地址或内网。
	if !Allowed(raw) {
		return nil, fmt.Errorf("图片来源不允许")
	}
	checked := *client
	checked.CheckRedirect = func(request *http.Request, via []*http.Request) error {
		if !Allowed(request.URL.String()) {
			return fmt.Errorf("图片重定向来源不允许")
		}
		if len(via) >= 10 {
			return fmt.Errorf("图片重定向次数过多")
		}
		if client.CheckRedirect != nil {
			return client.CheckRedirect(request, via)
		}
		return nil
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, raw, nil)
	if err != nil {
		return nil, err
	}
	if strings.HasSuffix(strings.ToLower(request.URL.Hostname()), ".doubanio.com") {
		request.Header.Set("Referer", "https://movie.douban.com/")
	}
	request.Header.Set("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36")
	response, err := checked.Do(request)
	if err != nil {
		return nil, err
	}
	if response.StatusCode != http.StatusOK || !strings.HasPrefix(response.Header.Get("Content-Type"), "image/") {
		response.Body.Close()
		return nil, fmt.Errorf("原图请求失败：HTTP %d %s", response.StatusCode, response.Header.Get("Content-Type"))
	}
	return response, nil
}
