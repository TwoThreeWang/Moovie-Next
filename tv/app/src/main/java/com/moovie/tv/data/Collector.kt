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
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * 空闲时帮影牛补全豆瓣资料（tv/README.md 第 5 节）：用家里的宽带出口匿名取豆瓣详情，原样交给影牛，减轻服务器机房 IP 被限流。
 *
 * 保护用户体验和家里的 IP 信誉，比浏览器插件更保守：
 *   - 没有后台 Service：只在 App 开在前台、遥控器 2 分钟没动时做，一按键就停下；
 *   - 播放时也做，但要已经稳定播放 1 分钟：起播、缓冲、换线路、出错时立刻停，缓冲好了再等 1 分钟。
 *     一次请求几十 KB，十几秒才一次，和视频流比可以忽略；
 *   - 每次请求间隔 12～15 秒再加随机抖动；每批 3～5 部；每天最多 60 部；
 *   - 单个条目 need_permission（403 code 1000）：跳过这一个；15 分钟内 5 个不同条目都这样，暂停 30 分钟；
 *   - 真限流（429、418、其他 403、跳到验证页、该给数据的地方给了网页）：这一批立刻停，暂停 6 小时；
 *   - 404：跳过。
 * 「我的 → 播放设置」里可以关掉。
 */
object Collector {
    private const val IDLE_MS = 2 * 60 * 1000L
    private const val STEADY_MS = 60 * 1000L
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
    @Volatile private var inPlayer = false
    /** 播放页从什么时候起一直在正常播放（STATE_READY），0 表示正在起播、缓冲或出错。 */
    @Volatile private var steadySince = 0L
    private val permissionRefusals = ArrayList<Pair<Long, String>>()

    /** 有按键：重新计空闲时间。 */
    fun touch() { lastKeyAt = SystemClock.uptimeMillis() }

    /** 进出播放页。ready：进来时播放器是不是已经在正常播放（从屏保、别的页面回来）。 */
    fun setInPlayer(on: Boolean, ready: Boolean = false) {
        inPlayer = on
        steadySince = if (on && ready) SystemClock.uptimeMillis() else 0L
        if (on) touch()
    }

    /** 播放器状态变了：ready 是正常播放（含暂停），否则是起播、缓冲、出错、播完。 */
    fun setPlaybackReady(ready: Boolean) {
        steadySince = if (!ready) 0L else steadySince.takeIf { it > 0 } ?: SystemClock.uptimeMillis()
    }

    fun onStart() { foreground++ }
    fun onStop() { foreground = (foreground - 1).coerceAtLeast(0) }

    private fun idle(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (foreground <= 0 || now - lastKeyAt <= IDLE_MS) return false
        if (!inPlayer) return true
        val since = steadySince
        return since > 0 && now - since > STEADY_MS
    }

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

    /** 豆瓣让暂停到什么时候（System.currentTimeMillis），没在暂停返回 0。 */
    fun pausedUntil(context: Context): Long = prefs(context).getLong("paused_until", 0).takeIf { it > System.currentTimeMillis() } ?: 0L

