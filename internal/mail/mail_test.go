package mail_test

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"strings"
	"testing"
	"time"

	"moovie/internal/db/testdb"
	"moovie/internal/mail"
	"moovie/internal/mail/mailtest"
)

func TestChecker(t *testing.T) {
	ctx := context.Background()
	resolver := mailtest.Default()
	checker := mail.NewChecker(resolver)
	cases := map[string]error{
		"a@example.com":      nil,
		"a@EXAMPLE.org":      nil,
		"a@nomx.test":        mail.ErrUndeliverable, // 域名存在但没有 MX
		"a@nullmx.test":      mail.ErrUndeliverable, // Null MX
		"a@missing.test":     mail.ErrUndeliverable, // 域名不存在
		"a@localhost":        mail.ErrUndeliverable, // 单段域名
		"a@[127.0.0.1]":      mail.ErrUndeliverable,
		"a@timeout.test":     nil, // 超时放行
		"a@例子.测试":            nil, // 中文域名放行
		"no-at-sign.example": mail.ErrUndeliverable,
	}
	for address, want := range cases {
		if err := checker.Check(ctx, address); !errors.Is(err, want) && err != want {
			t.Errorf("%s: 期望 %v，实际 %v", address, want, err)
		}
	}

	// 有结论的结果缓存，超时不缓存
	before := resolver.Calls
	checker.Check(ctx, "b@example.com")
	checker.Check(ctx, "b@missing.test")
	if resolver.Calls != before {
		t.Errorf("有结论的结果应该缓存，多查了 %d 次", resolver.Calls-before)
	}
	checker.Check(ctx, "b@timeout.test")
	if resolver.Calls != before+1 {
		t.Error("超时的结果不应该缓存")
	}
	// 单段域名不查 DNS
	before = resolver.Calls
	checker.Check(ctx, "a@intranet")
	if resolver.Calls != before {
		t.Error("单段域名应该直接拒绝，不查 DNS")
	}
}

func TestValidate(t *testing.T) {
	ctx := context.Background()
	checker := mail.NewChecker(mailtest.Default())
	for _, bad := range []string{"", "bad", "a b@example.com", "Evan <a@example.com>", "a@example.com\r\nBcc: x@example.com"} {
		if err := mail.Validate(ctx, checker, bad); !errors.Is(err, mail.ErrInvalid) {
			t.Errorf("%q 应该是格式错误，实际 %v", bad, err)
		}
	}
	if err := mail.Validate(ctx, checker, "a@nomx.test"); !errors.Is(err, mail.ErrUndeliverable) {
		t.Errorf("收不了信的域名应该被拒绝: %v", err)
	}
}

