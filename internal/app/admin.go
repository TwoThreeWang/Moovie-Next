package app

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"

	"moovie/internal/auth"
	"moovie/internal/feedback"
	"moovie/internal/httpx"
	"moovie/internal/ingest"
	"moovie/internal/jobs"
	"moovie/internal/media"
	"moovie/internal/providers"
	"moovie/internal/social"
)

const adminPageSize = 30

func (a *App) adminRoutes(r gin.IRouter) {
	r.GET("", a.adminDashboard)
	r.POST("/tasks", a.adminTask)
	r.GET("/users", a.adminUsers)
	r.GET("/users/:id/invitations", a.adminInvites)
	r.POST("/users/:id/invitations", a.adminInvites)
	r.GET("/email", a.adminEmail)
	r.POST("/email", a.adminEmailSave)
	r.POST("/users/:id/role", a.adminUserRole)
	r.POST("/users/:id/delete", a.adminUserDelete)
	r.POST("/users/:id/reset-link", a.adminUserResetLink)
	r.POST("/users/:id/restrict", a.adminUserRestrict)
	r.GET("/content", a.adminContent)
	r.POST("/content/delete", a.adminContentDelete)
	r.GET("/fingerprints", a.adminFingerprints)
	r.GET("/media", a.adminMedia)
	r.POST("/media/add", a.adminMediaAdd)
	r.POST("/media/:id/refresh", a.adminMediaRefresh)
	r.POST("/media/:id/hidden", a.adminMediaHidden)
	r.GET("/jobs", a.adminJobs)
	r.POST("/jobs/retry", a.adminJobsRetry)
	r.GET("/trends", a.adminTrends)
	r.POST("/trends/delete", a.adminTrendDelete)
	r.GET("/filters", a.adminFilters)
	r.POST("/filters", a.adminFilterAdd)
	r.POST("/filters/:id/delete", a.adminFilterDelete)
	r.GET("/feedback", a.adminFeedback)
	r.POST("/feedback/:id", a.adminFeedbackRespond)
	r.GET("/notifications", a.adminNotifications)
	r.POST("/notifications", a.adminNotificationSend)
	r.GET("/collections", a.adminCollections)
	r.GET("/collections/:id", a.adminCollectionReview)
	r.POST("/collections/:id", a.adminCollectionDecision)
	r.GET("/ads", a.adminAds)
	r.POST("/community", a.adminCommunitySave)
	r.POST("/ads", a.adminAdCreate)
	r.POST("/ads/images", a.adminAdImageUpload)
	r.POST("/ads/images/:key/delete", a.adminAdImageDelete)
	r.POST("/ads/:id", a.adminAdUpdate)
	r.POST("/ads/:id/delete", a.adminAdDelete)
}

// adminBack 回到来源页面，并带上一条提示。
func adminBack(c *gin.Context, fallback, notice string) { adminBackTo(c, fallback, notice, "") }

// adminBackTo 和 adminBack 一样，再带上页内锚点（比如 f-12，回到列表后展开刚处理的那一条）。
func adminBackTo(c *gin.Context, fallback, notice, anchor string) {
	target := fallback
	if referer, err := url.Parse(c.GetHeader("Referer")); err == nil && strings.HasPrefix(referer.Path, "/admin") {
		query := referer.Query()
		query.Del("notice")
		referer.RawQuery = query.Encode()
		target = referer.RequestURI()
	}
	separator := "?"
	if strings.Contains(target, "?") {
		separator = "&"
	}
	if anchor != "" {
		anchor = "#" + anchor
	}
	c.Redirect(http.StatusSeeOther, target+separator+"notice="+url.QueryEscape(notice)+anchor)
}

func (a *App) adminPage(c *gin.Context, template, title, section string, data gin.H) {
	data["Title"], data["Nav"], data["Section"], data["Notice"] = title+" · 管理后台", "admin", section, c.Query("notice")
	data["CSS"] = []string{"admin"}
	a.render.Page(c, http.StatusOK, template, data)
}

