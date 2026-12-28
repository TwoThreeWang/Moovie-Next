package mail

import (
	"context"
	"errors"
	"log/slog"
	"time"

	"github.com/jackc/pgx/v5"

	"moovie/internal/db"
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

func (m *Mailer) checkSender(ctx context.Context, logger *slog.Logger) error {
	s, ok := ctx.Value(sender{}).(sender)
	if !ok || s.ip == "" {
		return nil
	}
	ip := Fingerprint(s.ip)
	var blocked bool
	err := db.InTx(ctx, m.db, func(tx pgx.Tx) error {
		// 先锁住这个 IP 的额度，跨实例并发也只能消耗一次同一份额度。
		if _, err := tx.Exec(ctx, `INSERT INTO mail_ip_limits(ip_hash) VALUES ($1) ON CONFLICT DO NOTHING`, ip); err != nil {
			return err
		}
		var tokens float64
		var updated, now time.Time
		var until *time.Time
		err := tx.QueryRow(ctx, `SELECT tokens, updated_at, blocked_until, clock_timestamp()
FROM mail_ip_limits WHERE ip_hash=$1 FOR UPDATE`, ip).Scan(&tokens, &updated, &until, &now)
		if err != nil {
			return err
		}
		if until != nil && now.Before(*until) {
			blocked = true
			if s.userID == 0 {
				return nil
			}
			var hits int
			err = tx.QueryRow(ctx, `INSERT INTO mail_ip_hits(ip_hash,user_id,blocked_until,hits)
VALUES ($1,$2,$3,1) ON CONFLICT (ip_hash,user_id) DO UPDATE SET
hits=CASE WHEN mail_ip_hits.blocked_until=EXCLUDED.blocked_until THEN mail_ip_hits.hits+1 ELSE 1 END,
blocked_until=EXCLUDED.blocked_until RETURNING hits`, ip, s.userID, until).Scan(&hits)
			if err != nil {
				return err
			}
			if hits == 5 && m.BanAbuser != nil {
				return m.BanAbuser(ctx, tx, s.userID)
			}
			return nil
		}
		// 首次超限只启动一小时封控，后续请求才计入账号处罚。
		tokens = min(10, tokens+now.Sub(updated).Minutes()/6)
		until = nil
		if tokens < 1 {
			blocked = true
			end := now.Add(time.Hour)
			until = &end
			tokens = 0
		} else {
			tokens--
		}
		_, err = tx.Exec(ctx, `UPDATE mail_ip_limits SET tokens=$2, updated_at=$3, blocked_until=$4 WHERE ip_hash=$1`, ip, tokens, now, until)
		return err
	})
	if err != nil {
		return err
	}
	if blocked {
		logger.Warn("IP 发信风控拦截", "ip_hash", ip, "user_id", s.userID)
		return ErrSuppressed
	}
	return nil
}
