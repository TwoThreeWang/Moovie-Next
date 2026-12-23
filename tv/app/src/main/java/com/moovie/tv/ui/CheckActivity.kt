package com.moovie.tv.ui

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.BuildConfig
import com.moovie.tv.R
import com.moovie.tv.data.Cms
import com.moovie.tv.data.Config
import com.moovie.tv.data.Repo
import com.moovie.tv.metrics.Metrics
import com.moovie.tv.net.Net
import com.moovie.tv.net.NetError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * README 3.1 的第二项：实测站点域名、图片、资源站接口和播放源在 Android 6 上的 TLS 连通性。
 * 每一项都记下 TLS 版本、证书链顶端是哪张根证书、耗时；失败的翻译成能看懂的原因。
 * 结果同时写到 files/metrics/check-时间.txt，可以 adb pull 出来。
 */
class CheckActivity : BaseActivity() {
    private lateinit var list: LinearLayout
    private var running = false
    private val report = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_check)
        list = findViewById(R.id.list)
        findViewById<TextView>(R.id.btnRun).setOnClickListener { run() }
        if (Config.current == null) Config.load(this)
        run()
    }

    private fun device(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val clock = if (NetError.clockIsWrong()) "  ⚠ 盒子时间早于这个安装包的构建时间（${fmt.format(Date(BuildConfig.BUILD_TIME))}），时间一定不对" else ""
        return "Moovie TV ${BuildConfig.VERSION_NAME} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）· ${Build.HARDWARE}\n" +
            "TLS：${Net.tlsProvider} · 内置根证书 ISRG Root X1 / X2 · 盒子时间 ${fmt.format(Date())}$clock"
    }

    private fun run() {
        if (running) return
        running = true
        list.removeAllViews()
        report.setLength(0)
        val dev = device()
        findViewById<TextView>(R.id.device).text = dev
        report.append(dev).append("\n\n")
        lifecycleScope.launch {
            val config = Config.current
            val targets = mutableListOf<Pair<String, String>>()
            targets += "Moovie 站点" to "${config?.site ?: BuildConfig.SITE_URL}/healthz"
            targets += "Let's Encrypt 测试页（只认 ISRG Root X1）" to "https://valid-isrgrootx1.letsencrypt.org/"
            config?.sources?.forEach { targets += "资源站 · ${it.name}" to (Cms.latestUrl(it.api)?.toString() ?: it.api) }
            targets += "豆瓣移动版" to "https://m.douban.com/"
            targets += "豆瓣图片" to "https://img1.doubanio.com/"
            // 拿一部片子的海报和第一集播放地址
            val sample = config?.sources?.firstNotNullOfOrNull { s -> runCatching { Repo.latest(s).firstOrNull() }.getOrNull() }
            if (sample != null) {
                if (sample.pic.isNotEmpty()) targets += "海报图片 · ${sample.name}" to sample.pic
                targets += "播放地址 · ${sample.name} ${sample.lines[0].episodes[0].label}" to sample.lines[0].episodes[0].url
            }
            var ok = 0
            for ((name, url) in targets) {
                val row = addRow("…  $name", url)
                val result = probe(url)
                if (result.first) ok++
                row.text = "${if (result.first) "✓" else "✕"}  $name\n$url\n${result.second}"
                row.setTextColor(if (result.first) Color.parseColor("#FFF5F5F7") else Color.parseColor("#FFFF6B61"))
                report.append(row.text).append("\n\n")
            }
            val summary = "$ok / ${targets.size} 项通过"
            addRow(summary, "").setTextColor(Color.parseColor(if (ok == targets.size) "#FF30D158" else "#FFFFCC4D"))
            report.append(summary).append("\n")
            Metrics.event("check", summary)
            save()
            running = false
        }
    }

    /** 返回（是否连通，说明）。HTTP 4xx 也算连通：TLS 握手已经成功了。 */
    private suspend fun probe(url: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val parsed = url.toHttpUrlOrNull() ?: return@withContext false to "地址不对"
        val started = SystemClock.uptimeMillis()
        try {
            val request = Request.Builder().url(parsed).header("Range", "bytes=0-2047").build()
            Net.client.newCall(request).execute().use { response ->
                val ms = SystemClock.uptimeMillis() - started
                val hs = response.handshake
                val tls = if (hs != null) {
                    val top = hs.peerCertificates.lastOrNull() as? X509Certificate
                    val root = top?.issuerX500Principal?.name?.substringAfter("CN=")?.substringBefore(",") ?: "?"
                    "${hs.tlsVersion.javaName} · ${hs.cipherSuite.javaName.removePrefix("TLS_")} · 根证书 $root"
                } else "明文 HTTP"
                true to "HTTP ${response.code} · $tls · ${ms}ms"
            }
        } catch (e: Exception) {
            val info = NetError.describe(e)
            false to "${info.text}（${e.javaClass.simpleName}: ${e.message?.take(120) ?: ""}）"
        }
    }

    private fun addRow(title: String, sub: String): TextView {
        val density = resources.displayMetrics.density
        val tv = TextView(this).apply {
            text = if (sub.isEmpty()) title else "$title\n$sub"
            textSize = 12f
            setTextColor(Color.parseColor("#ADF5F5F7"))
            setLineSpacing(3 * density, 1f)
            setBackgroundResource(R.drawable.bg_row)
            val pad = (12 * density).toInt()
            setPadding(pad, (8 * density).toInt(), pad, (8 * density).toInt())
            isFocusable = true // 能获得焦点，遥控器上下键才能滚动
        }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = (6 * density).toInt()
        list.addView(tv, lp)
        return tv
    }

    private fun save() {
        val dir = getExternalFilesDir("metrics") ?: return
        val name = "check-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        runCatching { File(dir, name).writeText(report.toString()) }
        toast("结果已保存到 files/metrics/$name")
    }
}
