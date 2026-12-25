package app

import (
	"context"
	"math/rand/v2"
	"net/http"
	"strconv"
	"strings"

	"github.com/gin-gonic/gin"

	"moovie/internal/httpx"
	"moovie/internal/library"
	"moovie/internal/media"
)

// TonightCard 是盲盒抽片、二选一 PK 和播完推荐共用的轻量卡片 JSON。
type TonightCard struct {
	ID       int64    `json:"id"`
	Title    string   `json:"title"`
	Poster   string   `json:"poster"`
	Color    string   `json:"color,omitempty"`
	Year     int      `json:"year,omitempty"`
	Rating   string   `json:"rating,omitempty"`
	Type     string   `json:"type"`
	TypeName string   `json:"type_name"`
	Genres   []string `json:"genres,omitempty"`
	Duration int      `json:"duration,omitempty"`
	Summary  string   `json:"summary,omitempty"`
	Href     string   `json:"href"`
	PlayHref string   `json:"play_href"`
	Tag      string   `json:"tag,omitempty"`
	Reason   string   `json:"reason,omitempty"`
}

func (a *App) tonightCard(c media.Card, summary string, duration int, tag, reason string) TonightCard {
	rating := ""
	if c.Rating > 0 {
		rating = strconv.FormatFloat(c.Rating, 'f', 1, 64)
	}
	poster := ""
	if c.Poster != "" {
		poster = a.images.URL(c.Poster, "thumb", c.Title, "poster")
	}
	if summary == "" {
		summary = c.Summary
	}
	summary = strings.TrimSpace(summary)
	if rs := []rune(summary); len(rs) > 58 {
		summary = string(rs[:58]) + "…"
	}
	genres := c.Genres
	if len(genres) > 3 {
		genres = genres[:3]
	}
	return TonightCard{
		ID:       c.ID,
		Title:    c.Title,
		Poster:   poster,
		Year:     c.Year,
		Rating:   rating,
		Type:     c.Type,
		TypeName: c.TypeLabel(),
		Genres:   genres,
		Duration: duration,
		Summary:  summary,
		Href:     mediaHref(c.ID),
		PlayHref: playHref(c.ID, 1, 1),
		Tag:      tag,
		Reason:   reason,
	}
}

func (a *App) tonightDetails(ctx context.Context, ids []int64) map[int64]struct {
	Summary  string
	Duration int
} {
	out := map[int64]struct {
		Summary  string
		Duration int
	}{}
	if len(ids) == 0 {
		return out
	}
	rows, err := a.Pool.Query(ctx, `SELECT id, summary, duration_minutes FROM media WHERE id = ANY($1::bigint[])`, ids)
	if err != nil {
		return out
	}
	defer rows.Close()
	for rows.Next() {
		var id int64
		var summary string
		var duration int
		if err := rows.Scan(&id, &summary, &duration); err == nil {
			out[id] = struct {
				Summary  string
				Duration int
			}{Summary: summary, Duration: duration}
		}
	}
	return out
}

func queryInt64(c *gin.Context, name string) int64 {
	v, err := strconv.ParseInt(strings.TrimSpace(c.Query(name)), 10, 64)
	if err != nil || v <= 0 {
		return 0
	}
	return v
}

func parseExcludeIDs(raw string) map[int64]bool {
	out := map[int64]bool{}
	for _, part := range strings.Split(raw, ",") {
		if id, err := strconv.ParseInt(strings.TrimSpace(part), 10, 64); err == nil && id > 0 {
			out[id] = true
		}
	}
	return out
}

