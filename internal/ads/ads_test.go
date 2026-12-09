package ads_test

import (
	"context"
	"errors"
	"fmt"
	"testing"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"

	"moovie/internal/ads"
	"moovie/internal/db"
	"moovie/internal/db/testdb"
)

func TestNormalize(t *testing.T) {
	ok := func(change func(*ads.Ad)) ads.Ad {
		ad := ads.Ad{Slot: ads.Sidebar, Enabled: true, Kind: "image", ImageURL: "https://ads.example.com/a.jpg"}
		change(&ad)
		return ad
	}
	valid := map[string]ads.Ad{
		"https 图片":  ok(func(*ads.Ad) {}),
		"本站路径的图片":   ok(func(a *ads.Ad) { a.ImageURL = "/static/img/ad.png" }),
		"http 点击链接": ok(func(a *ads.Ad) { a.Link = "http://shop.example.com/x?a=1" }),
		"文字广告":      ok(func(a *ads.Ad) { a.Kind, a.ImageURL, a.Text = "text", "", "看看这个" }),
		"关着的空广告":    ok(func(a *ads.Ad) { a.Enabled, a.ImageURL = false, "" }),
		"60 个字":     ok(func(a *ads.Ad) { a.Text = string(make([]rune, 0)) + repeat("字", 60) }),
		"排序 999":    ok(func(a *ads.Ad) { a.Position = 999 }),
	}
	for name, ad := range valid {
		if err := ads.Normalize(&ad); err != nil {
			t.Errorf("%s 应该通过: %v", name, err)
		}
	}
	invalid := map[string]ads.Ad{
		"http 图片会被页面的安全策略拦下": ok(func(a *ads.Ad) { a.ImageURL = "http://ads.example.com/a.jpg" }),
		"javascript 链接":      ok(func(a *ads.Ad) { a.Link = "javascript:alert(1)" }),
		"data 图片":            ok(func(a *ads.Ad) { a.ImageURL = "data:image/png;base64,xx" }),
		"// 开头的地址":           ok(func(a *ads.Ad) { a.Link = "//evil.example.com" }),
		"带账号密码的地址":           ok(func(a *ads.Ad) { a.Link = "https://user:pass@example.com" }),
		"开着的图片广告没有图":         ok(func(a *ads.Ad) { a.ImageURL = "" }),
		"开着的文字广告没有字":         ok(func(a *ads.Ad) { a.Kind, a.Text = "text", "   " }),
		"61 个字":              ok(func(a *ads.Ad) { a.Text = repeat("字", 61) }),
		"未知类型":               ok(func(a *ads.Ad) { a.Kind = "video" }),
		"未知广告位":              ok(func(a *ads.Ad) { a.Slot = "header" }),
		"负的排序":               ok(func(a *ads.Ad) { a.Position = -1 }),
	}
	for name, ad := range invalid {
		err := ads.Normalize(&ad)
		var input *ads.InputError
		if !errors.As(err, &input) {
			t.Errorf("%s 应该被拒绝，并且是可以给管理员看的错误: %v", name, err)
		}
	}
	ad := ok(func(a *ads.Ad) { a.Text, a.Link = "  一段\n  文字  ", "  https://x.example.com  " })
	ads.Normalize(&ad)
	if ad.Text != "一段 文字" || ad.Link != "https://x.example.com" {
		t.Errorf("应该去掉多余的空白: %q %q", ad.Text, ad.Link)
	}
}

func repeat(s string, n int) string {
	out := ""
	for range n {
		out += s
	}
	return out
}

// 多条广告按排序号往下排；关着的、没内容的不显示；改动在本进程立刻生效；一个广告位最多 10 条。
func TestStore(t *testing.T) {
	store := ads.NewStore(testdb.Pool(t))
	ctx := context.Background()
	if shown := store.Current(ctx, ads.Sidebar); len(shown) != 0 {
		t.Fatalf("还没有广告: %v", shown)
	}
	second, err := store.Create(ctx, ads.Ad{Slot: ads.Sidebar, Position: 5, Enabled: true, Kind: "text", Text: "第二条"})
	if err != nil {
		t.Fatal(err)
	}
	first, _ := store.Create(ctx, ads.Ad{Slot: ads.Sidebar, Position: 1, Enabled: true, Kind: "image", ImageURL: "https://a.example.com/1.png"})
	off, _ := store.Create(ctx, ads.Ad{Slot: ads.Sidebar, Position: 0, Enabled: false, Kind: "text", Text: "关着的"})
	shown := store.Current(ctx, ads.Sidebar)
	if len(shown) != 2 || shown[0].ID != first || shown[1].ID != second {
		t.Fatalf("应该按排序号显示开着的两条: %+v", shown)
	}
	if err := store.Update(ctx, ads.Ad{ID: off, Slot: ads.Sidebar, Position: 0, Enabled: true, Kind: "text", Text: "打开了"}); err != nil {
		t.Fatal(err)
	}
	if shown := store.Current(ctx, ads.Sidebar); len(shown) != 3 || shown[0].Text != "打开了" {
		t.Errorf("修改应该立刻生效: %+v", shown)
	}
	if err := store.Delete(ctx, ads.Sidebar, second); err != nil {
		t.Fatal(err)
	}
	if shown := store.Current(ctx, ads.Sidebar); len(shown) != 2 {
		t.Errorf("删除应该立刻生效: %+v", shown)
	}
	if err := store.Delete(ctx, ads.Sidebar, second); !errors.Is(err, ads.ErrNotFound) {
		t.Errorf("删除不存在的广告应该返回 ErrNotFound: %v", err)
	}
	if err := store.Update(ctx, ads.Ad{ID: 9999, Slot: ads.Sidebar, Kind: "text"}); !errors.Is(err, ads.ErrNotFound) {
		t.Errorf("修改不存在的广告应该返回 ErrNotFound: %v", err)
	}
	for i := 0; i < 8; i++ {
		if _, err := store.Create(ctx, ads.Ad{Slot: ads.Sidebar, Kind: "text", Text: "填满"}); err != nil {
			t.Fatal(err)
		}
	}
	var input *ads.InputError
	if _, err := store.Create(ctx, ads.Ad{Slot: ads.Sidebar, Kind: "text", Text: "第 11 条"}); !errors.As(err, &input) {
		t.Errorf("一个广告位最多 10 条: %v", err)
	}
}

