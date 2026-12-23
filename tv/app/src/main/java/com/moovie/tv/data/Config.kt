package com.moovie.tv.data

import android.content.Context
import com.moovie.tv.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Source(val key: String, val name: String, val api: String)

/**
 * 播放源从哪来（都不打进 APK）：
 *   1. 扫码配对时手机交来的订阅（见 Account），正式用法；
 *   2. 没登录时，测试用的 p0.json，用 adb 推到盒子上（见 tv/p0/push-config.sh）：
 *   /sdcard/Android/data/com.moovie.tv/files/p0.json
 *   { "site": "https://你的站点", "sources": [ { "key": "...", "name": "...", "api": "https://.../api.php/provide/vod/" } ] }
 * 播放源由测试的人自己提供，App 和服务器都不内置、不存储。
 */
data class P0Config(val site: String, val sources: List<Source>)

object Config {
    const val FILE_NAME = "p0.json"

    @Volatile var current: P0Config? = null
        private set

    fun file(context: Context): File? = context.getExternalFilesDir(null)?.let { File(it, FILE_NAME) }

    /** 有没有用 adb 推过 p0.json（测试用，只有开发版认它）。 */
    fun hasTestFile(context: Context) = BuildConfig.DEV_TOOLS && file(context)?.exists() == true

    /** 读取配置；读不到或内容不对返回错误说明。 */
    fun load(context: Context): String? {
        Account.load(context)
        if (Account.signedIn) {
            if (Account.sources.isEmpty()) { current = null; return Account.subscriptionProblem ?: "账号的播放源还未同步，请点击立即同步。" }
            current = P0Config(BuildConfig.SITE_URL, Account.sources)
            return null
        }
        if (!BuildConfig.DEV_TOOLS) return "还没有登录"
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

    /** 解析一份标准订阅（JSON 数组，或者 {"sources": [...]}）里的源；格式不对返回空。 */
    fun parseSources(text: String, base: String = ""): List<Source> = runCatching { parse(text, base).sources }.getOrDefault(emptyList())

    private fun parse(text: String, base: String = ""): P0Config {
        val trimmed = text.trim().removePrefix("\uFEFF")
        val obj = if (trimmed.startsWith("[")) JSONObject().put("sources", JSONArray(trimmed)) else JSONObject(trimmed)
        val standard = obj.optJSONArray("sources")
        val tvBox = standard == null && obj.optJSONArray("sites") != null
        val list = standard ?: obj.optJSONArray("sites") ?: JSONArray()
        val sources = mutableListOf<Source>()
        val seen = HashSet<String>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (tvBox && (o.optInt("type", -1) !in 0..1 || o.optString("searchable", "1") == "0")) continue
            val rawApi = o.optString("api").trim()
            val api = if (tvBox && base.isNotBlank()) runCatching { java.net.URI(base).resolve(rawApi).toString() }.getOrDefault(rawApi) else rawApi
            if (!api.startsWith("http://") && !api.startsWith("https://")) continue
            val rawKey = o.optString("key").trim().take(40)
            val key = if (rawKey.matches(Regex("[A-Za-z0-9_.-]+"))) rawKey else {
                var hash = 0x811c9dc5.toInt()
                for (ch in api.trimEnd('/').lowercase(java.util.Locale.ROOT)) hash = (hash xor ch.code) * 0x01000193
                "u" + hash.toUInt().toString(16).padStart(8, '0')
            }
            if (!seen.add(key)) continue
            sources += Source(key, o.optString("name").trim().ifEmpty { key }.take(20), api)
        }
        return P0Config(obj.optString("site").trim().trimEnd('/').ifEmpty { BuildConfig.SITE_URL }, sources)
    }
}
