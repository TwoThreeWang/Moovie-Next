package com.moovie.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.BuildConfig
import com.moovie.tv.R
import com.moovie.tv.net.Net
import com.moovie.tv.net.NetError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 整屏出错页（设计稿 error.html）：断网、盒子时间不对、服务器出错。
 * 不用一直按重试：断网、时间不对时每 10 秒、服务器出错时每 60 秒自己试一次，通了就回到出错前的页面重新读。
 * 底下一行小字是错误原因和系统、版本，打电话问人的时候能照着念。
 */
class ErrorActivity : BaseActivity() {
    companion object {
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_TEXT = "text"

        fun intent(context: Context, error: Throwable): Intent {
            val info = NetError.describe(error)
            val kind = when {
                info.kind == NetError.Kind.CLOCK || NetError.clockIsWrong() -> "clock"
                info.kind == NetError.Kind.HTTP -> "server"
                else -> "offline"
            }
            return Intent(context, ErrorActivity::class.java).putExtra(EXTRA_KIND, kind).putExtra(EXTRA_TEXT, info.text)
        }
    }

    private val ui = Handler(Looper.getMainLooper())
    private var kind = "offline"
    private var interval = 10
    private var left = 10
    private var probing = false
    private lateinit var auto: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_message)
        kind = intent.getStringExtra(EXTRA_KIND) ?: "offline"
        val detail = intent.getStringExtra(EXTRA_TEXT) ?: ""
        val title = findViewById<TextView>(R.id.title)
        val body = findViewById<TextView>(R.id.body)
        val primary = findViewById<TextView>(R.id.btnPrimary)
        val secondary = findViewById<TextView>(R.id.btnSecondary)
        val third = findViewById<TextView>(R.id.btnThird)
        auto = findViewById(R.id.auto)
        findViewById<TextView>(R.id.detail).text = listOf(detail, "Android ${Build.VERSION.RELEASE}", "Moovie 电视版 ${BuildConfig.VERSION_NAME}")
            .filter { it.isNotEmpty() }.joinToString(" · ")
        val check = { startActivity(Intent(this, CheckActivity::class.java)) }
        when (kind) {
            "clock" -> {
                findViewById<TextView>(R.id.kicker).text = "安全连接失败 · 盒子时间 " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
                title.text = "盒子的时间不对"
                body.text = "时间不对时，安全连接会被当成证书过期，所以连不上影牛。很多盒子断电后时间会被重置，到系统设置里打开「自动确定日期和时间」就好了。改好回来会自动重试。"
                primary.text = "打开日期和时间设置"
                primary.setOnClickListener { openSettings(Settings.ACTION_DATE_SETTINGS) }
                secondary.text = "重试"
                secondary.setOnClickListener { finish() }
            }
            "server" -> {
                interval = 60
                findViewById<TextView>(R.id.kicker).text = "影牛服务器"
                title.text = "服务器出了点问题"
                body.text = "不是你这边的问题，一般过几分钟就好。这一页会每分钟自己试一次，好了就回到首页。"
                primary.text = "重试"
                primary.setOnClickListener { finish() }
                secondary.text = "连通性自检"
                secondary.setOnClickListener { check() }
            }
            else -> {
                findViewById<TextView>(R.id.kicker).text = "没有网络"
                title.text = "盒子没有连上网"
                body.text = "检查网线有没有插好，或者 Wi-Fi 是不是断了。路由器重启后，大约要等一分钟才能连上。家里其他设备能上网的话，打开「连通性自检」看是哪一步不通。"
                primary.text = "重试"
                primary.setOnClickListener { finish() }
                secondary.text = "打开网络设置"
                secondary.setOnClickListener { openSettings(Settings.ACTION_WIRELESS_SETTINGS) }
                third.text = "连通性自检"
                third.visibility = View.VISIBLE
                third.setOnClickListener { check() }
            }
        }
        primary.requestFocus()
        auto.visibility = View.VISIBLE
        left = interval
    }

    private var fromSettings = false

    private fun openSettings(action: String) {
        fromSettings = true
        runCatching { startActivity(Intent(action)) }
            .recoverCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            .onFailure { toast("打不开系统设置，请用遥控器到设置里改") }
    }

    override fun onResume() {
        super.onResume()
        if (fromSettings) { fromSettings = false; left = 1 } // 从系统设置回来，马上试一次
        ui.removeCallbacks(tick)
        ui.post(tick)
    }

    override fun onPause() {
        ui.removeCallbacks(tick)
        super.onPause()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!probing) {
                left--
                if (left <= 0) probe() else auto.text = "$left 秒后自动重试"
            }
            ui.postDelayed(this, 1000)
        }
    }

    /** 试着连一下影牛：连上了（服务器出错时要求不再 5xx）就关掉这一页，回到出错前的页面重新读。 */
    private fun probe() {
        probing = true
        auto.text = "正在重试…"
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val request = Request.Builder().url(BuildConfig.SITE_URL + "/api/tv/version").build()
                    Net.client.newCall(request).execute().use { it.code < 500 }
                }.getOrDefault(false)
            }
            probing = false
            if (ok) { finish(); return@launch }
            left = interval
            auto.text = "还是连不上，$left 秒后再试"
        }
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
