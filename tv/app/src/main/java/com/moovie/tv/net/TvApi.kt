package com.moovie.tv.net

import com.moovie.tv.BuildConfig
import com.moovie.tv.data.Account
import com.moovie.tv.data.Sync
import com.moovie.tv.data.Wanted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** 凭证失效（改了密码、在网页上退出了所有电视）：要重新扫码。 */
class SignedOutException : Exception("登录已经失效，请重新扫码")

/** 首页、详情、搜索里的一张作品卡片。 */
data class Card(
    val id: Long, val type: String, val title: String, val year: Int, val poster: String, val backdrop: String,
    val rating: Double, val episodes: Int, val summary: String, val genres: List<String>, val badge: String, val sub: String,
) {
    val typeLabel get() = when (type) { "movie" -> "电影"; "tv" -> "剧集"; "anime" -> "动漫"; "show" -> "综艺"; "short" -> "短剧"; else -> "" }
}

/** 继续观看的一项：服务器上的播放进度（秒）。 */
data class RemoteResume(
    val card: Card, val season: Int, val episode: Int, val position: Double, val duration: Double, val still: String,
    val at: Long = 0L,
) {
    val percent get() = if (duration > 0) (position * 100 / duration).toInt().coerceIn(0, 100) else 0
    val leftMinutes get() = ((duration - position).coerceAtLeast(0.0) / 60).toInt()
    val episodeLabel get() = when {
        card.type == "movie" -> "电影"
        card.type == "show" -> com.moovie.tv.data.Issue.label(episode)
        else -> "第 $episode 集"
    }
}

data class RemoteRow(val key: String, val title: String, val items: List<Card>)
data class ListSummary(
    val slug: String, val title: String, val author: String, val count: Int, val covers: List<String>,
    val description: String = "", val coverImage: String = "",
)
data class HomeData(val resume: List<RemoteResume>, val rows: List<RemoteRow>, val lists: List<ListSummary>, val part: String = "", val resumeVersion: Long? = null)
data class SearchPage(val items: List<Card>, val fast: Boolean)

data class UnitInfo(val episode: Int, val title: String, val upcoming: Boolean)
data class SeasonInfo(val id: Long, val season: Int, val title: String, val year: Int)
data class PositionInfo(val season: Int, val episode: Int, val position: Double, val duration: Double, val completed: Boolean, val at: Long)

data class MediaDetail(
    val id: Long, val type: String, val title: String, val originalTitle: String, val aliases: List<String>,
    val year: Int, val season: Int, val episodeCount: Int, val doubanId: String,
    val poster: String, val backdrop: String, val summary: String, val genres: List<String>, val countries: List<String>,
    val directors: List<String>, val actors: List<String>, val duration: Int, val rating: Double, val ratingSource: String,
    val units: List<UnitInfo>, val positions: List<PositionInfo>, val seasons: List<SeasonInfo> = emptyList(),
) {
    val isMovie get() = type == "movie"
    val wanted get() = Wanted(title, originalTitle, aliases, year, type, season, doubanId)
    /** 最近看的那一集（没看过为 null）。 */
    val lastPosition get() = positions.filter { it.season == season.coerceAtLeast(1) }.maxByOrNull { it.at }
}

data class ListEntry(val card: Card, val note: String)
data class LibraryPage(val items: List<Card>, val resumes: List<RemoteResume>, val lists: List<ListSummary>, val more: Boolean, val sort: String = "")
data class DiscoverOption(val key: String, val label: String)
data class DiscoverPage(val items: List<Card>, val more: Boolean, val genres: List<String>, val countries: List<DiscoverOption>, val periods: List<DiscoverOption>)
data class ListDetail(val list: ListSummary, val description: String, val items: List<ListEntry>)

/** 电视用凭证调用的影牛接口（服务端见 internal/app/tv_data.go）。 */
object TvApi {
    private val JSON = "application/json; charset=utf-8".toMediaType()

