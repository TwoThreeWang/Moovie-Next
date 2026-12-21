package app

// 电视版的只读数据接口（tv/README.md 第 6 节）：首页、作品详情、搜索、片单，都是网页同名页面的精简 JSON 版。
// 图片地址是站内路径（/img/...）或者原图的 https 地址，电视用自己连着的站点地址拼成完整链接。

import (
	"context"
	"errors"
	"net/http"
	"sort"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"golang.org/x/sync/errgroup"

	"moovie/internal/adskip"
	"moovie/internal/auth"
	"moovie/internal/collections"
	"moovie/internal/httpx"
	"moovie/internal/library"
	"moovie/internal/media"
	"moovie/internal/playback"
)

// tvCard 是电视上一张海报卡片和焦点舞台要用的资料。
type tvCard struct {
	ID       int64    `json:"id"`
	Type     string   `json:"type"`
	Title    string   `json:"title"`
	Year     int      `json:"year,omitempty"`
	Poster   string   `json:"poster,omitempty"`
	Backdrop string   `json:"backdrop,omitempty"`
	Rating   float64  `json:"rating,omitempty"`
	Episodes int      `json:"episodes,omitempty"`
	Summary  string   `json:"summary,omitempty"`
	Genres   []string `json:"genres,omitempty"`
	Badge    string   `json:"badge,omitempty"` // 角标：新
	Sub      string   `json:"sub,omitempty"`   // 卡片下的一行说明：更新第 21 集
}

// 电视上的图片尺寸：海报 100dp 宽，1080p 盒子上约 200 像素，card（360）够用；舞台剧照约 1300 像素宽，用 hero。
func (a *App) tvCard(card media.Card) tvCard {
	view := tvCard{
		ID: card.ID, Type: card.Type, Title: card.Title, Year: card.Year, Rating: card.Rating, Episodes: card.EpisodeCount,
		Poster:   a.images.URL(card.Poster, "card", card.Title, "poster"),
		Backdrop: a.images.URL(card.Backdrop, "hero", card.Title, "still"),
		Summary:  clip(card.Summary, 120),
	}
	if len(card.Genres) > 0 {
		view.Genres = firstN(card.Genres, 3)
	}
	return view
}

func (a *App) tvCards(cards []media.Card) []tvCard {
	list := make([]tvCard, 0, len(cards))
	for _, card := range cards {
		list = append(list, a.tvCard(card))
	}
	return list
}

type tvResume struct {
	tvCard
	Season   int     `json:"season"`
	Episode  int     `json:"episode"`
	Position float64 `json:"position"`
	Duration float64 `json:"duration"`
	At       int64   `json:"at"`
	Still    string  `json:"still,omitempty"` // 继续观看是横版卡片，用剧照
}

type tvRow struct {
	Key   string   `json:"key"`
	Title string   `json:"title"`
	Items []tvCard `json:"items"`
}

type tvList struct {
	Slug        string   `json:"slug"`
	Title       string   `json:"title"`
	Author      string   `json:"author"`
	Count       int      `json:"count"`
	Covers      []string `json:"covers"`
	Description string   `json:"description,omitempty"`
	CoverImage  string   `json:"cover_image,omitempty"`
}

func (a *App) tvList(list collections.Collection) tvList {
	covers := []string{}
	for _, cover := range firstN(list.Covers, 4) {
		if url := a.images.URL(cover.URL, "card", cover.Title, "poster"); url != "" {
			covers = append(covers, url)
		}
	}
	return tvList{Slug: list.Slug, Title: list.Title, Author: list.AuthorName, Count: list.Count, Covers: covers,
		Description: list.Description, CoverImage: list.CoverImage()}
}

// tvDataRoutes 注册电视用凭证访问的数据接口。
func (a *App) tvDataRoutes(authed gin.IRouter) {
	authed.GET("/home", a.tvHome)
	authed.GET("/media/:id", a.tvMedia)
	authed.GET("/search", a.tvSearch)
	authed.GET("/lists/:slug", a.tvListDetail)
	authed.GET("/discover", a.tvDiscover)
	authed.GET("/library", a.tvLibrary)
	playback.NewHandler(a.Positions).Routes(authed.Group("/positions"))
	// 广告指纹的列表谁都能取（/api/ad-fingerprints/list）；投票要登录，电视用自己的凭证投
	adskip.NewHandler(a.AdSkip).VoteRoutes(authed)
}