// tonightPool 返回盲盒抽片 / 二选一 PK 的候选片池（乱序）。
func (a *App) tonightPool(c *gin.Context) {
	ctx := c.Request.Context()
	pool := c.DefaultQuery("pool", "all")
	if pool != "wish" {
		pool = "all"
	}
	limit := min(max(httpx.QueryInt(c, "limit", 16), 4), 30)
	exclude := parseExcludeIDs(c.Query("exclude"))
	userID := viewerID(c)

	cards := []media.Card{}
	seen := map[int64]bool{}
	add := func(list []media.Card) {
		for _, item := range list {
			if seen[item.ID] || exclude[item.ID] || item.Poster == "" {
				continue
			}
			seen[item.ID] = true
			cards = append(cards, item)
		}
	}

	fallback := false
	needsLogin := false
	if pool == "wish" {
		if userID == 0 {
			needsLogin = true
			fallback = true
		} else {
			items, err := a.Library.List(ctx, userID, library.StatusWish, 80, 0)
			if err != nil {
				a.fail(c, err)
				return
			}
			wishCards := make([]media.Card, 0, len(items))
			for _, it := range items {
				wishCards = append(wishCards, it.Card)
			}
			rand.Shuffle(len(wishCards), func(i, j int) { wishCards[i], wishCards[j] = wishCards[j], wishCards[i] })
			add(wishCards)
			if len(cards) < 6 {
				fallback = true
			}
		}
	}

	if pool == "all" || fallback {
		ids := []int64{}
		rows, err := a.Pool.Query(ctx, `SELECT id FROM media
WHERE NOT hidden AND poster <> '' AND media_type <> 'short'
  AND COALESCE(NULLIF(rating_douban, 0), rating_tmdb, 0) >= 7.0
ORDER BY heat DESC, id DESC LIMIT 220`)
		if err != nil {
			a.fail(c, err)
			return
		}
		for rows.Next() {
			var id int64
			if err := rows.Scan(&id); err == nil {
				ids = append(ids, id)
			}
		}
		rows.Close()
		if len(ids) == 0 {
			// 测试库或冷启动库里可能评分较低，放宽评分兜底。
			rows, err := a.Pool.Query(ctx, `SELECT id FROM media
WHERE NOT hidden AND poster <> '' AND media_type <> 'short'
ORDER BY id DESC LIMIT 120`)
			if err != nil {
				a.fail(c, err)
				return
			}
			for rows.Next() {
				var id int64
				if err := rows.Scan(&id); err == nil {
					ids = append(ids, id)
				}
			}
			rows.Close()
		}
		rand.Shuffle(len(ids), func(i, j int) { ids[i], ids[j] = ids[j], ids[i] })
		if len(ids) > limit*2 {
			ids = ids[:limit*2]
		}
		more, err := a.Media.Cards(ctx, ids)
		if err != nil {
			a.fail(c, err)
			return
		}
		add(more)
	}

	if len(cards) > limit {
		cards = cards[:limit]
	}
	ids := make([]int64, 0, len(cards))
	for _, card := range cards {
		ids = append(ids, card.ID)
	}
	details := a.tonightDetails(ctx, ids)
	out := make([]TonightCard, 0, len(cards))
	for _, card := range cards {
		d := details[card.ID]
		out = append(out, a.tonightCard(card, d.Summary, d.Duration, "", ""))
	}
	c.JSON(http.StatusOK, gin.H{
		"pool":        pool,
		"fallback":    fallback,
		"needs_login": needsLogin,
		"items":       out,
	})
}

// ---------- 看完 A，适合接 B ----------

type NextPickView struct {
	CardView
	Tag    string
	Reason string
}

var heavyGenres = map[string]bool{
	"悬疑": true, "惊悚": true, "恐怖": true, "犯罪": true,
	"战争": true, "灾难": true, "历史": true, "黑色电影": true,
}

var lightGenres = []string{"喜剧", "动画", "爱情", "音乐", "奇幻", "家庭"}

func isHeavyMedia(m media.Media) bool {
	for _, g := range m.Genres {
		if heavyGenres[g] {
			return true
		}
	}
	return false
}

