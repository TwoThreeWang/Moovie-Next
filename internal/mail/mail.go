// Package mail 负责发邮件：SMTP 发信、收件域名检查、发信频率限制。
//
// 只发和账号有关的邮件（注册验证码、重置密码、确认新邮箱），不发通知和营销邮件。
package mail

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"mime"
	"mime/multipart"
	"net"
	"net/mail"
	"net/smtp"
	"net/textproto"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"

	"moovie/internal/db"
)

var (
	// ErrDisabled 表示没有配置邮件服务。
	ErrDisabled = errors.New("邮件服务暂时不可用，请联系管理员")
	// ErrInvalid 表示邮箱格式不对。
	ErrInvalid = errors.New("邮箱格式不正确")
	// ErrTooSoon 表示同一个邮箱刚收过一封。
	ErrTooSoon = errors.New("邮件发得太频繁，请 1 分钟后再试")
	// ErrTooMany 表示同一个邮箱一天内收得太多。
	ErrTooMany = errors.New("这个邮箱今天收到的邮件太多了，请明天再试")
	// ErrBusy 表示全站这一小时发得太多（防止被刷）。
	ErrBusy = errors.New("邮件服务繁忙，请稍后再试")
	// ErrSend 表示邮件服务器拒收或连不上。
	ErrSend = errors.New("邮件发送失败，请稍后再试")
)

// Message 是一封邮件，同时发纯文本和 HTML 两个版本（见 layout.go）。
// Kind 用于日志和频率统计（register、reset、email 等）。
type Message struct {
	To      string
	Subject string
	Title   string // 正文开头的大标题
	Text    string // 按钮前的正文，段落之间空一行
	Button  Button // 主按钮，可以不填
	Note    string // 按钮后的正文，可以不填
	Kind    string
	// Security 表示安全提醒（如"邮箱已修改"）：不受单个收件人的频率限制，仍受 IP 和全站上限，
	// 免得有人先刷满对方的次数，让提醒发不出去。
	Security bool
	// Reserve 在邮件配额检查通过后、SMTP 发送前，与发信日志同事务执行。
	Reserve func(context.Context, pgx.Tx) error
}

// Button 是邮件里的主按钮。纯文本版本里显示为"Label：URL"。
type Button struct{ Label, URL string }

// Site 是邮件页头的站名和页脚的网址。
type Site struct{ Name, URL string }

// Transport 把一封编好的邮件交给邮件服务器。
type Transport interface {
	Send(ctx context.Context, from, to string, raw []byte) error
}

// Limits 是发信频率限制。
type Limits struct {
	Gap     time.Duration // 同一个收件人两封之间至少隔多久
	PerDay  int           // 同一个收件人 24 小时内最多几封
	PerHour int           // 全站每小时最多几封
}

// DefaultLimits 是默认的发信频率限制。
var DefaultLimits = Limits{Gap: time.Minute, PerDay: 5, PerHour: 200}

// Mailer 发邮件。所有邮件都经过这里：先查收件域名，再查频率，最后交给 Transport。
type Mailer struct {
	// BanAbuser 在同一事务内执行账号处罚。未配置时仅拦截邮件。
	BanAbuser func(context.Context, pgx.Tx, int64) error
	transport Transport
	checker   *Checker
	db        *db.Pool
	from      string
	site      Site
	limits    Limits
	log       *slog.Logger
}

// New 创建 Mailer。transport 为 nil 时 Send 一律返回 ErrDisabled。
func New(transport Transport, checker *Checker, q *db.Pool, from string, site Site, limits Limits, log *slog.Logger) *Mailer {
	return &Mailer{transport: transport, checker: checker, db: q, from: from, site: site, limits: limits, log: log}
}

// Enabled 表示配置了邮件服务。
func (m *Mailer) Enabled() bool { return m != nil && m.transport != nil }

