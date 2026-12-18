package com.moovie.tv.ui

/** 只为一次真实的播放中断保留一次换线机会。提示框被占用时不消耗它。 */
internal class LinePrompt {
    private enum class Phase { IDLE, SEEKING, PLAYING, STALLED, OFFERED }
    private var phase = Phase.IDLE
    private var sample: Long? = null
    val stalled get() = phase == Phase.STALLED
    val seeking get() = phase == Phase.SEEKING

    fun reset() { phase = Phase.IDLE }

    fun seek() {
        phase = Phase.SEEKING
        sample = null
    }

    fun playing() {
        if (!seeking) phase = Phase.PLAYING
    }

    // 命中缓冲区时播放器可能不切换状态。两次跳转后的采样确认进度真的在走。
    fun samplePlaying(position: Long) {
        if (!seeking) return
        val previous = sample
        sample = position
        if (previous != null && position > previous) phase = Phase.PLAYING
    }

    fun buffering(): Boolean {
        if (seeking) reset() // 等这次定位缓冲结束后的 isPlaying 回调
        if (phase != Phase.PLAYING) return false
        phase = Phase.STALLED
        return true
    }

    fun tryOffer(buffering: Boolean, occupied: Boolean): Boolean {
        if (!stalled || !buffering || occupied) return false
        phase = Phase.OFFERED
        return true
    }
}
