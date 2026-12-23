package com.moovie.tv.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.moovie.tv.BuildConfig
import com.moovie.tv.R
import com.moovie.tv.data.Account
import com.moovie.tv.data.Collector
import com.moovie.tv.data.Config
import com.moovie.tv.data.Prefs
import com.moovie.tv.data.PrivateHistory
import com.moovie.tv.data.Progress
import com.moovie.tv.data.SpeedStore
import com.moovie.tv.data.Updater
import com.moovie.tv.net.NetError
import com.moovie.tv.net.PageCache
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 我的：想看、观看历史、收藏片单、账号、播放源、播放设置、关于与更新。 */
class MeActivity : BaseActivity() {
    private lateinit var panel: LinearLayout
    private lateinit var tabs: LinearLayout
    private var current = -1
    private var advancedOpen = false
    private var loadJob: Job? = null
    private var refreshHistory: (() -> Unit)? = null
    private val names = listOf("想看", "观看历史", "收藏片单", "账号", "播放源", "播放设置", "关于与更新")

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
                gravity = Gravity.CENTER_VERTICAL
                setPadding((18 * density).toInt(), 0, (18 * density).toInt(), 0)
                isFocusable = true
                setOnClickListener { show(i) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (36 * density).toInt()).apply { bottomMargin = (7 * density).toInt() })
        }
        tabs.getChildAt(0).requestFocus()
        show(0)
        // 返回键：焦点在右边内容里时先回到左边的菜单，在菜单上才退出这一页
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                var v: View? = currentFocus
                while (v != null && v !== panel) v = v.parent as? View
                if (v != null && current >= 0) tabs.getChildAt(current).requestFocus() else finish()
            }
        })
    }

    private fun show(index: Int) {
        if (index == current) return
        current = index
        loadJob?.cancel()
        refreshHistory = null
        for (i in 0 until tabs.childCount) tabs.getChildAt(i).isSelected = i == index
        panel.removeAllViews()
        when (index) {
            0 -> libraryList("wish", "想看", "还没有标记想看的作品，在手机或网页上标记后会出现在这里。")
            1 -> libraryList("history", "观看历史", "还没有观看记录。")
            2 -> libraryList("favlists", "收藏片单", "还没有收藏片单。")
            3 -> account()
            4 -> sources()
            5 -> playback()
            else -> about()
        }
    }

    override fun onRestart() {
        super.onRestart()
        refreshHistory?.invoke()
    }

    // ---------------- 内容 ----------------

    private fun title(text: String) = panel.addView(TextView(this).apply { this.text = text; setTextAppearance(R.style.Text); textSize = 20f; paint.isFakeBoldText = true })

    private fun line(text: String, dim: Boolean = true, into: LinearLayout = panel): TextView {
        val view = TextView(this).apply {
            this.text = text
            setTextAppearance(if (dim) R.style.Text_Dim else R.style.Text)
            setLineSpacing(4 * resources.displayMetrics.density, 1f)
        }
        into.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (10 * resources.displayMetrics.density).toInt()
        })
        return view
    }

    private fun button(text: String, into: LinearLayout = panel, onClick: (TextView) -> Unit): TextView {
        val density = resources.displayMetrics.density
        val view = TextView(this).apply {
            this.text = text
            setTextAppearance(R.style.Pill)
            setBackgroundResource(R.drawable.bg_pill)
            setTextColor(resources.getColorStateList(R.color.pill_text, theme))
            gravity = Gravity.CENTER
            setPadding((20 * density).toInt(), 0, (20 * density).toInt(), 0)
            isFocusable = true
            setOnClickListener { onClick(this) }
        }
        into.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (38 * density).toInt()).apply { topMargin = (14 * density).toInt() })
        return view
    }

    private fun listRow(primary: String, secondary: String, into: LinearLayout, onClick: () -> Unit) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_row)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            isFocusable = true
            isClickable = true
            addView(TextView(context).apply {
                text = primary
                setTextAppearance(R.style.Text)
                textSize = 14f
                paint.isFakeBoldText = true
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (secondary.isNotEmpty()) {
                addView(TextView(context).apply {
                    text = secondary
                    setTextAppearance(R.style.Text_Dim)
                    textSize = 12f
                    maxLines = 1
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
            }
            setOnClickListener { onClick() }
        }
        into.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    private fun libraryList(kind: String, heading: String, emptyText: String) {
        title(heading)
        val status = line("正在读取…")
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listBox, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = (8 * resources.displayMetrics.density).toInt()
        })
        val navigation = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        panel.addView(navigation)
        val pageSize = 30
        var offset = 0
        var nextOffset = 0
        lateinit var previousButton: TextView
        lateinit var nextButton: TextView

        fun loadPage(target: Int, refresh: Boolean = false) {
            if (loadJob?.isActive == true) return
            val restoreFocus = navigation.hasFocus()
            val focusedRow = if (refresh) listBox.indexOfChild(currentFocus) else -1
            status.visibility = View.VISIBLE
            status.text = "正在读取…"
            previousButton.isEnabled = false
            nextButton.isEnabled = false
            loadJob = lifecycleScope.launch {
                try {
                    val privateRecords = if (kind == "history") {
                        PrivateHistory.sync(this@MeActivity)
                        PrivateHistory.recent(this@MeActivity, includeCompleted = true)
                    } else emptyList()
                    val privatePage = privateRecords.drop(target).take(pageSize)
                    val remoteOffset = (target - privateRecords.size).coerceAtLeast(0)
                    val remoteLimit = pageSize - privatePage.size
                    val page = if (remoteLimit > 0) TvApi.library(kind, remoteOffset, remoteLimit) else null
                    val morePrivate = target + privatePage.size < privateRecords.size
                    val more = if (kind == "history") TvApi.hasMoreHistory(morePrivate, page) else page!!.more
                    listBox.removeAllViews()
                    when (kind) {
                        "wish" -> page!!.items.forEach { card ->
                            val meta = listOfNotNull(card.year.takeIf { it > 0 }?.toString(), card.typeLabel.ifEmpty { null }, card.rating.takeIf { it > 0 }?.let { "%.1f".format(it) }).joinToString(" · ")
                            listRow(card.title, meta, listBox) { startActivity(MediaActivity.intent(this@MeActivity, card)) }
                        }
                        "history" -> {
                            val rows = privatePage.map { it.at to (it as Any) } + page?.resumes.orEmpty().map { it.at to (it as Any) }
                            for ((_, item) in rows.sortedByDescending { it.first }) when (item) {
                                is com.moovie.tv.data.Resume -> listRow(item.name, "${item.episodeLabel} · 看到 ${item.percent}%", listBox) {
                                    lifecycleScope.launch {
                                        val resume = PrivateHistory.resolve(this@MeActivity, item)
                                        if (resume == null) toast("找不到可用的播放源或集数")
                                        else startActivity(PlayerActivity.intent(this@MeActivity, resume.sourceKey, resume.vodId, resume.line, resume.episode, true))
                                    }
                                }
                                is com.moovie.tv.net.RemoteResume -> listRow(item.card.title, "${item.episodeLabel} · 看到 ${item.percent}%", listBox) {
                                    startActivity(MediaActivity.intent(this@MeActivity, item.card, autoPlay = true))
                                }
                            }
                        }
                        else -> page!!.lists.forEach { list ->
                            val meta = if (list.count > 0) "${list.count} 部" else ""
                            listRow(list.title, meta, listBox) { startActivity(ListActivity.intent(this@MeActivity, list.slug, list.title)) }
                        }
                    }
                    val hadPage = offset != target || target > 0
                    offset = target
                    nextOffset = target + listBox.childCount
                    status.text = if (target == 0) emptyText else "没有更多记录"
                    status.visibility = if (listBox.childCount == 0) View.VISIBLE else View.GONE
                    previousButton.visibility = if (offset > 0) View.VISIBLE else View.GONE
                    nextButton.text = "下一页"
                    nextButton.visibility = if (more && listBox.childCount > 0) View.VISIBLE else View.GONE
                    scroll.scrollTo(0, 0)
                    if (hadPage || restoreFocus || navigation.hasFocus() || focusedRow >= 0 || (refresh && currentFocus == null)) {
                        previousButton.isEnabled = true
                        val rowIndex = focusedRow.coerceIn(0, maxOf(0, listBox.childCount - 1))
                        val row = listBox.getChildAt(rowIndex)
                        if (row?.requestFocus() != true &&
                            !(previousButton.visibility == View.VISIBLE && previousButton.requestFocus())) {
                            tabs.getChildAt(current)?.requestFocus()
                        }
                    }
                } catch (e: SignedOutException) {
                    signedOut()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    status.visibility = View.VISIBLE
                    status.text = "读取失败：${NetError.describe(e).text}"
                    nextOffset = target
                    nextButton.text = "重试"
                    nextButton.visibility = View.VISIBLE
                    nextButton.isEnabled = true
                    if (restoreFocus) nextButton.requestFocus()
                } finally {
                    previousButton.isEnabled = true
                    nextButton.isEnabled = true
                }
            }
        }
        previousButton = button("上一页", navigation) { loadPage((offset - pageSize).coerceAtLeast(0)) }
        nextButton = button("下一页", navigation) { loadPage(nextOffset) }
        previousButton.visibility = View.GONE
        nextButton.visibility = View.GONE
        (nextButton.layoutParams as LinearLayout.LayoutParams).marginStart = (10 * resources.displayMetrics.density).toInt()
        if (kind == "history") {
            refreshHistory = { loadPage(offset, refresh = true) }
            if (Progress.legacyRecords(this).isNotEmpty()) {
                val importButton = button("导入旧记录到当前账号", navigation) { view ->
                    view.isEnabled = false
                    lifecycleScope.launch {
                        try {
                            val count = PrivateHistory.importLegacy(this@MeActivity)
                            toast("已处理 $count 条本机旧记录")
                            loadPage(0, refresh = true)
                        } finally { view.isEnabled = true }
                    }
                }
                importButton.contentDescription = "将本机旧观看记录导入当前登录账号"
            }
        }
        loadPage(0)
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
        val count = line("共 ${list.size} 个资源站：", dim = false)
        val names = line(list.take(12).joinToString("、") { it.name } + if (list.size > 12) " 等" else "")
        val at = Account.refreshedAt(this)
        val status = line(if (at > 0) "上次从订阅地址更新：" + SimpleDateFormat("M 月 d 日 HH:mm", Locale.CHINA).format(Date(at)) else Account.subscriptionProblem ?: "尚未读取账号订阅，点击立即更新。")
        line("电视自动同步账号订阅地址，并定期重新读取订阅内容。")
        button("立即更新") { b ->
            b.isEnabled = false
            status.text = "正在读取订阅…"
            lifecycleScope.launch {
                try {
                    Account.refreshSubscription(this@MeActivity, force = true)
                    Config.load(this@MeActivity)
                    val updated = Account.sources
                    count.text = "共 ${updated.size} 个资源站："
                    names.text = updated.take(12).joinToString("、") { it.name } + if (updated.size > 12) " 等" else ""
                    status.text = Account.subscriptionProblem ?: "已更新：现在有 ${updated.size} 个资源站"
                } finally { b.isEnabled = true }
            }
        }
    }

    /** 开关行（设计稿 me.html）：左边名称和说明，右边一个开关；按 OK 切换。 */
    private fun toggle(label: String, get: () -> Boolean, set: (Boolean) -> Unit, note: String, into: LinearLayout = panel) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val knob = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(0xFFFFFFFF.toInt()) }
        }
        val track = android.widget.FrameLayout(this).apply { setPadding(dp(2), dp(2), dp(2), dp(2)); addView(knob, android.widget.FrameLayout.LayoutParams(dp(18), dp(18))) }
        fun render() {
            val on = get()
            track.background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(11).toFloat(); setColor(if (on) 0xFF30D158.toInt() else 0xFF48484F.toInt()) }
            (knob.layoutParams as android.widget.FrameLayout.LayoutParams).gravity = if (on) Gravity.END else Gravity.START
            knob.requestLayout()
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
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
        into.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
    }

    private fun playback() {
        title("播放设置")
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(box, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        toggle("自动跳过广告", { Prefs.adSkip(this) }, { Prefs.setAdSkip(this, it) },
            "大家确认过的广告片段自动跳过，按 OK 可以撤销。还没人确认的会问你一句。", box)
        toggle("自动播放下一集", { Prefs.autoNext(this) }, { Prefs.setAutoNext(this, it) },
            "一集播完倒数 5 秒播下一集，按 ← 取消。", box)

        val advancedBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (advancedOpen) View.VISIBLE else View.GONE
        }
        button(if (advancedOpen) "收起高级设置" else "高级设置", box) { b ->
            advancedOpen = !advancedOpen
            advancedBox.visibility = if (advancedOpen) View.VISIBLE else View.GONE
            b.text = if (advancedOpen) "收起高级设置" else "高级设置"
        }
        box.addView(advancedBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        toggle("优先软解", { Prefs.softwareDecoder(this) }, { Prefs.setSoftwareDecoder(this, it) },
            "老盒子出现花屏、绿屏或黑屏有声音时开启；可能增加耗电与发热，改完下次开播生效。", advancedBox)
        toggle("同时下载多段", { Prefs.parallelSegments(this) }, { Prefs.setParallelSegments(this, it) },
            "播放时把后面几段视频也同时下载，资源站回应慢时能快好几倍。不支持的线路会自动退回一段一段下，改完下次开播生效。", advancedBox)
        toggle("系统音频变速", { Prefs.audioTrackSpeed(this) }, { Prefs.setAudioTrackSpeed(this, it) },
            "把倍速时的音频拉伸交给系统 AudioTrack（Android 7 及以下默认开启，出现破音可关闭），改完下次开播生效。", advancedBox)
        val (today, total) = Collector.stats(this)
        val paused = Collector.pausedUntil(this).takeIf { it > 0 }
            ?.let { "豆瓣让歇一会儿，${SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(it))} 以后继续。" } ?: ""
        toggle("空闲时帮影牛补全资料", { Prefs.contribute(this) }, { Prefs.setContribute(this, it) },
            "遥控器 2 分钟没动且稳定播放 1 分钟后慢慢补资料，一按键就停。今天 $today 部，累计 $total 部。$paused", advancedBox)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val density = resources.displayMetrics.density
        button("清除缓存", actions) {
            Glide.get(this).clearMemory()
            lifecycleScope.launch {
                try {
                    PageCache.clearPages()
                    withContext(Dispatchers.IO) { Glide.get(this@MeActivity).clearDiskCache() }
                    toast("已清除图片与页面缓存")
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    toast("缓存清除失败，请重试")
                }
            }
        }
        button("重置测速记录", actions) {
            SpeedStore.init(this)
            SpeedStore.clear()
            toast("已重置线路测速记录")
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = (10 * density).toInt()
        }
        box.addView(actions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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
