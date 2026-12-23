package vault

import (
	"context"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/gin-gonic/gin"
	"github.com/jackc/pgx/v5"
	"moovie/internal/auth"
	"moovie/internal/db"
	"moovie/internal/httpx"
)

// Subscription returns nil when the account still needs legacy migration.
func (s *Store) Subscription(ctx context.Context, userID int64) (*string, error) {
	var subscription *string
	err := s.pool.QueryRow(ctx, `SELECT subscription_url FROM users WHERE id=$1`, userID).Scan(&subscription)
	return subscription, err
}

func ValidSubscription(value string) bool {
	if value == "" {
		return true
	}
	u, err := url.Parse(value)
	return err == nil && len(value) <= 8192 && (u.Scheme == "https" || u.Scheme == "http") && u.Hostname() != "" && u.User == nil
}

// Lock the user row so legacy writes and migration cannot race one another.
func lockSubscription(ctx context.Context, tx pgx.Tx, userID int64) (*string, error) {
	var sub *string
	err := tx.QueryRow(ctx, `SELECT subscription_url FROM users WHERE id=$1 FOR UPDATE`, userID).Scan(&sub)
	return sub, err
}

type accountRecord struct {
	RID     string          `json:"rid"`
	Data    json.RawMessage `json:"data"`
	Version int64           `json:"version"`
}

type migratedRecord struct {
	LegacyRID string `json:"legacy_rid"`
	Version   int64  `json:"version"`
	accountRecord
}

func validRID(rid string) bool {
	id, err := hex.DecodeString(rid)
	return err == nil && len(id) == 32
}

func validHistory(record accountRecord) bool {
	if !validRID(record.RID) || len(record.Data) > 16384 {
		return false
	}
	if len(record.Data) == 0 || string(record.Data) == "null" {
		return true
	}
	var value struct {
		Title string `json:"title"`
		At    int64  `json:"at"`
	}
	return json.Unmarshal(record.Data, &value) == nil && strings.TrimSpace(value.Title) != "" && value.At >= 0
}

func historyData(data json.RawMessage) any {
	if len(data) == 0 || string(data) == "null" {
		return nil
	}
	return data
}

// Migrate verifies the exact legacy snapshot, including deletions, then commits
// all readable records and the subscription together. Old ciphertext stays intact.
func (s *Store) MigrateAccount(ctx context.Context, userID int64, subscription string, keyringVersion int64, records []migratedRecord, local []accountRecord) error {
	if !ValidSubscription(subscription) || len(records) > MaxRecords || len(local) > MaxRecords {
		return errors.New("invalid account data")
	}
	return db.InTx(ctx, s.pool, func(tx pgx.Tx) error {
		sub, err := lockSubscription(ctx, tx, userID)
		if err != nil {
			return err
		}
		if sub != nil {
			return nil
		}
		var version int64
		if err := tx.QueryRow(ctx, `SELECT COALESCE((SELECT version FROM keyrings WHERE user_id=$1),0)`, userID).Scan(&version); err != nil {
			return err
		}
		if version != keyringVersion {
			return fmt.Errorf("%w: 钥匙圈版本已变化", ErrConflict)
		}
		expected := make(map[string]int64, len(records))
		rows, err := tx.Query(ctx, `SELECT encode(rid,'hex'),server_version FROM private_history WHERE user_id=$1`, userID)
		if err != nil {
			return err
		}
		for rows.Next() {
			var rid string
			var v int64
			if err = rows.Scan(&rid, &v); err != nil {
				rows.Close()
				return err
			}
			expected[rid] = v
		}
		rows.Close()
		if err := rows.Err(); err != nil {
			return err
		}
		if len(expected) != len(records) {
			return fmt.Errorf("%w: 旧记录数量不一致（服务器 %d 条，提交 %d 条）", ErrConflict, len(expected), len(records))
		}
		for _, record := range records {
			if expected[record.LegacyRID] != record.Version || record.Version == 0 {
				return fmt.Errorf("%w: 旧记录版本已变化", ErrConflict)
			}
			if !validRID(record.RID) {
				return fmt.Errorf("%w: 旧记录标识格式不正确", ErrConflict)
			}
			if !validHistory(record.accountRecord) {
				// Skip legacy records with incompatible data shape instead of blocking the whole migration.
				// Original ciphertext in private_history stays untouched.
				record.RID = record.LegacyRID
				record.Data = nil
			}
			delete(expected, record.LegacyRID)
			if _, err := tx.Exec(ctx, `INSERT INTO account_history_legacy_ids(user_id,legacy_rid,rid) VALUES($1,decode($2,'hex'),decode($3,'hex'))`, userID, record.LegacyRID, record.RID); err != nil {
				return err
			}
			if historyData(record.Data) != nil {
				local = append(local, record.accountRecord)
			}
			// A deletion made on the migrating device identifies the new record ID.
			if historyData(record.Data) == nil && record.RID != record.LegacyRID {
				local = append(local, record.accountRecord)
			}
		}
		// Legacy tombstones carry no playback timestamp. Preserve a known deletion over
		// duplicate snapshots regardless of their iteration order.
		for _, record := range local {
			if !validHistory(record) {
				return errors.New("invalid history")
			}
			rid, _ := hex.DecodeString(record.RID)
			if _, err := tx.Exec(ctx, `INSERT INTO account_history (user_id,rid,data) VALUES ($1,$2,$3)
ON CONFLICT (user_id,rid) DO UPDATE SET data=excluded.data,server_version=nextval('private_history_version_seq')
WHERE excluded.data IS NULL OR (account_history.data IS NOT NULL AND
COALESCE((excluded.data->>'at')::bigint,0) >= COALESCE((account_history.data->>'at')::bigint,0))`, userID, rid, historyData(record.Data)); err != nil {
				return err
			}
		}
		_, err = tx.Exec(ctx, `UPDATE users SET subscription_url=$2 WHERE id=$1`, userID, subscription)
		return err
	})
}

