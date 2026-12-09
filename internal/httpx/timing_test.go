package httpx

import (
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
)

func TestServerTimingFormatAndConcurrency(t *testing.T) {
	gin.SetMode(gin.TestMode)
	w := httptest.NewRecorder()
	c, _ := gin.CreateTestContext(w)

	timing := Timing(c)
	timing.Add("mirror", "miss", 1500*time.Microsecond)
	timing.Add("mirror", "hit", 500*time.Microsecond)
	timing.Add("tg", "", 12340*time.Microsecond)

	var wg sync.WaitGroup
	for range 10 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			timing.Add("db", "", time.Millisecond)
		}()
	}
	wg.Wait()

	timing.Write(c)
	want := `mirror;desc="hit";dur=2.00, tg;dur=12.34, db;dur=10.00`
	if got := w.Header().Get("Server-Timing"); got != want {
		t.Fatalf("Server-Timing = %q, want %q", got, want)
	}
}
