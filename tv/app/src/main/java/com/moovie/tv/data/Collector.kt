package com.moovie.tv.data

import android.content.Context
import android.os.SystemClock
import com.moovie.tv.BuildConfig
import com.moovie.tv.net.Net
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * 空闲时帮影牛补全豆瓣资料（tv/README.md 第 5 节）：用家里的宽带出口匿名取豆瓣详情，原样交给影牛，减轻服务器机房 IP 被限流。
 *
 * 保护用户体验和家里的 IP 信誉，比浏览器插件更保守：
 *   - 没有后台 Service：只在 App 开在前台、没有在播放、遥控器 2 分钟没动时做；一按键、一开始播放就停下；
 *   - 每次请求间隔 12～15 秒再加随机抖动；每批 3～5 部；每天最多 60 部；
 *   - 单个条目 need_permission（403 code 1000）：跳过这一个；15 分钟内 5 个不同条目都这样，暂停 30 分钟；
 *   - 真限流（429、418、其他 403、跳到验证页、该给数据的地方给了网页）：这一批立刻停，暂停 6 小时；
 *   - 404：跳过。
 * 「我的 → 播放设置」里可以关掉。
 */
object Collector {
    private const val IDLE_MS = 2 * 60 * 1000L
    private const val WAKE_MS = 3 * 60 * 1000L
    private const val DAILY_LIMIT = 60
    private const val PERMISSION_WINDOW_MS = 15 * 60 * 1000L
    private const val PERMISSION_LIMIT = 5
    private const val PERMISSION_PAUSE_MS = 30 * 60 * 1000L
    private const val THROTTLE_PAUSE_MS = 6 * 60 * 60 * 1000L
    private const val MOBILE_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    @Volatile private var lastKeyAt = SystemClock.uptimeMillis()
    @Volatile private var foreground = 0
    @Volatile private var playing = false
    private val permissionRefusals = ArrayList<Pair<Long, String>>()

    /** 有按键：重新计空闲时间。 */
    fun touch() { lastKeyAt = SystemClock.uptimeMillis() }
    fun setPlaying(on: Boolean) { playing = on; if (on) touch() }
    fun onStart() { foreground++ }
    fun onStop() { foreground = (foreground - 1).coerceAtLeast(0) }

    private fun idle() = foreground > 0 && !playing && SystemClock.uptimeMillis() - lastKeyAt > IDLE_MS

    fun start(context: Context) {
        if (loop != null) return
        val app = context.applicationContext
        loop = scope.launch {
            while (isActive) {
                delay(WAKE_MS)
                runCatching { if (idle() && Account.signedIn && Prefs.contribute(app)) batch(app) }
            }
        }
    }

    private class Throttled : Exception()
    private class Busy : Exception()

