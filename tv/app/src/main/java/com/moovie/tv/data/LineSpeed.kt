package com.moovie.tv.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * 线路测速的规则：分档、排序、显示的文字、挑哪几段来测。只做计算，不发请求（请求在 LineCheck）。
 * 和网页端 web/static/js/lib/linespeed.js 用同样的数值，改的时候两边一起改。
 *
 * "倍速"是每秒能下载几秒视频，按播放时的下法（同时下 3 段）量。2 倍速 = 下载比播放快一倍，基本不卡；不到 1 倍一定会卡。
 */
object LineSpeed {
    const val FAST = 2.0          // 2 倍速以上：流畅
    const val SLOW = 1.3          // 1.3 倍速以下：会卡
    const val SWITCH = 1.5        // 快 1.5 倍以上才值得提示换线路；差得更少的当作一样快
    const val RECORD_TTL_MS = 3 * 24 * 3600 * 1000L // 实测记录 3 天内有效
    const val CHECK_TTL_MS = 10 * 60 * 1000L        // 检查结果 10 分钟内直接用（作品页查过，进播放器不再查）
    const val PROBE_BYTES = 3_500_000L              // 试下计时的那部分最多下载这么多（另有一段热身，整条线路一般 2～5 MB）
    const val PROBE_SEGMENTS = 3                    // 和播放一样，同时下 3 段
    const val MAX_RATIO = 50.0                      // 记录的上限：再快也没有区别，免得个别异常值把记录拉得离谱
    const val SHOW_MAX = 10.0                       // 10 倍速以上显示成"10+ 倍速"、排序时当作一样快：再快对看片没有区别，测量误差也大

    /** 没测过的排在已知偏慢的前面：没测过的可能很快，已知慢的就是慢。 */
    enum class Tier(val rank: Int) { FAST(0), UNKNOWN(1), OK(2), SLOW(3) }

    fun tierOf(ratio: Double) = when {
        ratio <= 0 -> Tier.UNKNOWN
        ratio >= FAST -> Tier.FAST
        ratio >= SLOW -> Tier.OK
        else -> Tier.SLOW
    }

    /** 排序用的信息。order 是原来的顺序，都一样时保持不变。 */
    data class Info(val dead: Boolean = false, val missing: Boolean = false, val ratio: Double = 0.0, val ttfb: Long = 0, val order: Int = 0)

    /**
     * 线路排序：
     * 1. 播不了的（dead）放最后；
     * 2. 剧集没有要看的那一集的（missing）放在能播的后面；
     * 3. 按档位：流畅 > 还没测 > 偏慢 > 会卡。同一档里快的在前（10 倍速以上算一样快）；还没测的按视频服务器回应快慢（ttfb）；
     * 4. 都一样时保持原来的顺序。
     */
    val ORDER: Comparator<Info> = compareBy<Info>(
        { if (it.dead) 1 else 0 },
        { if (it.missing) 1 else 0 },
        { tierOf(it.ratio).rank },
        { -minOf(it.ratio, SHOW_MAX) },
        { if (it.ttfb > 0) it.ttfb else Long.MAX_VALUE },
        { it.order },
    )

    fun speedText(ratio: Double) = if (ratio >= SHOW_MAX) "${SHOW_MAX.toInt()}+ 倍速" else String.format(Locale.US, "%.1f 倍速", ratio)

    enum class Tone { FAST, OK, SLOW, MUTED, BAD }
    data class Label(val text: String, val tone: Tone)

    /** 线路右边显示什么。 */
    fun label(dead: Boolean = false, missing: Boolean = false, ratio: Double = 0.0, probing: Boolean = false, ok: Boolean = false, checking: Boolean = false): Label = when {
        dead -> Label("播不了", Tone.BAD)
        missing -> Label("没有这一集", Tone.MUTED)
        ratio > 0 -> Label(speedText(ratio), when (tierOf(ratio)) { Tier.FAST -> Tone.FAST; Tier.OK -> Tone.OK; else -> Tone.SLOW })
        probing -> Label("测速中…", Tone.MUTED)
        ok -> Label("可以播", Tone.MUTED)
        checking -> Label("检查中…", Tone.MUTED)
        else -> Label("", Tone.MUTED)
    }

    /** 一条速度记录：倍速、记下的时间、是不是播放时的实测（不是就是试下）。 */
    data class Record(val ratio: Double, val at: Long, val live: Boolean = true)

    /**
     * 合并一次新的测量（和网页端 mergeRecord 一样）。测不出来（0）的不改。
     * - 实测比试下可信：3 天内有实测记录时，试下的结果不改它；有了实测，直接换掉只有试下的记录；
     * - 同一种的，3 天内的旧记录和新值各占一半；过期的直接换成新值。
     */
    fun merge(old: Record?, ratio: Double, now: Long, live: Boolean = true): Record? {
        if (ratio <= 0) return old
        val value = minOf(ratio, MAX_RATIO)
        val fresh = old != null && old.ratio > 0 && now - old.at < RECORD_TTL_MS
        if (fresh && old!!.live && !live) return old
        if (!fresh || old!!.live != live) return Record(value, now, live)
        return Record(old.ratio * 0.5 + value * 0.5, now, live)
    }

