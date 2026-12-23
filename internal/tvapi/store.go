// Package tvapi 存取电视版（tv/ 目录）要用的数据：扫码配对的会话和电视的登录凭证。接口在 internal/app/tv.go。
//
// 配对流程（tv/README.md 第 4 节）：
//  1. 电视生成一对临时密钥，调 CreatePairing 拿到 6 位码和一个只有它知道的轮询密钥，屏幕上显示二维码和 6 位码；
//  2. 用户在已登录的手机上打开二维码里的链接（或输入 6 位码），手机用电视的公钥把订阅地址加密，调 Confirm；
//  3. 电视轮询 Claim：确认过的会话换成一个电视凭证和那段密文，会话随即删除。
//
// 服务器只转交密文，看不到订阅地址；凭证明文只在 Claim 的返回值里出现一次。
package tvapi

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"math/big"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"

	"moovie/internal/db"
)

const (
	// PairingTTL 是配对码的有效期：够拿出手机扫码、登录，又不至于让屏幕上的码长期有效。
	PairingTTL = 10 * time.Minute
	// tokenIdle 是电视凭证多久没用就删掉。电视可能几个月不开，比插件宽松。
	tokenIdle = 180 * 24 * time.Hour
	// MaxSealedBytes 是手机交来的密文最大长度：订阅地址加上解析好的源列表（最多几十个），加密后在这个数以内。
	MaxSealedBytes = 32 << 10
	maxDevice      = 80
)

var (
	// ErrNoToken 表示凭证不存在或已经失效。
	ErrNoToken = errors.New("电视凭证无效")
	// ErrNoPairing 表示配对码不存在或已过期。
	ErrNoPairing = errors.New("配对码不存在或已过期")
	// ErrPending 表示还没有人在手机上打开确认页。
	ErrPending = errors.New("还在等手机扫码")
	// ErrScanned 表示手机已经打开了确认页，还没点确认。
	ErrScanned = errors.New("已扫码，还在等手机确认")
	// ErrConfirmed 表示这个配对码已经被确认过了（不能被第二个账号抢走）。
	ErrConfirmed = errors.New("这个配对码已经确认过了")
)

// Store 读写电视相关的表。
type Store struct{ pool *db.Pool }

// NewStore 创建 Store。
func NewStore(pool *db.Pool) *Store { return &Store{pool: pool} }

func hash(secret string) []byte {
	sum := sha256.Sum256([]byte(secret))
	return sum[:]
}

func randomHex(n int) (string, error) {
	buffer := make([]byte, n)
	if _, err := rand.Read(buffer); err != nil {
		return "", err
	}
	return hex.EncodeToString(buffer), nil
}

// randomCode 生成 6 位数字（第一位可以是 0）。
func randomCode() (string, error) {
	n, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
	if err != nil {
		return "", err
	}
	return fmt.Sprintf("%06d", n.Int64()), nil
}

// NormalizeCode 去掉用户输入里的空格和连字符；不是 6 位数字返回空字符串。
func NormalizeCode(code string) string {
	code = strings.Map(func(r rune) rune {
		if r == ' ' || r == '-' {
			return -1
		}
		return r
	}, strings.TrimSpace(code))
	if len(code) != 6 {
		return ""
	}
	for _, r := range code {
		if r < '0' || r > '9' {
			return ""
		}
	}
	return code
}

func clip(s string, n int) string {
	if runes := []rune(strings.TrimSpace(s)); len(runes) > n {
		return string(runes[:n])
	}
	return strings.TrimSpace(s)
}

// Pairing 是一个配对会话，给手机确认页显示用。
type Pairing struct {
	Code      string
	TVKey     string
	Device    string
	Confirmed bool
	ExpiresAt time.Time
}

// CreatePairing 开一个配对会话，返回 6 位码和电视轮询用的密钥（明文只在这时出现一次）。
func (s *Store) CreatePairing(ctx context.Context, tvKey, device string) (code, poll string, expires time.Time, err error) {
	if poll, err = randomHex(32); err != nil {
		return "", "", time.Time{}, err
	}
	poll = "mvp_" + poll
	expires = time.Now().Add(PairingTTL)
	// 过期的会话顺手删掉，6 位码才不会越用越少
	if _, err = s.pool.Exec(ctx, `DELETE FROM tv_pairings WHERE expires_at < now()`); err != nil {
		return "", "", time.Time{}, err
	}
	for attempt := 0; attempt < 5; attempt++ {
		if code, err = randomCode(); err != nil {
			return "", "", time.Time{}, err
		}
		_, err = s.pool.Exec(ctx, `INSERT INTO tv_pairings (code, poll_hash, tv_key, device, expires_at) VALUES ($1, $2, $3, $4, $5)`,
			code, hash(poll), tvKey, clip(device, maxDevice), expires)
		var pgErr *pgconn.PgError
		if errors.As(err, &pgErr) && pgErr.Code == "23505" {
			continue // 6 位码撞上了正在用的，换一个
		}
		return code, poll, expires, err
	}
	return "", "", time.Time{}, errors.New("配对码暂时用完了，请稍后再试")
}