// Checker 返回收件域名检查器，给填写邮箱的入口当场检查用。
func (m *Mailer) Checker() *Checker {
	if m == nil {
		return nil
	}
	return m.checker
}

// Validate 检查用户填写的新邮箱：格式和收件域名。用在注册、改邮箱这些入口，放在发信计数之前。
func Validate(ctx context.Context, checker *Checker, address string) error {
	parsed, err := mail.ParseAddress(address)
	if err != nil || parsed.Address != address || len(address) > 254 || strings.ContainsAny(address, "\r\n") {
		return ErrInvalid
	}
	if checker == nil {
		return nil
	}
	return checker.Check(ctx, address)
}

// Send 发一封邮件。收件域名收不了信时跳过并记日志，返回 ErrUndeliverable。
func (m *Mailer) Send(ctx context.Context, message Message) error {
	if !m.Enabled() {
		return ErrDisabled
	}
	logger := m.log.With("kind", message.Kind, "domain", domainOf(message.To))
	source, _ := ctx.Value(sender{}).(sender)
	if source.ip != "" && message.Kind == "register" {
		logger = logger.With("ip", source.ip)
	}
	if err := Validate(ctx, m.checker, message.To); err != nil {
		logger.Warn("收件地址收不了信，跳过", "err", err)
		return err
	}
	var ip string
	if source.ip != "" {
		ip = Fingerprint(source.ip)
	}
	if err := m.reserve(ctx, message, ip, source.userID); err != nil {
		if errors.Is(err, ErrSuppressed) {
			logger.Warn("IP 发信风控拦截", "ip_hash", ip, "user_id", source.userID)
		} else {
			logger.Warn("发信频率超限", "err", err)
		}
		return err
	}
	raw := build(m.from, m.site, message, time.Now())
	if err := m.transport.Send(ctx, addressOf(m.from), message.To, raw); err != nil {
		// SMTP 错误可能带有完整收件地址，只记录错误类型。
		logger.Error("发信失败", "error_type", fmt.Sprintf("%T", err))
		return ErrSend
	}
	logger.Info("已发信")
	return nil
}

// reserve 检查并记下一次发信。收件地址和来源 IP 只存哈希。
func (m *Mailer) reserve(ctx context.Context, message Message, ip string, userID int64) error {
	var blocked bool
	// 串行化配额检查和记账，SMTP 在提交后执行。用取得锁后的时间计算滚动窗口。
	err := db.InTx(ctx, m.db, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, "LOCK TABLE mail_log IN SHARE ROW EXCLUSIVE MODE"); err != nil {
			return err
		}
		recipient := Fingerprint(message.To)
		var now time.Time
		var last *time.Time
		var today, hour, ipCount int
		err := tx.QueryRow(ctx, `SELECT statement_timestamp(), max(created_at) FILTER (WHERE recipient = $1),
count(*) FILTER (WHERE recipient = $1), count(*) FILTER (WHERE created_at > statement_timestamp() - interval '1 hour'),
count(*) FILTER (WHERE ip_hash = $2)
FROM mail_log WHERE created_at > statement_timestamp() - interval '24 hours'`, recipient, ip).Scan(&now, &last, &today, &hour, &ipCount)
		if err != nil {
			return err
		}
		if ip != "" && ipCount >= 10 {
			blocked = true
			return m.recordBlocked(ctx, tx, ip, userID, now)
		}
		switch {
		case m.limits.PerHour > 0 && hour >= m.limits.PerHour:
			return ErrBusy
		case message.Security: // 安全提醒不看单个收件人的限制
		case m.limits.PerDay > 0 && today >= m.limits.PerDay:
			return ErrTooMany
		case last != nil && now.Sub(*last) < m.limits.Gap:
			return ErrTooSoon
		}
		if message.Reserve != nil {
			if err := message.Reserve(ctx, tx); err != nil {
				return err
			}
		}
		_, err = tx.Exec(ctx, `INSERT INTO mail_log (recipient, kind, ip_hash, created_at)
VALUES ($1, $2, NULLIF($3, ''), $4)`, recipient, message.Kind, ip, now)
		return err
	})
	// 先提交拦截计数和账号处罚，再把静默拦截结果交给调用方。
	if err == nil && blocked {
		return ErrSuppressed
	}
	return err
}