    private fun prefs(context: Context) = context.getSharedPreferences("collector", Context.MODE_PRIVATE)
    private fun today() = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())

    private fun countToday(context: Context): Int {
        val p = prefs(context)
        return if (p.getString("day", "") == today()) p.getInt("count", 0) else 0
    }

    private fun counted(context: Context) {
        val p = prefs(context)
        p.edit().putString("day", today()).putInt("count", countToday(context) + 1).putInt("total", p.getInt("total", 0) + 1).apply()
    }

    private fun pause(context: Context, ms: Long) = prefs(context).edit().putLong("paused_until", System.currentTimeMillis() + ms).apply()

    /** 给「我的」页显示：今天补了几部、一共补了几部。 */
    fun stats(context: Context): Pair<Int, Int> = countToday(context) to prefs(context).getInt("total", 0)

    private suspend fun batch(context: Context) {
        if (prefs(context).getLong("paused_until", 0) > System.currentTimeMillis()) return
        val left = DAILY_LIMIT - countToday(context)
        if (left <= 0) return
        val size = minOf(left, Random.nextInt(3, 6))
        val tasks = JSONObject(api("GET", "/api/tv/ext/tasks?limit=$size&help=1", null)).optJSONArray("tasks") ?: return
        try {
            for (i in 0 until minOf(tasks.length(), size)) {
                val task = tasks.optJSONObject(i) ?: continue
                val id = task.optString("douban_id")
                if (!Regex("^\\d{6,9}$").matches(id)) continue
                val subject = try { fetchSubject(id, task.optString("type")) } catch (e: NotFoundException) { continue } catch (e: PermissionException) { continue }
                api("POST", "/api/tv/ext/douban/subject",
                    JSONObject().put("douban_id", id).put("kind", subject.first).put("response", subject.second).put("urgent", false).toString())
                counted(context)
            }
        } catch (e: Throttled) {
            pause(context, THROTTLE_PAUSE_MS)
        } catch (e: Busy) {
            // 用户回来了：这一批先停，下次空闲再做
        } catch (e: PermissionPause) {
            pause(context, PERMISSION_PAUSE_MS)
        }
    }

    private class NotFoundException : Exception()
    private class PermissionException : Exception()
    private class PermissionPause : Exception()

    /** 每次请求豆瓣前：歇够 12～15 秒（偶尔多歇一会儿），期间用户一按键、一开始播放就停。 */
    private suspend fun pace() {
        var gap = 12_000L + Random.nextLong(0, 3_000) + Random.nextLong(0, 3_000)
        if (Random.nextInt(30) == 0) gap += Random.nextLong(30_000, 90_000)
        val until = SystemClock.uptimeMillis() + gap
        while (SystemClock.uptimeMillis() < until) {
            if (!idle()) throw Busy()
            delay(1000)
        }
        if (!idle()) throw Busy()
    }

    /** 不带 Cookie 取一部作品的详情：先试 type 对应的接口（电影 / 剧集），返回 (kind, 原始回答)。 */
    private suspend fun fetchSubject(id: String, type: String): Pair<String, JSONObject> {
        val kinds = if (type == "movie") listOf("movie", "tv") else listOf("tv", "movie")
        var missing = 0
        for (kind in kinds) {
            pace()
            val request = Request.Builder().url("https://m.douban.com/rexxar/api/v2/$kind/$id?ck=&for_mobile=1")
                .header("User-Agent", MOBILE_UA)
                .header("Referer", "https://m.douban.com/movie/")
                .header("Accept", "application/json")
                .build()
            val (code, finalUrl, contentType, body) = Net.client.newCall(request).execute().use { r ->
                Quad(r.code, r.request.url.toString(), r.header("Content-Type").orEmpty(), r.body?.string().orEmpty())
            }
            if (code == 404) { missing++; continue }
            if (code == 403 && body.contains("need_permission")) {
                // 这个条目需要登录才看得到：跳过。短时间里好几个不同条目都这样，说明这个 IP 的匿名额度被收紧了
                val now = System.currentTimeMillis()
                synchronized(permissionRefusals) {
                    permissionRefusals.removeAll { now - it.first > PERMISSION_WINDOW_MS }
                    if (permissionRefusals.none { it.second == id }) permissionRefusals += now to id
                    if (permissionRefusals.size >= PERMISSION_LIMIT) { permissionRefusals.clear(); throw PermissionPause() }
                }
                throw PermissionException()
            }
            if (code == 429 || code == 418 || code == 403 || finalUrl.contains("sec.douban.com") || finalUrl.contains("/misc/sorry") ||
                (code in 200..299 && contentType.contains("text/html"))) throw Throttled()
            if (code !in 200..299) throw PermissionException() // 其他错误：这一个先跳过
            val json = runCatching { JSONObject(body) }.getOrNull() ?: throw Throttled()
            if (json.optString("id").isEmpty() || json.optString("title").isEmpty()) { missing++; continue }
            return kind to json
        }
        if (missing == kinds.size) throw NotFoundException()
        throw PermissionException()
    }

    private data class Quad(val code: Int, val url: String, val type: String, val body: String)

    private fun api(method: String, path: String, body: String?): String {
        val builder = Request.Builder().url(BuildConfig.SITE_URL + path)
            .header("Authorization", "Bearer ${Account.token}")
            .header("Accept", "application/json")
        if (method == "POST") builder.post((body ?: "").toRequestBody(JSON))
        Net.client.newCall(builder.build()).execute().use { r ->
            if (!r.isSuccessful) throw Busy() // 影牛那边不行（维护、限频、凭证失效）：这一批停，下次再说
            return r.body?.string().orEmpty()
        }
    }
}
