// Package report 生成月度观影报告。
//
// 报告不定时生成、也不保存：每次打开都按当时的数据现算，当月和过去的月份都一样。
package report

import (
	"context"
	"errors"
	"fmt"
	"regexp"
	"sort"
	"time"

	"github.com/jackc/pgx/v5"

	"moovie/internal/db"
	"moovie/internal/media"
)

// Report 是一个月的观影报告。
type Report struct {
	YearMonth     string          `json:"year_month"`
	WatchedCount  int             `json:"watched_count"`
	TotalMinutes  int             `json:"total_minutes"`
	AverageRating float64         `json:"average_rating"`
	RatedCount    int             `json:"rated_count"` // 打了分的有几部，平均分要有几部才算数
	Genres        []GenreStat     `json:"genres"`
	Top           *TopItem        `json:"top,omitempty"`
	ActiveDays    int             `json:"active_days"`
	LongestStreak int             `json:"longest_streak"`
	Percentile    int             `json:"percentile"` // 看得比百分之多少的用户多
	PersonaTitle  string          `json:"persona_title"`
	PersonaLine   string          `json:"persona_line"`
	Posters       []media.Picture `json:"posters"`
}

// GenreStat 是某个类型看了几部。
type GenreStat struct {
	Name  string `json:"name"`
	Count int    `json:"count"`
}

// TopItem 是当月评分最高的一部。
type TopItem struct {
	MediaID int64  `json:"media_id"`
	Title   string `json:"title"`
	Poster  string `json:"poster"`
	Rating  int    `json:"rating"`
}

// Hours 返回总时长（小时，向下取整）。
func (r Report) Hours() int { return r.TotalMinutes / 60 }

// Label 返回"2026 年 10 月"这样的标题。
func (r Report) Label() string {
	month, err := time.Parse("2006-01", r.YearMonth)
	if err != nil {
		return r.YearMonth
	}
	return month.Format("2006 年 1 月")
}

var monthPattern = regexp.MustCompile(`^[0-9]{4}-(0[1-9]|1[0-2])$`)

// ErrInvalidMonth 表示月份格式不对或者是未来的月份。
var ErrInvalidMonth = errors.New("月份不正确")

// Service 生成和读取报告。
type Service struct {
	pool *db.Pool
	now  func() time.Time
}

// NewService 创建 Service。
func NewService(pool *db.Pool) *Service { return &Service{pool: pool, now: time.Now} }

func (s *Service) bounds(yearMonth string) (start, end time.Time, err error) {
	if !monthPattern.MatchString(yearMonth) {
		return start, end, ErrInvalidMonth
	}
	start, _ = time.ParseInLocation("2006-01", yearMonth, time.Local)
	end = start.AddDate(0, 1, 0)
	if start.After(s.now()) {
		return start, end, ErrInvalidMonth
	}
	return start, end, nil
}

