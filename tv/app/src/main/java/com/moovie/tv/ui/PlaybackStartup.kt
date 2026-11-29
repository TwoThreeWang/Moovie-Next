package com.moovie.tv.ui

/** 起播期间由播放器加载线程记录收到数据的时间，主线程检查截止时间。 */
internal class PlaybackStartup(private val openedAt: Long, val hardDeadline: Long) {
    companion object {
        const val MAX_MS = 40_000L
        private const val OPEN_MS = 15_000L
        private const val IDLE_MS = 10_000L
    }

    enum class Timeout { OPENING, STALLED, TOTAL }

    var requiresPlaylist = false
    @Volatile var watching = true
        private set
    @Volatile private var lastByteAt = -1L
    private var playlistAt = -1L

    fun bytesReceived(now: Long) {
        // 收到每个读取块时不向主线程发送消息，约每 250ms 更新一次即可。
        if (now - lastByteAt >= 250 || lastByteAt < 0) lastByteAt = now
    }

    fun playlistLoaded(now: Long) {
        if (playlistAt < 0) playlistAt = now
    }

    fun timeout(now: Long): Timeout? {
        if (now >= hardDeadline) return Timeout.TOTAL
        val lastByte = lastByteAt
        val opening = if (requiresPlaylist) playlistAt < 0 else lastByte < 0
        if (opening) return if (now - openedAt >= OPEN_MS) Timeout.OPENING else null
        return if (now - maxOf(playlistAt, lastByte) >= IDLE_MS) Timeout.STALLED else null
    }

    fun stop() {
        watching = false
    }
}

internal fun detectHls(contentType: String?, prefix: String): Boolean? {
    if (prefix.removePrefix("\uFEFF").trimStart().lineSequence().firstOrNull()?.trimEnd() == "#EXTM3U") return true
    val type = contentType?.substringBefore(';')?.trim()?.lowercase()
    return when {
        type in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl") -> true
        type?.startsWith("video/") == true || type?.startsWith("audio/") == true -> false
        else -> null
    }
}