// tvHome 是电视首页：继续观看、今日更新、为你推荐、各类热门、新片单。
func (a *App) tvHome(c *gin.Context) {
	user := auth.Current(c)
	ctx := c.Request.Context()
	var (
		recent                     []playback.Recent
		airing                     []media.Airing
		movies, shows, anime, show []media.Card
		forYou                     []media.Card
		lists                      []collections.Collection
	)
	group, groupCtx := errgroup.WithContext(ctx)
	// 保留旧客户端的完整响应。新客户端分块取数据，慢推荐不会阻塞首屏。
	part := c.Query("part")
	switch part {
	case "", "resume", "today", "charts", "foryou", "lists":
	default:
		httpx.Error(c, http.StatusBadRequest, "首页分区不对")
		return
	}
	if part == "" || part == "resume" {
		group.Go(func() (err error) { recent, err = a.Positions.Recent(groupCtx, user.ID, 20, 0); return })
	}
	if part == "" || part == "today" {
		group.Go(func() (err error) { airing, err = a.Media.AiringOn(groupCtx, user.ID, time.Now(), 20); return })
	}
	if part == "" || part == "charts" {
		group.Go(func() (err error) { movies, err = a.chart(groupCtx, media.TypeMovie, chartCacheSize); return })
		group.Go(func() (err error) { shows, err = a.chart(groupCtx, media.TypeTV, chartCacheSize); return })
		group.Go(func() (err error) { anime, err = a.chart(groupCtx, media.TypeAnime, chartCacheSize); return })
		group.Go(func() (err error) { show, err = a.chart(groupCtx, media.TypeShow, chartCacheSize); return })
	}
	if part == "" || part == "foryou" {
		group.Go(func() error {
			// 推荐算得慢就先不放，下次打开首页再有
			var err error
			if forYou, _, err = a.Recommend.ForUserWithin(groupCtx, user.ID, 20, time.Second); err != nil {
				a.Log.Warn("电视首页的为你推荐没有算出来", "error", err)
			}
			return nil
		})
	}
	if part == "" || part == "lists" {
		group.Go(func() error {
			var err error
			if lists, err = a.Collections.Browse(groupCtx, "new", 10, 0); err != nil {
				a.Log.Warn("电视首页的片单没有读出来", "error", err)
			}
			return nil
		})
	}
	if err := group.Wait(); err != nil {
		a.fail(c, err)
		return
	}

	resume := make([]tvResume, 0, len(recent))
	for _, r := range recent {
		item := tvResume{tvCard: a.tvCard(r.Card), Season: r.Season, Episode: r.Episode, Position: r.Position, Duration: r.Duration, At: r.At.UnixMilli()}
		item.Still = a.images.URL(r.Card.Backdrop, "thumb", r.Card.Title, "still")
		resume = append(resume, item)
	}
	rows := []tvRow{}
	if len(airing) > 0 {
		today := make([]tvCard, 0, len(airing))
		for _, item := range airing {
			card := a.tvCard(item.Card)
			card.Badge, card.Sub = "新", item.Label()
			today = append(today, card)
		}
		rows = append(rows, tvRow{Key: "today", Title: "今日更新", Items: today})
	}
	for _, row := range []tvRow{
		{Key: "foryou", Title: "为你推荐", Items: a.tvCards(forYou)},
		{Key: "movie", Title: "热门电影", Items: a.tvCards(movies)},
		{Key: "tv", Title: "热门剧集", Items: a.tvCards(shows)},
		{Key: "anime", Title: "热门动漫", Items: a.tvCards(anime)},
		{Key: "show", Title: "热门综艺", Items: a.tvCards(show)},
	} {
		if len(row.Items) > 0 {
			rows = append(rows, row)
		}
	}
	listViews := make([]tvList, 0, len(lists))
	for _, list := range lists {
		listViews = append(listViews, a.tvList(list))
	}
	c.JSON(http.StatusOK, gin.H{"part": part, "continue": resume, "rows": rows, "lists": listViews})
}

