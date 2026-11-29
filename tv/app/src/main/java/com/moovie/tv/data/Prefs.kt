package com.moovie.tv.data

import android.content.Context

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

    /** 实验：把倍速音频时间拉伸交给系统 AudioTrack（部分盒子可能更稳或更省 CPU）。 */
    fun audioTrackSpeed(context: Context) = prefs(context).getBoolean("audio_track_speed", false)
    fun setAudioTrackSpeed(context: Context, on: Boolean) = prefs(context).edit().putBoolean("audio_track_speed", on).apply()
}