func TestMailerLimitsAndEncoding(t *testing.T) {
	ctx := context.Background()
	pool := testdb.Pool(t)
	recorder := &mailtest.Recorder{}
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	mailer := mail.New(recorder, mail.NewChecker(mailtest.Default()), pool, "影牛 <noreply@example.com>",
		mail.Site{Name: "影牛", URL: "https://moovie.test"}, mail.Limits{Gap: time.Hour, PerDay: 2, PerHour: 3}, logger)

	message := mail.Message{To: "a@example.com", Subject: "你的密码", Title: "欢迎", Text: "密码：<abc>\n第二行",
		Button: mail.Button{Label: "登录", URL: "https://moovie.test/login?a=1&b=2"}, Note: "不是你就忽略", Kind: "register"}
	if err := mailer.Send(ctx, message); err != nil {
		t.Fatal(err)
	}
	got, ok := recorder.Last("a@example.com")
	want := "欢迎\n\n密码：<abc>\n第二行\n\n登录：\nhttps://moovie.test/login?a=1&b=2\n\n不是你就忽略\n"
	if !ok || got.Subject != "你的密码" || got.Text != want {
		t.Errorf("纯文本内容不对: %+v", got)
	}
	for _, part := range []string{"<b style=\"font-size:17px;color:#e2605d\">影牛</b>", ">欢迎</h2>", "<p>密码：&lt;abc&gt;<br>第二行</p>",
		`href="https://moovie.test/login?a=1&amp;b=2"`, ">登录</a>", "<p>不是你就忽略</p>", `href="https://moovie.test" style="color:#999">moovie.test</a>`} {
		if !strings.Contains(got.HTML, part) {
			t.Errorf("HTML 里缺少 %q:\n%s", part, got.HTML)
		}
	}
	if err := mailer.Send(ctx, message); !errors.Is(err, mail.ErrTooSoon) {
		t.Errorf("间隔太短应该被拒绝: %v", err)
	}

	// 收不了信的域名在发信层被跳过，不占用次数
	if err := mailer.Send(ctx, mail.Message{To: "a@nomx.test", Subject: "x", Text: "x"}); !errors.Is(err, mail.ErrUndeliverable) {
		t.Errorf("收不了信的域名应该跳过: %v", err)
	}
	if recorder.Count() != 1 {
		t.Errorf("应该只发出 1 封，实际 %d", recorder.Count())
	}

	// 全站每小时上限
	mailer.Send(ctx, mail.Message{To: "b@example.com", Subject: "x", Text: "x"})
	mailer.Send(ctx, mail.Message{To: "c@example.com", Subject: "x", Text: "x"})
	if err := mailer.Send(ctx, mail.Message{To: "d@example.com", Subject: "x", Text: "x"}); !errors.Is(err, mail.ErrBusy) {
		t.Errorf("超过每小时上限应该被拒绝: %v", err)
	}

	// 记录里不出现邮箱本身
	var plain int
	pool.QueryRow(ctx, `SELECT count(*) FROM mail_log WHERE recipient LIKE '%@%'`).Scan(&plain)
	if plain != 0 {
		t.Error("发信记录不应该保存邮箱原文")
	}

	// 每天上限：换一个间隔为 0 的发信器
	daily := mail.New(recorder, mail.NewChecker(mailtest.Default()), pool, "noreply@example.com", mail.Site{}, mail.Limits{PerDay: 2}, logger)
	daily.Send(ctx, mail.Message{To: "e@example.com", Subject: "x", Text: "x"})
	daily.Send(ctx, mail.Message{To: "e@example.com", Subject: "x", Text: "x"})
	if err := daily.Send(ctx, mail.Message{To: "e@example.com", Subject: "x", Text: "x"}); !errors.Is(err, mail.ErrTooMany) {
		t.Errorf("超过每天上限应该被拒绝: %v", err)
	}

	if err := (*mail.Mailer)(nil).Send(ctx, message); !errors.Is(err, mail.ErrDisabled) {
		t.Errorf("没有配置时应该返回 ErrDisabled: %v", err)
	}
	if strings.Contains(got.Text, "\r") {
		t.Error("正文换行应该能还原")
	}
}

func TestMailIPConcurrent(t *testing.T) {
	pool := testdb.Pool(t)
	recorder := &mailtest.Recorder{}
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	var instances [2]*mail.Mailer
	for i := range instances {
		instances[i] = mail.New(recorder, mail.NewChecker(mailtest.Default()), pool, "noreply@example.com", mail.Site{}, mail.DefaultLimits, logger)
	}
	ctx := mail.WithSender(context.Background(), "192.0.2.1", 0)
	results := make(chan error, 20)
	for i := range cap(results) {
		go func() {
			results <- instances[i%2].Send(ctx, mail.Message{To: fmt.Sprintf("user%d@example.com", i), Subject: "test", Text: "test"})
		}()
	}
	for range cap(results) {
		if err := <-results; err != nil && !errors.Is(err, mail.ErrSuppressed) {
			t.Fatal(err)
		}
	}
	if recorder.Count() != 10 {
		t.Fatalf("并发发信数: %d", recorder.Count())
	}
	msg := mail.Message{To: "notice@example.com", Subject: "test", Text: "test", Security: true}
	if err := instances[0].Send(ctx, msg); !errors.Is(err, mail.ErrSuppressed) {
		t.Fatalf("安全通知应受 IP 封控: %v", err)
	}
	if err := instances[1].Send(mail.WithSender(ctx, "192.0.2.2", 0), msg); err != nil {
		t.Fatal(err)
	}
}