// PairingByCode 读取一个还没过期的配对会话。scanned 为 true 时顺便记下手机已经打开了确认页。
func (s *Store) PairingByCode(ctx context.Context, code string, scanned bool) (*Pairing, error) {
	var p Pairing
	err := s.pool.QueryRow(ctx, `UPDATE tv_pairings SET scanned_at = CASE WHEN $2 AND scanned_at IS NULL THEN now() ELSE scanned_at END
WHERE code = $1 AND expires_at > now() RETURNING code, tv_key, device, user_id IS NOT NULL, expires_at`, code, scanned).Scan(&p.Code, &p.TVKey, &p.Device, &p.Confirmed, &p.ExpiresAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, ErrNoPairing
	}
	return &p, err
}

// Confirm 把配对会话交给这个账号，附上手机加密好的订阅配置（可以为空：账号里还没有订阅地址）。
// 一个配对码只能确认一次。
func (s *Store) Confirm(ctx context.Context, code string, userID int64, epoch int, sealed string) error {
	if len(sealed) > MaxSealedBytes {
		return errors.New("加密配置太长")
	}
	tag, err := s.pool.Exec(ctx, `UPDATE tv_pairings SET user_id = $2, session_epoch = $3, sealed = $4
WHERE code = $1 AND expires_at > now() AND user_id IS NULL`, code, userID, epoch, sealed)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 1 {
		return nil
	}
	if _, err := s.PairingByCode(ctx, code, false); err != nil {
		return err
	}
	return ErrConfirmed
}

// Claimed 是电视轮询成功时拿到的东西。
type Claimed struct {
	UserID int64
	Token  string
	Sealed string
}

// Claim 电视用轮询密钥来取结果：还没扫码返回 ErrPending，扫了没确认返回 ErrScanned；确认了就签发凭证、删掉会话。
// epochOK 由调用方检查账号当前的密码版本（确认之后改了密码、被封禁，就不签发）。
func (s *Store) Claim(ctx context.Context, poll string, epochOK func(userID int64, epoch int) (bool, error)) (*Claimed, error) {
	if len(poll) < 20 || len(poll) > 200 {
		return nil, ErrNoPairing
	}
	var result *Claimed
	err := db.InTx(ctx, s.pool, func(tx pgx.Tx) error {
		var id int64
		var userID *int64
		var epoch *int
		var sealed *string
		var device string
		var expires time.Time
		var scanned bool
		err := tx.QueryRow(ctx, `SELECT id, user_id, session_epoch, sealed, device, expires_at, scanned_at IS NOT NULL FROM tv_pairings WHERE poll_hash = $1 FOR UPDATE`,
			hash(poll)).Scan(&id, &userID, &epoch, &sealed, &device, &expires, &scanned)
		if errors.Is(err, pgx.ErrNoRows) {
			return ErrNoPairing
		}
		if err != nil {
			return err
		}
		if time.Now().After(expires) {
			_, err := tx.Exec(ctx, `DELETE FROM tv_pairings WHERE id = $1`, id)
			if err == nil {
				err = ErrNoPairing
			}
			return err
		}
		if userID == nil && scanned {
			return ErrScanned
		}
		if userID == nil {
			return ErrPending
		}
		if _, err := tx.Exec(ctx, `DELETE FROM tv_pairings WHERE id = $1`, id); err != nil {
			return err
		}
		ok, err := epochOK(*userID, *epoch)
		if err != nil {
			return err
		}
		if !ok {
			return ErrNoPairing
		}
		token, err := issue(ctx, tx, *userID, *epoch, device)
		if err != nil {
			return err
		}
		result = &Claimed{UserID: *userID, Token: token}
		if sealed != nil {
			result.Sealed = *sealed
		}
		return nil
	})
	// ErrNoPairing 时上面删掉过期 / 失效会话的语句要生效，所以在事务外面再删一次（事务里返回错误会回滚）
	if errors.Is(err, ErrNoPairing) {
		_, _ = s.pool.Exec(ctx, `DELETE FROM tv_pairings WHERE poll_hash = $1 AND (expires_at < now() OR user_id IS NOT NULL)`, hash(poll))
	}
	return result, err
}

