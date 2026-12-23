package com.moovie.tv.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.json.JSONArray

data class Episode(val label: String, val url: String)
data class Line(val name: String, val episodes: List<Episode>)

data class Vod(
    val source: Source,
    val id: String,
    val name: String,
    val year: Int,
    val typeName: String,
    val pic: String,
    val remarks: String,
    val summary: String,
    val lines: List<Line>,
    val doubanId: String = "",
    /** 从分类名判断：movie、series，判断不出来为空。 */
    val kind: String = "",
) {
    val key get() = "${source.key}:$id"
    val isSeries get() = lines.any { it.episodes.size > 1 }
}

/**
 * 解析苹果 CMS 的 JSON / XML 接口（ac=detail）。规则和网页端 web/static/js/lib/cms.js 一致：
 * 文字去掉 HTML；只保留能直接播放的 m3u8 / mp4；预告、花絮不进选集。
 * 资源站返回的都是不可信数据。
 */
object Cms {
    private const val MAX_ITEMS = 40
    private const val MAX_EPISODES = 3000
    private val TRAILER = Regex("预告|片花|花絮|trailer", RegexOption.IGNORE_CASE)
    private val PLAYABLE = Regex("\\.(m3u8|mp4)(\\?|#|$)", RegexOption.IGNORE_CASE)
    private val TAGS = Regex("<[^>]*>")
    private val SPACES = Regex("\\s+")

    fun plain(value: String?): String = (value ?: "")
        .replace(TAGS, " ")
        .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&#39;", "'").replace("&#039;", "'").replace("&amp;", "&")
        .replace(SPACES, " ").trim()

    fun latestUrl(api: String, page: Int = 1): HttpUrl? = api.toHttpUrlOrNull()?.newBuilder()
        ?.setQueryParameter("ac", "detail")?.setQueryParameter("pg", page.toString())?.build()

    fun detailUrl(api: String, id: String): HttpUrl? = api.toHttpUrlOrNull()?.newBuilder()
        ?.setQueryParameter("ac", "detail")?.setQueryParameter("ids", id)?.build()

    fun searchUrl(api: String, keyword: String): HttpUrl? = api.toHttpUrlOrNull()?.newBuilder()
        ?.setQueryParameter("ac", "detail")?.setQueryParameter("wd", keyword)?.setQueryParameter("pg", "1")?.build()

    /** 根据资源站的分类名判断是电影还是分集的，和网页端 typeFromName 一致。 */
    fun kindFromType(typeName: String): String = when {
        typeName.contains("纪录") -> "" // 纪录片既有电影也有剧集，不猜
        typeName.endsWith("片") || typeName.contains("电影") -> "movie"
        Regex("剧|动漫|动画|番|综艺|连续").containsMatchIn(typeName) -> "series"
        else -> ""
    }

    fun parse(source: Source, body: String): List<Vod> {
        val text = body.trim()
        val list = when {
            text.startsWith("{") -> JSONObject(text).optJSONArray("list") ?: return emptyList()
            text.startsWith("<") -> xmlList(text)
            else -> return emptyList()
        }
        val out = ArrayList<Vod>()
        for (i in 0 until minOf(list.length(), MAX_ITEMS)) {
            val v = list.optJSONObject(i) ?: continue
            val name = plain(v.optString("vod_name"))
            val lines = parseLines(v.optString("vod_play_from"), v.optString("vod_play_url"))
            if (name.isEmpty() || lines.isEmpty()) continue
            val year = v.optString("vod_year").take(4).toIntOrNull()?.takeIf { it in 1881..2099 } ?: 0
            val pic = v.optString("vod_pic").trim().takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: ""
            val typeName = plain(v.optString("type_name"))
            val douban = v.optString("vod_douban_id").trim().takeIf { Regex("^\\d{6,9}$").matches(it) } ?: ""
            out += Vod(
                source = source,
                id = v.optString("vod_id"),
                name = name,
                year = year,
                typeName = typeName,
                pic = pic,
                remarks = plain(v.optString("vod_remarks")).take(40),
                summary = plain(v.optString("vod_content")).take(400),
                lines = lines,
                doubanId = douban,
                kind = kindFromType(typeName),
            )
        }
        return out
    }

    /** 苹果 CMS XML 与 JSON 字段一一对应，复用同一套播放列表校验。 */
    private fun xmlList(text: String): JSONArray {
        fun unwrap(value: String) = value.trim().removePrefix("<![CDATA[").removeSuffix("]]>").trim()
        fun tag(block: String, name: String): String = unwrap(
            Regex("<$name[^>]*>([\\s\\S]*?)</$name>", RegexOption.IGNORE_CASE).find(block)?.groupValues?.get(1).orEmpty()
        )
        val list = JSONArray()
        for (match in Regex("<video>[\\s\\S]*?</video>", RegexOption.IGNORE_CASE).findAll(text).take(MAX_ITEMS)) {
            val block = match.value
            val names = mutableListOf<String>()
            val urls = mutableListOf<String>()
            for (line in Regex("<dd[^>]*flag=\"([^\"]*)\"[^>]*>([\\s\\S]*?)</dd>", RegexOption.IGNORE_CASE).findAll(block)) {
                names += line.groupValues[1]
                urls += unwrap(line.groupValues[2])
            }
            list.put(JSONObject().put("vod_id", tag(block, "id")).put("vod_name", tag(block, "name"))
                .put("vod_year", tag(block, "year")).put("type_name", tag(block, "type"))
                .put("vod_pic", tag(block, "pic")).put("vod_remarks", tag(block, "note"))
                .put("vod_content", tag(block, "des")).put("vod_play_from", names.joinToString("$$$"))
                .put("vod_play_url", urls.joinToString("$$$")))
        }
        return list
    }

    /** "第1集$url#第2集$url$$$第1集$url2" + "线路A$$$线路B" */
    fun parseLines(playFrom: String, playUrl: String): List<Line> {
        val names = playFrom.split("$$$")
        val lines = ArrayList<Line>()
        playUrl.split("$$$").forEachIndexed { index, block ->
            val lineName = plain(names.getOrNull(index))
            if (TRAILER.containsMatchIn(lineName)) return@forEachIndexed
            val episodes = ArrayList<Episode>()
            for (part in block.split('#')) {
                if (episodes.size >= MAX_EPISODES) break
                val cut = part.lastIndexOf('$')
                val label = plain(if (cut >= 0) part.substring(0, cut) else "")
                if (TRAILER.containsMatchIn(label)) continue
                val url = (if (cut >= 0) part.substring(cut + 1) else part).trim()
                if (!url.startsWith("http://") && !url.startsWith("https://")) continue
                if (!PLAYABLE.containsMatchIn(url)) continue // 解析页之类的网页地址播放器放不了
                episodes += Episode(label.ifEmpty { (episodes.size + 1).toString() }, url)
            }
            if (episodes.isNotEmpty()) lines += Line(lineName.ifEmpty { "线路 ${index + 1}" }, episodes)
        }
        return lines
    }

    /** 选集按钮上显示的短名字："第05集" → "5"。 */
    fun shortLabel(label: String): String {
        Regex("第\\s*0*(\\d{1,4})\\s*[集话話期回]").find(label)?.let { return it.groupValues[1] }
        Regex("^\\s*0*(\\d{1,4})\\s*$").find(label)?.let { return it.groupValues[1] }
        return label.take(8)
    }
}