// nextRouteCards 计算“看完 A，适合接 B”的最多 2 部推荐：同款氛围 + 换换口味。
func (a *App) nextRouteCards(ctx context.Context, m media.Media) []NextPickView {
	picks := make([]NextPickView, 0, 2)
	used := map[int64]bool{m.ID: true}

	// 1. 同款氛围：从相似作品中挑 1 部高分（或首位）非同系列作品。
	sim, err := a.Media.Similar(ctx, m, 16)
	if err == nil && len(sim) > 0 {
		chosen := sim[0]
		for _, cand := range sim {
			if cand.Poster != "" && cand.Rating >= 7.0 {
				chosen = cand
				break
			}
		}
		used[chosen.ID] = true
		picks = append(picks, NextPickView{
			CardView: CardView{Card: chosen, Href: mediaHref(chosen.ID), Sub: defaultSub(chosen)},
			Tag:      "同款氛围",
			Reason:   "意犹未尽？接着沉浸",
		})
	}

	// 2. 换换口味：沉重/烧脑配轻松治愈；轻松则配不同主类型的高分佳作。
	heavy := isHeavyMedia(m)
	var contrastIDs []int64
	if heavy {
		rows, qerr := a.Pool.Query(ctx, `SELECT id FROM media
WHERE NOT hidden AND poster <> '' AND media_type <> 'short'
  AND id <> $1 AND series_key <> $2
  AND genres && $3::text[]
  AND NOT (genres && $4::text[])
  AND COALESCE(NULLIF(rating_douban, 0), rating_tmdb, 0) >= 7.2
ORDER BY heat DESC, id DESC LIMIT 40`,
			m.ID, m.SeriesKey, lightGenres, []string{"悬疑", "惊悚", "恐怖", "犯罪", "战争"})
		if qerr == nil {
			for rows.Next() {
				var id int64
				if rows.Scan(&id) == nil && !used[id] {
					contrastIDs = append(contrastIDs, id)
				}
			}
			rows.Close()
		}
	} else {
		rows, qerr := a.Pool.Query(ctx, `SELECT id FROM media
WHERE NOT hidden AND poster <> '' AND media_type <> 'short'
  AND id <> $1 AND series_key <> $2
  AND NOT (genres && $3::text[])
  AND COALESCE(NULLIF(rating_douban, 0), rating_tmdb, 0) >= 7.2
ORDER BY heat DESC, id DESC LIMIT 40`,
			m.ID, m.SeriesKey, m.Genres)
		if qerr == nil {
			for rows.Next() {
				var id int64
				if rows.Scan(&id) == nil && !used[id] {
					contrastIDs = append(contrastIDs, id)
				}
			}
			rows.Close()
		}
	}
	if len(contrastIDs) > 0 {
		// 用作品 ID 取模选出稳定的一部，详情页每次打开不乱跳，同时全站不会永远推荐同一部。
		pickID := contrastIDs[int(m.ID)%len(contrastIDs)]
		if cards, cerr := a.Media.Cards(ctx, []int64{pickID}); cerr == nil && len(cards) > 0 {
			chosen := cards[0]
			reason := "换个节奏，同样精彩"
			if heavy {
				reason = "刚看完太沉重？来部轻松的"
			}
			picks = append(picks, NextPickView{
				CardView: CardView{Card: chosen, Href: mediaHref(chosen.ID), Sub: defaultSub(chosen)},
				Tag:      "换换口味",
				Reason:   reason,
			})
		}
	}
	return picks
}

func (a *App) tonightNext(c *gin.Context) {
	m, ok := a.loadMedia(c)
	if !ok {
		return
	}
	ctx := c.Request.Context()
	picks := a.nextRouteCards(ctx, m)
	ids := make([]int64, 0, len(picks))
	for _, p := range picks {
		ids = append(ids, p.ID)
	}
	details := a.tonightDetails(ctx, ids)
	out := make([]TonightCard, 0, len(picks))
	for _, p := range picks {
		d := details[p.ID]
		out = append(out, a.tonightCard(p.Card, d.Summary, d.Duration, p.Tag, p.Reason))
	}
	c.JSON(http.StatusOK, gin.H{"items": out})
}

// ---------- 像某部片 + 双拼口味 ----------

func (a *App) tasteSeeds(ctx context.Context, userID int64) []media.Card {
	ids := []int64{}
	if userID > 0 {
		rows, err := a.Pool.Query(ctx, `SELECT m.id FROM user_movies um JOIN media m ON m.id = um.media_id
WHERE um.user_id = $1 AND NOT m.hidden AND m.poster <> '' AND (um.rating >= 4 OR um.status = 'wish')
ORDER BY um.rating DESC, um.updated_at DESC LIMIT 6`, userID)
		if err == nil {
			for rows.Next() {
				var id int64
				if rows.Scan(&id) == nil {
					ids = append(ids, id)
				}
			}
			rows.Close()
		}
	}
	if len(ids) < 6 {
		seen := map[int64]bool{}
		for _, id := range ids {
			seen[id] = true
		}
		rows, err := a.Pool.Query(ctx, `SELECT id FROM media
WHERE NOT hidden AND poster <> '' AND media_type <> 'short' AND embedding IS NOT NULL
ORDER BY heat DESC, id DESC LIMIT 12`)
		if err == nil {
			for rows.Next() && len(ids) < 6 {
				var id int64
				if rows.Scan(&id) == nil && !seen[id] {
					seen[id] = true
					ids = append(ids, id)
				}
			}
			rows.Close()
		}
	}
	if len(ids) < 6 {
		seen := map[int64]bool{}
		for _, id := range ids {
			seen[id] = true
		}
		rows, err := a.Pool.Query(ctx, `SELECT id FROM media
WHERE NOT hidden AND poster <> '' AND media_type <> 'short'
ORDER BY heat DESC, id DESC LIMIT 12`)
		if err == nil {
			for rows.Next() && len(ids) < 6 {
				var id int64
				if rows.Scan(&id) == nil && !seen[id] {
					seen[id] = true
					ids = append(ids, id)
				}
			}
			rows.Close()
		}
	}
	cards, err := a.Media.Cards(ctx, ids)
	if err != nil {
		return []media.Card{}
	}
	return cards
}

