package com.moovie.tv.ui

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.BuildConfig
import com.moovie.tv.R
import com.moovie.tv.data.Account
import com.moovie.tv.data.Collector
import com.moovie.tv.data.Config
import com.moovie.tv.data.Prefs
import com.moovie.tv.data.Updater
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 我的：账号、播放源、播放设置、关于与更新（设计稿 me.html 的四个分页）。 */
class MeActivity : BaseActivity() {
    private lateinit var panel: LinearLayout
    private lateinit var tabs: LinearLayout
    private var current = -1
    private val names = listOf("账号", "播放源", "播放设置", "关于与更新")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_me)
        panel = findViewById(R.id.panel)
        tabs = findViewById(R.id.tabs)
        findViewById<TextView>(R.id.name).text = Account.userName.ifEmpty { "已登录" }
        val density = resources.displayMetrics.density
        names.forEachIndexed { i, name ->
            tabs.addView(TextView(this).apply {
                text = name
                setTextAppearance(R.style.Pill)
                setBackgroundResource(R.drawable.bg_pill)
                setTextColor(resources.getColorStateList(R.color.pill_text, theme))
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((18 * density).toInt(), 0, (18 * density).toInt(), 0)
                isFocusable = true
                setOnFocusChangeListener { _, has -> if (has) show(i) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (38 * density).toInt()).apply { bottomMargin = (8 * density).toInt() })
        }
        tabs.getChildAt(0).requestFocus()
        show(0)
        // 返回键：焦点在右边内容里时先回到左边的菜单，在菜单上才退出这一页
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                var v: android.view.View? = currentFocus
                while (v != null && v !== panel) v = v.parent as? android.view.View
                if (v != null && current >= 0) tabs.getChildAt(current).requestFocus() else finish()
            }
        })
    }

    private fun show(index: Int) {
        if (index == current) return
        current = index
        panel.removeAllViews()
        when (index) {
            0 -> account()
            1 -> sources()
            2 -> playback()
            else -> about()
        }
    }

    // ---------------- 内容 ----------------

    private fun title(text: String) = panel.addView(TextView(this).apply { this.text = text; setTextAppearance(R.style.Text); textSize = 20f; paint.isFakeBoldText = true })

    private fun line(text: String, dim: Boolean = true): TextView {
        val view = TextView(this).apply {
            this.text = text
            setTextAppearance(if (dim) R.style.Text_Dim else R.style.Text)
            setLineSpacing(4 * resources.displayMetrics.density, 1f)
        }
        panel.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (10 * resources.displayMetrics.density).toInt()
        })
        return view
    }

    private fun button(text: String, onClick: (TextView) -> Unit): TextView {
        val density = resources.displayMetrics.density
        val view = TextView(this).apply {
            this.text = text
            setTextAppearance(R.style.Pill)
            setBackgroundResource(R.drawable.bg_pill)
            setTextColor(resources.getColorStateList(R.color.pill_text, theme))
            gravity = android.view.Gravity.CENTER
            setPadding((20 * density).toInt(), 0, (20 * density).toInt(), 0)
            isFocusable = true
            setOnClickListener { onClick(this) }
        }
        panel.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (38 * density).toInt()).apply { topMargin = (16 * density).toInt() })
        return view
    }

    private fun account() {
        title("账号")
        line("已登录：${Account.userName}", dim = false)
        line("这台电视用的是扫码时手机交给它的一个单独凭证，不是你的密码。改密码、在网页「设置 → 电视」里退出所有电视，都会让它失效。")
        var armedAt = 0L
        button("退出登录") { b ->
            // 退出以后要重新扫码，按两次才退，免得手滑
            val now = android.os.SystemClock.uptimeMillis()
            if (now - armedAt > 3000) { armedAt = now; b.text = "再按一次 OK 确认退出"; b.postDelayed({ b.text = "退出登录" }, 3000); return@button }
            lifecycleScope.launch {
                TvApi.logout()
                Account.clear(this@MeActivity)
                startActivity(Intent(this@MeActivity, PairActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
            }
        }
    }

    private fun sources() {
        title("播放源")
        val list = Account.sources
        if (list.isEmpty()) {
            line("还没有播放源：在手机网页的「设置 → 播放源」添加订阅后，在「账号」里退出，再重新扫码。", dim = false)
            return
        }
        line("共 ${list.size} 个资源站：", dim = false)
        line(list.take(12).joinToString("、") { it.name } + if (list.size > 12) " 等" else "")
        val at = Account.refreshedAt(this)
        val status = line(if (at > 0) "上次从订阅地址更新：" + SimpleDateFormat("M 月 d 日 HH:mm", Locale.CHINA).format(Date(at)) else "扫码时从手机同步过来的。")
        line("网页上改了订阅，电视每 6 小时会自己更新一次（只认标准 JSON 订阅；TVBox 之类的格式要重新扫码）。播放源在手机上加密后交给电视，影牛服务器看不到订阅地址。")
        button("立即更新") { b ->
            b.isEnabled = false
            status.text = "正在读取订阅…"
            lifecycleScope.launch {
                val ok = Account.refreshSubscription(this@MeActivity, force = true)
                if (ok) Config.load(this@MeActivity)
                status.text = if (ok) "已更新：现在有 ${Account.sources.size} 个资源站" else "没更新成功：订阅地址打不开，或者不是标准 JSON 格式。继续用原来的。"
                b.isEnabled = true
            }
        }
    }

    /** 开关行（设计稿 me.html）：左边名称和说明，右边一个开关；按 OK 切换。 */
    private fun toggle(label: String, get: () -> Boolean, set: (Boolean) -> Unit, note: String) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val knob = android.view.View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(0xFFFFFFFF.toInt()) }
        }
        val track = android.widget.FrameLayout(this).apply { setPadding(dp(2), dp(2), dp(2), dp(2)); addView(knob, android.widget.FrameLayout.LayoutParams(dp(18), dp(18))) }
        fun render() {
            val on = get()
            track.background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(11).toFloat(); setColor(if (on) 0xFF30D158.toInt() else 0xFF48484F.toInt()) }
            (knob.layoutParams as android.widget.FrameLayout.LayoutParams).gravity = if (on) android.view.Gravity.END else android.view.Gravity.START
            knob.requestLayout()
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_row)
            setPadding(dp(16), dp(11), dp(16), dp(11))
            isFocusable = true
            isClickable = true
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply { text = label; setTextAppearance(R.style.Text); textSize = 14f; paint.isFakeBoldText = true })
                addView(TextView(context).apply { text = note; setTextAppearance(R.style.Text_Dim); textSize = 11f; setLineSpacing(3 * density, 1f) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(track, LinearLayout.LayoutParams(dp(40), dp(22)).apply { marginStart = dp(16) })
            setOnClickListener { set(!get()); render() }
        }
        render()
        panel.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
    }

    private fun playback() {
        title("播放设置")
        toggle("自动跳过广告", { Prefs.adSkip(this) }, { Prefs.setAdSkip(this, it) },
            "大家确认过的广告片段自动跳过，按 OK 可以撤销。还没人确认的会问你一句。")
        toggle("自动播放下一集", { Prefs.autoNext(this) }, { Prefs.setAutoNext(this, it) },
            "一集播完倒数 5 秒播下一集，按 ← 取消。")
        toggle("同时下载多段", { Prefs.parallelSegments(this) }, { Prefs.setParallelSegments(this, it) },
            "播放时把后面几段视频也同时下载，资源站回应慢时能快好几倍、少卡。不支持的线路会自动退回一段一段下；个别盒子或线路不正常时可以关掉，改完下次开播生效。")
        val (today, total) = Collector.stats(this)
        val paused = Collector.pausedUntil(this).takeIf { it > 0 }
            ?.let { "豆瓣让歇一会儿，${java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(java.util.Date(it))} 以后继续。" } ?: ""
        toggle("空闲时帮影牛补全资料", { Prefs.contribute(this) }, { Prefs.setContribute(this, it) },
            "遥控器 2 分钟没动时（播放中要已经稳定播放 1 分钟），慢慢从豆瓣取几部作品的资料交给影牛，一按键、一缓冲就停（每天最多 60 部，豆瓣一拒绝就停）。今天 $today 部，一共 $total 部。$paused")
        toggle("系统音频变速", { Prefs.audioTrackSpeed(this) }, { Prefs.setAudioTrackSpeed(this, it) },
            "把倍速时的音频拉伸交给系统 AudioTrack（老盒子开启后能减少倍速卡顿，个别设备若出现破音可关闭）。Android 7 及以下默认开启，Android 8+ 默认关闭，改完下次开播生效。")
    }

    private fun about() {
        title("关于与更新")
        line("Moovie 电视版 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）", dim = false)
        line("连接的站点：${BuildConfig.SITE_URL.removePrefix("https://")}")
        val initial = Updater.latest?.takeIf { it.newer }?.let { "有新版本 ${it.versionName}" } ?: ""
        val status = line(initial)
        button("检查更新") { b ->
            b.isEnabled = false
            status.text = "正在检查…"
            lifecycleScope.launch {
                val release = Updater.check()
                b.isEnabled = true
                when {
                    release == null -> status.text = "没查到更新信息（网络不通，或者服务器没发布安装包）"
                    !release.newer -> status.text = "已经是最新版"
                    else -> { status.text = "有新版本 ${release.versionName}"; startActivity(UpdateActivity.intent(this@MeActivity, release)) }
                }
            }
        }
        button("连通性自检") { startActivity(Intent(this, CheckActivity::class.java)) }
    }

}
