package auth

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"regexp"
	"slices"
	"strings"

	"github.com/jackc/pgx/v5"

	"moovie/internal/mail"
)

const emailPolicyKey = "email_domains"

var (
	ErrEmailDomain = errors.New("暂不支持这个邮箱后缀，请换一个邮箱")
	domainLabel    = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$`)
)

// EmailPolicy 的顺序同时决定前台的推荐顺序。新站默认只提供补全。
type EmailPolicy struct {
	Enabled bool
	Domains []string
}

func (s *Store) EmailPolicy(ctx context.Context) (EmailPolicy, error) {
	var raw string
	err := s.db.QueryRow(ctx, "SELECT value FROM site_settings WHERE key=$1", emailPolicyKey).Scan(&raw)
	if errors.Is(err, pgx.ErrNoRows) {
		return EmailPolicy{Domains: []string{"qq.com", "163.com", "gmail.com", "outlook.com", "126.com", "hotmail.com", "icloud.com"}}, nil
	}
	var policy EmailPolicy
	if err != nil {
		return policy, err
	}
	err = json.Unmarshal([]byte(raw), &policy)
	return policy, err
}

func ParseEmailPolicy(enabled bool, text string) (EmailPolicy, error) {
	policy := EmailPolicy{Enabled: enabled}
	for i, line := range strings.Split(text, "\n") {
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		domain := strings.TrimPrefix(strings.ToLower(line), "@")
		if !validEmailDomain(domain) {
			return policy, fmt.Errorf("第 %d 行不是有效的邮箱域名，请填写例如 qq.com", i+1)
		}
		if !slices.Contains(policy.Domains, domain) {
			policy.Domains = append(policy.Domains, domain)
		}
		if len(policy.Domains) > 200 {
			return policy, errors.New("最多可设置 200 个邮箱域名")
		}
	}
	if enabled && len(policy.Domains) == 0 {
		return policy, errors.New("启用白名单前，请至少填写一个邮箱域名")
	}
	return policy, nil
}

func validEmailDomain(domain string) bool {
	if len(domain) > 253 || !strings.Contains(domain, ".") || net.ParseIP(domain) != nil {
		return false
	}
	for _, label := range strings.Split(domain, ".") {
		if !domainLabel.MatchString(label) {
			return false
		}
	}
	return true
}

func (s *Store) SaveEmailPolicy(ctx context.Context, policy EmailPolicy) error {
	raw, err := json.Marshal(policy)
	if err != nil {
		return err
	}
	_, err = s.db.Exec(ctx, `INSERT INTO site_settings (key,value) VALUES ($1,$2)
ON CONFLICT (key) DO UPDATE SET value=EXCLUDED.value, updated_at=now()`, emailPolicyKey, string(raw))
	return err
}

func (s *Store) checkEmailDomain(ctx context.Context, email string) error {
	policy, err := s.EmailPolicy(ctx)
	if err != nil {
		return err
	}
	domain := email[strings.LastIndexByte(email, '@')+1:]
	if policy.Enabled && !slices.Contains(policy.Domains, domain) {
		return ErrEmailDomain
	}
	return nil
}

// 先校验格式和白名单，拒绝的地址不触发 DNS 查询或发信。
func (h *Handler) validateNewEmail(ctx context.Context, email string) error {
	if err := mail.Validate(ctx, nil, email); err != nil {
		return err
	}
	if err := h.users.checkEmailDomain(ctx, email); err != nil {
		return err
	}
	if checker := h.Mail.Checker(); checker != nil {
		return checker.Check(ctx, email)
	}
	return nil
}
