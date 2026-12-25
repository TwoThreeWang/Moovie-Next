package app_test

import (
	"encoding/json"
	"net/http"
	"strconv"
	"strings"
	"testing"

	"moovie/internal/media"
)

func TestTonightDiscoverAndNextRoute(t *testing.T) {
	s := newSite(t)

	seed := func(doubanID, title string, genres []string, rating float64) int64 {
		t.Helper()
		return s.seedMedia(doubanID, title, media.TypeMovie, media.Patch{
			"year": 2024, "genres": genres, "rating_douban": rating,
			"poster": "https://example.com/" + doubanID + ".jpg",
		})
	}

	mA := seed("39000001", "迷雾追踪", []string{"悬疑", "犯罪"}, 8.2)
	mB := seed("39000002", "暗夜线索", []string{"悬疑", "惊悚"}, 8.0)
	mC := seed("39000005", "深渊档案", []string{"悬疑", "犯罪", "惊悚"}, 8.3)
	_ = seed("39000003", "夏日泡泡", []string{"喜剧", "爱情"}, 7.9)
	_ = seed("39000004", "星光小镇", []string{"动画", "奇幻"}, 8.5)

	// 1. 发现页入口
	mustContain(t, s.get("/discover"), "今晚看啥", "双拼找片", `id="tonight-modal"`)

	// 2. 盲盒抽片 / 二选一 片池接口（未登录）
	poolRes := s.get("/api/tonight/pool?pool=all&limit=10")
	if poolRes.status != http.StatusOK {
		t.Fatalf("pool status = %d: %s", poolRes.status, poolRes.body)
	}
	var poolPayload struct {
		Items []struct {
			ID    int64  `json:"id"`
			Title string `json:"title"`
		} `json:"items"`
	}
	if err := json.Unmarshal([]byte(poolRes.body), &poolPayload); err != nil {
		t.Fatal(err)
	}
	if len(poolPayload.Items) < 2 {
		t.Fatalf("期望至少 2 部候选作品，得到 %d", len(poolPayload.Items))
	}

	// 3. 看完 A 适合接 B：详情页与接口
	nextRes := s.get("/api/tonight/next/" + strconv.FormatInt(mA, 10))
	if nextRes.status != http.StatusOK {
		t.Fatalf("next status = %d: %s", nextRes.status, nextRes.body)
	}
	mustContain(t, nextRes, "同款氛围", "换换口味", "深渊档案", "夏日泡泡", "刚看完太沉重？来部轻松的")
	mustContain(t, s.get("/m/"+strconv.FormatInt(mA, 10)), "看完这部，适合接", "同款氛围", "换换口味")

	// 4. 双拼找片页与搜索/结果接口
	mustContain(t, s.get("/taste"), "同款与双拼找片", "选第 1 部影片", "双拼口味")
	mustContain(t, s.get("/api/taste/search?q=迷雾"), "迷雾追踪")
	mustContain(t, s.get("/api/htmx/taste/results?a="+strconv.FormatInt(mA, 10)), "同款味道推荐")
	mustContain(t, s.get("/api/htmx/taste/results?a="+strconv.FormatInt(mA, 10)+"&b="+strconv.FormatInt(mB, 10)), "双拼口味结果")

	// 5. 登录后「我的想看」入口
	s.register("picker")
	s.htmx(http.MethodPost, "/api/library/"+strconv.FormatInt(mA, 10)+"/wish", nil)
	mustContain(t, s.get("/me/wish"), "今晚挑一部", `id="tonight-modal"`)
	wishPool := s.get("/api/tonight/pool?pool=wish&limit=8")
	if wishPool.status != http.StatusOK {
		t.Fatalf("wish pool status = %d", wishPool.status)
	}
	mustContain(t, wishPool, "迷雾追踪")

	// 6. 过滤看过：保留“想看”，排除“看过”
	s.htmx(http.MethodPost, "/api/library/"+strconv.FormatInt(mC, 10)+"/wish", nil)
	s.htmx(http.MethodPost, "/api/library/"+strconv.FormatInt(mB, 10)+"/watched", nil)
	unseenRes := s.get("/api/htmx/taste/results?a=" + strconv.FormatInt(mA, 10) + "&unseen=1")
	mustContain(t, unseenRes, "深渊档案")
	if strings.Contains(unseenRes.body, "暗夜线索") {
		t.Fatalf("过滤看过应该排除已看过的作品《暗夜线索》: %s", unseenRes.body)
	}
}