// tvMedia 是作品详情：资料、分集、这个用户各集的进度，以及在资源站里找片用的片名和别名。
func (a *App) tvMedia(c *gin.Context) {
	m, ok := a.loadMedia(c)
	if !ok {
		return
	}
	ctx := c.Request.Context()
	user := auth.Current(c)
	if c.Query("part") == "positions" {
		positions, err := a.Positions.ForMedia(ctx, user.ID, m.ID)
		if err != nil {
			a.fail(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"id": m.ID, "positions": positions})
		return
	}
	var (
		aliases   []string
		units     []media.Unit
		positions []playback.Position
		series    []media.Card
	)
	group, groupCtx := errgroup.WithContext(ctx)
	group.Go(func() (err error) { aliases, err = a.Media.Aliases(groupCtx, m.ID, 6); return })
	group.Go(func() (err error) { units, err = a.Media.Units(groupCtx, m.ID); return })
	group.Go(func() (err error) { positions, err = a.Positions.ForMedia(groupCtx, user.ID, m.ID); return })
	group.Go(func() (err error) { series, err = a.Media.Series(groupCtx, m); return })
	if err := group.Wait(); err != nil {
		a.fail(c, err)
		return
	}
	rating, ratingSource := m.RatingDouban, "豆瓣"
	if rating == 0 && m.RatingTMDB > 0 {
		rating, ratingSource = m.RatingTMDB, "TMDB"
	}
	backdrop := ""
	if len(m.Backdrops) > 0 {
		backdrop = a.images.URL(m.Backdrops[0], "display", m.Title, "still")
	}
	type unit struct {
		Episode  int    `json:"episode"`
		Title    string `json:"title,omitempty"`
		Upcoming bool   `json:"upcoming,omitempty"`
	}
	list := []unit{}
	today := media.Today()
	for _, u := range units {
		if u.Season == m.Season {
			list = append(list, unit{Episode: u.Episode, Title: u.Title, Upcoming: u.AirDate != nil && u.AirDate.After(today)})
		}
	}
	// 同一部剧的各季（含这一季），详情页上切换。电影系列不列
	type season struct {
		ID     int64  `json:"id"`
		Season int    `json:"season"`
		Title  string `json:"title"`
		Year   int    `json:"year,omitempty"`
	}
	seasons := []season{}
	if m.Type != media.TypeMovie && len(series) > 0 {
		seasons = append(seasons, season{ID: m.ID, Season: m.Season, Title: m.Title, Year: m.Year})
		for _, s := range series {
			seasons = append(seasons, season{ID: s.ID, Season: s.Season, Title: s.Title, Year: s.Year})
		}
		sort.SliceStable(seasons, func(i, j int) bool {
			if seasons[i].Season != seasons[j].Season {
				return seasons[i].Season < seasons[j].Season
			}
			return seasons[i].Year < seasons[j].Year
		})
	}
	c.JSON(http.StatusOK, gin.H{
		"seasons": seasons,
		"id":      m.ID, "type": m.Type, "title": m.Title, "original_title": m.OriginalTitle, "aliases": aliases,
		"year": m.Year, "season": m.Season, "episode_count": m.EpisodeCount, "douban_id": m.DoubanID,
		"poster": a.images.URL(m.Poster, "display", m.Title, "poster"), "backdrop": backdrop,
		"summary": m.Summary, "genres": m.Genres, "countries": m.Countries, "directors": firstN(m.Directors, 3), "actors": firstN(m.Actors, 6),
		"duration": m.DurationMinutes, "rating": rating, "rating_source": ratingSource,
		"units": list, "positions": positions,
	})
}

// tvSearch 按片名、原名、别名搜作品库。库里没有时和网页一样去外部来源找一下（有频率限制）。
func (a *App) tvSearch(c *gin.Context) {
	query := strings.TrimSpace(c.Query("q"))
	if query == "" || len([]rune(query)) > 60 {
		c.JSON(http.StatusOK, gin.H{"items": []tvCard{}})
		return
	}
	ctx := c.Request.Context()
	cards, err := a.Media.Search(ctx, query, 36)
	if err != nil {
		a.fail(c, err)
		return
	}
	// 快速查询不消耗外部补搜额度。客户端可先展示已有结果，再发起普通搜索。
	if c.Query("fast") == "1" {
		c.JSON(http.StatusOK, gin.H{"items": a.tvCards(cards), "fast": true})
		return
	}
	if len(cards) < 3 && len([]rune(query)) >= 2 && a.discover.Allow(visitorKey(c)) {
		probeCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
		if err := a.Ingest.Discover(probeCtx, query); err == nil {
			if again, err := a.Media.Search(ctx, query, 36); err == nil {
				cards = again
			}
		}
		cancel()
	}
	c.JSON(http.StatusOK, gin.H{"items": a.tvCards(cards)})
}

// tvDiscoverPage 是电视发现页每次取多少部：7 列海报，30 部是四行多。
const tvDiscoverPage = 30

// tvDiscover 是电视的发现页：和网页端共用筛选条件，按 offset 往下翻。
func (a *App) tvDiscover(c *gin.Context) {
	mediaType := c.Query("type")
	if mediaType != "" && !media.ValidType(mediaType) {
		httpx.Error(c, http.StatusBadRequest, "类型不对")
		return
	}
	offset := httpx.QueryInt(c, "offset", 0)
	if offset < 0 || offset > 3000 {
		offset = 0
	}
	ctx := c.Request.Context()
	genres := Genres
	if mediaType == media.TypeShort {
		genres = a.shortTopicList(ctx)
	}
	filter := discoverFilter(c, mediaType, offset)
	filter.Limit = tvDiscoverPage + 1
	cards, err := a.Media.Discover(ctx, filter)
	if err != nil {
		a.fail(c, err)
		return
	}
	more := len(cards) > tvDiscoverPage
	if more {
		cards = cards[:tvDiscoverPage]
	}
	countries := []discoverOption{}
	if mediaType != media.TypeShort {
		countries = discoverCountryOptions()
	}
	c.JSON(http.StatusOK, gin.H{"items": a.tvCards(cards), "more": more, "genres": genres,
		"countries": countries, "periods": discoverPeriods(filter)})
}

