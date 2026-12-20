package com.moovie.tv.data

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap

/**
 * 线路速度的本机记录（只存在这台电视上，不上报）：
 * - hosts：视频服务器 → 实测或试下的倍速（3 天内有效）；
 * - map：播放清单所在的服务器 → 视频实际放在哪台服务器上（下次不用读清单就能查到速度）；
 * - serial：不让同时下几段的视频服务器 → 到什么时候为止（记一周，之后再试）。
 */
object SpeedStore {
    // 写的几个方法都 @Synchronized：试下在后台线程、播放实测在主线程，同时合并同一台服务器的记录会丢掉一次
    private const val NAME = "linespeed"
    private const val BLOCK_MS = 7 * 24 * 3600 * 1000L
    private const val MAP_TTL_MS = 30 * 24 * 3600 * 1000L

    private val hosts = ConcurrentHashMap<String, LineSpeed.Record>()
    private val segOf = ConcurrentHashMap<String, String>()
    private val segAt = ConcurrentHashMap<String, Long>()
    private val serial = ConcurrentHashMap<String, Long>()
    @Volatile private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs != null) return
            val p = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            for (row in p.getString("hosts", "").orEmpty().lineSequence()) {
                val f = row.split('\t')
                // 第 4 列：1 是实测、0 是试下；0.4.0 存的没有这一列，当作试下（那时实测和试下混在一起）
                if (f.size >= 3) { val r = LineSpeed.Record(f[1].toDoubleOrNull() ?: 0.0, f[2].toLongOrNull() ?: 0L, f.getOrNull(3) == "1"); if (LineSpeed.fresh(r, now) > 0) hosts[f[0]] = r }
            }
            for (row in p.getString("map", "").orEmpty().lineSequence()) {
                val f = row.split('\t')
                if (f.size == 3) { val at = f[2].toLongOrNull() ?: 0L; if (now - at < MAP_TTL_MS) { segOf[f[0]] = f[1]; segAt[f[0]] = at } }
            }
            for (row in p.getString("serial", "").orEmpty().lineSequence()) {
                val f = row.split('\t')
                if (f.size == 2) { val until = f[1].toLongOrNull() ?: 0L; if (until > now) serial[f[0]] = until }
            }
            prefs = p
        }
    }

    @Synchronized
    private fun save() {
        val p = prefs ?: return
        p.edit()
            .putString("hosts", hosts.entries.joinToString("\n") { "${it.key}\t${it.value.ratio}\t${it.value.at}\t${if (it.value.live) 1 else 0}" })
            .putString("map", segOf.entries.joinToString("\n") { "${it.key}\t${it.value}\t${segAt[it.key] ?: 0}" })
            .putString("serial", serial.entries.joinToString("\n") { "${it.key}\t${it.value}" })
            .apply()
    }

    /** 记住"这个清单地址的视频放在哪台服务器上"。 */
    @Synchronized
    fun noteHost(playlistUrl: String, segmentHost: String) {
        val from = LineSpeed.hostOf(playlistUrl)
        if (from.isEmpty() || segmentHost.isEmpty() || segOf[from] == segmentHost) return
        segOf[from] = segmentHost
        segAt[from] = System.currentTimeMillis()
        save()
    }

    /** 记一次测量。live：播放时边播边量的实测（true）还是试下（false），实测比试下可信，见 LineSpeed.merge。 */
    @Synchronized
    fun record(segmentHost: String, ratio: Double, playlistUrl: String = "", live: Boolean = true) {
        if (segmentHost.isEmpty() || ratio <= 0) return
        LineSpeed.merge(hosts[segmentHost], ratio, System.currentTimeMillis(), live)?.let { hosts[segmentHost] = it }
        if (playlistUrl.isNotEmpty()) noteHost(playlistUrl, segmentHost)
        save()
    }

    /** 视频服务器：检查过就用检查到的，否则用记下的对应关系，都没有就是清单所在的服务器。 */
    fun segmentHostFor(url: String): String {
        LineCheck.cached(url)?.host?.takeIf { it.isNotEmpty() }?.let { return it }
        val from = LineSpeed.hostOf(url)
        return segOf[from] ?: from
    }

    /** 一条线路已知的倍速（3 天内的实测或试下），不知道是 0。 */
    fun ratioFor(url: String): Double = LineSpeed.fresh(hosts[segmentHostFor(url)], System.currentTimeMillis())

    fun parallelAllowed(host: String) = (serial[host] ?: 0L) <= System.currentTimeMillis()

    @Synchronized
    fun blockParallel(host: String) {
        if (host.isEmpty()) return
        serial[host] = System.currentTimeMillis() + BLOCK_MS
        save()
    }

    @Synchronized
    fun clear() {
        hosts.clear()
        segOf.clear()
        segAt.clear()
        serial.clear()
        prefs?.edit()?.clear()?.apply()
    }
}