// Get 计算某个月的报告。每次都现算：几条带索引的查询，比存一份再处理"数据改了要重算"简单。
func (s *Service) Get(ctx context.Context, userID int64, yearMonth string) (Report, error) {
	start, end, err := s.bounds(yearMonth)
	if err != nil {
		return Report{}, err
	}
	report := Report{YearMonth: yearMonth, Genres: []GenreStat{}, Posters: []media.Picture{}}

	if err := s.pool.QueryRow(ctx, `SELECT count(*),
COALESCE(sum(m.duration_minutes * CASE WHEN m.media_type = 'movie' THEN 1 ELSE GREATEST(m.episode_count, 1) END), 0),
COALESCE(avg(um.rating) FILTER (WHERE um.rating > 0), 0), count(*) FILTER (WHERE um.rating > 0)
FROM user_movies um JOIN media m ON m.id = um.media_id
WHERE um.user_id = $1 AND um.status = 'watched' AND um.updated_at >= $2 AND um.updated_at < $3`, userID, start, end).
		Scan(&report.WatchedCount, &report.TotalMinutes, &report.AverageRating, &report.RatedCount); err != nil {
		return report, err
	}

	rows, err := s.pool.Query(ctx, `SELECT genre, count(*) FROM user_movies um JOIN media m ON m.id = um.media_id, unnest(m.genres) AS genre
WHERE um.user_id = $1 AND um.status = 'watched' AND um.updated_at >= $2 AND um.updated_at < $3
GROUP BY genre ORDER BY count(*) DESC, genre LIMIT 6`, userID, start, end)
	if err != nil {
		return report, err
	}
	for rows.Next() {
		var stat GenreStat
		if err := rows.Scan(&stat.Name, &stat.Count); err != nil {
			rows.Close()
			return report, err
		}
		report.Genres = append(report.Genres, stat)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return report, err
	}

	var top TopItem
	err = s.pool.QueryRow(ctx, `SELECT m.id, m.title, m.poster, um.rating FROM user_movies um JOIN media m ON m.id = um.media_id
WHERE um.user_id = $1 AND um.status = 'watched' AND um.rating > 0 AND um.updated_at >= $2 AND um.updated_at < $3
ORDER BY um.rating DESC, um.updated_at DESC LIMIT 1`, userID, start, end).Scan(&top.MediaID, &top.Title, &top.Poster, &top.Rating)
	if err == nil {
		report.Top = &top
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return report, err
	}

	rows, err = s.pool.Query(ctx, `SELECT m.poster, m.title FROM user_movies um JOIN media m ON m.id = um.media_id
WHERE um.user_id = $1 AND um.status = 'watched' AND m.poster <> '' AND um.updated_at >= $2 AND um.updated_at < $3
ORDER BY um.rating DESC, um.updated_at DESC LIMIT 12`, userID, start, end)
	if err != nil {
		return report, err
	}
	for rows.Next() {
		var poster media.Picture
		if err := rows.Scan(&poster.URL, &poster.Title); err != nil {
			rows.Close()
			return report, err
		}
		report.Posters = append(report.Posters, poster)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return report, err
	}

	days, err := s.days(ctx, userID, start, end)
	if err != nil {
		return report, err
	}
	report.ActiveDays, report.LongestStreak = len(days), longestStreak(days)

	// 排名：这个月看过的数量超过了百分之多少的活跃用户。
	if report.WatchedCount > 0 {
		var fewer, total int
		if err := s.pool.QueryRow(ctx, `WITH counts AS (
  SELECT user_id, count(*) AS n FROM user_movies
  WHERE status = 'watched' AND updated_at >= $1 AND updated_at < $2 GROUP BY user_id
) SELECT count(*) FILTER (WHERE n < $3), count(*) FROM counts`, start, end, report.WatchedCount).Scan(&fewer, &total); err != nil {
			return report, err
		}
		if total > 1 {
			report.Percentile = fewer * 100 / (total - 1)
		}
	}
	report.PersonaTitle, report.PersonaLine = persona(report)

	return report, nil
}

func (s *Service) days(ctx context.Context, userID int64, start, end time.Time) ([]time.Time, error) {
	rows, err := s.pool.Query(ctx, `SELECT day FROM watch_days WHERE user_id = $1 AND day >= $2::date AND day < $3::date ORDER BY day`,
		userID, start.Format("2006-01-02"), end.Format("2006-01-02"))
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	days := []time.Time{}
	for rows.Next() {
		var day time.Time
		if err := rows.Scan(&day); err != nil {
			return nil, err
		}
		days = append(days, day)
	}
	return days, rows.Err()
}

// longestStreak 返回最长连续天数。days 必须已按日期升序排列。
func longestStreak(days []time.Time) int {
	longest, current := 0, 0
	for index, day := range days {
		if index > 0 && day.Sub(days[index-1]) == 24*time.Hour {
			current++
		} else {
			current = 1
		}
		longest = max(longest, current)
	}
	return longest
}

// ---------- 本月身份 ----------
//
// 从这个月的数据里各找一个特点（最常看的类型、看了多少、连着看了几天、打分松紧、本月最爱……），
// 按明显程度排好，再按月份在最明显的前三个里轮换，每个身份也有几种说法轮着用：
// 看片习惯每个月都差不多的人，也不会连着两个月拿到一模一样的身份。
// 只看这个月的数据和月份，所以同一个月每次打开都一样（月中数据有变化时会跟着变）。

// personaPick 是一个候选身份。
type personaPick struct {
	title string
	lines []string // 同一个身份的几种说法
	score int      // 这个特点有多明显，越大越靠前
}

