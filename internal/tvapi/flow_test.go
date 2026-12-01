package tvapi_test

import (
	"context"
	"errors"
	"testing"

	"moovie/internal/db/testdb"
	"moovie/internal/tvapi"
)

func TestPairingFlow(t *testing.T) {
	pool := testdb.Pool(t)
	ctx := context.Background()
	if _, err := pool.Exec(ctx, `INSERT INTO users (id, email, username, password_hash) VALUES (1, 'a@example.com', 'alice', 'x'), (2, 'b@example.com', 'bob', 'x')`); err != nil {
		t.Fatal(err)
	}
	store := tvapi.NewStore(pool)
	epochOK := func(int64, int) (bool, error) { return true, nil }

	code, poll, _, err := store.CreatePairing(ctx, "KEY", "客厅的盒子")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.Claim(ctx, poll, epochOK); !errors.Is(err, tvapi.ErrPending) {
		t.Fatalf("没确认时 Claim 应该返回 ErrPending，得到 %v", err)
	}
	p, err := store.PairingByCode(ctx, code, true)
	if err != nil || p.TVKey != "KEY" || p.Device != "客厅的盒子" || p.Confirmed {
		t.Fatalf("PairingByCode = %+v, %v", p, err)
	}
	if _, err := store.Claim(ctx, poll, epochOK); !errors.Is(err, tvapi.ErrScanned) {
		t.Fatalf("手机打开确认页之后 Claim 应该返回 ErrScanned，得到 %v", err)
	}
	if err := store.Confirm(ctx, code, 1, 0, "SEALED"); err != nil {
		t.Fatal(err)
	}
	// 同一个码不能被第二个账号抢走
	if err := store.Confirm(ctx, code, 2, 0, "OTHER"); !errors.Is(err, tvapi.ErrConfirmed) {
		t.Fatalf("第二次确认应该返回 ErrConfirmed，得到 %v", err)
	}
	if _, err := store.Claim(ctx, "mvp_wrong_secret_wrong_secret", epochOK); !errors.Is(err, tvapi.ErrNoPairing) {
		t.Fatalf("错误的轮询密钥应该返回 ErrNoPairing，得到 %v", err)
	}
	claimed, err := store.Claim(ctx, poll, epochOK)
	if err != nil || claimed.UserID != 1 || claimed.Sealed != "SEALED" || claimed.Token == "" {
		t.Fatalf("Claim = %+v, %v", claimed, err)
	}
	// 会话只能领一次
	if _, err := store.Claim(ctx, poll, epochOK); !errors.Is(err, tvapi.ErrNoPairing) {
		t.Fatalf("第二次 Claim 应该返回 ErrNoPairing，得到 %v", err)
	}
	user, epoch, err := store.Authenticate(ctx, claimed.Token, "")
	if err != nil || user != 1 || epoch != 0 {
		t.Fatalf("Authenticate = %d, %d, %v", user, epoch, err)
	}
	devices, err := store.Devices(ctx, 1)
	if err != nil || len(devices) != 1 || devices[0].Name != "客厅的盒子" {
		t.Fatalf("Devices = %+v, %v", devices, err)
	}
	if err := store.Revoke(ctx, claimed.Token); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.Authenticate(ctx, claimed.Token, ""); !errors.Is(err, tvapi.ErrNoToken) {
		t.Fatalf("退出后凭证应该失效，得到 %v", err)
	}
}

func TestClaimRejectsChangedPassword(t *testing.T) {
	pool := testdb.Pool(t)
	ctx := context.Background()
	if _, err := pool.Exec(ctx, `INSERT INTO users (id, email, username, password_hash) VALUES (1, 'a@example.com', 'alice', 'x')`); err != nil {
		t.Fatal(err)
	}
	store := tvapi.NewStore(pool)
	code, poll, _, err := store.CreatePairing(ctx, "KEY", "")
	if err != nil {
		t.Fatal(err)
	}
	if err := store.Confirm(ctx, code, 1, 0, ""); err != nil {
		t.Fatal(err)
	}
	// 确认之后改了密码：不签发凭证，会话作废
	if _, err := store.Claim(ctx, poll, func(int64, int) (bool, error) { return false, nil }); !errors.Is(err, tvapi.ErrNoPairing) {
		t.Fatalf("应该返回 ErrNoPairing，得到 %v", err)
	}
	if _, err := store.PairingByCode(ctx, code, false); !errors.Is(err, tvapi.ErrNoPairing) {
		t.Fatalf("作废的会话应该被删掉，得到 %v", err)
	}
}

func TestTokenStats(t *testing.T) {
	pool := testdb.Pool(t)
	ctx := context.Background()
	for id, name := range map[int64]string{1: "alice", 2: "bob", 3: "carol"} {
		if _, err := pool.Exec(ctx, `INSERT INTO users (id, email, username, password_hash) VALUES ($1, $2, $3, 'x')`, id, name+"@example.com", name); err != nil {
			t.Fatal(err)
		}
	}
	store := tvapi.NewStore(pool)
	claimUser := func(uid int64, device string) {
		code, poll, _, err := store.CreatePairing(ctx, "KEY", device)
		if err != nil {
			t.Fatal(err)
		}
		if err := store.Confirm(ctx, code, uid, 0, ""); err != nil {
			t.Fatal(err)
		}
		if _, err := store.Claim(ctx, poll, func(int64, int) (bool, error) { return true, nil }); err != nil {
			t.Fatal(err)
		}
	}
	claimUser(1, "客厅")
	claimUser(1, "卧室")
	claimUser(2, "书房")
	claimUser(3, "老盒子")
	if _, err := pool.Exec(ctx, `UPDATE tv_tokens SET last_used_at = now() - interval '10 days' WHERE user_id = 2`); err != nil {
		t.Fatal(err)
	}
	if _, err := pool.Exec(ctx, `UPDATE tv_tokens SET last_used_at = now() - interval '40 days' WHERE user_id = 3`); err != nil {
		t.Fatal(err)
	}

	st, err := store.Stats(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if st != (tvapi.TokenStats{Users: 3, Devices: 4, Active7d: 1, Active30d: 2}) {
		t.Fatalf("电视版统计不对: %+v", st)
	}
}
