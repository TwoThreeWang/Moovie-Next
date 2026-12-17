package app_test

import (
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"moovie/internal/app"
	"moovie/internal/config"
)

func tvDownloadRouter(t *testing.T, transport roundTripFunc) http.Handler {
	t.Helper()
	a, err := app.New(config.Config{Env: "production"}, nil, slog.Default(), app.Options{
		HTTP: &http.Client{Transport: transport}, DisablePoW: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	return a.Router()
}

type tvChunkReader func([]byte) (int, error)

func (read tvChunkReader) Read(p []byte) (int, error) { return read(p) }

// 经过完整的路由和中间件，读下一段时上一段应已写到客户端。
func TestTVDownloadStreams(t *testing.T) {
	w := httptest.NewRecorder()
	second := tvChunkReader(func(p []byte) (int, error) {
		if w.Body.String() != "abc" {
			t.Error("第一段被缓存在服务端")
		}
		return copy(p, "def"), io.EOF
	})
	router := tvDownloadRouter(t, func(*http.Request) (*http.Response, error) {
		return &http.Response{
			StatusCode: 200, ContentLength: 6,
			Header: http.Header{"Content-Type": {"application/vnd.android.package-archive"}},
			Body:   io.NopCloser(io.MultiReader(strings.NewReader("abc"), second)),
		}, nil
	})
	req := httptest.NewRequest("GET", "/tv/download/0.4.1", nil)
	req.Header.Set("Accept-Encoding", "gzip")
	router.ServeHTTP(w, req)
	if w.Body.String() != "abcdef" {
		t.Fatalf("下载内容有误: %q", w.Body)
	}
}

func TestTVDownload(t *testing.T) {
	const origin = "https://github.com/TwoThreeWang/Moovie-Next/releases/download/tv-v0.4.1/moovie-tv-0.4.1.apk"
	const asset = "https://release-assets.githubusercontent.com/asset?signature=secret"
	for _, tc := range []struct {
		method, byteRange          string
		status                     int
		contentRange, length, body string
	}{
		{"GET", "", 200, "", "6", "abcdef"},
		{"HEAD", "", 200, "", "6", ""},
		{"GET", "bytes=3-", 206, "bytes 3-5/6", "3", "def"},
		{"GET", "bytes=9-", 416, "bytes */6", "", ""},
	} {
		t.Run(tc.method+tc.byteRange, func(t *testing.T) {
			router := tvDownloadRouter(t, func(r *http.Request) (*http.Response, error) {
				if r.Method != tc.method || r.Header.Get("Range") != tc.byteRange || r.Header.Get("Accept-Encoding") != "identity" {
					t.Fatalf("回源请求有误: %s %v", r.Method, r.Header)
				}
				if r.Header.Get("Cookie") != "" || r.Header.Get("Authorization") != "" {
					t.Fatal("不能向 GitHub 发送用户凭证")
				}
				if tc.byteRange != "" && r.Header.Get("If-Range") != `"v1"` {
					t.Fatal("丢失 If-Range")
				}
				switch r.URL.String() {
				case origin:
					return &http.Response{StatusCode: 302, Header: http.Header{"Location": {asset}}, Body: http.NoBody}, nil
				case asset:
					header := http.Header{
						"Content-Type": {"application/octet-stream"}, "Accept-Ranges": {"bytes"},
						"Set-Cookie": {"private=secret"}, "Content-Range": {tc.contentRange}, "Etag": {`"v1"`},
					}
					body := "abcdef"
					if tc.status == 206 {
						body = "def"
					}
					return &http.Response{StatusCode: tc.status, Header: header, ContentLength: int64(len(body)), Body: io.NopCloser(strings.NewReader(body))}, nil
				default:
					t.Fatalf("意外的回源地址: %s", r.URL)
					return nil, nil
				}
			})
			req := httptest.NewRequest(tc.method, "/tv/download/0.4.1?url=https://example.com", nil)
			req.Header.Set("Cookie", "session=private")
			req.Header.Set("Authorization", "Bearer private")
			if tc.byteRange != "" {
				req.Header.Set("Range", tc.byteRange)
				req.Header.Set("If-Range", `"v1"`)
			}
			w := httptest.NewRecorder()
			router.ServeHTTP(w, req)
			h := w.Result().Header
			if w.Code != tc.status || w.Body.String() != tc.body || h.Get("Content-Range") != tc.contentRange || h.Get("Content-Length") != tc.length {
				t.Fatalf("下载响应有误: %d %v %q", w.Code, h, w.Body)
			}
			if h.Get("Location") != "" || h.Get("Set-Cookie") != "" {
				t.Fatalf("泄露上游响应头: %v", h)
			}
			if tc.status == 416 {
				if h.Get("Cache-Control") != "no-store" {
					t.Fatal("错误响应不应缓存")
				}
				return
			}
			if h.Get("Content-Type") != "application/vnd.android.package-archive" || h.Get("Content-Disposition") != `attachment; filename="moovie-tv-0.4.1.apk"` ||
				h.Get("Accept-Ranges") != "bytes" || h.Get("ETag") != `"v1"` || !strings.Contains(h.Get("Cache-Control"), "public") {
				t.Fatalf("缺少下载响应头: %v", h)
			}
		})
	}
}

func TestTVDownloadErrors(t *testing.T) {
	router := tvDownloadRouter(t, func(r *http.Request) (*http.Response, error) {
		if r.URL.Host != "github.com" {
			t.Fatalf("不应访问 %s", r.URL)
		}
		switch {
		case strings.HasSuffix(r.URL.Path, "-1.0.0.apk"):
			return &http.Response{StatusCode: 404, Body: http.NoBody}, nil
		case strings.HasSuffix(r.URL.Path, "-1.0.1.apk"):
			return &http.Response{StatusCode: 302, Header: http.Header{"Location": {"https://release-assets.githubusercontent.com.example.org/fake"}}, Body: http.NoBody}, nil
		case strings.HasSuffix(r.URL.Path, "-1.0.2.apk"):
			return &http.Response{StatusCode: 200, Header: http.Header{"Content-Type": {"text/html"}}, Body: http.NoBody}, nil
		case strings.HasSuffix(r.URL.Path, "-1.0.3.apk"):
			return nil, errors.New("connection failed")
		}
		t.Fatalf("无效版本不应回源: %s", r.URL)
		return nil, nil
	})
	for version, status := range map[string]int{
		"latest": 400, "1.2": 400, "tv-v0.4.1": 400, "1.2.3.apk": 400, "1.2.3%3Furl=evil": 400,
		"1.0.0": 404, "1.0.1": 502, "1.0.2": 502, "1.0.3": 502,
	} {
		w := httptest.NewRecorder()
		router.ServeHTTP(w, httptest.NewRequest("GET", "/tv/download/"+version, nil))
		if w.Code != status || w.Header().Get("Cache-Control") != "no-store" || w.Header().Get("Location") != "" {
			t.Errorf("%s: %d %v", version, w.Code, w.Header())
		}
	}
}
