package com.moovie.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.TextView
import com.moovie.tv.R
import com.moovie.tv.net.NetError
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 整屏出错页（设计稿 error.html）：断网、盒子时间不对、服务器出错。
 * 「重试」回到出错前的页面重新读；盒子时间不对时直接带到系统的日期设置。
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_message)
        val kind = intent.getStringExtra(EXTRA_KIND) ?: "offline"
        val detail = intent.getStringExtra(EXTRA_TEXT) ?: ""
        val title = findViewById<TextView>(R.id.title)
        val body = findViewById<TextView>(R.id.body)
        val primary = findViewById<TextView>(R.id.btnPrimary)
        val secondary = findViewById<TextView>(R.id.btnSecondary)
        findViewById<TextView>(R.id.detail).text = detail
        when (kind) {
            "clock" -> {
                findViewById<TextView>(R.id.kicker).text = "盒子时间 " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
                title.text = "盒子的时间不对"
                body.text = "时间不对时，安全连接会被当成证书过期，所以连不上影牛。到系统设置里打开「自动确定日期和时间」，或者手动改成现在的时间，再回来重试。"
                primary.text = "去设置时间"
                primary.setOnClickListener { runCatching { startActivity(Intent(Settings.ACTION_DATE_SETTINGS)) }.onFailure { toast("打不开系统设置，请用遥控器到设置里改") } }
            }
            "server" -> {
                findViewById<TextView>(R.id.kicker).text = "影牛服务器"
                title.text = "服务器出了点问题"
                body.text = "不是你这边的问题。一般过几分钟就好，可以稍后重试。"
                primary.text = "重试"
                primary.setOnClickListener { finish() }
            }
            else -> {
                findViewById<TextView>(R.id.kicker).text = "网络"
                title.text = "连不上网络"
                body.text = "看看盒子有没有连上 Wi-Fi 或网线；家里其他设备能上网的话，可以打开「连通性自检」看是哪一步不通。"
                primary.text = "重试"
                primary.setOnClickListener { finish() }
            }
        }
        secondary.text = "连通性自检"
        secondary.setOnClickListener { startActivity(Intent(this, CheckActivity::class.java)) }
        primary.requestFocus()
    }
}