func (a *App) adminDashboard(c *gin.Context) {
	ctx := c.Request.Context()
	_, userCount, err := a.Users.List(ctx, "", 1, 0)
	if err != nil {
		a.fail(c, err)
		return
	}
	total, complete, hidden, embedded, err := a.Media.Counts(ctx)
	if err != nil {
		a.fail(c, err)
		return
	}
	jobCounts, err := a.Queue.Counts(ctx)
	if err != nil {
		a.fail(c, err)
		return
	}
	openFeedback, err := a.Feedback.OpenCount(ctx)
	if err != nil {
		a.fail(c, err)
		return
	}
	pendingCollections, err := a.Collections.PendingCount(ctx)
	if err != nil {
		a.fail(c, err)
		return
	}
	fingerprints, confirmed, rejected, err := a.AdSkip.Counts(ctx)
	if err != nil {
		a.fail(c, err)
		return
	}
	mirrored, mirroredBytes := 0, int64(0)
	if a.images.Mirror != nil {
		mirrored, mirroredBytes, _ = a.images.Mirror.Counts(ctx)
	}
	trends, err := a.trends30(ctx)
	if err != nil {
		a.fail(c, err)
		return
	}
	shorts, shortsComplete, shortsWaiting, err := a.Media.ShortCounts(ctx)
	if err != nil {
		a.fail(c, err)
		return
	}
	extStats, err := a.Ext.Stats(ctx)
	if err != nil {
		a.fail(c, err)
		return
	}
	tvStats, err := a.TV.Stats(ctx)
	if err != nil {
		a.fail(c, err)
		return
	}
	collector, err := a.collectorRows(ctx)
	if err != nil {
		a.fail(c, err)
		return
	}
	doubanLane, backlog := a.laneStatus(ctx, doubanKinds, ingest.KindRefresh, "等待采集的作品 %d 部")
	hongguoLane, shortBacklog := a.laneStatus(ctx, ingest.ShortKinds, ingest.KindShortRefresh, "等待抓取的短剧 %d 部")
	a.adminPage(c, "admin.html", "概览", "dashboard", gin.H{
		"ExtStats": extStats, "TVStats": tvStats, "Collector": collector,
		"Shorts": shorts, "ShortsComplete": shortsComplete, "ShortsWaiting": shortsWaiting, "ShortSync": a.Ingest.ShortSync,
		"HongguoLane": hongguoLane, "ShortBacklog": shortBacklog,
		"Trends":   trends,
		"Telegram": a.images.Mirror != nil, "Mirrored": mirrored, "MirroredMB": float64(mirroredBytes) / 1e6,
		"Mail": a.Mail.Enabled(), "DoubanProxy": a.Config.DoubanProxy != "",
		"DoubanLane": doubanLane, "Backlog": backlog,
		"Users": userCount, "MediaTotal": total, "MediaComplete": complete, "MediaHidden": hidden, "MediaEmbedded": embedded,
		"Jobs": jobCounts, "OpenFeedback": openFeedback, "PendingCollections": pendingCollections, "PendingTotal": openFeedback + pendingCollections,
		"Fingerprints": fingerprints, "FingerprintsConfirmed": confirmed, "FingerprintsRejected": rejected,
		"TMDB": a.Ingest.TMDB.Enabled(), "AI": a.Ingest.AI.Enabled(), "Embedder": a.Ingest.Embedder.Enabled(),
	})
}

