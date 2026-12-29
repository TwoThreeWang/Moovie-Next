package auth

import (
	"testing"
	"time"
)

func TestSessionAuditCompatibility(t *testing.T) {
	s := NewSessions("test-secret", time.Hour, nil)
	s.now = func() time.Time { return time.Unix(1000, 0) }
	legacy := "42.3.4600"
	old := legacy + "." + s.sign(legacy)
	first, second := s.Token(42, 3), s.Token(42, 3)
	if AuditRef(first) == AuditRef(second) {
		t.Fatal("同一秒登录的两个会话必须能区分")
	}
	for _, token := range []string{old, first, second} {
		if id, epoch, valid := s.Parse(token); !valid || id != 42 || epoch != 3 {
			t.Fatal("新旧会话都应保留原账号和密码版本")
		}
	}
}
