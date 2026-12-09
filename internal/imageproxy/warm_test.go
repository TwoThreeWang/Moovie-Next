package imageproxy

import (
	"bytes"
	"context"
	"fmt"
	"image/color"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"

	"moovie/internal/db/testdb"
	"moovie/internal/telegram"
)

func TestWarmVariantsReuseLegacyAndPersistReturnedIDOnce(t *testing.T) {
	ctx := t.Context()
	pool := testdb.Pool(t)
	const raw = "https://image.tmdb.org/t/p/original/a.jpg"
	const oldKey = "https://image.tmdb.org/t/p/w780/a.jpg"
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	legacy := pictureBytes(t, 780, 1170, color.RGBA{R: 220, G: 35, A: 255}, false)
	if _, err := pool.Exec(ctx, `INSERT INTO image_mirrors (url_hash, original_url, tg_file_id, content_type, bytes)
VALUES ($1, $2, 'old-file', 'image/jpeg', $3)`, hashURL(oldKey), oldKey, len(legacy)); err != nil {
		t.Fatal(err)
	}
	// Fail the first new DB write after the remote upload has returned its ID.
	if _, err := pool.Exec(ctx, `
CREATE SEQUENCE test_mirror_write;
CREATE FUNCTION test_fail_mirror_write() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF nextval('test_mirror_write') = 1 THEN RAISE EXCEPTION 'transient write failure'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER test_fail_mirror_write BEFORE INSERT ON image_mirrors
FOR EACH ROW EXECUTE FUNCTION test_fail_mirror_write();`); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if _, err := pool.Exec(context.Background(), `DROP TRIGGER test_fail_mirror_write ON image_mirrors;
DROP FUNCTION test_fail_mirror_write(); DROP SEQUENCE test_mirror_write`); err != nil {
			t.Error(err)
		}
	})

	var uploads, oldReads, originReads atomic.Int32
	var downloadsFail atomic.Bool
	var mu sync.Mutex
	files := map[string][]byte{"old-file": legacy}
	sending, finish := make(chan struct{}), make(chan struct{})
	tg := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/botTEST/sendDocument":
			n := uploads.Add(1)
			if n == 1 {
				close(sending)
				<-finish
			}
			f, header, err := r.FormFile("document")
			if err != nil {
				http.Error(w, err.Error(), 400)
				return
			}
			defer f.Close()
			if header.Header.Get("Content-Type") != webpType {
				t.Errorf("TG variant content type: %v", header.Header)
			}
			id := fmt.Sprintf("returned-%d", n)
			data, _ := io.ReadAll(f)
			mu.Lock()
			files[id] = data
			mu.Unlock()
			fmt.Fprintf(w, `{"ok":true,"result":{"document":{"file_id":%q}}}`, id)
		case "/botTEST/getFile":
			fmt.Fprintf(w, `{"ok":true,"result":{"file_path":%q}}`, r.FormValue("file_id"))
		default:
			id := strings.TrimPrefix(r.URL.Path, "/file/botTEST/")
			if downloadsFail.Load() {
				http.NotFound(w, r)
				return
			}
			if id == "old-file" {
				oldReads.Add(1)
			}
			mu.Lock()
			defer mu.Unlock()
			w.Write(files[id])
		}
	}))
	defer tg.Close()
	remote := telegram.New("TEST", "123", tg.URL, nil)
	m := newMirror(pool, remote, logger)
	m.gap = 0
	h := New(&http.Client{Transport: transportFunc(func(req *http.Request) (*http.Response, error) {
		originReads.Add(1)
		if req.URL.Path == "/t/p/original/a.jpg" {
			return originImage(legacy, "image/jpeg"), nil
		}
		return &http.Response{StatusCode: 404, Header: make(http.Header), Body: http.NoBody}, nil
	})}, "secret")
	h.Mirror = m
	colorWrites := 0
	warm := func(ctx context.Context) error {
		return h.Warm(ctx, raw, "片名", "poster", []string{"card", "thumb"}, func(tint string) error {
			colorWrites++
			if !strings.HasPrefix(tint, "#") || tint == "#000000" {
				t.Errorf("bad tint %q", tint)
			}
			return nil
		})
	}

	m.pendingBytes = maxPendingBytes
	if err := warm(ctx); err != nil || oldReads.Load() != 0 || colorWrites != 0 {
		t.Fatalf("full queue should skip work: %v", err)
	}
	m.pendingBytes = 0
	cancelled, cancel := context.WithCancel(ctx)
	cancel()
	if err := warm(cancelled); err == nil || oldReads.Load() != 0 {
		t.Fatalf("cancelled warm must not fetch: %v", err)
	}
	for range 2 {
		if err := warm(ctx); err != nil {
			t.Fatal(err)
		}
	}
	if len(m.pending) != 2 || oldReads.Load() != 1 || colorWrites != 1 || originReads.Load() != 0 {
		t.Fatalf("warming did not share the old source and decode: pending=%d TG reads=%d colors=%d origin=%d", len(m.pending), oldReads.Load(), colorWrites, originReads.Load())
	}
	r := imageRouter(h)
	link := h.WebURL(raw, "card", "片名", "poster")
	if res := fetchImage(r, link, nil); res.Code != 200 || res.Header().Get("X-Image-From") != "memory" {
		t.Fatalf("queued variant should be reusable before upload: %d %v", res.Code, res.Header())
	}

	other := newMirror(pool, remote, logger)
	other.Offer(m.pending[0].raw, m.pending[0].contentType, m.pending[0].data, m.pending[0].name)
	drained := make(chan struct{})
	go func() { m.drain(); close(drained) }()
	<-sending
	other.drain() // a second instance sees the same key while the first is sending
	close(finish)
	<-drained
	if uploads.Load() != 2 {
		t.Fatalf("expected one upload per variant despite overlap and write retry, saw %d", uploads.Load())
	}
	for key, id := range map[string]string{oldKey: "old-file", variantKey(oldKey, "card"): "returned-1", variantKey(oldKey, "thumb"): "returned-2"} {
		record, found, err := m.Lookup(ctx, key)
		if err != nil || !found || record.FileID != id {
			t.Fatalf("key %q: %#v present=%v err=%v", key, record, found, err)
		}
	}
	// 各规格都已经有了：不要主色时什么都不读；还要主色时（比如海报先被访客看过、规格早就生成了）读一次源图取色。
	reads := oldReads.Load()
	if err := h.Warm(ctx, raw, "片名", "poster", []string{"card", "thumb"}, nil); err != nil || oldReads.Load() != reads {
		t.Fatalf("variants present and no color wanted must not read the source: %v reads %d→%d", err, reads, oldReads.Load())
	}
	if err := warm(ctx); err != nil || colorWrites != 2 || oldReads.Load() != reads+1 || len(m.pending) != 0 {
		t.Fatalf("color still wanted should read the source once and queue nothing: %v colors=%d reads %d→%d pending=%d",
			err, colorWrites, reads, oldReads.Load(), len(m.pending))
	}
	if res := fetchImage(r, link, nil); res.Code != 200 || res.Header().Get("X-Image-From") != "telegram" ||
		!bytes.Equal(res.Body.Bytes(), files["returned-1"]) {
		t.Fatalf("v2 hit: %d %v", res.Code, res.Header())
	}
	downloadsFail.Store(true)
	fall := fetchImage(r, link, map[string]string{"If-None-Match": "*"})
	if fall.Code != 200 || fall.Header().Get("Cache-Control") != "no-store" || len(m.pending) != 0 {
		t.Fatalf("TG/origin fallback must not persist a v2 response: %d %v queued %d", fall.Code, fall.Header(), len(m.pending))
	}
}
