package com.moovie.tv.metrics

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.moovie.tv.BuildConfig
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * P0 验收指标（README 3.1）：
 *   - 内存曲线：每 10 秒记一次 PSS / Java 堆 / Native 堆
 *   - 遥控器响应：按方向键到下一次画面绘制的时间（p50 / p95）
 *   - 首帧起播时间：播放器里记
 * 写到 /sdcard/Android/data/com.moovie.tv/files/metrics/ 下的 CSV，用 adb pull 拿出来画曲线。
 */
object Metrics {
    private const val SAMPLE_MS = 10_000L
    // 采样放在后台线程：读 PSS 在老盒子上要几十毫秒，放主线程会把按键响应测歪
    private val worker = HandlerThread("metrics").apply { start() }
    private val bg = Handler(worker.looper)
    private var writer: FileWriter? = null
    private val startedAt = SystemClock.uptimeMillis()

    var screen: String = "-"
        private set
    var file: File? = null
        private set

    // 按键响应（只在主线程读写，percentile 从后台读时加锁）
    private val latencies = ArrayList<Long>()
    private var pendingKeyAt = 0L

    /** 最近一次采样，给界面角落的调试信息用。 */
    var lastPssMb = 0
        private set

    fun start(app: Application) {
        val dir = app.getExternalFilesDir("metrics")
        if (dir != null) {
            val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val f = File(dir, "metrics-$name.csv")
            file = f
            writer = FileWriter(f, true).apply {
                write("# Moovie TV ${BuildConfig.VERSION_NAME} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · ${Build.HARDWARE}\n")
                write("t_s,screen,pss_mb,java_mb,native_mb,event,value\n")
                flush()
            }
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) { screen = activity.javaClass.simpleName.removeSuffix("Activity"); event("screen", screen) }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        bg.post(sampler)
    }

    private val sampler = object : Runnable {
        override fun run() {
            row("", "")
            if (percentile(50) > 0) {
                row("key_p50_ms", percentile(50).toString())
                row("key_p95_ms", percentile(95).toString())
            }
            bg.postDelayed(this, SAMPLE_MS)
        }
    }

    fun event(name: String, value: String) { bg.post { row(name, value) } }

    @Synchronized
    private fun row(event: String, value: String) {
        val w = writer ?: return
        // 不用 ActivityManager.getProcessMemoryInfo：Android 10 起对普通应用 5 分钟内返回同一个缓存值
        val pss = Debug.getPss() // KB，本进程实时值
        lastPssMb = (pss / 1024).toInt()
        val rt = Runtime.getRuntime()
        val java = (rt.totalMemory() - rt.freeMemory()) / 1048576
        val native = Debug.getNativeHeapAllocatedSize() / 1048576
        val t = (SystemClock.uptimeMillis() - startedAt) / 1000
        try {
            w.write("$t,$screen,$lastPssMb,$java,$native,$event,${value.replace(',', ' ')}\n")
            w.flush()
        } catch (_: Exception) {
        }
    }

    // ---- 遥控器响应：BaseActivity 在按方向键时调用 onKey，在每次绘制时调用 onDraw ----
    // 按了键但画面没变（比如在行首按 ←）时不会有对应的绘制，下一次绘制可能是 2 秒后的时钟刷新。
    // 超过 1 秒还没画的按键当作「没有引起画面变化」丢掉，免得 p95 被这种情况拉高。
    private const val NO_DRAW_MS = 1000L

    fun onKey(eventTime: Long) {
        if (pendingKeyAt == 0L || eventTime - pendingKeyAt > NO_DRAW_MS) pendingKeyAt = eventTime
    }

    fun onDraw() {
        if (pendingKeyAt == 0L) return
        val ms = SystemClock.uptimeMillis() - pendingKeyAt
        pendingKeyAt = 0L
        if (ms in 0..NO_DRAW_MS) synchronized(latencies) {
            latencies += ms
            if (latencies.size > 500) latencies.subList(0, 100).clear()
        }
    }

    fun percentile(p: Int): Long {
        val sorted = synchronized(latencies) { latencies.sorted() }
        if (sorted.isEmpty()) return 0
        return sorted[((sorted.size - 1) * p / 100.0).toInt()]
    }

    fun summary(): String = "内存 ${lastPssMb}MB · 按键 p50 ${percentile(50)}ms / p95 ${percentile(95)}ms"
}
