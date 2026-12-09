package app

import (
	"bytes"
	"fmt"
	"image"
	"image/color"
	"image/draw"
	"image/jpeg"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"moovie/internal/collections"
	"moovie/internal/config"
	"moovie/internal/db/testdb"
	"moovie/internal/jobs"
	"moovie/internal/telegram"
)

type coverOrigin func(*http.Request) (*http.Response, error)

func (f coverOrigin) RoundTrip(req *http.Request) (*http.Response, error) { return f(req) }

func TestPublishedCollectionCoverUsesCurrentOrderAndFallsBack(t *testing.T) {
	ctx := t.Context()
	pool := testdb.Pool(t)
	const raw = "https://image.tmdb.org/t/p/original/"
	_, err := pool.Exec(ctx, `
INSERT INTO users (id, email, username, password_hash, role) VALUES (1, 'editor@test.local', 'editor', 'fixture', 'admin');
INSERT INTO media (id, title, poster, metadata_status)
SELECT i, '作品' || i, 'https://image.tmdb.org/t/p/original/' || i || '.jpg', 'complete' FROM generate_series(1, 4) i;`)
	if err != nil {
		t.Fatal(err)
	}
	sources := map[string][]byte{}
	palette := []color.RGBA{{R: 220, A: 255}, {G: 200, A: 255}, {B: 220, A: 255}, {R: 200, G: 160, A: 255}}
	for i, swatch := range palette {
		img := image.NewRGBA(image.Rect(0, 0, 300, 450))
		draw.Draw(img, img.Bounds(), image.NewUniform(swatch), image.Point{}, draw.Src)
		var data bytes.Buffer
		if err := jpeg.Encode(&data, img, nil); err != nil {
			t.Fatal(err)
		}
		sources[fmt.Sprintf("/t/p/w780/%d.jpg", i+1)] = data.Bytes()
	}
	var mu sync.Mutex
	files := map[string][]byte{}
	var failDownload atomic.Bool
	tg := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		switch r.URL.Path {
		case "/botTEST/sendDocument":
			f, header, err := r.FormFile("document")
			if err != nil {
				http.Error(w, err.Error(), 400)
				return
			}
			defer f.Close()
			if !strings.HasSuffix(header.Filename, ".webp") {
				t.Errorf("unexpected filename %q", header.Filename)
			}
			id := strconv.Itoa(len(files) + 1)
			files[id], _ = io.ReadAll(f)
			fmt.Fprintf(w, `{"ok":true,"result":{"document":{"file_id":%q}}}`, id)
		case "/botTEST/getFile":
			fmt.Fprintf(w, `{"ok":true,"result":{"file_path":%q}}`, r.FormValue("file_id"))
		default:
			data := files[strings.TrimPrefix(r.URL.Path, "/file/botTEST/")]
			if len(data) == 0 || failDownload.Load() {
				http.NotFound(w, r)
				return
			}
			w.Write(data)
		}
	}))
	defer tg.Close()

	a, err := New(config.Config{Env: "production", AppSecret: "test-secret", SiteName: "Moovie", SiteURL: "http://moovie.test"},
		pool, slog.New(slog.NewTextHandler(io.Discard, nil)), Options{
			Telegram: telegram.New("TEST", "123", tg.URL, nil), DisablePoW: true,
			HTTP: &http.Client{Transport: coverOrigin(func(req *http.Request) (*http.Response, error) {
				data := sources[req.URL.Path]
				if req.URL.Host != "image.tmdb.org" || data == nil {
					return nil, fmt.Errorf("unexpected origin %s", req.URL)
				}
				return &http.Response{StatusCode: 200, ContentLength: int64(len(data)), Header: http.Header{"Content-Type": {"image/jpeg"}}, Body: io.NopCloser(bytes.NewReader(data))}, nil
			})},
		})
	if err != nil {
		t.Fatal(err)
	}
	router := a.Router()
	get := func(path string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		router.ServeHTTP(w, httptest.NewRequest(http.MethodGet, path, nil))
		return w
	}
	draft := collections.Draft{OwnerID: 1, Slug: "ordered-cover", Title: "有顺序的片单", MediaIDs: []int64{1, 2, 3, 4}, Submit: true}
	id, err := a.Collections.Save(ctx, draft)
	if err != nil {
		t.Fatal(err)
	}
	current := func() collections.Collection {
		t.Helper()
		list, err := a.Collections.ByID(ctx, id)
		if err != nil {
			t.Fatal(err)
		}
		return list
	}
	publish := func() {
		t.Helper()
		if err := a.Collections.Review(ctx, id, 1, current().UpdatedAt, "approve", ""); err != nil {
			t.Fatal(err)
		}
	}
	publish()
	if page := get("/list"); page.Code != 200 || strings.Contains(page.Body.String(), "data-cover=") ||
		!strings.Contains(page.Body.String(), `<div class="covers"><img src="/img/`) {
		t.Fatalf("unprepared collection should use the poster grid: %d", page.Code)
	}
	// The same unique queued job is used by chart updates and periodic scans.
	a.enqueueImageWarm(ctx)
	a.enqueueImageWarm(ctx)
	var queued int
	if err := pool.QueryRow(ctx, "SELECT count(*) FROM jobs WHERE kind=$1 AND status='queued'", imageWarmJob).Scan(&queued); err != nil || queued != 1 {
		t.Fatalf("warm queue count %d, %v", queued, err)
	}

	awaitCover := func() string {
		t.Helper()
		if err := a.warmImages(ctx, jobs.Job{}); err != nil {
			t.Fatal(err)
		}
		deadline := time.Now().Add(4 * time.Second)
		for time.Now().Before(deadline) {
			if link := current().CoverImage(); link != "" {
				return link
			}
			time.Sleep(10 * time.Millisecond)
		}
		t.Fatal("cover upload was not recorded")
		return ""
	}
	first := awaitCover()
	checkCover := func(link string, dominant int) {
		t.Helper()
		w := get(link)
		if w.Code != 200 || w.Header().Get("Cache-Control") != "private, no-store" || w.Header().Get("Content-Type") != "image/webp" {
			t.Fatalf("cover: HTTP %d %v", w.Code, w.Header())
		}
		im, _, err := image.Decode(w.Body)
		if err != nil || im.Bounds() != image.Rect(0, 0, 840, 400) {
			t.Fatalf("cover dimensions, decode error = %v", err)
		}
		r, g, b, _ := im.At(105, 200).RGBA()
		channels := [3]uint32{r, g, b}
		if channels[dominant] < 2*channels[(dominant+1)%3] || channels[dominant] < 2*channels[(dominant+2)%3] {
			t.Fatalf("incorrect first tile: %v", channels)
		}
	}
	checkCover(first, 0)
	if page := get("/list"); !strings.Contains(page.Body.String(), first) || !strings.Contains(page.Body.String(), `<template><img src="/img/`) {
		t.Fatal("public listing needs composite and inert grid fallback")
	}
	failDownload.Store(true)
	if fall := get(first); fall.Code != 404 || fall.Header().Get("Cache-Control") != "private, no-store" {
		t.Fatalf("unreachable cover must trigger the grid fallback: %d %v", fall.Code, fall.Header())
	}
	failDownload.Store(false)

	draft.ID, draft.Base = id, current().UpdatedAt
	draft.MediaIDs = []int64{3, 1, 2, 4}
	if _, err := a.Collections.Save(ctx, draft); err != nil {
		t.Fatal(err)
	}
	if current().CoverImage() != first {
		t.Fatal("a pending revision must not affect the published cover")
	}
	publish()
	if current().CoverImage() != "" || get(first).Code != 404 {
		t.Fatal("previous composition should be rejected after the new order goes public")
	}
	second := awaitCover()
	if second == first {
		t.Fatal("cover key did not change after reordering")
	}
	checkCover(second, 2)
	if err := a.Collections.Withdraw(ctx, id, 1, current().UpdatedAt, true); err != nil {
		t.Fatal(err)
	}
	if visible := get("/list/" + draft.Slug); visible.Code != 200 ||
		get(second).Code != 404 || current().CoverImage() != "" {
		t.Fatal("link-only collection retains its existing visibility without a publicly fetchable cover")
	}
	if err := a.Collections.SetLinkVisibility(ctx, id, 1, current().UpdatedAt, false); err != nil {
		t.Fatal(err)
	}
	if get("/list/"+draft.Slug).Code != 404 || get(second).Code != 404 {
		t.Fatal("an old public cover must not expose the new private collection")
	}
	// Poster mismatch and an existing color must both prevent overwrites.
	if err := a.Media.RecordPosterColor(ctx, []int64{1}, raw+"1.jpg", "#123456"); err != nil {
		t.Fatal(err)
	}
	if err := a.Media.RecordPosterColor(ctx, []int64{1}, raw+"1.jpg", "#ffffff"); err != nil {
		t.Fatal(err)
	}
	detail := get("/m/1")
	if !strings.Contains(detail.Body.String(), `style="--c:#123456"`) {
		t.Fatal("detail must use the recorded tint")
	}
	if missing, err := a.Media.WithoutPosterColor(ctx, []int64{1}); err != nil || missing[1] {
		t.Fatalf("a poster that already has a tint must not be re-read for color: %v %v", missing, err)
	}
	if _, err := pool.Exec(ctx, "UPDATE media SET poster=$1 WHERE id=1", raw+"2.jpg"); err != nil {
		t.Fatal(err)
	}
	if err := a.Media.RecordPosterColor(ctx, []int64{1}, raw+"1.jpg", "#123456"); err != nil {
		t.Fatal(err)
	}
	m, err := a.Media.Get(ctx, 1)
	if err != nil || m.PosterColor != "" {
		t.Fatalf("poster replacement should clear color: %q, %v", m.PosterColor, err)
	}
	if missing, err := a.Media.WithoutPosterColor(ctx, []int64{1}); err != nil || !missing[1] {
		t.Fatalf("a replaced poster without a tint must be warmed for color again: %v %v", missing, err)
	}
}
