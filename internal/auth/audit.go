package auth

import (
	"crypto/sha256"
	"encoding/hex"

	"github.com/gin-gonic/gin"
)

// AuditEvent 只收集排查需要的业务信息。事件名、原因使用程序定义的固定值。
type AuditEvent struct {
	DoubanIDs                            []string
	Event, Reason                        string
	TargetUserID, ObjectID               int64
	EmailHash, IssuedSessionRef, FlowRef string
}

func Audit(c *gin.Context) *AuditEvent {
	const key = "security_audit"
	if value, ok := c.Get(key); ok {
		return value.(*AuditEvent)
	}
	event := &AuditEvent{}
	c.Set(key, event)
	return event
}

// AuditRef 只用于关联高熵随机凭证，不保留凭证本身。
func AuditRef(token string) string {
	if token == "" {
		return ""
	}
	digest := sha256.Sum256([]byte("audit:" + token))
	return hex.EncodeToString(digest[:16])
}

func (e *AuditEvent) Target(user *User) {
	if user != nil {
		e.TargetUserID = user.ID
	}
}
