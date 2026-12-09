package imageproxy

import (
	"bytes"
	"context"
	"encoding/base64"
	"image"
	"image/color"
	"image/draw"
	"image/gif"
	"image/jpeg"
	"image/png"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/deepteams/webp/animation"
)

func pictureBytes(t *testing.T, width, height int, painted color.Color, alpha bool) []byte {
	t.Helper()
	img := image.NewNRGBA(image.Rect(0, 0, width, height))
	draw.Draw(img, img.Bounds(), image.NewUniform(painted), image.Point{}, draw.Src)
	var data bytes.Buffer
	var err error
	if alpha {
		err = png.Encode(&data, img)
	} else {
		err = jpeg.Encode(&data, img, nil)
	}
	if err != nil {
		t.Fatal(err)
	}
	return data.Bytes()
}

func originImage(data []byte, typ string) *http.Response {
	return &http.Response{StatusCode: 200, ContentLength: int64(len(data)),
		Header: http.Header{"Content-Type": {typ}}, Body: io.NopCloser(bytes.NewReader(data))}
}

func TestWebVariantsKeepVersionAndExactWidth(t *testing.T) {
	raw := "https://image.tmdb.org/t/p/original/a.jpg"
	for _, purpose := range []string{"poster", "still"} {
		t.Run(purpose, func(t *testing.T) {
			w, height := 1000, 1500
			if purpose == "still" {
				w, height = 1280, 720
			}
			data := pictureBytes(t, w, height, color.RGBA{R: 128, A: 255}, false)
			h := New(&http.Client{Transport: transportFunc(func(*http.Request) (*http.Response, error) {
				return originImage(data, "image/jpeg"), nil
			})}, "secret")
			r := imageRouter(h)
			legacy, _ := url.Parse(h.URL(raw, "card", "film", purpose))
			paths := map[string]bool{legacy.Path: true}
			for size, width := range map[string]int{"card": 240, "thumb": 420, "hero": 600, "display": 780} {
				link := h.WebURL(raw, size, "film", purpose)
				parsed, _ := url.Parse(link)
				if paths[parsed.Path] {
					t.Fatalf("%s shares a CDN path", size)
				}
				paths[parsed.Path] = true
				result := fetchImage(r, link, nil)
				cfg, format, err := image.DecodeConfig(result.Body)
				if result.Code != 200 || err != nil || format != "webp" || cfg.Width != width ||
					!strings.Contains(result.Header().Get("Cache-Control"), "immutable") ||
					result.Header().Get("Content-Type") != webpType {
					t.Fatalf("%s: HTTP %d, %s, %+v, %v, headers %v", size, result.Code, format, cfg, err, result.Header())
				}
				// Even a valid MAC for v1-shaped query parameters can't select
				// a different representation on this v2 path.
				sig := h.signature(strings.TrimPrefix(parsed.Path, "/img/"), "original")
				values := url.Values{"size": {"original"}, "sig": {base64.RawURLEncoding.EncodeToString(sig)}}
				if w := fetchImage(r, parsed.Path+"?"+values.Encode(), nil); w.Code != 403 {
					t.Fatalf("tampered v2 request: HTTP %d", w.Code)
				}
			}
			original := h.WebURL(raw, "original", "film", purpose)
			if original != h.URL(raw, "original", "film", purpose) || !bytes.Equal(fetchImage(r, original, nil).Body.Bytes(), data) {
				t.Fatal("original must be byte-for-byte")
			}
		})
	}
}

func TestVariantTransparencyAnimationAndFallbackCache(t *testing.T) {
	raw := "https://image.tmdb.org/t/p/original/a.png"
	small := pictureBytes(t, 80, 120, color.NRGBA{B: 200, A: 90}, true)
	var gifData, webpData bytes.Buffer
	frame := image.NewPaletted(image.Rect(0, 0, 2, 2), color.Palette{color.Black, color.White})
	second := image.NewPaletted(frame.Bounds(), frame.Palette)
	second.SetColorIndex(1, 1, 1)
	if err := gif.EncodeAll(&gifData, &gif.GIF{Image: []*image.Paletted{frame, second}, Delay: []int{10, 10}}); err != nil {
		t.Fatal(err)
	}
	enc := animation.NewEncoder(&webpData, 2, 2, &animation.EncodeOptions{Lossless: true})
	for _, img := range []*image.Paletted{frame, second} {
		if err := enc.AddFrame(img, 100*time.Millisecond); err != nil {
			t.Fatal(err)
		}
	}
	if err := enc.Close(); err != nil {
		t.Fatal(err)
	}
	webpStill, err := encodeWebP(image.NewNRGBA(image.Rect(0, 0, 80, 120)))
	if err != nil {
		t.Fatal(err)
	}
	for name, tc := range map[string]struct {
		data                 []byte
		typ                  string
		busy, missingPrimary bool
		want                 string
		immutable            bool
	}{
		"transparent small": {small, "image/png", false, false, webpType, true},
		"animated GIF":      {gifData.Bytes(), "image/gif", false, false, "image/gif", false},
		"animated WebP":     {webpData.Bytes(), webpType, false, false, webpType, false},
		"small WebP":        {webpStill, webpType, false, false, webpType, true},
		"encoder busy":      {small, "image/png", true, false, "image/png", false},
		"temporary source":  {small, "image/png", false, true, webpType, false},
	} {
		t.Run(name, func(t *testing.T) {
			h := New(&http.Client{Transport: transportFunc(func(req *http.Request) (*http.Response, error) {
				if tc.missingPrimary && req.URL.Path != "/t/p/original/a.png" {
					return &http.Response{StatusCode: 404, Header: make(http.Header), Body: http.NoBody}, nil
				}
				return originImage(tc.data, tc.typ), nil
			})}, "secret")
			if tc.busy {
				for range cap(h.resizeSlots) {
					h.resizeSlots <- struct{}{}
				}
			}
			link := h.WebURL(raw, "card", "film", "poster")
			r := imageRouter(h)
			w := fetchImage(r, link, nil)
			control := w.Header().Get("Cache-Control")
			if w.Code != 200 || w.Header().Get("Content-Type") != tc.want ||
				tc.immutable != strings.Contains(control, "immutable") {
				t.Fatalf("HTTP %d, %v", w.Code, w.Header())
			}
			if tc.want == webpType && tc.typ != webpType {
				im, _, err := image.Decode(bytes.NewReader(w.Body.Bytes()))
				if err != nil || im.Bounds().Dx() != 80 || im.Bounds().Dy() != 120 {
					t.Fatalf("small source grew or couldn't decode: %v", err)
				}
				if _, _, _, a := im.At(40, 60).RGBA(); a != 90*257 {
					t.Fatalf("alpha = %d, want %d", a, 90*257)
				}
			} else if !bytes.Equal(w.Body.Bytes(), tc.data) {
				t.Fatal("passthrough modified the original")
			}
			conditional := fetchImage(r, link, map[string]string{"If-None-Match": "*"})
			if tc.immutable {
				if conditional.Code != 304 || w.Header().Get("ETag") == "" {
					t.Fatalf("stable variant should revalidate: %d %v", conditional.Code, w.Header())
				}
			} else if control != "no-store" || conditional.Code != 200 || conditional.Header().Get("ETag") != "" {
				t.Fatalf("temporary response should neither cache nor revalidate: %d %v", conditional.Code, conditional.Header())
			}
			if tc.busy {
				release := time.AfterFunc(5*time.Millisecond, func() { <-h.resizeSlots })
				defer release.Stop()
				retry := fetchImage(r, link, nil)
				if retry.Header().Get("Content-Type") != webpType || !strings.Contains(retry.Header().Get("Cache-Control"), "immutable") {
					t.Fatalf("a brief burst should still produce the variant: %v", retry.Header())
				}
			}
		})
	}
}