func (a *App) adminTask(c *gin.Context) {
	kinds := map[string]string{"charts": ingest.KindCharts, "sweep": ingest.KindSweep}
	if a.Ingest.ShortSync {
		// 这两个任务只有开了 HONGGUO_SYNC 才注册，没开时不接受，免得排进去没人处理。
		kinds["short-lists"], kinds["short-sitemaps"] = ingest.KindShortLists, ingest.KindShortSitemaps
	}
	kind, ok := kinds[c.PostForm("task")]
	if !ok {
		httpx.Error(c, http.StatusBadRequest, "未知的任务")
		return
	}
	auth.Audit(c).Event = "admin.task." + kind
	queued, err := a.Queue.Enqueue(c.Request.Context(), kind, "", jobs.Options{Priority: 10})
	if err != nil {
		a.fail(c, err)
		return
	}
	if !queued {
		auth.Audit(c).Reason = "already_queued"
		adminBack(c, "/admin", "这个任务已经在排队或运行中")
		return
	}
	adminBack(c, "/admin", "任务已加入队列")
}

func pager(c *gin.Context, total int) gin.H {
	page, _ := httpx.Page(c, adminPageSize)
	query := c.Request.URL.Query()
	query.Del("notice")
	link := func(target int) string {
		query.Set("page", strconv.Itoa(target))
		return c.Request.URL.Path + "?" + query.Encode()
	}
	pages := (total + adminPageSize - 1) / adminPageSize
	result := gin.H{"Page": page, "Pages": max(1, pages), "Total": total}
	if page > 1 {
		result["Prev"] = link(page - 1)
	}
	if page < pages {
		result["Next"] = link(page + 1)
	}
	return result
}

// ---------- 用户 ----------

func (a *App) adminUsers(c *gin.Context) { a.renderAdminUsers(c, gin.H{}) }

func (a *App) renderAdminUsers(c *gin.Context, data gin.H) {
	_, offset := httpx.Page(c, adminPageSize)
	users, total, err := a.Users.List(c.Request.Context(), c.Query("q"), adminPageSize, offset)
	if err != nil {
		a.fail(c, err)
		return
	}
	data["Users"], data["Query"], data["Pager"] = users, c.Query("q"), pager(c, total)
	a.adminPage(c, "admin_users.html", "用户", "users", data)
}

// adminUserResetLink 生成重置密码的链接，直接显示在页面上（不放进地址栏，免得留在历史记录里）。
// 用户收不到邮件时，管理员可以通过别的渠道把链接给他。
func (a *App) adminUserResetLink(c *gin.Context) {
	id, ok := httpx.ParamID(c, "id")
	if !ok {
		return
	}
	user, err := a.Users.ByID(c.Request.Context(), id)
	if err != nil {
		httpx.Error(c, http.StatusNotFound, "用户不存在")
		return
	}
	link := a.accounts.ResetLink(user)
	auth.Audit(c).Event = "admin.password.reset_link"
	auth.Audit(c).FlowRef = auth.AuditRef(link)
	data := gin.H{"ResetLink": link, "ResetFor": user.Username}
	if httpx.IsHTMX(c) {
		a.render.Partial(c, "reset_link", data)
		return
	}
	a.renderAdminUsers(c, data)
}

