package relay

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/gin-gonic/gin"
	"moovie/internal/auth"
)

func TestParseSubscription(t *testing.T) {
	base, _ := url.Parse("https://box.example/tv/config.json")
	config := "\ufeff" + `{
 // comments
 "sites": [
 {"key":"lz","name":"<b>量子</b>","type":1,"api":"https://LZ.example/api/"},
 {"key":"dup","type":1,"api":"https://lz.example/api"},
 {"key":"xml","name":"XML","type":"0","api":"http://xml.example/api"},
 {"type":1,"name":"相对","api":"./cms/api.php"},
 {"type":3,"api":"csp_X"},
 {"type":1,"api":"https://x.example/api","searchable":0},
 ], /* comment */
 }`
	got := parseSubscription([]byte(config), base)
	if len(got.Sources) != 3 || got.Sources[0] != (Source{"lz", "量子", "https://lz.example/api/"}) || got.Sources[1].API != "http://xml.example/api" || got.Sources[2].API != "https://box.example/tv/cms/api.php" || len(got.Errors) != 2 {
		t.Fatalf("TVBox: %+v", got)
	}
	standard := parseSubscription([]byte(`{"sources":[{"name":"相对","api":"https://box.example/tv/cms/api.php"},{"api":"javascript:bad"},{"key":"a","api":"https://a.example"},{"key":"a","api":"https://b.example"}]}`), base)
	if len(standard.Sources) != 2 || standard.Sources[0].Key != got.Sources[2].Key || len(standard.Errors) != 2 {
		t.Fatalf("standard: %+v", standard)
	}
	for input, want := range map[string]string{
		`{"sources":[] // comment`:                 "不是合法的 JSON",
		`{"urls":[{"name":"仓","url":"./a.json"}]}`: "https://box.example/tv/a.json",
		strings.Repeat("ab12", 40):                 "加密或编码",
	} {
		res := parseSubscription([]byte(input), base)
		if len(res.Sources) != 0 || len(res.Errors) == 0 || !strings.Contains(res.Errors[0], want) {
			t.Fatalf("%q: %+v", input, res)
		}
	}
}

func TestSharedSubscriptionAndQueryRoutes(t *testing.T) {
	var hits atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		switch r.URL.Path {
		case "/bad":
			http.Error(w, "unauthorized", http.StatusUnauthorized)
		case "/query":
			w.Write([]byte(`{"list":[]}`))
		default:
			w.Write([]byte(`{"sources":[{"key":"one","name":"源","api":"https://source.example/api"}]}`))
		}
	}))
	defer upstream.Close()
	gin.SetMode(gin.TestMode)
	router := gin.New()
	authenticated := func(c *gin.Context) { c.Set("user", &auth.User{ID: 1}); c.Next() }
	r := newRelay(true)
	r.RegisterAuthenticated(router.Group("/api", authenticated))
	r.RegisterAuthenticated(router.Group("/api/tv", authenticated))
	get := func(path, target string) *httptest.ResponseRecorder {
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, httptest.NewRequest("GET", path+"?url="+url.QueryEscape(upstream.URL+target), nil))
		return rec
	}
	var results []subscription
	for _, path := range []string{"/api/subscription/read", "/api/tv/subscription/read"} {
		rec := get(path, "/sub")
		var result subscription
		if rec.Code != 200 || json.Unmarshal(rec.Body.Bytes(), &result) != nil || len(result.Sources) != 1 {
			t.Fatalf("%s: %d %s", path, rec.Code, rec.Body.String())
		}
		results = append(results, result)
	}
	if !reflect.DeepEqual(results[0], results[1]) || hits.Load() != 1 {
		t.Fatalf("subscriptions not shared: %+v hits=%d", results, hits.Load())
	}
	for _, path := range []string{"/api/relay", "/api/tv/relay"} {
		rec := get(path, "/query")
		if rec.Code != 200 || rec.Body.String() != `{"list":[]}` {
			t.Fatalf("%s: %d %s", path, rec.Code, rec.Body.String())
		}
	}
	if hits.Load() != 2 {
		t.Fatalf("query not shared: %d", hits.Load())
	}
	if rec := get("/api/tv/relay", "/bad"); rec.Code != 502 {
		t.Fatalf("upstream unauthorized should not invalidate TV token: %d", rec.Code)
	}
}