// tvListDetail 是一个公开片单的内容。
func (a *App) tvListDetail(c *gin.Context) {
	list, items, err := a.Collections.VisibleDetail(c.Request.Context(), c.Param("slug"))
	if errors.Is(err, collections.ErrNotFound) {
		httpx.Error(c, http.StatusNotFound, "片单不存在或已经下架")
		return
	}
	if err != nil {
		a.fail(c, err)
		return
	}
	type entry struct {
		tvCard
		Note string `json:"note,omitempty"`
	}
	entries := make([]entry, 0, len(items))
	for _, item := range items {
		if item.Hidden {
			continue
		}
		entries = append(entries, entry{tvCard: a.tvCard(item.Card), Note: item.Note})
	}
	c.JSON(http.StatusOK, gin.H{"list": a.tvList(list), "description": list.Description, "items": entries})
}

// tvLibrary 返回电视「我的」里的想看、观看历史、收藏片单与片单广场。
func (a *App) tvLibrary(c *gin.Context) {
	const maxOffset = 3000
	ctx, user := c.Request.Context(), auth.Current(c)
	kind := c.DefaultQuery("kind", "wish")
	limit := 60
	if kind == "lists" {
		limit = 40
	}
	if c.Query("limit") != "" {
		limit = httpx.QueryInt(c, "limit", 0)
	}
	offset := 0
	if c.Query("offset") != "" {
		offset = httpx.QueryInt(c, "offset", -1)
	}
	if offset < 0 || offset > maxOffset || limit < 1 || limit > 60 {
		httpx.Error(c, http.StatusBadRequest, "分页参数不对")
		return
	}
	// 最后一个可翻页的区间收窄，避免未整页对齐的 offset 被提前截断或产生重叠。
	canAdvance := offset < maxOffset
	if canAdvance {
		limit = min(limit, maxOffset-offset)
	}
	switch kind {
	case "wish":
		items, err := a.Library.List(ctx, user.ID, library.StatusWish, limit+1, offset)
		if err != nil {
			a.fail(c, err)
			return
		}
		more := canAdvance && len(items) > limit
		items = firstN(items, limit)
		cards := make([]media.Card, 0, len(items))
		for _, item := range items {
			cards = append(cards, item.Card)
		}
		c.JSON(http.StatusOK, gin.H{"kind": kind, "items": a.tvCards(cards), "more": more})
	case "history":
		recent, err := a.Positions.Recent(ctx, user.ID, limit+1, offset)
		if err != nil {
			a.fail(c, err)
			return
		}
		more := canAdvance && len(recent) > limit
		recent = firstN(recent, limit)
		resume := make([]tvResume, 0, len(recent))
		for _, r := range recent {
			item := tvResume{tvCard: a.tvCard(r.Card), Season: r.Season, Episode: r.Episode, Position: r.Position, Duration: r.Duration, At: r.At.UnixMilli()}
			item.Still = a.images.URL(r.Card.Backdrop, "thumb", r.Card.Title, "still")
			resume = append(resume, item)
		}
		c.JSON(http.StatusOK, gin.H{"kind": kind, "continue": resume, "more": more})
	case "favlists":
		rows, err := a.Collections.FavoriteCollections(ctx, user.ID, limit+1, offset)
		if err != nil {
			a.fail(c, err)
			return
		}
		a.tvLibraryLists(c, kind, "", rows, limit, canAdvance)
	case "lists":
		order := "new"
		if c.Query("sort") == "hot" {
			order = "hot"
		}
		rows, err := a.Collections.Browse(ctx, order, limit+1, offset)
		if err != nil {
			a.fail(c, err)
			return
		}
		a.tvLibraryLists(c, kind, order, rows, limit, canAdvance)
	default:
		httpx.Error(c, http.StatusBadRequest, "不支持的列表类型")
	}
}

func (a *App) tvLibraryLists(c *gin.Context, kind, order string, rows []collections.Collection, limit int, canAdvance bool) {
	lists := make([]tvList, 0, min(len(rows), limit))
	for _, list := range firstN(rows, limit) {
		lists = append(lists, a.tvList(list))
	}
	data := gin.H{"kind": kind, "lists": lists, "more": canAdvance && len(rows) > limit}
	if order != "" {
		data["sort"] = order
	}
	c.JSON(http.StatusOK, data)
}