// genrePersonas 是按类型给的身份。"剧情"几乎每部都有，说明不了口味，只在没有别的类型时才用。
var genrePersonas = map[string]personaPick{
	"悬疑":  {title: "线索收集者", lines: []string{"别人看剧情，你在找破绽。", "凶手还没露面，你已经怀疑了三个人。"}},
	"犯罪":  {title: "线索收集者", lines: []string{"别人看剧情，你在找破绽。", "凶手还没露面，你已经怀疑了三个人。"}},
	"惊悚":  {title: "深夜冒险家", lines: []string{"越紧张越停不下来，这个月你的心跳不太平。", "背景音乐一变，你就知道要出事了。"}},
	"爱情":  {title: "浪漫主义者", lines: []string{"你相信每一次对视都有后续。", "这个月替主角心动了不少回，也着急了不少回。"}},
	"喜剧":  {title: "快乐供应商", lines: []string{"这个月，你把笑声存了不少。", "日子够累了，你选择先笑为敬。"}},
	"科幻":  {title: "星际旅人", lines: []string{"你的片单比现实走得更远。", "飞船、时间线、平行宇宙，你都去过一遍了。"}},
	"动画":  {title: "次元旅行者", lines: []string{"二维的世界里，你找到了三维的感动。", "谁说动画只是给小孩看的。"}},
	"动作":  {title: "肾上腺素玩家", lines: []string{"没有什么是一场追车戏解决不了的。", "拳拳到肉，你看得比主角还带劲。"}},
	"恐怖":  {title: "夜行勇者", lines: []string{"灯都不开，胆子不小。", "别人捂眼睛的地方，你看得最认真。"}},
	"纪录片": {title: "现实观察员", lines: []string{"比起虚构，你更想知道真的发生了什么。", "这个月你在屏幕里见识了不少真实世界。"}},
	"奇幻":  {title: "造梦者", lines: []string{"你偏爱那些不讲道理的世界。", "魔法、神兽和远方，这个月都在你的片单里。"}},
	"家庭":  {title: "温度收藏家", lines: []string{"你总能在平常日子里看出味道。", "一家人吵吵闹闹的样子，你看得最入迷。"}},
	"历史":  {title: "时光考古员", lines: []string{"你在别人的年代里走了一圈又一圈。", "朝代换了好几个，你都看得津津有味。"}},
	"古装":  {title: "时光考古员", lines: []string{"你在别人的年代里走了一圈又一圈。", "朝代换了好几个，你都看得津津有味。"}},
	"战争":  {title: "硝烟见证者", lines: []string{"你看过的战场，比课本里写的更重。", "炮火下面的每一个人，你都看得很认真。"}},
	"传记":  {title: "人生旁听者", lines: []string{"别人的一生，你认真听完了好几回。", "每一段真实的人生，都在你这儿留了个座。"}},
	"音乐":  {title: "节拍收集者", lines: []string{"片尾曲没放完，你不会关。", "这个月的片单，自带背景音乐。"}},
	"歌舞":  {title: "节拍收集者", lines: []string{"片尾曲没放完，你不会关。", "这个月的片单，自带背景音乐。"}},
	"冒险":  {title: "远行者", lines: []string{"地图上没去过的地方，你先在屏幕里去了。", "背上包就出发，这个月你走得很远。"}},
	"武侠":  {title: "江湖过客", lines: []string{"刀光剑影里，你自有一套江湖。", "侠客来来去去，你都记得他们的名字。"}},
	"运动":  {title: "场边观众", lines: []string{"比分之外，你更爱看人怎么拼。", "汗水和逆转，这个月你看了个够。"}},
	"真人秀": {title: "综艺气氛组", lines: []string{"节目里的人在笑，屏幕前的你笑得更大声。", "下饭节目一档接一档，这个月很热闹。"}},
	"脱口秀": {title: "综艺气氛组", lines: []string{"节目里的人在笑，屏幕前的你笑得更大声。", "下饭节目一档接一档，这个月很热闹。"}},
	"灾难":  {title: "末日幸存者", lines: []string{"世界毁灭了好几次，你都平安看完了。", "地震、海啸、外星人，这个月你都见过了。"}},
	"儿童":  {title: "童心保管员", lines: []string{"你还留着看童话的那份耐心。", "简单的故事，你也看得很认真。"}},
}

var storyPersona = personaPick{title: "故事品鉴家", lines: []string{"你愿意花两个小时，认真听一个人讲完他的一生。", "不靠特效也不靠反转，你爱看的是人。"}}