func TestCurrentCanceledContextDoesNotPolluteCache(t *testing.T) {
	store := ads.NewStore(testdb.Pool(t))
	ctx := context.Background()
	id, err := store.Create(ctx, ads.Ad{Slot: ads.Sidebar, Position: 1, Enabled: true, Kind: "text", Text: "正常广告"})
	if err != nil {
		t.Fatal(err)
	}

	canceled, cancel := context.WithCancel(ctx)
	cancel()
	if got := store.Current(canceled, ads.Sidebar); len(got) != 0 {
		t.Fatalf("已取消且无缓存时应返回空，实际 %+v", got)
	}

	if got := store.Current(ctx, ads.Sidebar); len(got) != 1 || got[0].ID != id {
		t.Fatalf("取消的请求不能污染 30s 缓存，后续正常查询应读到广告: %+v", got)
	}
}

type injectOnceQuerier struct {
	db.Querier
	err     error
	queries int
}

func (q *injectOnceQuerier) Query(ctx context.Context, sql string, args ...any) (pgx.Rows, error) {
	q.queries++
	if q.err != nil {
		err := q.err
		q.err = nil
		return nil, err
	}
	return q.Querier.Query(ctx, sql, args...)
}

type sqlStateErr struct{ code string }

func (e sqlStateErr) Error() string    { return "db error " + e.code }
func (e sqlStateErr) SQLState() string { return e.code }

func TestCurrentPG57014DoesNotPolluteCache(t *testing.T) {
	pool := testdb.Pool(t)
	ctx := context.Background()
	id, err := ads.NewStore(pool).Create(ctx, ads.Ad{Slot: ads.Sidebar, Position: 1, Enabled: true, Kind: "text", Text: "有效广告"})
	if err != nil {
		t.Fatal(err)
	}

	cases := []struct {
		name string
		err  error
	}{
		{
			name: "direct PgError 57014",
			err:  &pgconn.PgError{Code: "57014", Message: "canceling statement due to statement timeout"},
		},
		{
			name: "wrapped PgError 57014",
			err:  fmt.Errorf("query ads: %w", &pgconn.PgError{Code: "57014", Message: "canceling statement due to user request"}),
		},
		{
			name: "SQLState 57014",
			err:  sqlStateErr{code: "57014"},
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			q := &injectOnceQuerier{Querier: pool, err: tc.err}
			store := ads.NewStore(q)

			if got := store.Current(ctx, ads.Sidebar); len(got) != 0 {
				t.Fatalf("57014 降级应返回空，实际 %+v", got)
			}
			got := store.Current(ctx, ads.Sidebar)
			if q.queries != 2 {
				t.Fatalf("57014 不得写入 30s 空缓存，期望重新查库 2 次，实际 %d 次", q.queries)
			}
			if len(got) != 1 || got[0].ID != id {
				t.Fatalf("下一次健康请求应拿到有效广告 id=%d，实际 %+v", id, got)
			}
		})
	}

	// 非 57014 的普通数据库错误仍按原逻辑写 30 秒降级缓存，避免持续打库。
	q := &injectOnceQuerier{
		Querier: pool,
		err:     &pgconn.PgError{Code: "42P01", Message: "relation does not exist"},
	}
	store := ads.NewStore(q)
	if got := store.Current(ctx, ads.Sidebar); len(got) != 0 {
		t.Fatalf("普通错误降级应返回空，实际 %+v", got)
	}
	if got := store.Current(ctx, ads.Sidebar); len(got) != 0 || q.queries != 1 {
		t.Fatalf("普通 DB 错误应命中 30s 降级缓存不再查库: queries=%d got=%+v", q.queries, got)
	}
}