    /** 记录还有效就返回倍速，否则 0。 */
    fun fresh(record: Record?, now: Long): Double = if (record != null && record.ratio > 0 && now - record.at < RECORD_TTL_MS) record.ratio else 0.0

    /** 和浏览器的 URL.host 一样：默认端口不写，其他端口带上。 */
    fun hostOf(url: String): String {
        val u = url.toHttpUrlOrNull() ?: return ""
        return if (u.port == HttpUrl.defaultPort(u.scheme)) u.host else "${u.host}:${u.port}"
    }

    /** start 是这一段在视频里的起点（秒）。 */
    data class Segment(val url: String, val duration: Double, val start: Double)

    /** 媒体播放清单里的分片。用 BYTERANGE 的清单（一个文件分段取）返回空：这种清单不测，也不提前下。 */
    fun parseMedia(text: String, baseUrl: String): List<Segment> {
        val base = baseUrl.toHttpUrlOrNull() ?: return emptyList()
        val out = ArrayList<Segment>()
        var duration: Double? = null
        var start = 0.0
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-BYTERANGE") -> return emptyList()
                line.startsWith("#EXTINF:") -> duration = line.substring(8).substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                line.isEmpty() || line.startsWith("#") -> {}
                duration != null -> {
                    val url = base.resolve(line)?.toString()
                    if (url != null) { out += Segment(url, duration, start); start += duration }
                    duration = null
                }
            }
        }
        return out
    }

    /**
     * 挑中间的几段连续分片来测：片头常是广告（可能放在别的服务器上），也最容易被 CDN 缓存住，测出来偏快。
     * ads 是疑似广告的时间段（起点到终点，秒），挑的时候避开。
     */
    fun middle(segments: List<Segment>, count: Int, ads: List<Pair<Double, Double>> = emptyList()): List<Segment> {
        if (segments.isEmpty()) return emptyList()
        val want = minOf(count, segments.size)
        fun inAd(s: Segment) = ads.any { (a, b) -> s.start < b && s.start + s.duration > a }
        val mid = (segments.size - want) / 2
        for (offset in 0..segments.size) {
            for (at in if (offset == 0) listOf(mid) else listOf(mid + offset, mid - offset)) {
                if (at < 0 || at + want > segments.size) continue
                val pick = segments.subList(at, at + want)
                if (pick.none(::inAd)) return pick.toList()
            }
        }
        return segments.subList(mid, mid + want).toList()
    }

    /** 试下时下完的一段：多少字节、多少秒视频。 */
    data class Done(val bytes: Long, val duration: Double)

    /**
     * 试下的倍速 = 计时那段时间的下载速度 ÷ 这条线路的码率（和网页端 probeRatio 一样）。
     * 码率只用下完的段算：很多服务器不告诉文件大小，没下完的段折算不了视频时长。
     */
    fun probeRatio(bytes: Long, ms: Long, completed: List<Done>): Double {
        val size = completed.sumOf { it.bytes }
        val seconds = completed.sumOf { it.duration }
        if (bytes <= 0 || ms <= 0 || size <= 0 || seconds <= 0) return 0.0
        return bytes / (ms / 1000.0) / (size / seconds)
    }

    /**
     * 同时下几段时的倍速：最近几段一共多少秒视频，除以这段时间里"至少有一段在下载"的时长。
     * 几段同时下载时等待时间是重叠的；缓冲攒满、停下来的空档不算在内。可以在不同线程里调用。
     */
    class BusyMeter(private val window: Int = 8) {
        private class Sample(val start: Long, val end: Long, val bytes: Long, val seconds: Double)
        private val samples = ArrayDeque<Sample>()

        /** start、end 是毫秒（同一个时钟）。不到 30 毫秒的不算：不是从网上下的（和网页端一样）。 */
        @Synchronized fun add(start: Long, end: Long, bytes: Long, seconds: Double) {
            if (end - start < 30 || bytes <= 0 || seconds <= 0) return
            samples.addLast(Sample(start, end, bytes, seconds))
            if (samples.size > window) samples.removeFirst()
        }

        @Synchronized fun busyMs(): Long {
            var total = 0L
            var from = Long.MIN_VALUE
            var to = Long.MIN_VALUE
            for (s in samples.sortedBy { it.start }) {
                if (s.start > to) { if (to > from) total += to - from; from = s.start; to = s.end } else if (s.end > to) to = s.end
            }
            if (to > from) total += to - from
            return total
        }

        @Synchronized fun value(): Double {
            val busy = busyMs()
            return if (busy > 0) samples.sumOf { it.seconds } / (busy / 1000.0) else 0.0
        }

        val known: Boolean get() = synchronized(this) { samples.size >= 3 }
        fun isSlow(playbackSpeed: Float) = known && value() < playbackSpeed * SLOW
    }
}
