package com.moovie.tv.ui

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import com.moovie.tv.data.LineSpeed
import com.moovie.tv.net.Net
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 同时下 3 段：播放器要第 k 段时，顺手把第 k+1、k+2 段也开始下，等它要的时候已经下好了。
 * 和网页端 web/static/js/core/prefetch.js 规矩一样：
 * 1. 眼前的优先：播放器要的那一段收到回应（开始传数据）以后，后面的才跟上；
 * 2. 攒够就停：只在播放器要新的一段时顺手下后面 2 段，缓冲满了播放器不要，这里也不下；
 * 3. 跳走就作废：播放器要的不是预料中的那一段（拖动、换清晰度）时，提前下的作废并停止下载；
 * 4. 不行就退回：提前下的被拒（403 / 429 / 503）或出错，这条线路马上退回一段一段下，被拒的服务器记一周。
 *    提前下的没用上，播放器照常自己下，所以不会比原来差。
 * 直播、用 BYTERANGE 的清单不提前下。每次起播（换线路、换集）建一个新的。
 *
 * onNetwork：每下完一段（不管是播放器自己下的还是提前下的）报一次，用来量速度（毫秒用 elapsedRealtime）。
 * onBytes：交给播放器数据时调用，起播看门狗靠它知道"还在收数据"。
 * onRefused：提前下的被拒或出错。persistent 为 true 时是对方明确拒绝，值得记住。
 */
