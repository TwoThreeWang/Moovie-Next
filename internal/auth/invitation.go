package auth

import (
	"context"
	"errors"

	"github.com/jackc/pgx/v5"

	"moovie/internal/db"
	"moovie/internal/mail"
)

var errInvitation = errors.New("邀请码无效、已过期或已绑定其他邮箱")
var errInvitationLimit = errors.New("此邀请码已发过 3 封验证码邮件，请使用最新验证码或申请新码")

// 空站仅接受预置的初始化码。站点已有用户时，必须有有效的邀请人。
const eligibleInviter = `(EXISTS (SELECT 1 FROM users WHERE id=inviter_id AND NOT invites_suspended
AND (restriction<>'ban' OR restricted_until<=now())) OR (inviter_id=0 AND NOT EXISTS (SELECT 1 FROM users)))`

// 首次发信锁定邮箱。配额检查通过后才记账，SMTP 结果不确定时也保留这次尝试。
func reserveInvitation(ctx context.Context, tx pgx.Tx, code, email string, id *int64) error {
	err := tx.QueryRow(ctx, `UPDATE invitations SET recipient_hash=$2, sends=sends+1
WHERE code_hash=$1 AND expires_at>clock_timestamp() AND revoked_at IS NULL AND invitee_id IS NULL
AND (recipient_hash IS NULL OR recipient_hash=$2) AND sends<3
AND `+eligibleInviter+`
RETURNING id`, AuditRef(code), mail.Fingerprint(email)).Scan(id)
	if errors.Is(err, pgx.ErrNoRows) {
		return errInvitation
	}
	return err
}

// 只接受发出当前验证码的那个邀请码。行锁一直持有到建号与核销一起提交。
func lockInvitation(ctx context.Context, tx pgx.Tx, recipient string) (int64, error) {
	var id int64
	err := tx.QueryRow(ctx, `SELECT i.id FROM registration_codes r JOIN invitations i ON i.id=r.invitation_id
WHERE r.recipient=$1 AND i.recipient_hash=$1 AND i.expires_at>clock_timestamp()
AND i.revoked_at IS NULL AND i.invitee_id IS NULL AND `+eligibleInviter+` FOR UPDATE OF i`, recipient).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return 0, errInvitation
	}
	return id, err
}

func consumeInvitation(ctx context.Context, tx pgx.Tx, id, userID int64) error {
	tag, err := tx.Exec(ctx, `UPDATE invitations SET invitee_id=$2,used_at=now()
WHERE id=$1 AND expires_at>clock_timestamp() AND revoked_at IS NULL AND invitee_id IS NULL`, id, userID)
	if err == nil && tag.RowsAffected() != 1 {
		return errInvitation
	}
	return err
}

func checkInvitation(ctx context.Context, q db.Querier, code, email string) error {
	var sends int
	err := q.QueryRow(ctx, `SELECT sends FROM invitations WHERE code_hash=$1 AND expires_at>now()
AND revoked_at IS NULL AND invitee_id IS NULL AND (recipient_hash IS NULL OR recipient_hash=$2)
AND `+eligibleInviter+``, AuditRef(code), mail.Fingerprint(email)).Scan(&sends)
	if errors.Is(err, pgx.ErrNoRows) {
		return errInvitation
	}
	if err == nil && sends >= 3 {
		return errInvitationLimit
	}
	return err
}