func TestRegistrationMailLog(t *testing.T) {
	var logs bytes.Buffer
	logger := slog.New(slog.NewTextHandler(&logs, nil))
	m := mail.New(&mailtest.Recorder{}, mail.NewChecker(mailtest.Default()), testdb.Pool(t),
		"noreply@example.com", mail.Site{}, mail.DefaultLimits, logger)
	ctx := mail.WithSender(context.Background(), "192.0.2.1", 0)
	msg := mail.Message{Kind: "register", To: "private@example.com", Subject: "注册", Text: "验证码 123456"}
	check := func(want string, wantErr error) {
		t.Helper()
		logs.Reset()
		if err := m.Send(ctx, msg); !errors.Is(err, wantErr) {
			t.Fatalf("发信结果: %v，期望: %v", err, wantErr)
		}
		line := logs.String()
		if !strings.Contains(line, want) || !strings.Contains(line, "kind=register") ||
			!strings.Contains(line, "ip=192.0.2.1") || strings.Contains(line, msg.To) || strings.Contains(line, "123456") {
			t.Fatal(line)
		}
	}
	check("已发信", nil)
	check("发信频率超限", mail.ErrTooSoon)
	for i := range 9 {
		msg.To = fmt.Sprintf("user%d@example.com", i)
		check("已发信", nil)
	}
	check("IP 发信风控拦截", mail.ErrSuppressed)
	logs.Reset()
	msg.Kind = "reset"
	_ = m.Send(ctx, msg)
	if strings.Contains(logs.String(), "ip=192.0.2.1") {
		t.Fatal("非注册邮件记录了原始 IP")
	}
}

func TestMailIPRollingDay(t *testing.T) {
	pool := testdb.Pool(t)
	recorder := &mailtest.Recorder{}
	m := mail.New(recorder, mail.NewChecker(mailtest.Default()), pool, "noreply@example.com",
		mail.Site{}, mail.DefaultLimits, slog.New(slog.NewTextHandler(io.Discard, nil)))
	ctx := mail.WithSender(context.Background(), "192.0.2.1", 0)
	send := func(i int, want error) {
		t.Helper()
		err := m.Send(ctx, mail.Message{To: fmt.Sprintf("user%d@example.com", i), Subject: "test", Text: "test"})
		if !errors.Is(err, want) {
			t.Fatalf("发信 %d: %v，期望 %v", i, err, want)
		}
	}
	for i := range 10 {
		send(i, nil)
	}
	// 过去 23 小时的记录仍占用全部额度，跨日也不能重置。
	if _, err := pool.Exec(ctx, "UPDATE mail_log SET created_at=now()-interval '23 hours'"); err != nil {
		t.Fatal(err)
	}
	send(10, mail.ErrSuppressed)
	if _, err := pool.Exec(ctx, "UPDATE mail_log SET created_at=now()-interval '24 hours' WHERE id=1"); err != nil {
		t.Fatal(err)
	}
	send(10, nil)
	send(11, mail.ErrSuppressed)
	if recorder.Count() != 11 {
		t.Fatalf("实际发信数: %d", recorder.Count())
	}
}

func TestNormalize(t *testing.T) {
	cases := map[string]string{
		" Evan@Example.com ":         "evan@example.com",
		"e.v.a.n+tag@gmail.com":      "evan@gmail.com",
		"E.Van+1+2@googlemail.com.":  "evan@gmail.com",
		"evan+news@outlook.com":      "evan@outlook.com",
		"ev.an@outlook.com":          "ev.an@outlook.com",
		"lin.wei+work@example.org":   "lin.wei@example.org",
		"evan+1@icloud.com":          "evan@icloud.com",
		"+leading@example.com":       "+leading@example.com",
		"...@gmail.com":              "...@gmail.com",
		" 192.0.2.1 ":                "192.0.2.1",
		"a@b.com.":                   "a@b.com",
		"a@":                         "a@",
		"@b.com":                     "@b.com",
	}
	for input, want := range cases {
		if got := mail.Normalize(input); got != want {
			t.Errorf("Normalize(%q) = %q，期望 %q", input, got, want)
		}
	}
	if mail.Fingerprint("e.v.a.n+1@gmail.com") != mail.Fingerprint("evan@googlemail.com") {
		t.Error("等价的 Gmail 别名应产生相同的 Fingerprint")
	}
	if mail.Fingerprint("lin.wei@example.org") == mail.Fingerprint("linwei@example.org") {
		t.Error("非 Gmail 域名的点号不应被合并")
	}
}
