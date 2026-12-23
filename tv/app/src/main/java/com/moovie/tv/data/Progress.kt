package com.moovie.tv.data

import android.content.Context
import org.json.JSONObject

/** P0 只在本机记进度（不登录）。正式版换成 /api/positions。 */
data class Resume(
    val sourceKey: String, val vodId: String, val name: String, val pic: String,
    val line: Int, val episode: Int, val episodeLabel: String,
    val positionMs: Long, val durationMs: Long, val at: Long, val rid: String = "",
) {
    val key get() = "$sourceKey:$vodId"
    val percent get() = if (durationMs > 0) (positionMs * 100 / durationMs).toInt() else 0
    val leftMinutes get() = ((durationMs - positionMs).coerceAtLeast(0) / 60000).toInt()
}

object Progress {
    private const val PREFS = "progress"

    fun save(context: Context, r: Resume, vod: Vod? = null) {
        if (Account.signedIn) { if (vod != null) PrivateHistory.save(context, vod, r); return }
        val json = JSONObject()
            .put("s", r.sourceKey).put("v", r.vodId).put("n", r.name).put("p", r.pic)
            .put("l", r.line).put("e", r.episode).put("el", r.episodeLabel)
            .put("pos", r.positionMs).put("dur", r.durationMs).put("at", r.at)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(r.key, json.toString()).apply()
    }

    fun get(context: Context, vod: Vod): Resume? = if (Account.signedIn) PrivateHistory.get(context, vod) else get(context, vod.key)

    fun get(context: Context, key: String): Resume? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, null)?.let(::decode)

    fun remove(context: Context, key: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(key).apply()
    }

    /** Older releases stored these without an account ID. Only import on explicit user action. */
    fun legacyRecords(context: Context): List<Resume> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.values
            .mapNotNull { (it as? String)?.let(::decode) }.sortedByDescending { it.at }

    /** 继续观看：最近 10 条，看完 95% 以上的不算。 */
    fun recent(context: Context): List<Resume> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.values
            .mapNotNull { (it as? String)?.let(::decode) }
            .filter { it.durationMs <= 0 || it.positionMs < it.durationMs * 0.95 }
            .sortedByDescending { it.at }
            .take(10)

    private fun decode(text: String): Resume? = try {
        val o = JSONObject(text)
        Resume(o.getString("s"), o.getString("v"), o.getString("n"), o.optString("p"),
            o.optInt("l"), o.optInt("e"), o.optString("el"), o.optLong("pos"), o.optLong("dur"), o.optLong("at"))
    } catch (e: Exception) { null }
}