    /** 图片地址：站内路径拼上站点地址，原图的 https 地址原样用。 */
    fun image(path: String): String = when {
        path.isEmpty() -> ""
        path.startsWith("/") -> BuildConfig.SITE_URL + path
        else -> path
    }

    private suspend fun call(method: String, path: String, body: String? = null, owner: String = Account.token): String = withContext(Dispatchers.IO) {
        if (owner.isEmpty() || owner != Account.token) throw CancellationException("账号已变更")
        val builder = Request.Builder().url(BuildConfig.SITE_URL + path)
            .header("Authorization", "Bearer $owner")
            .header("Accept", "application/json")
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            else -> builder.method(method, (body ?: "").toRequestBody(JSON))
        }
        try {
            Net.client.newCall(builder.build()).readText(authenticated = true)
        } finally {
            if (owner != Account.token) throw CancellationException("账号已变更")
        }
    }

    /** 订阅读取与播放源查询使用网页端同一个后端中转器。 */
    suspend fun readSubscription(url: String, fresh: Boolean, owner: String): JSONObject {
        val query = "/api/tv/subscription/read?url=" + java.net.URLEncoder.encode(url, "UTF-8") + if (fresh) "&fresh=1" else ""
        return JSONObject(call("GET", query, owner = owner))
    }

    suspend fun relay(url: String): String = call("GET", "/api/tv/relay?url=" + java.net.URLEncoder.encode(url, "UTF-8"))

    /** At the private-history boundary, query whether the first ordinary history row exists. */
    internal suspend fun hasMoreHistory(morePrivate: Boolean, page: LibraryPage?): Boolean =
        morePrivate || (page?.more ?: library("history", 0, 1).resumes.isNotEmpty())

    suspend fun privateHistory(since: Long, owner: String): JSONObject =
        JSONObject(call("GET", "/api/tv/account-data/history?since=$since", owner = owner))

    suspend fun savePrivateHistory(rid: String, data: JSONObject?, base: Long, owner: String): Long =
        JSONObject(call("PUT", "/api/tv/account-data/history/$rid",
            JSONObject().put("data", data ?: JSONObject.NULL).put("base", base).toString(), owner)).getLong("version")

    private suspend fun <T> cached(key: String, ttl: Long, parse: (JSONObject) -> T, allowStale: Boolean = false): T? =
        withContext(Dispatchers.Default) {
            val raw = PageCache.read(key, ttl, allowStale) ?: return@withContext null
            runCatching { parse(JSONObject(raw)) }.getOrNull()
        }

    private suspend fun <T> fetch(key: String, path: String, parse: (JSONObject) -> T): T =
        withContext(Dispatchers.Default) {
            val owner = Account.token
            val version = PageCache.progressVersion
            val raw = call("GET", path, owner = owner)
            val value = parse(JSONObject(raw))
            if (owner != Account.token) throw CancellationException("账号已变更")
            PageCache.save(owner, key, raw, version)
            value
        }

    val homeParts = listOf("resume", "charts", "today", "foryou", "lists")
    suspend fun cachedHome(part: String, allowStale: Boolean = false): HomeData? {
        require(part in homeParts)
        return cached("home-$part", 86_400_000, ::parseHome, allowStale)
    }
    suspend fun home(part: String): HomeData = withContext(Dispatchers.Default) {
        require(part in homeParts)
        val owner = Account.token
        val version = PageCache.progressVersion
        val raw = call("GET", "/api/tv/home?part=$part", owner = owner)
        val home = parseHome(JSONObject(raw))
        val includesResume = home.part.isEmpty() || home.part == "resume"
        val persisted = PageCache.save(owner, if (includesResume) "home-resume" else "home-$part", raw, version)
        if (includesResume) Sync.reconcileHome(owner, version, persisted)
        if (owner != Account.token) throw CancellationException("账号已变更")
        if (includesResume) home.copy(resumeVersion = version) else home
    }

    private fun parseResumeList(o: JSONObject): List<RemoteResume> = o.optJSONArray("continue").objects().map { r ->
        RemoteResume(card(r), r.optInt("season"), r.optInt("episode"), r.optDouble("position", 0.0), r.optDouble("duration", 0.0), image(r.optString("still")), r.optLong("at", 0L))
    }

    private fun parseHome(o: JSONObject): HomeData {
        return HomeData(
            resume = parseResumeList(o),
            rows = o.optJSONArray("rows").objects().map { r -> RemoteRow(r.optString("key"), r.optString("title"), r.optJSONArray("items").objects().map(::card)) },
            lists = o.optJSONArray("lists").objects().map(::listSummary), part = o.optString("part"),
        )
    }

    /** 电视个人库与片单广场：wish、history、favlists、lists。 */
    suspend fun library(kind: String, offset: Int = 0, limit: Int = 30, sort: String = ""): LibraryPage = withContext(Dispatchers.Default) {
        val query = "/api/tv/library?kind=" + java.net.URLEncoder.encode(kind, "UTF-8") + "&offset=$offset&limit=$limit"
        val order = if (sort.isEmpty()) "" else "&sort=" + java.net.URLEncoder.encode(sort, "UTF-8")
        val o = JSONObject(call("GET", query + order))
        LibraryPage(
            items = o.optJSONArray("items").objects().map(::card),
            resumes = parseResumeList(o),
            lists = o.optJSONArray("lists").objects().map(::listSummary),
            more = o.optBoolean("more"), sort = o.optString("sort"),
        )
    }

    suspend fun cachedMedia(id: Long) = cached("media-$id", 60_000, ::parseMedia)
    suspend fun media(id: Long) = fetch("media-$id", "/api/tv/media/$id", ::parseMedia)
    suspend fun positions(id: Long) = withContext(Dispatchers.Default) {
        parsePositions(JSONObject(call("GET", "/api/tv/media/$id?part=positions")))
    }

    private fun parseMedia(o: JSONObject): MediaDetail {
        return MediaDetail(
            id = o.optLong("id"), type = o.optString("type"), title = o.optString("title"), originalTitle = o.optString("original_title"),
            aliases = o.optJSONArray("aliases").strings(), year = o.optInt("year"), season = o.optInt("season"),
            episodeCount = o.optInt("episode_count"), doubanId = o.optString("douban_id"),
            poster = image(o.optString("poster")), backdrop = image(o.optString("backdrop")), summary = o.optString("summary"),
            genres = o.optJSONArray("genres").strings(), countries = o.optJSONArray("countries").strings(),
            directors = o.optJSONArray("directors").strings(), actors = o.optJSONArray("actors").strings(),
            duration = o.optInt("duration"), rating = o.optDouble("rating", 0.0), ratingSource = o.optString("rating_source"),
            units = o.optJSONArray("units").objects().map { UnitInfo(it.optInt("episode"), it.optString("title"), it.optBoolean("upcoming")) },
            positions = parsePositions(o),
            seasons = o.optJSONArray("seasons").objects().map { SeasonInfo(it.optLong("id"), it.optInt("season"), it.optString("title"), it.optInt("year")) },
        )
    }

    private fun parsePositions(o: JSONObject) = o.optJSONArray("positions").objects().map {
        PositionInfo(it.optInt("season"), it.optInt("episode"), it.optDouble("position", 0.0), it.optDouble("duration", 0.0), it.optBoolean("completed"), it.optLong("at"))
    }

    private fun parseSearch(o: JSONObject) = SearchPage(o.optJSONArray("items").objects().map(::card), o.optBoolean("fast"))
    // 快速结果不能覆盖完整补搜。旧服务端没有 fast 标记，按完整结果处理。
    suspend fun cachedSearch(query: String) =
        cached("search-full-$query", 300_000, ::parseSearch)
            ?: cached("search-fast-$query", 300_000, ::parseSearch)

    suspend fun search(query: String, fast: Boolean = true): SearchPage {
        val builder = (BuildConfig.SITE_URL + "/api/tv/search").toHttpUrl().newBuilder().addQueryParameter("q", query)
        if (fast) builder.addQueryParameter("fast", "1")
        val url = builder.build()
        val key = if (fast) "search-fast-$query" else "search-full-$query"
        return fetch(key, url.encodedPath + "?" + url.encodedQuery, ::parseSearch)
    }

    /** 发现页一页，period 是 decade 或 before 筛选项，由服务端提供。 */
    suspend fun discover(type: String, genre: String, country: String, period: String, sort: String, offset: Int): DiscoverPage = withContext(Dispatchers.Default) {
        val builder = (BuildConfig.SITE_URL + "/api/tv/discover").toHttpUrl().newBuilder()
            .addQueryParameter("type", type).addQueryParameter("genre", genre)
            .addQueryParameter("country", country).addQueryParameter("sort", sort)
            .addQueryParameter("offset", offset.toString())
        val key = period.substringBefore('=')
        if (key == "decade" || key == "before") builder.addQueryParameter(key, period.substringAfter('='))
        val url = builder.build()
        val o = JSONObject(call("GET", url.encodedPath + "?" + url.encodedQuery))
        val genres = o.optJSONArray("genres")
        fun options(name: String) = o.optJSONArray(name).objects().map { DiscoverOption(it.optString("key"), it.optString("label")) }
        DiscoverPage(
            items = o.optJSONArray("items").objects().map(::card),
            more = o.optBoolean("more"),
            genres = if (genres == null) emptyList() else (0 until genres.length()).map { genres.optString(it) }.filter { it.isNotEmpty() },
            countries = options("countries"),
            periods = options("periods"),
        )
    }

    suspend fun list(slug: String): ListDetail = withContext(Dispatchers.Default) {
        val o = JSONObject(call("GET", "/api/tv/lists/" + java.net.URLEncoder.encode(slug, "UTF-8")))
        ListDetail(
            list = listSummary(o.optJSONObject("list") ?: JSONObject()),
            description = o.optString("description"),
            items = o.optJSONArray("items").objects().map { ListEntry(card(it), it.optString("note")) },
        )
    }

    /** 上报播放进度（秒）。 */
    suspend fun savePosition(mediaId: Long, season: Int, episode: Int, position: Double, duration: Double, completed: Boolean, at: Long, owner: String = Account.token) {
        val item = JSONObject().put("media_id", mediaId).put("season", season).put("episode", episode)
            .put("position", position).put("duration", duration).put("completed", completed).put("at", at)
        call("POST", "/api/tv/positions", JSONObject().put("items", JSONArray().put(item)).toString(), owner)
        PageCache.invalidateProgress(owner, mediaId)
    }

    /** 从继续观看里移除。 */
    suspend fun removePosition(mediaId: Long, owner: String = Account.token) {
        call("DELETE", "/api/tv/positions/$mediaId", owner = owner)
    }

    suspend fun logout() { runCatching { call("POST", "/api/tv/logout") } }

    /** 账号的设置（第一次登录时用来定这台电视的默认值）。 */
    suspend fun me(): JSONObject = JSONObject(call("GET", "/api/tv/me"))

    /** 给一段疑似广告投票：confirm 是广告，reject 不是。失败就算了，不影响播放。 */
    suspend fun voteAd(hex: String, vote: String) {
        runCatching { call("POST", "/api/tv/ad-fingerprints/vote", JSONObject().put("fingerprint", hex).put("vote", vote).toString()) }
    }

    private fun card(o: JSONObject) = Card(
        id = o.optLong("id"), type = o.optString("type"), title = o.optString("title"), year = o.optInt("year"),
        poster = image(o.optString("poster")), backdrop = image(o.optString("backdrop")), rating = o.optDouble("rating", 0.0),
        episodes = o.optInt("episodes"), summary = o.optString("summary"), genres = o.optJSONArray("genres").strings(),
        badge = o.optString("badge"), sub = o.optString("sub"),
    )

    private fun listSummary(o: JSONObject) = ListSummary(
        o.optString("slug"), o.optString("title"), o.optString("author"), o.optInt("count"), o.optJSONArray("covers").strings().map(::image),
        o.optString("description"), image(o.optString("cover_image")),
    )

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotEmpty() }
}