func TestConcurrentVariantMissSharesOneFetch(t *testing.T) {
	data := pictureBytes(t, 500, 300, color.Black, false)
	var hits atomic.Int32
	started, unblock := make(chan struct{}), make(chan struct{})
	h := New(&http.Client{Transport: transportFunc(func(req *http.Request) (*http.Response, error) {
		if hits.Add(1) == 1 {
			close(started)
		}
		select {
		case <-unblock:
		case <-req.Context().Done():
			return nil, req.Context().Err()
		}
		return originImage(data, "image/jpeg"), nil
	})}, "secret")
	r := imageRouter(h)
	link := h.WebURL("https://image.tmdb.org/t/p/original/a.jpg", "card", "a", "still")
	var wg sync.WaitGroup
	for range 2 {
		wg.Go(func() {
			if w := fetchImage(r, link, nil); w.Code != 200 || w.Header().Get("Content-Type") != webpType {
				t.Errorf("HTTP %d, %v", w.Code, w.Header())
			}
		})
	}
	<-started
	deadline := time.Now().Add(2 * time.Second)
	for {
		h.mu.Lock()
		joined := false
		for _, flight := range h.flights {
			joined = flight.users == 2
		}
		h.mu.Unlock()
		if joined || time.Now().After(deadline) {
			break
		}
		time.Sleep(time.Millisecond)
	}
	close(unblock)
	wg.Wait()
	if hits.Load() != 1 {
		t.Fatalf("same uncached variant made %d upstream requests", hits.Load())
	}
}

// 发起生成的请求中途断开（关页面、懒加载图片滑出视口）时，同时在等的请求要自己重做，不能跟着 502。
func TestVariantWaiterSurvivesLeaderDisconnect(t *testing.T) {
	data := pictureBytes(t, 500, 300, color.Black, false)
	var hits atomic.Int32
	started := make(chan struct{})
	h := New(&http.Client{Transport: transportFunc(func(req *http.Request) (*http.Response, error) {
		if err := req.Context().Err(); err != nil {
			return nil, err
		}
		if hits.Add(1) == 1 {
			close(started)
			<-req.Context().Done()
			return nil, req.Context().Err()
		}
		return originImage(data, "image/jpeg"), nil
	})}, "secret")
	r := imageRouter(h)
	link := h.WebURL("https://image.tmdb.org/t/p/original/leave.jpg", "card", "a", "still")

	leaderCtx, leave := context.WithCancel(t.Context())
	leaderDone := make(chan struct{})
	go func() {
		defer close(leaderDone)
		r.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, link, nil).WithContext(leaderCtx))
	}()
	<-started
	waiter := make(chan *httptest.ResponseRecorder, 1)
	go func() { waiter <- fetchImage(r, link, nil) }()
	deadline := time.Now().Add(2 * time.Second)
	for {
		h.mu.Lock()
		joined := false
		for _, flight := range h.flights {
			joined = flight.users == 2
		}
		h.mu.Unlock()
		if joined {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("second request never joined the flight")
		}
		time.Sleep(time.Millisecond)
	}
	leave()
	<-leaderDone
	w := <-waiter
	if w.Code != 200 || w.Header().Get("Content-Type") != webpType || !strings.Contains(w.Header().Get("Cache-Control"), "immutable") {
		t.Fatalf("waiter must redo the work after the leader left: HTTP %d %v", w.Code, w.Header())
	}
	if hits.Load() != 2 {
		t.Fatalf("expected the waiter to fetch once more, saw %d upstream requests", hits.Load())
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.flights) != 0 {
		t.Fatalf("finished flights must not stay registered: %d", len(h.flights))
	}
}
