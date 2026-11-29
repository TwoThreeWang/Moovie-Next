package extapi_test

import (
	"context"
	"testing"

	"moovie/internal/db/testdb"
	"moovie/internal/extapi"
)

func TestStoreStats(t *testing.T) {
	pool := testdb.Pool(t)
	testdb.User(t, pool, 1, 2, 3)
	store := extapi.NewStore(pool)
	ctx := context.Background()

	// 用户 1 连了 2 个浏览器，其中 1 个刚用过；用户 2 10 天前用过；用户 3 40 天前用过。
	if _, err := store.Issue(ctx, 1, 0, "Chrome"); err != nil {
		t.Fatal(err)
	}
	if _, err := store.Issue(ctx, 1, 0, "Edge"); err != nil {
		t.Fatal(err)
	}
	t2, err := store.Issue(ctx, 2, 0, "Firefox")
	if err != nil {
		t.Fatal(err)
	}
	t3, err := store.Issue(ctx, 3, 0, "Safari")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := pool.Exec(ctx, `UPDATE extension_tokens SET last_used_at = now() - interval '10 days' WHERE user_id = 2`); err != nil {
		t.Fatal(err)
	}
	_ = t2
	_ = t3
	if _, err := pool.Exec(ctx, `UPDATE extension_tokens SET last_used_at = now() - interval '40 days' WHERE user_id = 3`); err != nil {
		t.Fatal(err)
	}

	st, err := store.Stats(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if st != (extapi.TokenStats{Users: 3, Devices: 4, Active7d: 1, Active30d: 2}) {
		t.Fatalf("插件统计不对: %+v", st)
	}
}
