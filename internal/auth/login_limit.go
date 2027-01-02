package auth

import (
	"sync"
	"time"
)

// 登录限制独立于注册、重置等操作。每个维度保留最近三次尝试的时间。
type loginWindow struct {
	attempts    [3]time.Time
	failures    int
	lastFailure time.Time
}

type loginLimits struct {
	mu        sync.Mutex
	windows   map[string]loginWindow
	now       func() time.Time
	nextSweep time.Time
}

func newLoginLimits() *loginLimits {
	return &loginLimits{windows: make(map[string]loginWindow), now: time.Now}
}

func (l *loginLimits) allow(key string) time.Duration {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now()
	if now.After(l.nextSweep) {
		for k, w := range l.windows {
			if now.Sub(w.attempts[2]) >= time.Minute && now.Sub(w.lastFailure) >= 15*time.Minute {
				delete(l.windows, k)
			}
		}
		l.nextSweep = now.Add(time.Minute)
	}
	w := l.windows[key]
	if wait := w.attempts[0].Add(time.Minute).Sub(now); wait > 0 {
		return wait
	}
	w.attempts = [3]time.Time{w.attempts[1], w.attempts[2], now}
	l.windows[key] = w
	return 0
}

func (l *loginLimits) clear(key string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	delete(l.windows, key)
}

func (l *loginLimits) record(key string, failed bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	w := l.windows[key]
	now := l.now()
	if !failed || now.Sub(w.lastFailure) >= 15*time.Minute {
		w.failures = 0
	}
	if failed {
		w.failures++
		w.lastFailure = now
	}
	l.windows[key] = w
}

func (l *loginLimits) extraBits(key string) int {
	l.mu.Lock()
	defer l.mu.Unlock()
	w := l.windows[key]
	if w.failures >= 2 && l.now().Sub(w.lastFailure) < 15*time.Minute {
		return 2
	}
	return 0
}