func (a *App) adminUserRole(c *gin.Context) {
	id, ok := httpx.ParamID(c, "id")
	if !ok {
		return
	}
	role := c.PostForm("role")
	if role != "user" && role != "admin" {
		httpx.Error(c, http.StatusBadRequest, "角色不正确")
		return
	}
	if id == auth.Current(c).ID {
		auth.Audit(c).Reason = "self_change"
		adminBack(c, "/admin/users", "不能修改自己的角色")
		return
	}
	auth.Audit(c).Event = "admin.role." + role
	if err := a.Users.Update(c.Request.Context(), id, "role", role); err != nil {
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/users", "角色已更新")
}

func (a *App) adminUserDelete(c *gin.Context) {
	id, ok := httpx.ParamID(c, "id")
	if !ok {
		return
	}
	if id == auth.Current(c).ID {
		auth.Audit(c).Reason = "self_change"
		adminBack(c, "/admin/users", "不能删除自己")
		return
	}
	if err := a.deleteAccount(c.Request.Context(), id); err != nil {
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/users", "用户已删除（名下的片单转给了其他管理员）")
}

// ---------- 作品 ----------

func (a *App) adminMedia(c *gin.Context) {
	_, offset := httpx.Page(c, adminPageSize)
	kind := c.Query("kind")
	query := c.Query("q")
	// 搜索框里可以直接粘贴豆瓣或红果的链接：取出里面的 ID 来查。
	if _, id := externalRef(query); id != "" {
		query = id
	}
	list, total, err := a.Media.AdminList(c.Request.Context(), query, kind, adminPageSize, offset)
	if err != nil {
		a.fail(c, err)
		return
	}
	a.adminPage(c, "admin_media.html", "作品", "media", gin.H{"List": list, "Query": c.Query("q"), "Kind": kind, "Pager": pager(c, total)})
}

var (
	doubanRef  = regexp.MustCompile(`douban\.com/(?:movie/)?subject/([0-9]{7,9})`)
	hongguoRef = regexp.MustCompile(`series_id=([1-9][0-9]{18})`)
)

// externalRef 认出管理员输入的是哪个来源的作品：豆瓣的 ID 或链接、红果的 series_id 或链接。认不出时 id 为空。
func externalRef(input string) (provider, id string) {
	input = strings.TrimSpace(input)
	switch {
	case media.ValidDoubanID(input):
		return media.ProviderDouban, input
	case media.ValidHongguoID(input):
		return media.ProviderHongguo, input
	}
	if match := doubanRef.FindStringSubmatch(input); match != nil {
		return media.ProviderDouban, match[1]
	}
	if match := hongguoRef.FindStringSubmatch(input); match != nil {
		return media.ProviderHongguo, match[1]
	}
	return "", ""
}

// adminMediaAdd 把一部作品收进作品库：豆瓣的 ID 或链接，或者红果短剧的链接（用户反馈"搜不到某部短剧"时用）。
func (a *App) adminMediaAdd(c *gin.Context) {
	ctx := c.Request.Context()
	var id int64
	var err error
	switch provider, ref := externalRef(c.PostForm("ref")); provider {
	case media.ProviderDouban:
		id, err = a.Ingest.EnsureDouban(ctx, providers.DoubanItem{ID: ref}, "", ingest.PriorityManual)
	case media.ProviderHongguo:
		id, _, err = a.Media.EnsureHongguo(ctx, ref)
	default:
		auth.Audit(c).Reason = "invalid_media"
		adminBack(c, "/admin/media", "认不出来：请填豆瓣 ID（7–9 位数字）、豆瓣链接，或者红果短剧的详情页链接")
		return
	}
	if err != nil {
		a.fail(c, err)
		return
	}
	if err := a.Ingest.RefreshNow(ctx, id); err != nil {
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/media", "已加入作品库，资料会在后台补全")
}

func (a *App) adminMediaRefresh(c *gin.Context) {
	id, ok := httpx.ParamID(c, "id")
	if !ok {
		return
	}
	if err := a.Ingest.RefreshNow(c.Request.Context(), id); err != nil {
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/media", "已加入同步队列")
}

func (a *App) adminMediaHidden(c *gin.Context) {
	id, ok := httpx.ParamID(c, "id")
	if !ok {
		return
	}
	hidden := c.PostForm("hidden") == "1"
	defer a.forgetCharts()
	if err := a.Media.SetHidden(c.Request.Context(), id, hidden); err != nil {
		a.fail(c, err)
		return
	}
	if hidden {
		adminBack(c, "/admin/media", "作品已隐藏")
		return
	}
	adminBack(c, "/admin/media", "作品已恢复展示")
}

// ---------- 任务 ----------

func (a *App) adminJobs(c *gin.Context) {
	_, offset := httpx.Page(c, adminPageSize)
	status := c.Query("status")
	list, err := a.Queue.List(c.Request.Context(), status, adminPageSize, offset)
	if err != nil {
		a.fail(c, err)
		return
	}
	counts, err := a.Queue.Counts(c.Request.Context())
	if err != nil {
		a.fail(c, err)
		return
	}
	total := counts[status]
	if status == "" {
		for _, count := range counts {
			total += count
		}
	}
	a.adminPage(c, "admin_jobs.html", "任务", "jobs", gin.H{"Jobs": list, "Status": status, "Counts": counts, "Pager": pager(c, total)})
}

func (a *App) adminJobsRetry(c *gin.Context) {
	id, _ := strconv.ParseInt(c.PostForm("id"), 10, 64)
	auth.Audit(c).ObjectID = id
	count, err := a.Queue.Retry(c.Request.Context(), id)
	if err != nil {
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/jobs", "已重新排队 "+strconv.FormatInt(count, 10)+" 个任务")
}

// ---------- 热搜 ----------

// adminTrends 列出今天或本周的热搜榜，和公开的榜单一样，不合适的词可以在这里删掉。
func (a *App) adminTrends(c *gin.Context) {
	days := 1
	if c.Query("range") == "week" {
		days = 7
	}
	keywords, err := a.Trends.Top(c.Request.Context(), days, 2, 50)
	if err != nil {
		a.fail(c, err)
		return
	}
	a.adminPage(c, "admin_trends.html", "热搜", "trends", gin.H{"Keywords": keywords, "Week": days > 1})
}

// adminTrendDelete 删除一个热搜词的全部搜索次数，让它立刻下榜。以后再有人搜会重新计数。
func (a *App) adminTrendDelete(c *gin.Context) {
	keyword, normalized := strings.TrimSpace(c.PostForm("keyword")), c.PostForm("normalized")
	if normalized == "" {
		normalized = media.Normalize(keyword)
	}
	if normalized == "" {
		auth.Audit(c).Reason = "empty_keyword"
		adminBack(c, "/admin/trends", "没有要删除的词")
		return
	}
	count, err := a.Trends.Delete(c.Request.Context(), normalized)
	if err != nil {
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/trends", "已删除「"+keyword+"」，清掉了 "+strconv.Itoa(count)+" 次搜索")
}

// ---------- 屏蔽词 ----------

// BlockedKeyword 是一条屏蔽词。
type BlockedKeyword struct {
	ID        int64
	Kind      string
	Keyword   string
	CreatedAt time.Time
}

func (a *App) blockedKeywords(ctx context.Context) ([]BlockedKeyword, error) {
	rows, err := a.Pool.Query(ctx, `SELECT id, kind, keyword, created_at FROM blocked_keywords ORDER BY kind, id DESC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	list := []BlockedKeyword{}
	for rows.Next() {
		var keyword BlockedKeyword
		if err := rows.Scan(&keyword.ID, &keyword.Kind, &keyword.Keyword, &keyword.CreatedAt); err != nil {
			return nil, err
		}
		list = append(list, keyword)
	}
	return list, rows.Err()
}

func (a *App) adminFilters(c *gin.Context) {
	list, err := a.blockedKeywords(c.Request.Context())
	if err != nil {
		a.fail(c, err)
		return
	}
	a.adminPage(c, "admin_filters.html", "屏蔽词", "filters", gin.H{"Keywords": list})
}

// adminFilterAdd 添加屏蔽词，并立刻隐藏片名命中的作品。
func (a *App) adminFilterAdd(c *gin.Context) {
	kind, keyword := c.PostForm("kind"), strings.TrimSpace(c.PostForm("keyword"))
	if (kind != "copyright" && kind != "nsfw") || len([]rune(keyword)) < 2 || len([]rune(keyword)) > 60 {
		auth.Audit(c).Reason = "invalid_keyword"
		adminBack(c, "/admin/filters", "屏蔽词需要 2–60 个字")
		return
	}
	ctx := c.Request.Context()
	if _, err := a.Pool.Exec(ctx, `INSERT INTO blocked_keywords (kind, keyword) VALUES ($1, $2) ON CONFLICT DO NOTHING`, kind, keyword); err != nil {
		a.fail(c, err)
		return
	}
	if err := a.Media.ApplyBlockedKeywords(ctx, 0); err != nil {
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/filters", "已添加，片名命中的作品已隐藏")
}

// adminFilterDelete 删除屏蔽词。已经隐藏的作品不会自动恢复，需要在作品管理里手动恢复。
func (a *App) adminFilterDelete(c *gin.Context) {
	id, ok := httpx.ParamID(c, "id")
	if !ok {
		return
	}
	if _, err := a.Pool.Exec(c.Request.Context(), `DELETE FROM blocked_keywords WHERE id = $1`, id); err != nil {
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/filters", "已删除。之前被它隐藏的作品需要在作品管理里手动恢复")
}

// ---------- 反馈 ----------

func (a *App) adminFeedback(c *gin.Context) {
	page, offset := httpx.Page(c, adminPageSize)
	state := c.DefaultQuery("state", feedback.StateStaff)
	filter := state
	if filter == "all" {
		filter = ""
	}
	ctx := c.Request.Context()
	list, err := a.Feedback.List(ctx, 0, filter, adminPageSize, offset)
	if err == nil {
		err = a.Feedback.WithMessages(ctx, list)
	}
	if err != nil {
		a.fail(c, err)
		return
	}
	data := gin.H{"List": list, "State": state, "AutoCloseDays": feedback.AutoCloseDays}
	if len(list) == adminPageSize {
		data["Next"] = "/admin/feedback?state=" + url.QueryEscape(state) + "&page=" + strconv.Itoa(page+1)
	}
	a.adminPage(c, "admin_feedback.html", "反馈", "feedback", data)
}

func (a *App) adminNotifications(c *gin.Context) {
	_, total, err := a.Users.List(c.Request.Context(), "", 1, 0)
	if err != nil {
		a.fail(c, err)
		return
	}
	a.adminPage(c, "admin_notifications.html", "系统通知", "notifications", gin.H{"Total": total})
}

func (a *App) adminNotificationSend(c *gin.Context) {
	title := strings.TrimSpace(c.PostForm("title"))
	body := strings.TrimSpace(c.PostForm("body"))
	if title == "" || len([]rune(title)) > 100 || body == "" || len([]rune(body)) > 5000 {
		httpx.Error(c, http.StatusBadRequest, "请填写标题（最多 100 字）和正文（最多 5000 字）")
		return
	}
	count, err := a.Social.Broadcast(c.Request.Context(), auth.Current(c).ID, title, body)
	if err != nil {
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/notifications", fmt.Sprintf("已向 %d 位用户发送系统通知", count))
}

// adminFeedbackRespond 回复一条反馈；action 为 close 时同时关闭并标上结果（这时回复可以不写）。每次都通知提交人。
func (a *App) adminFeedbackRespond(c *gin.Context) {
	id, ok := httpx.ParamID(c, "id")
	if !ok {
		return
	}
	ctx, admin := c.Request.Context(), auth.Current(c)
	reply, closing := strings.TrimSpace(c.PostForm("reply")), c.PostForm("action") == "close"
	event := auth.Audit(c)
	switch {
	case closing && reply != "":
		event.Event = "admin.feedback.reply_close"
	case closing:
		event.Event = "admin.feedback.close"
	default:
		event.Event = "admin.feedback.reply"
	}
	if reply == "" && !closing {
		httpx.Error(c, http.StatusBadRequest, "请填写回复")
		return
	}
	var userID int64
	var err error
	if reply != "" {
		userID, err = a.Feedback.Reply(ctx, id, 0, admin.ID, true, reply)
	}
	body := reply
	if err == nil && closing {
		outcome := c.PostForm("outcome")
		userID, err = a.Feedback.Close(ctx, id, 0, outcome)
		if body == "" {
			body = "已关闭这条反馈"
			if f, getErr := a.Feedback.Get(ctx, id, 0); getErr == nil && f.OutcomeLabel() != "" {
				body += "，结果：" + f.OutcomeLabel()
			}
		}
	}
	event.TargetUserID = userID
	if err == nil {
		err = a.Social.Notify(ctx, social.Notice{UserID: userID, ActorID: admin.ID, Kind: "feedback", FeedbackID: id, Body: body})
	}
	switch {
	case errors.Is(err, feedback.ErrInvalid):
		httpx.Error(c, http.StatusBadRequest, "回复最多 5000 字，结果只能从列表里选")
	case errors.Is(err, feedback.ErrNotFound):
		httpx.Error(c, http.StatusNotFound, "反馈不存在")
	case err != nil:
		a.fail(c, err)
	case closing:
		adminBackTo(c, "/admin/feedback", "已关闭", "f-"+strconv.FormatInt(id, 10))
	default:
		adminBackTo(c, "/admin/feedback", "已回复", "f-"+strconv.FormatInt(id, 10))
	}
}

// laneView 是后台概览上一条执行通道的状态。
type laneView struct {
	Text    string
	Stalled bool // 有任务在排队，最近 1 小时却一个也没做完
}

// laneStatus 说明一条执行通道实际做得怎么样，以及 backlogKind 还有多少在排队、照最近的速度大概多久能做完。
//
// 全部从任务表里统计：任务可能由单独的 worker 进程执行，网站进程内存里的请求节奏只反映它自己发出的请求，
// 拿来判断会出现"豆瓣一直在拒绝，后台却写着正常"。
func (a *App) laneStatus(ctx context.Context, kinds []string, backlogKind, backlogFormat string) (laneView, string) {
	activity, err := a.Queue.Activity(ctx, kinds...)
	if err != nil {
		return laneView{Text: "查询失败：" + err.Error()}, ""
	}
	waiting, _, err := a.Queue.Backlog(ctx, kinds...)
	if err != nil {
		return laneView{Text: "查询失败：" + err.Error()}, ""
	}
	var lane laneView
	switch {
	case activity.Done > 0:
		lane.Text = fmt.Sprintf("最近 1 小时做完 %d 个任务", activity.Done)
	case waiting == 0:
		lane.Text = "空闲"
	default:
		lane.Stalled = true
		lane.Text = fmt.Sprintf("%d 个任务在排队，最近 1 小时一个也没做完", waiting)
		if activity.LastDone != nil {
			lane.Text += "，上一次做完是" + roughDuration(time.Since(*activity.LastDone)) + "前"
		} else {
			lane.Text += "，3 天内没有做完过"
		}
		if activity.LastError != "" {
			lane.Text += "。最近的错误：" + activity.LastError
		}
	}

	count, oldest, err := a.Queue.Backlog(ctx, backlogKind)
	if err != nil || count == 0 || oldest == nil {
		return lane, ""
	}
	backlog := fmt.Sprintf(backlogFormat, count) + "，最早的已经等了" + roughDuration(time.Since(*oldest))
	if activity.Done > 0 {
		backlog += "；照最近 1 小时的速度大约还要" + roughDuration(time.Duration(count)*time.Hour/time.Duration(activity.Done))
	}
	return lane, backlog
}

func roughDuration(d time.Duration) string {
	switch {
	case d < time.Minute:
		return "不到 1 分钟"
	case d < time.Hour:
		return fmt.Sprintf(" %d 分钟", int(d.Minutes()))
	case d < 48*time.Hour:
		return fmt.Sprintf(" %d 小时", int(d.Hours()))
	}
	return fmt.Sprintf(" %d 天", int(d.Hours()/24))
}
