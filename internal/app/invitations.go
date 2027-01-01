package app

import (
	"context"
	"crypto/rand"
	"errors"
	"net/http"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/jackc/pgx/v5"

	"moovie/internal/auth"
	"moovie/internal/db"
	"moovie/internal/httpx"
)

type inviteQuota struct {
	Age, Days, Seconds, Issued, Limit int
	Suspended                         bool
}

func (q inviteQuota) available() int {
	if q.Suspended {
		return 0
	}
	return max(0, q.Limit-q.Issued)
}

func loadQuota(ctx context.Context, conn db.Querier, id int64) (inviteQuota, error) {
	var q inviteQuota
	err := conn.QueryRow(ctx, `SELECT floor(extract(epoch FROM now()-created_at)/86400)::int,
 invites_suspended OR (restriction='ban' AND (restricted_until IS NULL OR restricted_until>now())),
 (SELECT count(*) FROM invitations WHERE inviter_id=u.id AND created_at >=
 date_trunc('month',now() AT TIME ZONE 'Asia/Shanghai') AT TIME ZONE 'Asia/Shanghai'),
 (SELECT count(*) FROM invitation_watch WHERE user_id=u.id AND day >= (now() AT TIME ZONE 'Asia/Shanghai')::date-29 AND seconds>=1200),
 (SELECT coalesce(sum(seconds),0) FROM invitation_watch WHERE user_id=u.id AND day >= (now() AT TIME ZONE 'Asia/Shanghai')::date-29)
 FROM users u WHERE id=$1`, id).Scan(&q.Age, &q.Suspended, &q.Issued, &q.Days, &q.Seconds)
	switch {
	case q.Age >= 30 && q.Days >= 8 && q.Seconds >= 12*3600:
		q.Limit = 5
	case q.Age >= 14 && q.Days >= 5 && q.Seconds >= 6*3600:
		q.Limit = 3
	case q.Age >= 7 && q.Days >= 3 && q.Seconds >= 3*3600:
		q.Limit = 1
	}
	return q, err
}

type inviteRow struct {
	ID, Owner, Guest             int64
	OwnerName, GuestName, Status string
	Sends                        int
	Expires                      time.Time
}

func (a *App) invitePage(c *gin.Context, id int64, admin bool, code, message string) {
	ctx := c.Request.Context()
	q, err := loadQuota(ctx, a.Pool, id)
	deleted := admin && errors.Is(err, pgx.ErrNoRows)
	if err != nil && !deleted {
		a.fail(c, err)
		return
	}
	const selectInvites = `SELECT i.id,i.inviter_id,coalesce(i.invitee_id,0),coalesce(u.username,'已注销'),coalesce(g.username,'已注销'),
 CASE WHEN i.invitee_id IS NOT NULL THEN '已使用' WHEN i.revoked_at IS NOT NULL THEN '已撤销'
 WHEN i.expires_at<=now() THEN '已过期' WHEN i.sends>0 THEN '已绑定' ELSE '未使用' END, i.sends,i.expires_at
 FROM invitations i LEFT JOIN users u ON u.id=i.inviter_id LEFT JOIN users g ON g.id=i.invitee_id
 `
	query := selectInvites + ` WHERE i.inviter_id=$1 AND (i.expires_at>now() OR i.created_at>now()-interval '31 days') ORDER BY i.id DESC`
	args := []any{id}
	var total int
	if admin {
		// 从当前账号向上找到邀请树根，再展示所有分支，便于核查同一来源的账号。
		tree := `WITH RECURSIVE ancestors(id) AS (
		 SELECT $1::bigint UNION SELECT i.inviter_id FROM invitations i JOIN ancestors a ON i.invitee_id=a.id WHERE i.inviter_id>0
		), tree(id) AS (
		 SELECT id FROM ancestors UNION SELECT i.invitee_id FROM invitations i JOIN tree t ON i.inviter_id=t.id WHERE i.invitee_id IS NOT NULL
		) `
		const filter = ` WHERE i.inviter_id IN (SELECT id FROM tree)`
		if err := a.Pool.QueryRow(ctx, tree+`SELECT count(*) FROM invitations i`+filter, id).Scan(&total); err != nil {
			a.fail(c, err)
			return
		}
		if deleted && total == 0 {
			httpx.Error(c, http.StatusNotFound, "用户或邀请记录不存在")
			return
		}
		_, offset := httpx.Page(c, adminPageSize)
		query = tree + selectInvites + filter + ` ORDER BY i.id DESC LIMIT $2 OFFSET $3`
		args = append(args, adminPageSize, offset)
	}
	rows, err := a.Pool.Query(ctx, query, args...)
	if err != nil {
		a.fail(c, err)
		return
	}
	list, err := pgx.CollectRows(rows, pgx.RowToStructByPos[inviteRow])
	if err != nil {
		a.fail(c, err)
		return
	}
	data := gin.H{"ID": id, "Deleted": deleted, "Quota": q, "Available": q.available(), "Codes": list, "NewCode": code, "Error": message, "Title": "邀请码"}
	c.Header("Cache-Control", "private, no-store")
	if admin {
		data["Pager"] = pager(c, total)
		a.adminPage(c, "admin_invitations.html", "邀请关系", "invitations", data)
		return
	}
	a.render.Page(c, http.StatusOK, "invitations.html", data)
}