// Prune 清理过期风控数据和验证码，保留最近 35 天的发信趋势。
func (m *Mailer) Prune(ctx context.Context) error {
	if _, err := m.db.Exec(ctx, `DELETE FROM mail_ip_limits WHERE blocked_until <= now()`); err != nil {
		return err
	}
	if _, err := m.db.Exec(ctx, `UPDATE mail_log SET ip_hash=NULL WHERE ip_hash IS NOT NULL AND created_at <= now() - interval '24 hours'`); err != nil {
		return err
	}
	if _, err := m.db.Exec(ctx, `DELETE FROM invitation_watch WHERE day < (now() AT TIME ZONE 'Asia/Shanghai')::date - 30`); err != nil {
		return err
	}
	if _, err := m.db.Exec(ctx, `DELETE FROM registration_codes WHERE expires_at <= now()`); err != nil {
		return err
	}
	_, err := m.db.Exec(ctx, `DELETE FROM mail_log WHERE created_at < now() - interval '35 days'`)
	return err
}

// Fingerprint 是邮箱或 IP 的哈希，用于频率统计。
func Fingerprint(address string) string {
	sum := sha256.Sum256([]byte(Normalize(address)))
	return hex.EncodeToString(sum[:])
}

func domainOf(address string) string {
	if at := strings.LastIndexByte(address, '@'); at >= 0 {
		return strings.ToLower(address[at+1:])
	}
	return ""
}

func addressOf(from string) string {
	if parsed, err := mail.ParseAddress(from); err == nil {
		return parsed.Address
	}
	return from
}

// build 编码一封 UTF-8 邮件：multipart/alternative，纯文本在前、HTML 在后。
func build(from string, site Site, message Message, now time.Time) []byte {
	clean := func(s string) string { return strings.NewReplacer("\r", "", "\n", "").Replace(s) }
	sender := from
	if parsed, err := mail.ParseAddress(from); err == nil {
		sender = parsed.String() // 显示名会按 RFC 2047 编码
	}
	var id [12]byte
	_, _ = rand.Read(id[:])
	var b bytes.Buffer
	parts := multipart.NewWriter(&b)
	header := func(key, value string) { b.WriteString(key + ": " + clean(value) + "\r\n") }
	header("From", sender)
	header("To", message.To)
	header("Subject", mime.BEncoding.Encode("utf-8", message.Subject))
	header("Date", now.Format(time.RFC1123Z))
	header("Message-ID", "<"+hex.EncodeToString(id[:])+"@"+domainOf(addressOf(from))+">")
	header("MIME-Version", "1.0")
	header("Content-Type", `multipart/alternative; boundary="`+parts.Boundary()+`"`)
	header("Auto-Submitted", "auto-generated")
	b.WriteString("\r\n")
	for _, part := range [][2]string{{"text/plain", message.plain()}, {"text/html", message.html(site)}} {
		w, _ := parts.CreatePart(textproto.MIMEHeader{"Content-Type": {part[0] + "; charset=utf-8"}, "Content-Transfer-Encoding": {"base64"}})
		body := base64.StdEncoding.EncodeToString([]byte(strings.ReplaceAll(part[1], "\n", "\r\n")))
		for len(body) > 76 {
			io.WriteString(w, body[:76]+"\r\n")
			body = body[76:]
		}
		io.WriteString(w, body+"\r\n")
	}
	parts.Close()
	return b.Bytes()
}

