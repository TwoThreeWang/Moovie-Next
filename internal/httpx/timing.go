package httpx

import (
	"fmt"
	"strings"
	"sync"
	"time"

	"github.com/gin-gonic/gin"
)

const timingKey = "httpx.timing"

type timingEntry struct {
	name string
	desc string
	dur  time.Duration
}

// ServerTiming 收集单次请求各阶段耗时并生成标准 Server-Timing 响应头。
// 并发安全，可在 errgroup 等协程里安全调用。
type ServerTiming struct {
	mu        sync.Mutex
	startedAt time.Time
	entries   []timingEntry
}

// Timing 返回绑定在请求上下文上的 ServerTiming，不存在时自动创建。
// 若需在并发协程里记录耗时，应先在主协程调用 Timing(c) 再把返回值传入协程。
func Timing(c *gin.Context) *ServerTiming {
	if c == nil {
		return &ServerTiming{startedAt: time.Now()}
	}
	if v, ok := c.Get(timingKey); ok {
		if t, ok := v.(*ServerTiming); ok && t != nil {
			return t
		}
	}
	t := &ServerTiming{startedAt: time.Now()}
	c.Set(timingKey, t)
	return t
}

// Add 记录或累加同名指标的耗时。desc 非空时会更新该指标的描述。
func (t *ServerTiming) Add(name, desc string, d time.Duration) {
	if t == nil || name == "" {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	for i := range t.entries {
		if t.entries[i].name == name {
			t.entries[i].dur += d
			if desc != "" {
				t.entries[i].desc = desc
			}
			return
		}
	}
	t.entries = append(t.entries, timingEntry{name: name, desc: desc, dur: d})
}

// SetDesc 更新已有指标的描述（不存在时追加）。
func (t *ServerTiming) SetDesc(name, desc string) {
	if t == nil || name == "" {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	for i := range t.entries {
		if t.entries[i].name == name {
			t.entries[i].desc = desc
			return
		}
	}
	t.entries = append(t.entries, timingEntry{name: name, desc: desc})
}

var descEscaper = strings.NewReplacer(`\`, `\\`, `"`, `\"`)

// Header 格式化为标准 Server-Timing 头值。没有任何记录时返回空字符串。
func (t *ServerTiming) Header() string {
	if t == nil {
		return ""
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if len(t.entries) == 0 {
		return ""
	}
	parts := make([]string, 0, len(t.entries))
	for _, e := range t.entries {
		ms := float64(e.dur.Microseconds()) / 1000.0
		if e.desc != "" {
			parts = append(parts, fmt.Sprintf(`%s;desc="%s";dur=%.2f`, e.name, descEscaper.Replace(e.desc), ms))
		} else {
			parts = append(parts, fmt.Sprintf(`%s;dur=%.2f`, e.name, ms))
		}
	}
	return strings.Join(parts, ", ")
}

// Write 在仍有未记录响应时将 Server-Timing 写入响应头。
func (t *ServerTiming) Write(c *gin.Context) {
	if c == nil {
		return
	}
	if value := t.Header(); value != "" {
		c.Header("Server-Timing", value)
	}
}

// EnsureAndWrite 在写响应头前确保至少存在一条耗时记录并输出 Server-Timing。
func (t *ServerTiming) EnsureAndWrite(c *gin.Context) {
	if t == nil || c == nil {
		return
	}
	t.mu.Lock()
	empty := len(t.entries) == 0
	startedAt := t.startedAt
	t.mu.Unlock()
	if empty {
		var d time.Duration
		if !startedAt.IsZero() {
			d = time.Since(startedAt)
		}
		t.Add("app", "", d)
	}
	t.Write(c)
}
