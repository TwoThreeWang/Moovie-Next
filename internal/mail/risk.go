package mail

import (
	"context"
	"errors"
	"time"

	"github.com/jackc/pgx/v5"
)

// ErrSuppressed 仅供内部判断是否实际发信，业务页面按正常请求响应。
var ErrSuppressed = errors.New("邮件已被风控拦截")

type sender struct {
	ip     string
	userID int64
}

// WithSender 只使用服务端解析的 IP 和已验证的登录身份。匿名请求的 userID 为 0。
func WithSender(ctx context.Context, ip string, userID int64) context.Context {
	return context.WithValue(ctx, sender{}, sender{ip: ip, userID: userID})
}

// recordBlocked 在发信事务中记录超限请求。首次超限开启一小时计数窗口，
// 之后只累计当前登录账号的拦截次数，匿名请求不参与封号。
func (m *Mailer) recordBlocked(ctx context.Context, tx pgx.Tx, ip string, userID int64, now time.Time) error {
	tag, err := tx.Exec(ctx, `INSERT INTO mail_ip_limits(ip_hash, blocked_until) VALUES ($1, $2)
ON CONFLICT (ip_hash) DO UPDATE SET blocked_until=EXCLUDED.blocked_until
WHERE mail_ip_limits.blocked_until <= $3`, ip, now.Add(time.Hour), now)
	if err != nil || tag.RowsAffected() != 0 || userID == 0 {
		return err
	}
	var hits int
	err = tx.QueryRow(ctx, `INSERT INTO mail_ip_hits(ip_hash,user_id,blocked_until,hits)
SELECT ip_hash,$2,blocked_until,1 FROM mail_ip_limits WHERE ip_hash=$1
ON CONFLICT (ip_hash,user_id) DO UPDATE SET
hits=CASE WHEN mail_ip_hits.blocked_until=EXCLUDED.blocked_until THEN mail_ip_hits.hits+1 ELSE 1 END,
blocked_until=EXCLUDED.blocked_until RETURNING hits`, ip, userID).Scan(&hits)
	if err != nil {
		return err
	}
	if hits == 5 && m.BanAbuser != nil {
		return m.BanAbuser(ctx, tx, userID)
	}
	return nil
}