// Decode 解出邮件的主题、纯文本和 HTML 正文，给开发环境的日志和测试用。
func Decode(raw []byte) (subject, text, html string, err error) {
	msg, err := mail.ReadMessage(bytes.NewReader(raw))
	if err != nil {
		return "", "", "", err
	}
	subject, _ = new(mime.WordDecoder).DecodeHeader(msg.Header.Get("Subject"))
	_, params, err := mime.ParseMediaType(msg.Header.Get("Content-Type"))
	if err != nil {
		return subject, "", "", err
	}
	reader := multipart.NewReader(msg.Body, params["boundary"])
	for {
		part, err := reader.NextRawPart()
		if err == io.EOF {
			return subject, text, html, nil
		}
		if err != nil {
			return subject, text, html, err
		}
		data, _ := io.ReadAll(base64.NewDecoder(base64.StdEncoding, part))
		body := strings.ReplaceAll(string(data), "\r\n", "\n")
		if strings.HasPrefix(part.Header.Get("Content-Type"), "text/html") {
			html = body
		} else {
			text = body
		}
	}
}

// SMTP 通过 SMTP 服务器发信。端口 465 用 TLS 直连，其他端口要求 STARTTLS（本机除外）。
type SMTP struct {
	Host     string
	Port     int
	Username string
	Password string
}

// Check 连接 SMTP 服务器并登录，然后断开，不发任何邮件。用来检查配置。
func (s *SMTP) Check(ctx context.Context) error {
	client, err := s.dial(ctx)
	if err != nil {
		return err
	}
	defer client.Close()
	return client.Quit()
}

// Send 实现 Transport。
func (s *SMTP) Send(ctx context.Context, from, to string, raw []byte) error {
	client, err := s.dial(ctx)
	if err != nil {
		return err
	}
	defer client.Close()
	if err := client.Mail(from); err != nil {
		return err
	}
	if err := client.Rcpt(to); err != nil {
		return err
	}
	writer, err := client.Data()
	if err != nil {
		return err
	}
	if _, err := writer.Write(raw); err != nil {
		return err
	}
	if err := writer.Close(); err != nil {
		return err
	}
	return client.Quit()
}

// dial 连接、加密、登录。
func (s *SMTP) dial(ctx context.Context) (*smtp.Client, error) {
	address := net.JoinHostPort(s.Host, strconv.Itoa(s.Port))
	dialer := &net.Dialer{Timeout: 10 * time.Second}
	var conn net.Conn
	var err error
	if s.Port == 465 {
		conn, err = (&tls.Dialer{NetDialer: dialer, Config: &tls.Config{ServerName: s.Host}}).DialContext(ctx, "tcp", address)
	} else {
		conn, err = dialer.DialContext(ctx, "tcp", address)
	}
	if err != nil {
		return nil, err
	}
	_ = conn.SetDeadline(time.Now().Add(30 * time.Second))
	client, err := smtp.NewClient(conn, s.Host)
	if err != nil {
		conn.Close()
		return nil, err
	}
	if s.Port != 465 {
		if ok, _ := client.Extension("STARTTLS"); ok {
			if err := client.StartTLS(&tls.Config{ServerName: s.Host}); err != nil {
				client.Close()
				return nil, err
			}
		} else if s.Username != "" && s.Host != "localhost" && s.Host != "127.0.0.1" {
			client.Close()
			return nil, fmt.Errorf("SMTP 服务器 %s 不支持 STARTTLS，拒绝明文发送密码", s.Host)
		}
	}
	if s.Username != "" {
		if err := client.Auth(smtp.PlainAuth("", s.Username, s.Password, s.Host)); err != nil {
			client.Close()
			return nil, err
		}
	}
	return client, nil
}

// LogTransport 只把邮件写进日志，开发环境没配 SMTP 时用。
type LogTransport struct{ Log *slog.Logger }

// Send 实现 Transport。
func (t LogTransport) Send(_ context.Context, _, to string, raw []byte) error {
	subject, text, _, _ := Decode(raw)
	t.Log.Info("开发环境：邮件没有真的发出，内容如下", "to", to, "subject", subject, "text", text)
	return nil
}
