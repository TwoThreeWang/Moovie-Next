package com.moovie.tv.data

import android.content.Context
import android.os.Build

/** 播放设置（「我的 → 播放设置」），只存在这台电视上。 */
object Prefs {
    private const val NAME = "prefs"

    private fun prefs(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** 自动跳过已确认的广告。第一次登录时跟账号在网页上的设置走。 */
    fun adSkip(context: Context) = prefs(context).getBoolean("ad_skip", true)
    fun setAdSkip(context: Context, on: Boolean) = prefs(context).edit().putBoolean("ad_skip", on).apply()

    /** 一集播完自动播下一集（有 5 秒倒计时，可以取消）。 */
    fun autoNext(context: Context) = prefs(context).getBoolean("auto_next", true)
    fun setAutoNext(context: Context, on: Boolean) = prefs(context).edit().putBoolean("auto_next", on).apply()

    /** 帮影牛补全资料（空闲时取豆瓣详情，见 Collector）。 */
    fun contribute(context: Context) = prefs(context).getBoolean("contribute", true)
    fun setContribute(context: Context, on: Boolean) = prefs(context).edit().putBoolean("contribute", on).apply()

    /** 同时下载多段：播放时把后面几段视频也同时下（见 SegmentPrefetcher），资源站回应慢时能快好几倍。 */
    fun parallelSegments(context: Context) = prefs(context).getBoolean("parallel_segments", true)
    fun setParallelSegments(context: Context, on: Boolean) = prefs(context).edit().putBoolean("parallel_segments", on).apply()

    fun audioTrackSpeedDefault() = Build.VERSION.SDK_INT <= Build.VERSION_CODES.N_MR1

    /** 把倍速音频时间拉伸交给系统 AudioTrack：Android 7 及以下老盒子默认开启，新系统默认关闭。 */
    fun audioTrackSpeed(context: Context) = prefs(context).getBoolean("audio_track_speed", audioTrackSpeedDefault())
    fun setAudioTrackSpeed(context: Context, on: Boolean) = prefs(context).edit().putBoolean("audio_track_speed", on).apply()

    /** 画面比例：0 适应，1 填充裁剪，2 拉伸铺满。 */
    fun aspectMode(context: Context) = prefs(context).getInt("aspect_mode", 0).coerceIn(0, 2)
    fun setAspectMode(context: Context, mode: Int) = prefs(context).edit().putInt("aspect_mode", mode.coerceIn(0, 2)).apply()

    /** 优先软件解码（部分老盒子硬解花屏/绿屏/黑屏有声音时开启）。 */
    fun softwareDecoder(context: Context) = prefs(context).getBoolean("software_decoder", false)
    fun setSoftwareDecoder(context: Context, on: Boolean) = prefs(context).edit().putBoolean("software_decoder", on).apply()
}
