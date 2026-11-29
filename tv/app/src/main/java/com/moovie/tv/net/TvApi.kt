package com.moovie.tv.net

import com.moovie.tv.BuildConfig
import com.moovie.tv.data.Account
import com.moovie.tv.data.Wanted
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
data class RemoteResume(val card: Card, val season: Int, val episode: Int, val position: Double, val duration: Double, val still: String) {
    val percent get() = if (duration > 0) (position * 100 / duration).toInt().coerceIn(0, 100) else 0
    val leftMinutes get() = ((duration - position).coerceAtLeast(0.0) / 60).toInt()
    val episodeLabel get() = when {
        card.type == "movie" -> "电影"
        card.type == "show" -> com.moovie.tv.data.Issue.label(episode)
        else -> "第 $episode 集"
    }
}

data class RemoteRow(val key: String, val title: String, val items: List<Card>)
data class ListSummary(val slug: String, val title: String, val author: String, val count: Int, val covers: List<String>)
data class HomeData(val resume: List<RemoteResume>, val rows: List<RemoteRow>, val lists: List<ListSummary>)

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
data class DiscoverPage(val items: List<Card>, val more: Boolean, val genres: List<String>)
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

    private suspend fun call(method: String, path: String, body: String? = null): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(BuildConfig.SITE_URL + path)
            .header("Authorization", "Bearer ${Account.token}")
            .header("Accept", "application/json")
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            else -> builder.method(method, (body ?: "").toRequestBody(JSON))
        }
        Net.client.newCall(builder.build()).execute().use { response ->
            if (response.code == 401) throw SignedOutException()
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            response.body?.string().orEmpty()
        }
    }

    suspend fun home(): HomeData {
        val o = JSONObject(call("GET", "/api/tv/home"))
        return HomeData(
            resume = o.optJSONArray("continue").objects().map { r ->
                RemoteResume(card(r), r.optInt("season"), r.optInt("episode"), r.optDouble("position", 0.0), r.optDouble("duration", 0.0), image(r.optString("still")))
            },
            rows = o.optJSONArray("rows").objects().map { r -> RemoteRow(r.optString("key"), r.optString("title"), r.optJSONArray("items").objects().map(::card)) },
            lists = o.optJSONArray("lists").objects().map(::listSummary),
        )
    }

    suspend fun media(id: Long): MediaDetail {
        val o = JSONObject(call("GET", "/api/tv/media/$id"))
        return MediaDetail(
            id = o.optLong("id"), type = o.optString("type"), title = o.optString("title"), originalTitle = o.optString("original_title"),
            aliases = o.optJSONArray("aliases").strings(), year = o.optInt("year"), season = o.optInt("season"),
            episodeCount = o.optInt("episode_count"), doubanId = o.optString("douban_id"),
            poster = image(o.optString("poster")), backdrop = image(o.optString("backdrop")), summary = o.optString("summary"),
            genres = o.optJSONArray("genres").strings(), countries = o.optJSONArray("countries").strings(),
            directors = o.optJSONArray("directors").strings(), actors = o.optJSONArray("actors").strings(),
            duration = o.optInt("duration"), rating = o.optDouble("rating", 0.0), ratingSource = o.optString("rating_source"),
            units = o.optJSONArray("units").objects().map { UnitInfo(it.optInt("episode"), it.optString("title"), it.optBoolean("upcoming")) },
            positions = o.optJSONArray("positions").objects().map {
                PositionInfo(it.optInt("season"), it.optInt("episode"), it.optDouble("position", 0.0), it.optDouble("duration", 0.0), it.optBoolean("completed"), it.optLong("at"))
            },
            seasons = o.optJSONArray("seasons").objects().map { SeasonInfo(it.optLong("id"), it.optInt("season"), it.optString("title"), it.optInt("year")) },
        )
    }

    suspend fun search(query: String): List<Card> {
        val url = (BuildConfig.SITE_URL + "/api/tv/search").toHttpUrl().newBuilder().addQueryParameter("q", query).build()
        val path = url.encodedPath + "?" + url.encodedQuery
        return JSONObject(call("GET", path)).optJSONArray("items").objects().map(::card)
    }

    /** 发现页一页：type 为空是全部；decade 为 0 是不限年代；sort 是 hot、rating、new。genres 是这个类型可选的类别。 */
    suspend fun discover(type: String, genre: String, decade: Int, sort: String, offset: Int): DiscoverPage {
        val url = (BuildConfig.SITE_URL + "/api/tv/discover").toHttpUrl().newBuilder()
            .addQueryParameter("type", type).addQueryParameter("genre", genre)
            .addQueryParameter("decade", decade.toString()).addQueryParameter("sort", sort)
            .addQueryParameter("offset", offset.toString()).build()
        val o = JSONObject(call("GET", url.encodedPath + "?" + url.encodedQuery))
        val genres = o.optJSONArray("genres")
        return DiscoverPage(
            items = o.optJSONArray("items").objects().map(::card),
            more = o.optBoolean("more"),
            genres = if (genres == null) emptyList() else (0 until genres.length()).map { genres.optString(it) }.filter { it.isNotEmpty() },
        )
    }

    suspend fun list(slug: String): ListDetail {
        val o = JSONObject(call("GET", "/api/tv/lists/" + java.net.URLEncoder.encode(slug, "UTF-8")))
        return ListDetail(
            list = listSummary(o.optJSONObject("list") ?: JSONObject()),
            description = o.optString("description"),
            items = o.optJSONArray("items").objects().map { ListEntry(card(it), it.optString("note")) },
        )
    }

    /** 上报播放进度（秒）。 */
    suspend fun savePosition(mediaId: Long, season: Int, episode: Int, position: Double, duration: Double, completed: Boolean, at: Long) {
        val item = JSONObject().put("media_id", mediaId).put("season", season).put("episode", episode)
            .put("position", position).put("duration", duration).put("completed", completed).put("at", at)
        call("POST", "/api/tv/positions", JSONObject().put("items", JSONArray().put(item)).toString())
    }

    /** 从继续观看里移除。 */
    suspend fun removePosition(mediaId: Long) { call("DELETE", "/api/tv/positions/$mediaId") }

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
    )

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotEmpty() }
}