type execer interface {
	Exec(ctx context.Context, sql string, arguments ...any) (pgconn.CommandTag, error)
}

func issue(ctx context.Context, tx execer, userID int64, epoch int, device string) (string, error) {
	secret, err := randomHex(32)
	if err != nil {
		return "", err
	}
	token := "mvt_" + secret
	_, err = tx.Exec(ctx, `INSERT INTO tv_tokens (user_id, token_hash, session_epoch, device) VALUES ($1, $2, $3, $4)`,
		userID, hash(token), epoch, clip(device, maxDevice))
	return token, err
}

// Issue signs in a TV after an existing account has been verified by WeChat.
func (s *Store) Issue(ctx context.Context, userID int64, epoch int, device string) (string, error) {
	return issue(ctx, s.pool, userID, epoch, device)
}

// Authenticate 校验电视凭证，返回用户 ID 和签发时的密码版本，顺便记下最近使用时间（一小时内只记一次）
// 和电视报的版本（version 为空时不改，2026-12 之前的版本不报）。
func (s *Store) Authenticate(ctx context.Context, token, version string) (userID int64, epoch int, err error) {
	if len(token) < 20 || len(token) > 200 {
		return 0, 0, ErrNoToken
	}
	err = s.pool.QueryRow(ctx, `UPDATE tv_tokens SET last_used_at = CASE WHEN last_used_at < now() - interval '1 hour' THEN now() ELSE last_used_at END,
  version = coalesce(nullif($2::text, ''), version)
WHERE token_hash = $1 RETURNING user_id, session_epoch`, hash(token), version).Scan(&userID, &epoch)
	if errors.Is(err, pgx.ErrNoRows) {
		return 0, 0, ErrNoToken
	}
	return userID, epoch, err
}

// Revoke 删掉一个凭证（电视上点「退出登录」）。
func (s *Store) Revoke(ctx context.Context, token string) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM tv_tokens WHERE token_hash = $1`, hash(token))
	return err
}

// RevokeAll 删掉用户的全部电视凭证（设置页点「退出所有电视」）。
func (s *Store) RevokeAll(ctx context.Context, userID int64) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM tv_tokens WHERE user_id = $1`, userID)
	return err
}

// Device 是一台登录着的电视，给设置页列出来。
type Device struct {
	Name     string
	LastUsed time.Time
}

// Devices 返回用户登录着的电视，最近用过的在前。
func (s *Store) Devices(ctx context.Context, userID int64) ([]Device, error) {
	rows, err := s.pool.Query(ctx, `SELECT device, last_used_at FROM tv_tokens WHERE user_id = $1 ORDER BY last_used_at DESC`, userID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	devices := []Device{}
	for rows.Next() {
		var d Device
		if err := rows.Scan(&d.Name, &d.LastUsed); err != nil {
			return nil, err
		}
		devices = append(devices, d)
	}
	return devices, rows.Err()
}

// TokenStats 是电视版的登录和活跃统计。
type TokenStats struct {
	Users     int
	Devices   int
	Active7d  int
	Active30d int
}

// Stats 返回电视版的独立用户数、已连接设备数和近 7 天、30 天活跃用户数。
func (s *Store) Stats(ctx context.Context) (TokenStats, error) {
	var st TokenStats
	err := s.pool.QueryRow(ctx, `SELECT
  count(DISTINCT user_id),
  count(*),
  count(DISTINCT user_id) FILTER (WHERE last_used_at >= now() - interval '7 days'),
  count(DISTINCT user_id) FILTER (WHERE last_used_at >= now() - interval '30 days')
FROM tv_tokens`).Scan(&st.Users, &st.Devices, &st.Active7d, &st.Active30d)
	return st, err
}

// Prune 删掉过期的配对会话和长期没用的凭证。
func (s *Store) Prune(ctx context.Context) error {
	if _, err := s.pool.Exec(ctx, `DELETE FROM tv_pairings WHERE expires_at < now()`); err != nil {
		return err
	}
	_, err := s.pool.Exec(ctx, `DELETE FROM tv_tokens WHERE last_used_at < now() - make_interval(secs => $1)`, tokenIdle.Seconds())
	return err
}