// personaPicks 列出这个月符合的所有身份。
func personaPicks(r Report) []personaPick {
	n := r.WatchedCount
	if n == 0 {
		return []personaPick{{title: "潜水观察员", lines: []string{"这个月你很安静，好片子还在等你。", "片单还在等你，下个月见。"}}}
	}
	picks := []personaPick{}
	add := func(score int, title string, lines ...string) {
		picks = append(picks, personaPick{title: title, lines: lines, score: score})
	}
	// 最常看的类型：占这个月的比例越高越明显。
	genreFound := false
	for _, genre := range r.Genres {
		if pick, ok := genrePersonas[genre.Name]; ok {
			pick.score = 40 + 50*min(genre.Count, n)/n
			picks, genreFound = append(picks, pick), true
			break
		}
	}
	if !genreFound && len(r.Genres) > 0 {
		pick := storyPersona
		pick.score = 30
		picks = append(picks, pick)
	}
	if len(r.Genres) >= 5 && r.Genres[0].Count*10 <= n*4 {
		add(55, "杂食影迷", "什么都看一点，什么都不错过。", "类型换着看，口味很宽。")
	}
	// 看了多少、看了多久
	switch {
	case n >= 20:
		add(min(90, 60+n-20), "片库吞噬者", fmt.Sprintf("一个月 %d 部，屏幕都要认识你了。", n), "看片的速度，快赶上片库更新了。")
	case n <= 2:
		add(35, "慢热观众", "看得不多，但每一部都认真看完了。", "不赶进度，好片子慢慢看。")
	}
	if hours := r.Hours(); hours >= 50 {
		add(min(90, 50+(hours-50)/2), "马拉松选手", fmt.Sprintf("这个月在屏幕前坐了 %d 个小时。", hours), fmt.Sprintf("%d 个小时的故事，你一段一段都看下来了。", hours))
	}
	if r.Percentile >= 90 && n >= 5 {
		add(55, "榜上常客", "这个月你看得比绝大多数人都多。", "论看片数量，这个月你排在前头。")
	}
	// 什么时候看：连着看，还是隔三岔五都在看。
	switch {
	case r.LongestStreak >= 5:
		add(min(90, 50+4*(r.LongestStreak-5)), "打卡型影迷", fmt.Sprintf("连着 %d 天都在看，追剧也讲究不断更。", r.LongestStreak), fmt.Sprintf("连续 %d 天没落下，这股劲儿难得。", r.LongestStreak))
	case r.ActiveDays >= 15:
		add(min(90, 45+2*(r.ActiveDays-15)), "日常放映员", fmt.Sprintf("这个月有 %d 天都在看，屏幕是你的日常。", r.ActiveDays), fmt.Sprintf("%d 天有观影，比很多人上班还勤快。", r.ActiveDays))
	}
	// 打分松紧，以及这个月的五星。
	if r.RatedCount >= 3 {
		switch {
		case r.AverageRating <= 2.5:
			add(55, "毒舌评委", "能让你打高分的片子，这个月还没出现。", "你的星星很贵，不随便给。")
		case r.AverageRating >= 4.5:
			add(50, "温柔评审", "好片子遇到你，算它们运气好。", "你总能先看到一部片子好的地方。")
		}
	}
	if r.Top != nil && r.Top.Rating == 5 {
		add(40, "五星发现者", fmt.Sprintf("《%s》拿到了你的五星，这个月值了。", r.Top.Title), fmt.Sprintf("这个月的五星给了《%s》，眼光不错。", r.Top.Title))
	}
	if len(picks) == 0 {
		add(30, "杂食影迷", "什么都看一点，什么都不错过。", "类型换着看，口味很宽。")
	}
	return picks
}

// persona 选出这个月的身份：在最明显的三个里按月份轮换，说法也按月份轮换。
func persona(r Report) (title, line string) {
	picks := personaPicks(r)
	sort.SliceStable(picks, func(i, j int) bool { return picks[i].score > picks[j].score })
	turn := 0
	if month, err := time.Parse("2006-01", r.YearMonth); err == nil {
		turn = month.Year()*12 + int(month.Month())
	}
	// 说法按"轮到这个身份第几次"换，不跟着月份直接换：否则两个身份轮换时，每个身份永远是同一句。
	pool := min(len(picks), 3)
	pick := picks[turn%pool]
	return pick.title, pick.lines[turn/pool%len(pick.lines)]
}

// Months 返回用户有观影记录的月份，新的在前。
func (s *Service) Months(ctx context.Context, userID int64, limit int) ([]string, error) {
	rows, err := s.pool.Query(ctx, `SELECT DISTINCT to_char(updated_at, 'YYYY-MM') AS ym FROM user_movies
WHERE user_id = $1 AND status = 'watched' ORDER BY ym DESC LIMIT $2`, userID, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	months := []string{}
	for rows.Next() {
		var month string
		if err := rows.Scan(&month); err != nil {
			return nil, err
		}
		months = append(months, month)
	}
	return months, rows.Err()
}
