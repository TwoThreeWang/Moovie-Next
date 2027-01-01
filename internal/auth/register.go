package auth

import (
	"context"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/jackc/pgx/v5"
	"golang.org/x/crypto/bcrypt"

	"moovie/internal/mail"
)

func registrationRedirect(target string) string {
	if target == "" {
		return "/settings?welcome=1#sources"
	}
	return SafeRedirect(target)
}

func (h *Handler) registerSubmit(c *gin.Context) {
	ctx := c.Request.Context()
	email := normalizeEmail(c.PostForm("email"))
	Audit(c).EmailHash = mail.Fingerprint(email)
	redirect := registrationRedirect(c.PostForm("redirect"))
	invite := strings.ToUpper(strings.TrimSpace(c.PostForm("invite")))
	fail := func(status int, message string) {
		if wantsJSON(c) {
			c.JSON(status, gin.H{"error": message, "pow": h.challenge("register")})
			return
		}
		h.page(c, status, "register.html", gin.H{"Title": "注册", "Email": email, "Redirect": redirect, "Error": message, "Invite": invite, "Exists": status == http.StatusConflict,
			"PoW": h.challenge("register"), "Scripts": []string{"pages/auth.js"}})
	}
	if c.PostForm("hp_trap") != "" || !h.human(c, "register") {
		fail(http.StatusBadRequest, "安全校验没有通过，请再试一次")
		return
	}
	if err := h.validateNewEmail(ctx, email); err != nil {
		if errors.Is(err, mail.ErrInvalid) || errors.Is(err, mail.ErrUndeliverable) || errors.Is(err, ErrEmailDomain) {
			fail(http.StatusBadRequest, err.Error())
		} else {
			c.Error(err)
			fail(http.StatusServiceUnavailable, "暂时无法验证邮箱，请稍后再试")
		}
		return
	}
	if !h.Mail.Enabled() {
		fail(http.StatusServiceUnavailable, mail.ErrDisabled.Error())
		return
	}
	if _, err := h.users.ByEmail(ctx, email); err == nil {
		fail(http.StatusConflict, "这个邮箱已经注册过了")
		return
	} else if !errors.Is(err, ErrNotFound) {
		c.Error(err)
		fail(http.StatusInternalServerError, "暂时无法注册，请稍后再试")
		return
	}
	if err := checkInvitation(ctx, h.users.db, invite, email); err != nil {
		if errors.Is(err, errInvitation) || errors.Is(err, errInvitationLimit) {
			Audit(c).Reason = "invalid_invitation"
			fail(http.StatusBadRequest, err.Error())
		} else {
			c.Error(err)
			fail(http.StatusServiceUnavailable, "暂时无法验证邀请码，请稍后再试")
		}
		return
	}
	var invitationID int64
	code := randomDigits(6)
	err := h.Mail.Send(ctx, mail.Message{To: email, Kind: "register", Reserve: func(ctx context.Context, tx pgx.Tx) error {
		return reserveInvitation(ctx, tx, invite, email, &invitationID)
	}, Subject: h.SiteName + "注册验证码", Title: "欢迎加入" + h.SiteName,
		Text: "注册验证码：" + code + "\n\n验证码 10 分钟内有效，请勿告诉他人。", Note: "如果不是你本人注册，请忽略这封邮件。"})
	Audit(c).ObjectID = invitationID
	if errors.Is(err, errInvitation) {
		fail(http.StatusBadRequest, err.Error())
		return
	}
	if errors.Is(err, mail.ErrSuppressed) {
		Audit(c).Reason = "mail_suppressed"
	}
	if err != nil && !errors.Is(err, mail.ErrSuppressed) {
		if errors.Is(err, mail.ErrTooSoon) && !wantsJSON(c) {
			var active bool
			if h.users.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM registration_codes WHERE recipient=$1 AND expires_at>now() AND attempts_left>0 AND invitation_id=(SELECT id FROM invitations WHERE code_hash=$2))`, mail.Fingerprint(email), AuditRef(invite)).Scan(&active) == nil && active {
				Audit(c).Reason = "already_sent"
				h.codePage(c, http.StatusOK, email, redirect, "请使用刚才收到的验证码。")
				return
			}
		}
		switch {
		case errors.Is(err, mail.ErrTooSoon), errors.Is(err, mail.ErrTooMany), errors.Is(err, mail.ErrBusy):
			fail(http.StatusTooManyRequests, err.Error())
		default:
			c.Error(err)
			fail(http.StatusServiceUnavailable, mail.ErrSend.Error())
		}
		return
	}
	if err == nil {
		// 发信失败时保留上一个验证码，成功重发才替换。
		saveCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		defer cancel()
		_, err = h.users.db.Exec(saveCtx, `INSERT INTO registration_codes(recipient,digest,expires_at,invitation_id)
 VALUES($1,$2,now()+interval '10 minutes',$3) ON CONFLICT(recipient) DO UPDATE
 SET invitation_id=excluded.invitation_id,digest=excluded.digest,expires_at=excluded.expires_at,attempts_left=DEFAULT`, mail.Fingerprint(email), h.sign("register", email, code), invitationID)
		if err != nil {
			c.Error(err)
			fail(http.StatusInternalServerError, "验证码保存失败，请稍后重新获取")
			return
		}
	}
	if wantsJSON(c) {
		c.JSON(http.StatusOK, gin.H{"pow": h.challenge("register")})
		return
	}
	h.codePage(c, http.StatusOK, email, redirect, "")
}

func (h *Handler) codePage(c *gin.Context, status int, email, redirect, message string) {
	h.page(c, status, "register.html", gin.H{"Title": "完成注册", "Verify": true, "Invite": c.PostForm("invite"), "Email": email, "Redirect": redirect, "Error": message,
		"PoW": h.challenge("register"), "Scripts": []string{"pages/auth.js"}})
}

var errCode = errors.New("验证码已过期或失效，请重新获取")
var errLegacyCode = errors.New("注册规则已更新，请返回注册页填写邀请码并重新获取验证码")
var errWrongCode = errors.New("验证码不正确，请检查最新邮件")

// 锁住同一邮箱的验证记录。错误扣次数，正确时建号和消费验证码一起提交。
func (h *Handler) verifyRegistration(ctx context.Context, email, code, password string) (*User, error) {
	var user *User
	var remaining int
	recipient := mail.Fingerprint(email)
	beginner, ok := h.users.db.(interface {
		Begin(context.Context) (pgx.Tx, error)
	})
	if !ok {
		return nil, errors.New("数据库不支持事务")
	}
	err := pgx.BeginFunc(ctx, beginner, func(tx pgx.Tx) error {
		var matches, legacy bool
		err := tx.QueryRow(ctx, `SELECT digest=$2, invitation_id IS NULL FROM registration_codes WHERE recipient=$1 AND expires_at>now() AND attempts_left>0 FOR UPDATE`, recipient, h.sign("register", email, code)).Scan(&matches, &legacy)
		if errors.Is(err, pgx.ErrNoRows) {
			return errCode
		}
		if err != nil {
			return err
		}
		if legacy {
			return errLegacyCode
		}
		if !matches {
			err = tx.QueryRow(ctx, `UPDATE registration_codes SET attempts_left=attempts_left-1 WHERE recipient=$1 RETURNING attempts_left`, recipient).Scan(&remaining)
			return err
		}
		invitationID, err := lockInvitation(ctx, tx, recipient)
		if err != nil {
			return err
		}
		store := NewStore(tx)
		if err := store.checkEmailDomain(ctx, email); err != nil {
			return err
		}
		hash, err := bcrypt.GenerateFromPassword([]byte(password), bcrypt.DefaultCost)
		if err != nil {
			return err
		}
		user, err = store.createAccount(ctx, email, string(hash))
		if err != nil {
			return err
		}
		if err := consumeInvitation(ctx, tx, invitationID, user.ID); err != nil {
			return err
		}
		_, err = tx.Exec(ctx, `DELETE FROM registration_codes WHERE recipient=$1`, recipient)
		return err
	})
	if err == nil && user == nil {
		if remaining > 0 {
			return nil, errWrongCode
		}
		return nil, errCode
	}
	return user, err
}

func (h *Handler) registerVerify(c *gin.Context) {
	email, password := normalizeEmail(c.PostForm("email")), c.PostForm("password")
	code := strings.TrimSpace(c.PostForm("code"))
	Audit(c).EmailHash = mail.Fingerprint(email)
	redirect := registrationRedirect(c.PostForm("redirect"))
	fail := func(status int, message string) {
		if wantsJSON(c) {
			c.JSON(status, gin.H{"error": message})
			return
		}
		h.codePage(c, status, email, redirect, message)
	}
	if msg := validatePassword(password); msg != "" {
		fail(http.StatusBadRequest, msg)
		return
	}
	if len(code) != 6 || strings.Trim(code, "0123456789") != "" {
		fail(http.StatusBadRequest, "请输入 6 位数字验证码")
		return
	}
	user, err := h.verifyRegistration(c.Request.Context(), email, code, password)
	switch {
	case errors.Is(err, errLegacyCode):
		if wantsJSON(c) {
			fail(http.StatusBadRequest, err.Error())
			return
		}
		h.page(c, http.StatusBadRequest, "register.html", gin.H{"Title": "注册", "Email": email, "Redirect": redirect, "Error": err.Error(),
			"PoW": h.challenge("register"), "Scripts": []string{"pages/auth.js"}})
		return
	case errors.Is(err, errInvitation), errors.Is(err, errCode), errors.Is(err, errWrongCode), errors.Is(err, ErrEmailDomain):
		fail(http.StatusBadRequest, err.Error())
		return
	case errors.Is(err, ErrTaken):
		fail(http.StatusConflict, "邮箱或用户名已被占用，请尝试登录")
		return
	case err != nil:
		c.Error(err)
		fail(http.StatusInternalServerError, "注册失败，请重试")
		return
	}
	h.sessions.SignIn(c, user)
	h.trustWechatBrowser(c, user)
	if wantsJSON(c) {
		c.JSON(http.StatusOK, gin.H{"redirect": redirect, "user_id": user.ID})
		return
	}
	c.Redirect(http.StatusSeeOther, redirect)
}