func (h *Handler) RegisterAccountData(router gin.IRouter) {
	api := router.Group("/api/account-data", auth.Require())
	api.GET("", h.accountSubscription)
	api.PUT("/subscription", h.saveAccountSubscription)
	api.POST("/migrate", h.migrateAccount)
	h.RegisterAccountHistory(api)
	api.GET("/history/legacy-ids", h.legacyHistoryIDs)
}

// RegisterAccountHistory mounts the shared history protocol on an authenticated group.
func (h *Handler) RegisterAccountHistory(api gin.IRouter) {
	api.GET("/history", h.accountHistory)
	api.PUT("/history/:rid", h.saveAccountHistory)
}

func (h *Handler) accountSubscription(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	sub, err := h.store.Subscription(c.Request.Context(), auth.Current(c).ID)
	if err != nil {
		httpx.Error(c, 500, "读取失败")
		return
	}
	c.JSON(200, gin.H{"migrated": sub != nil, "subscription": sub})
}

func (h *Handler) saveAccountSubscription(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	var body struct {
		URL string `json:"url"`
	}
	if c.ShouldBindJSON(&body) != nil || !ValidSubscription(body.URL) {
		httpx.Error(c, 400, "订阅地址不正确")
		return
	}
	tag, err := h.store.pool.Exec(c.Request.Context(), `UPDATE users SET subscription_url=$2 WHERE id=$1 AND subscription_url IS NOT NULL`, auth.Current(c).ID, body.URL)
	if err != nil {
		httpx.Error(c, 500, "保存失败")
		return
	}
	if tag.RowsAffected() == 0 {
		httpx.Error(c, 409, "账号正在迁移")
		return
	}
	c.JSON(200, gin.H{"ok": true})
}

func (h *Handler) migrateAccount(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 16<<20)
	var body struct {
		Subscription   string           `json:"subscription"`
		KeyringVersion int64            `json:"keyring_version"`
		Records        []migratedRecord `json:"records"`
		Local          []accountRecord  `json:"local"`
	}
	if c.ShouldBindJSON(&body) != nil {
		httpx.Error(c, 400, "迁移数据格式不正确")
		return
	}
	err := h.store.MigrateAccount(c.Request.Context(), auth.Current(c).ID, body.Subscription, body.KeyringVersion, body.Records, body.Local)
	if errors.Is(err, ErrConflict) {
		msg := strings.TrimPrefix(err.Error(), ErrConflict.Error()+": ")
		if msg == ErrConflict.Error() {
			msg = "账号已变化，请重试"
		}
		httpx.Error(c, 409, msg)
		return
	}
	if err != nil {
		c.Error(err)
		httpx.Error(c, 500, "迁移失败，原数据已保留")
		return
	}
	h.accountSubscription(c)
}

