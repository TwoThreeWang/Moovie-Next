package app

import (
	"net/http/httptest"
	"testing"

	"github.com/gin-gonic/gin"
)

func TestClientVersion(t *testing.T) {
	for header, want := range map[string]string{
		"":              "",
		"1.0.1":         "1.0.1",
		" 0.2.57 ":      "0.2.57",
		"0.2.57 (57)":   "0.2.57 (57)",
		"1.0.1<script>": "",
		"版本1":           "",
		"1234567890123456789012345678901234567890x": "",
	} {
		c, _ := gin.CreateTestContext(httptest.NewRecorder())
		c.Request = httptest.NewRequest("GET", "/", nil)
		c.Request.Header.Set("X-Moovie-Version", header)
		if got := clientVersion(c); got != want {
			t.Errorf("clientVersion(%q) = %q，应该是 %q", header, got, want)
		}
	}
}