func (a *App) tastePage(c *gin.Context) {
	ctx := c.Request.Context()
	userID := viewerID(c)
	seeds := a.tasteSeeds(ctx, userID)
	var pick1, pick2 *TonightCard
	var pickIDs []int64
	if id := queryInt64(c, "a"); id > 0 {
		if m, err := a.Media.Get(ctx, id); err == nil && !m.Hidden {
			card := a.tonightCard(media.Card{
				ID: m.ID, Title: m.Title, Poster: m.Poster,
				Year: m.Year, Type: m.Type, Genres: m.Genres,
				Rating: m.Rating(),
			}, "", 0, "", "")
			pick1 = &card
			pickIDs = append(pickIDs, m.ID)
		}
	}
	if id := queryInt64(c, "b"); id > 0 && (pick1 == nil || id != pick1.ID) {
		if m, err := a.Media.Get(ctx, id); err == nil && !m.Hidden {
			card := a.tonightCard(media.Card{
				ID: m.ID, Title: m.Title, Poster: m.Poster,
				Year: m.Year, Type: m.Type, Genres: m.Genres,
				Rating: m.Rating(),
			}, "", 0, "", "")
			if pick1 == nil {
				pick1 = &card
			} else {
				pick2 = &card
			}
			pickIDs = append(pickIDs, m.ID)
		}
	}
	var results []CardView
	mode := ""
	if len(pickIDs) > 0 {
		cards, m, err := a.computeTaste(ctx, userID, pickIDs, c.Query("type"), c.Query("high") == "1", c.Query("unseen") == "1")
		if err == nil {
			results = cardViews(cards)
			mode = m
		}
	}
	a.render.Page(c, http.StatusOK, "taste.html", gin.H{
		"Title":     "同款与双拼找片",
		"Nav":       "discover",
		"CSS":       []string{"tonight"},
		"Scripts":   []string{"tonight.js"},
		"Seeds":     cardViews(seeds),
		"Pick1":     pick1,
		"Pick2":     pick2,
		"Results":   results,
		"Mode":      mode,
		"Type":      c.Query("type"),
		"High":      c.Query("high") == "1",
		"Unseen":    c.Query("unseen") == "1",
		"LoggedIn":  userID > 0,
		"SEO":       SEO{NoIndex: true},
	})
}

func (a *App) tasteSearch(c *gin.Context) {
	q := strings.TrimSpace(c.Query("q"))
	if q == "" {
		c.JSON(http.StatusOK, gin.H{"items": []TonightCard{}})
		return
	}
	cards, err := a.Media.Search(c.Request.Context(), q, 8)
	if err != nil {
		a.fail(c, err)
		return
	}
	out := make([]TonightCard, 0, len(cards))
	for _, card := range cards {
		out = append(out, a.tonightCard(card, "", 0, "", ""))
	}
	c.JSON(http.StatusOK, gin.H{"items": out})
}