func (h *Handler) legacyHistoryIDs(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	rows, err := h.store.pool.Query(c.Request.Context(), `SELECT encode(legacy_rid,'hex'),encode(rid,'hex') FROM account_history_legacy_ids WHERE user_id=$1`, auth.Current(c).ID)
	if err != nil {
		httpx.Error(c, 500, "读取失败")
		return
	}
	defer rows.Close()
	ids := map[string]string{}
	for rows.Next() {
		var oldID, newID string
		if err := rows.Scan(&oldID, &newID); err != nil {
			httpx.Error(c, 500, "读取失败")
			return
		}
		ids[oldID] = newID
	}
	if rows.Err() != nil {
		httpx.Error(c, 500, "读取失败")
		return
	}
	c.JSON(200, ids)
}

func (h *Handler) accountHistory(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	since, _ := strconv.ParseInt(c.Query("since"), 10, 64)
	rows, err := h.store.pool.Query(c.Request.Context(), `SELECT encode(rid,'hex'),data,server_version FROM account_history WHERE user_id=$1 AND server_version>$2 ORDER BY server_version LIMIT 500`, auth.Current(c).ID, since)
	if err != nil {
		httpx.Error(c, 500, "读取失败")
		return
	}
	defer rows.Close()
	items := []accountRecord{}
	version := since
	for rows.Next() {
		var r accountRecord
		if err = rows.Scan(&r.RID, &r.Data, &r.Version); err != nil {
			httpx.Error(c, 500, "读取失败")
			return
		}
		version = r.Version
		items = append(items, r)
	}
	if rows.Err() != nil {
		httpx.Error(c, 500, "读取失败")
		return
	}
	c.JSON(200, gin.H{"items": items, "version": version})
}

func (h *Handler) saveAccountHistory(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 20<<10)
	var body struct {
		Data json.RawMessage `json:"data"`
		Base int64           `json:"base"`
	}
	rid := c.Param("rid")
	if c.ShouldBindJSON(&body) != nil || !validHistory(accountRecord{RID: rid, Data: body.Data}) {
		httpx.Error(c, 400, "记录格式不正确")
		return
	}
	id, _ := hex.DecodeString(rid)
	ctx := c.Request.Context()
	uid := auth.Current(c).ID
	var version int64
	var current accountRecord
	err := db.InTx(ctx, h.store.pool, func(tx pgx.Tx) error {
		sub, err := lockSubscription(ctx, tx, uid)
		if err != nil {
			return err
		}
		if sub == nil {
			return ErrConflict
		}
		var data json.RawMessage
		err = tx.QueryRow(ctx, `SELECT data,server_version FROM account_history WHERE user_id=$1 AND rid=$2`, uid, id).Scan(&data, &current.Version)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		current.RID = rid
		current.Data = data
		if current.Version != body.Base {
			return ErrConflict
		}
		if current.Version == 0 {
			var count int
			if err := tx.QueryRow(ctx, `SELECT count(*) FROM account_history WHERE user_id=$1`, uid).Scan(&count); err != nil {
				return err
			}
			if count >= MaxRecords {
				return ErrFull
			}
		}
		return tx.QueryRow(ctx, `INSERT INTO account_history(user_id,rid,data) VALUES($1,$2,$3) ON CONFLICT(user_id,rid) DO UPDATE SET data=excluded.data,server_version=nextval('private_history_version_seq') RETURNING server_version`, uid, id, historyData(body.Data)).Scan(&version)
	})
	if errors.Is(err, ErrConflict) {
		c.JSON(409, gin.H{"current": current})
		return
	}
	if errors.Is(err, ErrFull) {
		httpx.Error(c, 507, "历史记录已达上限")
		return
	}
	if err != nil {
		c.Error(err)
		httpx.Error(c, 500, "保存失败")
		return
	}
	c.JSON(200, gin.H{"version": version})
}