func (a *App) issueInvite(c *gin.Context, id int64, admin bool) {
	ctx := c.Request.Context()
	code := rand.Text()
	var inviteID int64
	var message string
	// 同一账号的发码、暂停和恢复串行执行，手动发码也计入每月上限。
	err := db.InTx(ctx, a.Pool, func(tx pgx.Tx) error {
		if err := tx.QueryRow(ctx, "SELECT id FROM users WHERE id=$1 FOR UPDATE", id).Scan(&id); err != nil {
			return err
		}
		q, err := loadQuota(ctx, tx, id)
		if err != nil {
			return err
		}
		if q.Suspended || q.Issued >= 5 || (!admin && q.available() == 0) {
			message = "发码权限已暂停或本月额度不足"
			return nil
		}
		return tx.QueryRow(ctx, "INSERT INTO invitations(inviter_id,code_hash) VALUES($1,$2) RETURNING id", id, auth.AuditRef(code)).Scan(&inviteID)
	})
	if errors.Is(err, pgx.ErrNoRows) {
		httpx.Error(c, http.StatusNotFound, "用户不存在")
		return
	}
	if err != nil {
		a.fail(c, err)
		return
	}
	event := auth.Audit(c)
	event.TargetUserID = id
	event.ObjectID = inviteID
	if message != "" {
		event.Reason = "invite_quota"
		code = ""
	}
	a.invitePage(c, id, admin, code, message)
}

func (a *App) revokeInvite(c *gin.Context) {
	id, ok := httpx.ParamID(c, "id")
	if !ok {
		return
	}
	_, err := a.Pool.Exec(c.Request.Context(), `UPDATE invitations SET revoked_at=now()
 WHERE id=$1 AND inviter_id=$2 AND revoked_at IS NULL AND invitee_id IS NULL`, id, auth.Current(c).ID)
	if err != nil {
		a.fail(c, err)
		return
	}
	c.Redirect(http.StatusSeeOther, "/settings/invitations")
}

func (a *App) adminInvites(c *gin.Context) {
	id, ok := httpx.ParamID(c, "id")
	if !ok {
		return
	}
	if c.Request.Method == http.MethodGet {
		a.invitePage(c, id, true, "", "")
		return
	}
	event := auth.Audit(c)
	event.TargetUserID = id
	action := c.PostForm("action")
	switch action {
	case "issue":
		event.Event = "admin.invite.issue"
		a.issueInvite(c, id, true)
		return
	case "confirm", "suspend", "restore":
		event.Event = "admin.invite." + action
	default:
		c.AbortWithStatus(http.StatusBadRequest)
		return
	}
	ctx := c.Request.Context()
	err := db.InTx(ctx, a.Pool, func(tx pgx.Tx) error {
		if action == "confirm" {
			// 管理员确认受邀人违规，只暂停直接邀请人，其他关联账号由管理员核查。
			if err := tx.QueryRow(ctx, "SELECT inviter_id,id FROM invitations WHERE invitee_id=$1", id).Scan(&id, &event.ObjectID); err != nil {
				return err
			}
		}
		tag, err := tx.Exec(ctx, "UPDATE users SET invites_suspended=$2 WHERE id=$1", id, action != "restore")
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			return pgx.ErrNoRows
		}
		if action != "restore" {
			_, err = tx.Exec(ctx, "UPDATE invitations SET revoked_at=now() WHERE inviter_id=$1 AND revoked_at IS NULL AND invitee_id IS NULL", id)
		}
		return err
	})
	if errors.Is(err, pgx.ErrNoRows) {
		c.AbortWithStatus(http.StatusNotFound)
		return
	}
	if err != nil {
		a.fail(c, err)
		return
	}
	c.Redirect(http.StatusSeeOther, c.Request.URL.Path)
}

func (a *App) inviteWatch(c *gin.Context) {
	const windowSeconds = 75
	var input struct {
		Seconds int `json:"seconds"`
	}
	if c.ShouldBindJSON(&input) != nil || input.Seconds < 0 || input.Seconds > windowSeconds {
		c.AbortWithStatus(http.StatusBadRequest)
		return
	}
	ctx := c.Request.Context()
	id := auth.Current(c).ID
	err := db.InTx(ctx, a.Pool, func(tx pgx.Tx) error {
		if err := tx.QueryRow(ctx, "SELECT id FROM users WHERE id=$1 FOR UPDATE", id).Scan(&id); err != nil {
			return err
		}
		// 只累计服务器两次收到上报之间的时间。首次和中断后的上报仅建立起点。
		_, err := tx.Exec(ctx, `WITH beat AS (SELECT clock_timestamp() AS at),
 last AS (SELECT last_beat FROM invitation_watch WHERE user_id=$1 ORDER BY day DESC LIMIT 1)
 INSERT INTO invitation_watch(user_id,day,seconds,last_beat)
 SELECT $1,(at AT TIME ZONE 'Asia/Shanghai')::date,
 CASE WHEN at-last_beat BETWEEN interval '0' AND make_interval(secs => $3)
 THEN least($2::int,floor(extract(epoch FROM at-last_beat))::int) ELSE 0 END,at
 FROM beat LEFT JOIN last ON true
 ON CONFLICT(user_id,day) DO UPDATE SET seconds=invitation_watch.seconds+excluded.seconds,last_beat=excluded.last_beat`, id, input.Seconds, windowSeconds)
		return err
	})
	if err != nil {
		a.fail(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}