    private suspend fun batch(context: Context) {
        if (prefs(context).getLong("paused_until", 0) > System.currentTimeMillis()) return
        val left = DAILY_LIMIT - countToday(context)
        if (left <= 0) return
        val size = minOf(left, Random.nextInt(3, 6))
        val tasks = JSONObject(api("GET", "/api/tv/ext/tasks?limit=$size&help=1", null)).optJSONArray("tasks") ?: return
        val report = Report()
        var networkErrors = 0
        try {
            for (i in 0 until minOf(tasks.length(), size)) {
                val task = tasks.optJSONObject(i) ?: continue
                val id = task.optString("douban_id")
                if (!Regex("^\\d{6,9}$").matches(id)) continue
                val subject = try {
                    fetchSubject(id, task.optString("type"))
                } catch (e: NotFoundException) {
                    report.notFound++; continue
                } catch (e: RestrictedException) {
                    report.restricted++; continue
                } catch (e: FailedException) {
                    report.failed++; continue
                } catch (e: IOException) {
                    // 连豆瓣超时、断网、回答读到一半断了：算这一部出错跳过；连着两部都这样多半是网络不好，这一批先停
                    report.failed++
                    if (++networkErrors >= 2) break
                    continue
                }
                networkErrors = 0
                if (upload(id, subject)) counted(context)
            }
        } catch (e: Throttled) {
            report.throttled = true
            pause(context, THROTTLE_PAUSE_MS)
        } catch (e: Busy) {
            // 用户回来了、或者影牛那边不行：这一批先停，下次再做
        } catch (e: PermissionPause) {
            report.restricted++ // 触发暂停的这一部也是要登录才能看
            report.permissionPaused = true
            pause(context, PERMISSION_PAUSE_MS)
        } catch (e: IOException) {
            // 交资料时连不上影牛：这一批先停，下面照样试着报一下
        } finally {
            // 不管这一批怎么结束的都报：不然断网、出错的那几批在后台看不到
            if (!report.empty()) runCatching { api("POST", "/api/tv/ext/tasks/report", report.json()) }
        }
    }

    /**
     * 这一批在豆瓣那边碰到的情况。豆瓣上没有、要登录才能看、出错跳过、被限流停下的，资料不会交给影牛；
     * 每批做完报一次数（/api/tv/ext/tasks/report），后台概览才看得出卡在哪儿。影牛自己拒绝的它那边已经记了，不重复报。
     */
    private class Report {
        var notFound = 0
        var restricted = 0
        var failed = 0
        var throttled = false
        var permissionPaused = false
        fun empty() = notFound == 0 && restricted == 0 && failed == 0 && !throttled && !permissionPaused
        fun json(): String = JSONObject().put("not_found", notFound).put("restricted", restricted).put("failed", failed)
            .put("throttled", throttled).put("permission_paused", permissionPaused).toString()
    }

    /**
     * 把取回的详情交给影牛，返回采用了没有。影牛说资料不对（4xx，原因它那边已经记了）只跳过这一部；
     * 凭证失效、限频、维护（401、429、5xx）整批停下，下次再说。
     */
    private fun upload(id: String, subject: Pair<String, JSONObject>): Boolean {
        val body = JSONObject().put("douban_id", id).put("kind", subject.first).put("response", subject.second).put("urgent", false).toString()
        val request = Request.Builder().url(BuildConfig.SITE_URL + "/api/tv/ext/douban/subject")
            .header("Authorization", "Bearer ${Account.token}")
            .header("Accept", "application/json")
            .post(body.toRequestBody(JSON))
            .build()
        Net.client.newCall(request).execute().use { r ->
            if (r.isSuccessful) return runCatching { JSONObject(r.body?.string().orEmpty()).optBoolean("applied") }.getOrDefault(false)
            if (r.code in 400..499 && r.code != 401 && r.code != 429) return false
            throw Busy()
        }
    }

    private class NotFoundException : Exception()
    /** 豆瓣要求登录才能看这个条目（403 need_permission）。 */
    private class RestrictedException : Exception()
    /** 豆瓣的其他错误（非限流的状态码），这一部先跳过。 */
    private class FailedException : Exception()
    private class PermissionPause : Exception()

    /** 每次请求豆瓣前：歇够 12～15 秒（偶尔多歇一会儿），期间用户一按键、播放一缓冲就停。 */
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
                throw RestrictedException()
            }
            if (code == 429 || code == 418 || code == 403 || finalUrl.contains("sec.douban.com") || finalUrl.contains("/misc/sorry") ||
                (code in 200..299 && contentType.contains("text/html"))) throw Throttled()
            if (code !in 200..299) throw FailedException() // 其他错误：这一个先跳过
            // 说是 JSON 却解析不了（回答被截断、空回答）：这一部出错跳过，不当限流——限流的标志是上面那几种
            val json = runCatching { JSONObject(body) }.getOrNull() ?: throw FailedException()
            if (json.optString("id").isEmpty() || json.optString("title").isEmpty()) { missing++; continue }
            return kind to json
        }
        if (missing == kinds.size) throw NotFoundException()
        throw FailedException()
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
