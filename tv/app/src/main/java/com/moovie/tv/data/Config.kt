package com.moovie.tv.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Source(val key: String, val name: String, val api: String)

/**
 * P0 的配置不打进 APK，用 adb 推到盒子上（见 tv/p0/push-config.sh）：
 *   /sdcard/Android/data/com.moovie.tv/files/p0.json
 *   { "site": "https://你的站点", "sources": [ { "key": "...", "name": "...", "api": "https://.../api.php/provide/vod/" } ] }
 * 播放源由测试的人自己提供，App 和服务器都不内置、不存储。
 */
data class P0Config(val site: String, val sources: List<Source>)

object Config {
    const val FILE_NAME = "p0.json"
    private const val MAX_SOURCES = 8

    @Volatile var current: P0Config? = null
        private set

    fun file(context: Context): File? = context.getExternalFilesDir(null)?.let { File(it, FILE_NAME) }

    /** 读取配置；读不到或内容不对返回错误说明。 */
    fun load(context: Context): String? {
        val f = file(context) ?: return "存储不可用，读不到配置文件"
        if (!f.exists()) return "还没有配置文件"
        return try {
            val parsed = parse(f.readText())
            if (parsed.sources.isEmpty()) "配置文件里没有可用的资源站" else { current = parsed; null }
        } catch (e: Exception) {
            "配置文件不是合法的 JSON：${e.message}"
        }
    }

    fun source(key: String): Source? = current?.sources?.firstOrNull { it.key == key }

    private fun parse(text: String): P0Config {
        val trimmed = text.trim()
        val obj = if (trimmed.startsWith("[")) JSONObject().put("sources", JSONArray(trimmed)) else JSONObject(trimmed)
        val list = obj.optJSONArray("sources") ?: JSONArray()
        val sources = mutableListOf<Source>()
        val seen = HashSet<String>()
        for (i in 0 until minOf(list.length(), MAX_SOURCES)) {
            val o = list.optJSONObject(i) ?: continue
            val api = o.optString("api").trim()
            if (!api.startsWith("http://") && !api.startsWith("https://")) continue
            val key = o.optString("key").trim().ifEmpty { api.hashCode().toUInt().toString(16) }
            if (!seen.add(key)) continue
            sources += Source(key, o.optString("name").trim().ifEmpty { key }.take(20), api)
        }
        return P0Config(obj.optString("site").trim().trimEnd('/'), sources)
    }
}