func (a *App) computeTaste(ctx context.Context, userID int64, pickIDs []int64, mediaType string, highOnly, unseenOnly bool) ([]media.Card, string, error) {
	if len(pickIDs) == 0 {
		return nil, "", nil
	}
	if mediaType != media.TypeMovie && mediaType != media.TypeTV && mediaType != media.TypeAnime {
		mediaType = ""
	}
	// 计算种子平均向量（1 部时即本身，2 部时即双拼中心向量）。
	var avgVec *string
	if err := a.Pool.QueryRow(ctx, `SELECT avg(embedding)::text FROM media WHERE id = ANY($1::bigint[]) AND embedding IS NOT NULL`, pickIDs).Scan(&avgVec); err != nil {
		return nil, "", err
	}
	excluded := map[int64]bool{}
	for _, id := range pickIDs {
		excluded[id] = true
	}
	seriesKeys := []string{}
	genres := []string{}
	genreSeen := map[string]bool{}
	for _, id := range pickIDs {
		m, err := a.Media.Get(ctx, id)
		if err != nil {
			continue
		}
		if m.SeriesKey != "" {
			seriesKeys = append(seriesKeys, m.SeriesKey)
		}
		for _, g := range m.Genres {
			if !genreSeen[g] {
				genreSeen[g] = true
				genres = append(genres, g)
			}
		}
	}
	if unseenOnly && userID > 0 {
		rows, err := a.Pool.Query(ctx, `SELECT media_id FROM user_movies WHERE user_id = $1 AND status = 'watched'
UNION SELECT media_id FROM playback_positions WHERE user_id = $1`, userID)
		if err == nil {
			for rows.Next() {
				var id int64
				if rows.Scan(&id) == nil {
					excluded[id] = true
				}
			}
			rows.Close()
		}
	}
	exIDs := make([]int64, 0, len(excluded))
	for id := range excluded {
		exIDs = append(exIDs, id)
	}
	minRating := 0.0
	if highOnly {
		minRating = 7.5
	}

	mode := "single"
	if len(pickIDs) >= 2 {
		mode = "blend"
	}

	if avgVec != nil {
		rows, err := a.Pool.Query(ctx, `SELECT id FROM (
  SELECT id, series_key, hidden, poster, media_type,
         COALESCE(NULLIF(rating_douban, 0), rating_tmdb, 0) AS r,
         embedding <=> $1::vector AS dist
  FROM media WHERE embedding IS NOT NULL
  ORDER BY embedding <=> $1::vector LIMIT 200
) c
WHERE NOT c.hidden AND c.poster <> '' AND c.media_type <> 'short'
  AND NOT (c.id = ANY($2::bigint[]))
  AND (cardinality($3::text[]) = 0 OR NOT (c.series_key = ANY($3::text[])))
  AND ($4 = '' OR c.media_type = $4)
  AND c.r >= $5
ORDER BY c.dist LIMIT 24`, *avgVec, exIDs, seriesKeys, mediaType, minRating)
		if err != nil {
			return nil, mode, err
		}
		ids := []int64{}
		for rows.Next() {
			var id int64
			if rows.Scan(&id) == nil {
				ids = append(ids, id)
			}
		}
		rows.Close()
		cards, err := a.Media.Cards(ctx, ids)
		return cards, mode, err
	}

	// 无向量时回退类型重合度。
	if len(genres) == 0 {
		return []media.Card{}, mode, nil
	}
	rows, err := a.Pool.Query(ctx, `SELECT id FROM media
WHERE NOT hidden AND poster <> '' AND media_type <> 'short'
  AND NOT (id = ANY($1::bigint[]))
  AND (cardinality($2::text[]) = 0 OR NOT (series_key = ANY($2::text[])))
  AND ($3 = '' OR media_type = $3)
  AND COALESCE(NULLIF(rating_douban, 0), rating_tmdb, 0) >= $4
  AND genres && $5::text[]
ORDER BY cardinality(ARRAY(SELECT unnest(genres) INTERSECT SELECT unnest($5::text[]))) DESC,
         COALESCE(NULLIF(rating_douban, 0), rating_tmdb, 0) DESC, heat DESC
LIMIT 24`, exIDs, seriesKeys, mediaType, minRating, genres)
	if err != nil {
		return nil, mode, err
	}
	ids := []int64{}
	for rows.Next() {
		var id int64
		if rows.Scan(&id) == nil {
			ids = append(ids, id)
		}
	}
	rows.Close()
	cards, err := a.Media.Cards(ctx, ids)
	return cards, mode, err
}

func (a *App) tasteResults(c *gin.Context) {
	ctx := c.Request.Context()
	userID := viewerID(c)
	pickIDs := []int64{}
	if id := queryInt64(c, "a"); id > 0 {
		pickIDs = append(pickIDs, id)
	}
	if id := queryInt64(c, "b"); id > 0 && (len(pickIDs) == 0 || id != pickIDs[0]) {
		pickIDs = append(pickIDs, id)
	}
	cards, mode, err := a.computeTaste(ctx, userID, pickIDs, c.Query("type"), c.Query("high") == "1", c.Query("unseen") == "1")
	if err != nil {
		a.fail(c, err)
		return
	}
	a.render.Partial(c, "taste_results", gin.H{
		"Results": cardViews(cards),
		"HasPick": len(pickIDs) > 0,
		"Mode":    mode,
	})
}
