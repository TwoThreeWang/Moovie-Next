package com.moovie.tv.data

import com.moovie.tv.net.Net
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 线路检查和测速：作品页、播放器共用。规则和数值见 LineSpeed（和网页端一样）。
 *
 * - 检查（check）：读播放清单，再打开中间一段视频、收到回应就断开。几 KB 到几十 KB，
 *   看能不能播、视频实际放在哪台服务器上、服务器回应快不快。电视没有跨域限制，连不上就是真的播不了。
 * - 试下（probe）：像播放一样同时下中间 3 段，最多 1.5 MB，量出倍速，记进 SpeedStore。什么时候试由页面决定。
 *
 * 请求都由电视直接发给资源站，不经过影牛。
 */
object LineCheck {
    enum class Status { OK, DEAD, UNKNOWN }

    data class Result(
        val url: String,
        val at: Long,
        val status: Status,
        val reason: String = "",
        val host: String = "",
        val ttfb: Long = 0,
        val segments: List<LineSpeed.Segment>? = null,
        val ads: List<Pair<Double, Double>> = emptyList(),
    )

    private const val TIMEOUT_S = 8L
    private const val WARM_TIMEOUT_MS = 15_000L  // 试下：热身那段的时限
    private const val TIMED_TIMEOUT_MS = 15_000L // 试下：计时那段的时限
    private val results = Collections.synchronizedMap(object : LinkedHashMap<String, Result>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Result>?) = size > 64
    })
    private val heads = LinkedHashMap<String, Pair<Long, Deferred<Long>>>() // 视频服务器 → (开始时间, 回应时间)：10 分钟内只碰一次。用 synchronized(heads) 保护
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(4) // 同时最多检查 4 条

    /** 10 分钟内的检查结果，没有是 null。 */
    fun cached(url: String): Result? = results[url]?.takeIf { System.currentTimeMillis() - it.at < LineSpeed.CHECK_TTL_MS }

    private class HttpError(val code: Int) : IOException("HTTP $code")

    /** OkHttp 的请求挂起等待；协程取消时取消请求。 */
    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) { cont.resume(response) { response.close() } }
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
        })
    }

    /**
     * 响应看起来是文字（报错页、JSON、XML、空的），不是视频文件。
     * 视频文件开头有不可见字符（MP4 开头是 \0，TS 是同步字节后跟二进制），解码成文字会有 \0、控制字符或乱码。
     */
    internal fun looksLikeText(contentType: String?, prefix: String): Boolean {
        val type = contentType.orEmpty().lowercase(java.util.Locale.ROOT)
        if (type.startsWith("text/") || "json" in type || "xml" in type || "html" in type || "javascript" in type) return true
        val head = prefix.trimStart()
        if (head.isEmpty() || head[0] == '<' || head[0] == '{' || head[0] == '[') return true
        return head.none { it == '\u0000' || it == '\uFFFD' || (it.isISOControl() && it != '\n' && it != '\r' && it != '\t') }
    }

    private fun request(url: String) = Request.Builder().url(url).header("User-Agent", Net.PLAYBACK_USER_AGENT).build()

    private fun reasonOf(e: Throwable, what: String) = when (e) {
        is HttpError -> "${what}返回 HTTP ${e.code}"
        is InterruptedIOException -> "${what}超时"
        else -> "${what}连不上"
    }

    /**
     * 检查一条线路。segment 为 false 时只读清单（几 KB）；之后再以 segment = true 调用会接着碰视频段。
     * 被取消时抛出 CancellationException，不记结果。
     */
    suspend fun check(url: String, segment: Boolean = true): Result {
        cached(url)?.let { if (it.status != Status.OK || it.ttfb != 0L || !segment) return it }
        val result = gate.withPermit { withContext(Dispatchers.IO) { inspect(url, segment) } }
        results[url] = result
        return result
    }

    private suspend fun inspect(url: String, segment: Boolean): Result {
        val now = System.currentTimeMillis()
        if (url.toHttpUrlOrNull() == null) return Result(url, now, Status.DEAD, "地址不对")
        var segments = results[url]?.segments
        var ads = results[url]?.ads.orEmpty()
        if (segments == null) {
            // 先打开地址：是播放清单就读下来；是视频文件（MP4 等）就看能不能打开
            val started = System.nanoTime()
            val (text, finalUrl) = try {
                val call = Net.client.newCall(request(url)).apply { timeout().timeout(TIMEOUT_S, TimeUnit.SECONDS) }
                call.await().use { response ->
                    if (!response.isSuccessful) throw HttpError(response.code)
                    val prefix = runCatching { response.peekBody(512).string() }.getOrDefault("")
                    val type = response.header("Content-Type")
                    when (com.moovie.tv.ui.detectHls(type, prefix)) {
                        true -> {} // 播放清单：往下读
                        false -> { // 服务器说是音视频文件（MP4 等）：能打开就算能播
                            val ttfb = (System.nanoTime() - started) / 1_000_000
                            return Result(url, now, Status.OK, host = LineSpeed.hostOf(response.request.url.toString()), ttfb = ttfb.coerceAtLeast(1))
                        }
                        null -> {
                            // 说不清是什么：资源站常把失效链接换成一个 200 的网页或 JSON 报错，这种算播不了；
                            // 其他（没写类型的二进制文件）当作视频文件
                            if (looksLikeText(type, prefix)) return Result(url, now, Status.DEAD, "链接打开的不是视频（可能已经失效）")
                            val ttfb = (System.nanoTime() - started) / 1_000_000
                            return Result(url, now, Status.OK, host = LineSpeed.hostOf(response.request.url.toString()), ttfb = ttfb.coerceAtLeast(1))
                        }
                    }
                    (response.body?.string().orEmpty()) to response.request.url.toString()
                }
            } catch (e: IOException) {
                return Result(url, now, Status.DEAD, reasonOf(e, "播放地址"))
            }
            var playlist = text to finalUrl
            if (AdSkip.isMaster(text)) {
                val variant = AdSkip.pickVariant(text, finalUrl) ?: return Result(url, now, Status.DEAD, "清单里没有视频")
                playlist = try {
                    Net.client.newCall(request(variant)).apply { timeout().timeout(TIMEOUT_S, TimeUnit.SECONDS) }.await().use { response ->
                        if (!response.isSuccessful) throw HttpError(response.code)
                        response.body?.string().orEmpty() to response.request.url.toString()
                    }
                } catch (e: IOException) {
                    return Result(url, now, Status.DEAD, reasonOf(e, "清单"))
                }
            }
            segments = LineSpeed.parseMedia(playlist.first, playlist.second)
            if (segments.isEmpty()) return Result(url, now, Status.OK, host = LineSpeed.hostOf(playlist.second), ttfb = -1) // BYTERANGE 等少见格式：不细查
            ads = runCatching { AdSkip.analyze(playlist.first, playlist.second).map { it.start to it.end } }.getOrDefault(emptyList())
        }
        val pick = LineSpeed.middle(segments, 1, ads).first()
        val host = LineSpeed.hostOf(pick.url)
        SpeedStore.noteHost(url, host)
        val base = Result(url, now, Status.OK, host = host, segments = segments, ads = ads)
        if (!segment) return base
        return try {
            base.copy(ttfb = head(pick.url, host))
        } catch (e: IOException) {
            base.copy(status = Status.DEAD, reason = reasonOf(e, "视频服务器"))
        }
    }

    /**
     * 打开一段视频，收到回应就断开：能不能连上、回应要多久（毫秒）。同一台服务器 10 分钟内只碰一次。
     * 不用 ConcurrentHashMap.compute：它是 Android 7（API 24）才有的，Android 6 的盒子上会直接崩。
     */
    private suspend fun head(url: String, host: String): Long {
        val now = System.currentTimeMillis()
        val job = synchronized(heads) {
            val old = heads[host]
            if (old != null && now - old.first < LineSpeed.CHECK_TTL_MS) return@synchronized old.second
            // 先建好、挂上"失败就删掉"再开始，免得还没挂上就已经结束
            val created = scope.async(start = CoroutineStart.LAZY) {
                val started = System.nanoTime()
                Net.client.newCall(request(url)).apply { timeout().timeout(TIMEOUT_S, TimeUnit.SECONDS) }.await().use { response ->
                    if (!response.isSuccessful) throw HttpError(response.code)
                    ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1)
                }
            }
            if (heads.size >= 128) heads.remove(heads.keys.first())
            heads[host] = now to created
            created.invokeOnCompletion { e -> // 失败的下次重新碰
                if (e != null) synchronized(heads) { if (heads[host]?.second === created) heads.remove(host) }
            }
            created.start()
            created
        }
        return job.await()
    }

    /**
     * 试下一条线路，返回倍速（测不出来是 0），并记进 SpeedStore（算试下，不改播放时的实测）。被取消时抛出 CancellationException。
     *
     * 和网页端一样：
     * 1. 先完整下一段"热身"（不计时）：连接建好、提起速来，也知道了这条线路的码率；
     * 2. 再像播放一样同时下后面 3 段，计时，最多 3.5 MB；
     * 3. 倍速 = 计时那段时间的下载速度 ÷ 码率（码率用下完的段算，服务器不告诉文件大小也能算）。
     * 热身和计时各自限时 15 秒。热身那一段 15 秒都没下完的，倍速一定低于"段长 ÷ 15 秒"，按这个记（会卡），
     * 不当成测不出来——测不出来的线路排在偏慢的前面，慢线路反而会被排上去。
     * 下载的内容边读边丢，只数字节（老盒子内存小，不把整段读进内存）。
     */
    suspend fun probe(url: String, budget: Long = LineSpeed.PROBE_BYTES): Double = withContext(Dispatchers.IO) {
        val info = results[url]?.takeIf { it.segments != null }
            ?: inspect(url, segment = false).also { r -> if (r.segments != null) results[url] = r.copy(ttfb = results[url]?.ttfb ?: 0) }
        val segments = info.segments
        if (info.status != Status.OK || segments.isNullOrEmpty()) return@withContext 0.0
        val picks = LineSpeed.middle(segments, LineSpeed.PROBE_SEGMENTS + 1, info.ads)
        if (picks.size < 2) return@withContext 0.0
        val warm = picks.first()
        val timed = picks.drop(1)

        val completed = java.util.Collections.synchronizedList(ArrayList<LineSpeed.Done>())
        val total = AtomicLong(0)
        val startedAt = AtomicLong(0)
        val endedAt = AtomicLong(0)
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val warmTimedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        // 整个请求（包括读数据）也限时：对方卡住时阻塞的读取不会拖得比测速上限久太多
        val warmCall = Net.client.newCall(request(warm.url)).apply { timeout().timeout(WARM_TIMEOUT_MS + 5_000, TimeUnit.MILLISECONDS) }
        val calls = timed.map { Net.client.newCall(request(it.url)).apply { timeout().timeout(TIMED_TIMEOUT_MS + 5_000, TimeUnit.MILLISECONDS) } }
        // 停下：记下停的时间，取消所有请求（卡在读取里的会马上抛出 IOException，当作正常停下）
        fun halt() {
            if (!stopped.compareAndSet(false, true)) return
            endedAt.compareAndSet(0, System.nanoTime())
            warmCall.cancel()
            calls.forEach { it.cancel() }
        }

        /** 下一段，边读边丢只数字节。下完返回字节数；停下了（够量、到时间、被取消）返回 null。 */
        suspend fun read(call: Call, counting: Boolean): Long? = try {
            call.await().use { response ->
                if (!response.isSuccessful) throw HttpError(response.code)
                val stream = response.body?.byteStream() ?: throw IOException("empty")
                val buffer = ByteArray(32 * 1024)
                var bytes = 0L
                var result: Long? = null
                var reading = true
                while (reading && !stopped.get()) {
                    currentCoroutineContext().ensureActive()
                    val n = stream.read(buffer)
                    if (n < 0) { result = bytes; reading = false; continue }
                    bytes += n
                    if (counting && total.addAndGet(n.toLong()) >= budget) { halt(); reading = false }
                }
                result
            }
        } catch (e: IOException) {
            if (stopped.get()) null else throw e // 停下时被取消的请求不算出错
        }

        // supervisorScope：一段出错不会连带整个测速抛出去（错误由下面的 catch 接住）
        val ok = supervisorScope {
            // 看门：热身 15 秒、计时 15 秒到了，或者外面取消了测速（播放器开始卡、进了播放器），都马上停
            val guard = launch {
                try {
                    delay(WARM_TIMEOUT_MS)
                    val started = startedAt.get()
                    if (started == 0L) { warmTimedOut.set(true); return@launch }
                    delay((TIMED_TIMEOUT_MS - (System.nanoTime() - started) / 1_000_000).coerceAtLeast(1))
                } finally {
                    halt()
                }
            }
            try {
                val warmBytes = read(warmCall, counting = false)
                if (warmBytes == null || warmBytes <= 0) return@supervisorScope false
                completed += LineSpeed.Done(warmBytes, warm.duration)
                startedAt.set(System.nanoTime())
                timed.mapIndexed { i, s ->
                    async { read(calls[i], counting = true)?.let { completed += LineSpeed.Done(it, s.duration) } }
                }.awaitAll()
                true
            } catch (e: IOException) {
                halt()
                false // 出错（被拒、断开）：这次测不出来
            } finally {
                endedAt.compareAndSet(0, System.nanoTime()) // 都下完了：现在就是结束的时间
                guard.cancel()
            }
        }
        if (warmTimedOut.get()) {
            // 热身那一段 15 秒都没下完：至少慢到这个程度
            val ratio = warm.duration / (WARM_TIMEOUT_MS / 1000.0)
            SpeedStore.record(info.host, ratio, url, live = false)
            return@withContext ratio
        }
        val started = startedAt.get()
        if (!ok || started == 0L) return@withContext 0.0
        val ms = (endedAt.get() - started) / 1_000_000
        val ratio = if (total.get() > 200_000) LineSpeed.probeRatio(total.get(), ms, completed.toList()) else 0.0
        if (ratio > 0) SpeedStore.record(info.host, ratio, url, live = false)
        ratio
    }

}