@OptIn(UnstableApi::class)
internal class SegmentPrefetcher(
    private val maxHeldBytes: Long,
    private val allowed: (host: String) -> Boolean,
    private val onNetwork: (startMs: Long, endMs: Long, bytes: Long, seconds: Double, url: String) -> Unit,
    private val onBytes: () -> Unit,
    private val onRefused: (host: String, persistent: Boolean) -> Unit,
) {
    companion object {
        private const val WINDOW = 2          // 除了播放器要的那一段，最多再提前下几段
        private const val TIMEOUT_S = 40L
        private const val STALL_MS = 8_000L   // 播放器在等的那一段 8 秒没有新数据：放弃，让播放器自己下
    }

    private class Seg(val url: String, val seconds: Double, val ranged: Boolean)

    private inner class Entry(val url: String, val position: Int, val seconds: Double) {
        val done = CountDownLatch(1)
        @Volatile var call: Call? = null
        @Volatile var data: ByteArray? = null
        @Volatile var lastProgress = SystemClock.elapsedRealtime()
        @Volatile var bytes = 0L

        fun cancel() { call?.cancel(); done.countDown() }

        /** 等它下完：成功返回数据，失败或卡住返回 null。线程被中断时抛出 InterruptedIOException。 */
        fun await(): ByteArray? {
            while (!done.await(500, TimeUnit.MILLISECONDS)) {
                if (Thread.currentThread().isInterrupted) { cancel(); throw InterruptedIOException() }
                if (SystemClock.elapsedRealtime() - lastProgress > STALL_MS) { cancel(); return null }
            }
            return data
        }
    }

    @Volatile private var segments: List<Seg> = emptyList()
    @Volatile private var index: Map<String, Int> = emptyMap()
    @Volatile var disabled = false
        private set
    private val entries = ConcurrentHashMap<String, Entry>()

    /** 播放清单读到或刷新时调用（主线程）。 */
    fun update(playlist: HlsMediaPlaylist) {
        if (!playlist.hasEndTag) { segments = emptyList(); index = emptyMap(); return } // 直播不提前下
        val list = playlist.segments.map { s ->
            Seg(UriUtil.resolve(playlist.baseUri, s.url), s.durationUs / 1_000_000.0, s.byteRangeLength != C.LENGTH_UNSET.toLong())
        }
        // 同一个地址在清单里出现好几次的（比如重复的广告占位段）不提前下：按地址对不上是第几段
        val counts = list.groupingBy { it.url }.eachCount()
        index = list.withIndex().filter { counts[it.value.url] == 1 }.associate { it.value.url to it.index }
        segments = list
    }

    /** 作废所有提前下的。 */
    fun reset() {
        for (entry in entries.values) entry.cancel()
        entries.clear()
    }

    /** 这条线路不再同时下（直到下次起播）。 */
    fun disable() {
        disabled = true
        reset()
    }

    /** 包在播放器下载分片用的数据源外面。 */
    fun wrap(upstream: DataSource): DataSource = Source(upstream)

    private fun held() = entries.values.sumOf { if (it.data != null) it.bytes else 0L }

    private fun refuse(code: Int, url: String) {
        if (disabled) return
        disable()
        onRefused(LineSpeed.hostOf(url), code == 403 || code == 429 || code == 503)
    }

    private fun start(seg: Seg, position: Int) {
        if (held() > maxHeldBytes) return
        val entry = Entry(seg.url, position, seg.seconds)
        if (entries.putIfAbsent(seg.url, entry) != null) return
        // 和播放器自己下载时的请求一样：同一个 OkHttp、同一个 UA、不压缩
        val request = Request.Builder().url(seg.url).header("User-Agent", Net.PLAYBACK_USER_AGENT).header("Accept-Encoding", "identity").build()
        val call = Net.client.newCall(request)
        call.timeout().timeout(TIMEOUT_S, TimeUnit.SECONDS)
        entry.call = call
        val startedAt = SystemClock.elapsedRealtime()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!call.isCanceled()) refuse(0, seg.url) // 网络错误：可能是对方不让同时连
                entry.done.countDown()
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        if (!it.isSuccessful) { refuse(it.code, seg.url); return }
                        val stream = it.body?.byteStream() ?: return
                        val out = ByteArrayOutputStream(maxOf(it.body?.contentLength() ?: 0L, 0L).toInt().coerceAtMost(16 shl 20))
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val n = stream.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            entry.bytes += n
                            entry.lastProgress = SystemClock.elapsedRealtime()
                        }
                        entry.data = out.toByteArray()
                        onNetwork(startedAt, SystemClock.elapsedRealtime(), entry.bytes, seg.seconds, seg.url)
                    }
                } catch (e: IOException) {
                    if (!call.isCanceled()) refuse(0, seg.url)
                } finally {
                    entry.done.countDown()
                }
            }
        })
    }

    /** 播放器开始要第 position 段了：后面的几段也开始下。 */
    private fun ahead(position: Int) {
        if (disabled) return
        val list = segments
        for (i in 1..WINDOW) {
            val seg = list.getOrNull(position + i) ?: break
            if (seg.ranged || !allowed(LineSpeed.hostOf(seg.url))) break
            if (index[seg.url] != position + i) continue // 重复的地址：播放器要它时会自己下
            if (!entries.containsKey(seg.url)) start(seg, position + i)
        }
    }

    /** 播放器要第 position 段了：有提前下的就拿出来；预料之外的（拖动、换清晰度）全部作废。 */
    private fun take(url: String, position: Int): Entry? {
        val found = entries.remove(url)
        for ((key, entry) in entries) {
            if (entry.position <= position || entry.position > position + WINDOW) { entry.cancel(); entries.remove(key) }
        }
        return found
    }

    private inner class Source(private val upstream: DataSource) : DataSource {
        private var served: ByteArray? = null
        private var servedUri: Uri? = null
        private var readAt = 0
        // 播放器自己下的这一段：量速度用
        private var seg: Seg? = null
        private var openedAt = 0L
        private var bytes = 0L
        private var ended = false

        override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

        override fun open(dataSpec: DataSpec): Long {
            val url = dataSpec.uri.toString()
            val whole = dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()
            val position = if (!whole) null else index[url]
            if (position != null && !disabled) {
                val entry = take(url, position)
                val data = entry?.await()
                if (data != null) {
                    served = data
                    servedUri = dataSpec.uri
                    readAt = 0
                    onBytes()
                    ahead(position)
                    return data.size.toLong()
                }
            }
            seg = position?.let { segments.getOrNull(it) } // 停用同时下以后，播放器自己下的也照样量速度
            openedAt = SystemClock.elapsedRealtime()
            bytes = 0
            ended = false
            val length = try {
                upstream.open(dataSpec)
            } catch (e: IOException) {
                if (position != null && entries.isNotEmpty()) disable() // 同时下时出错：先退回一段一段下
                throw e
            }
            if (position != null && !disabled) ahead(position) // 眼前这一段已经收到回应，后面的跟上
            return length
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val data = served
            if (data != null) {
                if (readAt >= data.size) return C.RESULT_END_OF_INPUT
                val n = minOf(length, data.size - readAt)
                System.arraycopy(data, readAt, buffer, offset, n)
                readAt += n
                onBytes()
                return n
            }
            val n = upstream.read(buffer, offset, length)
            if (n == C.RESULT_END_OF_INPUT) ended = true else bytes += n
            return n
        }

        override fun getUri(): Uri? = if (served != null) servedUri else upstream.uri

        override fun getResponseHeaders(): Map<String, List<String>> = if (served != null) emptyMap() else upstream.responseHeaders

        override fun close() {
            if (served != null) {
                served = null
                servedUri = null
                return
            }
            val s = seg
            if (s != null && ended) onNetwork(openedAt, SystemClock.elapsedRealtime(), bytes, s.seconds, s.url)
            seg = null
            upstream.close()
        }
    }
}
