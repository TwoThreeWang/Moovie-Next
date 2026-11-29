package com.moovie.tv.ui

import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomViewTarget
import com.bumptech.glide.request.transition.Transition
import com.moovie.tv.R
import com.moovie.tv.data.Account
import com.moovie.tv.data.Config
import com.moovie.tv.data.Progress
import com.moovie.tv.data.Repo
import com.moovie.tv.data.Resume
import com.moovie.tv.data.Vod
import com.moovie.tv.metrics.Metrics
import com.moovie.tv.net.Card
import com.moovie.tv.net.ListSummary
import com.moovie.tv.net.NetError
import com.moovie.tv.net.RemoteResume
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 一行内容：海报行，或者横版卡片行（继续观看、片单）。key 为 resume 的是继续观看。 */
class Row(val title: String, val wide: Boolean, val items: MutableList<Any>, val key: String = "")

class HomeActivity : BaseActivity() {
    private lateinit var rows: VerticalGridView
    private lateinit var kicker: TextView
    private lateinit var title: TextView
    private lateinit var meta: TextView
    private lateinit var summary: TextView
    private lateinit var status: TextView
    private lateinit var clock: TextView
    private lateinit var debug: TextView
    private lateinit var backdrop: Backdrop

    private val data = mutableListOf<Row>()
    private val ui = Handler(Looper.getMainLooper())
    private var backPressedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val problem = Config.load(this)
        if (problem != null) {
            // 没登录、也没推测试配置：去扫码登录；其他情况（登录了但没有播放源、配置文件不对）去说明页
            val next = if (!Account.signedIn && !Config.hasTestFile(this)) Intent(this, PairActivity::class.java)
            else Intent(this, SetupActivity::class.java).putExtra(SetupActivity.EXTRA_PROBLEM, problem)
            startActivity(next)
            finish()
            return
        }
        setContentView(R.layout.activity_home)
        rows = findViewById(R.id.rows)
        kicker = findViewById(R.id.kicker)
        title = findViewById(R.id.title)
        meta = findViewById(R.id.meta)
        summary = findViewById(R.id.summary)
        status = findViewById(R.id.status)
        clock = findViewById(R.id.clock)
        debug = findViewById(R.id.debug)
        backdrop = Backdrop(findViewById(R.id.backA), findViewById(R.id.backB))
        findViewById<View>(R.id.btnCheck).setOnClickListener { startActivity(Intent(this, CheckActivity::class.java)) }
        findViewById<View>(R.id.btnSearch).setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        findViewById<View>(R.id.btnMe).setOnClickListener { startActivity(Intent(this, MeActivity::class.java)) }
        // 登录后才有搜索和「我的」；没登录（只推了测试配置）时还是 P0 的样子
        findViewById<View>(R.id.btnSearch).visibility = if (Account.signedIn) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnMe).visibility = if (Account.signedIn) View.VISIBLE else View.GONE

        // 焦点行对齐到内容区顶部
        rows.windowAlignment = BaseGridView.WINDOW_ALIGN_BOTH_EDGE
        rows.windowAlignmentOffset = 0
        rows.windowAlignmentOffsetPercent = 0f
        rows.itemAlignmentOffsetPercent = 0f
        rows.adapter = RowsAdapter()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val now = SystemClock.uptimeMillis()
                if (now - backPressedAt < 2000) finish() else { backPressedAt = now; toast("再按一次返回键退出") }
            }
        })
        load()
        tick.run()
    }

    private fun load() {
        if (Account.signedIn) { loadRemote(); return }
        val config = Config.current ?: return
        status.visibility = View.VISIBLE
        lifecycleScope.launch {
            val started = SystemClock.uptimeMillis()
            // 每个资源站一行「最近更新」，并行去取，单个最多等 10 秒
            val results = config.sources.take(4).map { source ->
                async { source to runCatching { withTimeout(10_000) { Repo.latest(source) } } }
            }.awaitAll()
            Metrics.event("home_load_ms", (SystemClock.uptimeMillis() - started).toString())
            data.clear()
            val recent = Progress.recent(this@HomeActivity)
            if (recent.isNotEmpty()) data += Row("继续观看", true, recent.toMutableList())
            val errors = StringBuilder()
            for ((source, result) in results) {
                result.onSuccess { list -> if (list.isNotEmpty()) data += Row("${source.name} · 最近更新", false, list.toMutableList()) }
                result.onFailure { e ->
                    val info = NetError.describe(e)
                    errors.append("${source.name}：${info.text}\n")
                    Metrics.event("source_error", "${source.key} ${info.kind}")
                }
            }
            rows.adapter?.notifyDataSetChanged()
            if (data.isEmpty()) {
                status.text = "所有资源站都没取到内容：\n$errors\n按 ↑ 到「连通性自检」看是哪一步出了问题。"
                findViewById<View>(R.id.btnCheck).requestFocus()
            } else {
                status.visibility = View.GONE
                if (errors.isNotEmpty()) toast(errors.toString().trim())
                rows.requestFocus()
            }
        }
    }

    /** 登录后的首页：/api/tv/home。 */
    private fun loadRemote() {
        status.visibility = View.VISIBLE
        status.text = "正在读取…"
        lifecycleScope.launch {
            val started = SystemClock.uptimeMillis()
            val home = try {
                TvApi.home()
            } catch (e: SignedOutException) {
                signedOut(); return@launch
            } catch (e: Exception) {
                status.text = "读不到首页：${NetError.describe(e).text}\n按 ↑ 到「连通性自检」看是哪一步出了问题，或者按 OK 重试。"
                findViewById<View>(R.id.btnCheck).apply { requestFocus(); setOnClickListener { loadRemote() } }
                return@launch
            }
            Metrics.event("home_load_ms", (SystemClock.uptimeMillis() - started).toString())
            findViewById<View>(R.id.btnCheck).setOnClickListener { startActivity(Intent(this@HomeActivity, CheckActivity::class.java)) }
            data.clear()
            if (home.resume.isNotEmpty()) data += Row("继续观看", true, home.resume.toMutableList(), "resume")
            home.rows.forEach { data += Row(it.title, false, it.items.toMutableList(), it.key) }
            if (home.lists.isNotEmpty()) data += Row("片单", true, home.lists.toMutableList(), "lists")
            rows.adapter?.notifyDataSetChanged()
            status.visibility = View.GONE
            rows.requestFocus()
        }
    }

    /** 从播放器、详情回来：只换继续观看这一行，焦点留在原处。 */
    private fun refreshRemoteResume() {
        lifecycleScope.launch {
            val home = runCatching { TvApi.home() }.getOrNull() ?: return@launch
            val index = data.indexOfFirst { it.key == "resume" }
            when {
                index >= 0 && home.resume.isNotEmpty() -> {
                    data[index].items.clear(); data[index].items.addAll(home.resume)
                    rows.adapter?.notifyItemChanged(index, "items")
                }
                index >= 0 -> { data.removeAt(index); rows.adapter?.notifyItemRemoved(index) }
                home.resume.isNotEmpty() -> { data.add(0, Row("继续观看", true, home.resume.toMutableList(), "resume")); rows.adapter?.notifyItemInserted(0) }
            }
        }
    }

    /** 长按继续观看里的一项：从继续观看移除（设计稿 home.html 的长按菜单）。 */
    private fun askRemove(item: RemoteResume) {
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(item.card.title)
            .setItems(arrayOf("从继续观看移除", "取消")) { _, which ->
                if (which != 0) return@setItems
                lifecycleScope.launch {
                    try {
                        TvApi.removePosition(item.card.id)
                        val index = data.indexOfFirst { it.key == "resume" }
                        if (index >= 0) {
                            data[index].items.remove(item)
                            if (data[index].items.isEmpty()) { data.removeAt(index); rows.adapter?.notifyItemRemoved(index) }
                            else rows.adapter?.notifyItemChanged(index, "items")
                        }
                        toast("已从继续观看移除")
                    } catch (e: SignedOutException) {
                        signedOut()
                    } catch (e: Exception) {
                        toast("没移除成功：${NetError.describe(e).text}")
                    }
                }
            }
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (data.isEmpty()) return
        if (Account.signedIn) { refreshRemoteResume(); return }
        // 从播放器回来：刷新继续观看（不重建整行，焦点留在原处）
        val recent = Progress.recent(this)
        val first = data.first()
        if (first.wide) {
            first.items.clear(); first.items.addAll(recent)
            rows.adapter?.notifyItemChanged(0, "items")
        } else if (recent.isNotEmpty()) {
            data.add(0, Row("继续观看", true, recent.toMutableList()))
            rows.adapter?.notifyItemInserted(0)
        }
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 菜单键：显示 / 隐藏右上角的调试信息（内存、按键响应）
        if (event.keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
            debug.visibility = if (debug.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private val tick = object : Runnable {
        override fun run() {
            clock.text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
            debug.text = Metrics.summary()
            ui.postDelayed(this, 2000)
        }
    }

    // ---------------- 舞台 ----------------
    private var stageKey = ""
    private val swap = Runnable { backdrop.show(pendingPic) }
    private var pendingPic = ""

    private fun stage(key: String, k: String, t: String, m: String, s: String, pic: String) {
        if (key == stageKey) return
        stageKey = key
        kicker.text = k; title.text = t; meta.text = m; summary.text = s
        // 文字立即换；剧照等焦点停稳 300ms 再换，连按时不解码大图
        pendingPic = pic
        ui.removeCallbacks(swap)
        ui.postDelayed(swap, if (backdrop.empty) 0 else 300)
    }

    private fun onVodFocused(v: Vod) {
        val eps = v.lines.maxOfOrNull { it.episodes.size } ?: 0
        val m = listOfNotNull(
            v.year.takeIf { it > 0 }?.toString(), v.typeName.ifEmpty { null },
            if (v.isSeries) "$eps 集" else null, "${v.lines.size} 条线路",
        ).joinToString(" · ")
        stage(v.key, "${v.source.name}${if (v.remarks.isNotEmpty()) " · ${v.remarks}" else ""}", v.name, m, v.summary, v.pic)
    }

    private fun onCardFocused(c: Card, row: String) {
        val m = listOfNotNull(
            c.year.takeIf { it > 0 }?.toString(), c.typeLabel.ifEmpty { null }, c.genres.take(2).joinToString(" / ").ifEmpty { null },
            if (c.episodes > 0 && c.type != "movie") "${c.episodes} 集" else null, if (c.rating > 0) "%.1f 分".format(c.rating) else null,
        ).joinToString(" · ")
        stage("c:${c.id}", listOf(row, c.sub).filter { it.isNotEmpty() }.joinToString(" · "), c.title, m, c.summary, c.backdrop.ifEmpty { c.poster })
    }

    private fun onRemoteResumeFocused(r: RemoteResume) {
        stage("r:${r.card.id}", "继续观看 · ${r.episodeLabel}", r.card.title, "剩 ${r.leftMinutes} 分钟 · 看到 ${r.percent}%", r.card.summary, r.card.backdrop.ifEmpty { r.still })
    }

    private fun onListFocused(l: ListSummary) {
        stage("l:${l.slug}", "片单 · ${l.author}", l.title, "${l.count} 部", "", l.covers.firstOrNull() ?: "")
    }

    private fun onResumeFocused(r: Resume) {
        val s = Repo.cached(r.key)?.summary ?: ""
        stage("r:" + r.key, "继续观看 · ${r.episodeLabel}", r.name, "剩 ${r.leftMinutes} 分钟 · 看到 ${r.percent}%", s, r.pic)
    }

    private fun open(item: Any) {
        when (item) {
            is Vod -> startActivity(Intent(this, DetailActivity::class.java)
                .putExtra(DetailActivity.EXTRA_SOURCE, item.source.key).putExtra(DetailActivity.EXTRA_VOD, item.id))
            // 继续观看：直接起播，不经过详情页
            is Resume -> startActivity(PlayerActivity.intent(this, item.sourceKey, item.vodId, item.line, item.episode, resume = true))
            is Card -> startActivity(MediaActivity.intent(this, item.id))
            // 继续观看：找到片源就直接起播
            is RemoteResume -> startActivity(MediaActivity.intent(this, item.card.id, autoplay = true))
            is ListSummary -> startActivity(ListActivity.intent(this, item.slug, item.title))
        }
    }

    // ---------------- 列表 ----------------
    private val pool = RecyclerView.RecycledViewPool()

    inner class RowsAdapter : RecyclerView.Adapter<RowsAdapter.VH>() {
        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.rowTitle)
            val grid: HorizontalGridView = view.findViewById<HorizontalGridView>(R.id.grid).apply {
                setRecycledViewPool(pool)
                // 焦点卡固定停在左边距处，内容往左滚；行首行尾不越过边距
                windowAlignment = BaseGridView.WINDOW_ALIGN_BOTH_EDGE
                windowAlignmentOffset = resources.getDimensionPixelSize(R.dimen.safe_x)
                windowAlignmentOffsetPercent = 0f
                itemAlignmentOffsetPercent = 0f
                setHorizontalSpacing(resources.getDimensionPixelSize(R.dimen.card_gap))
            }
        }

        override fun getItemCount() = data.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_row, parent, false))

        override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty()) { holder.grid.adapter?.notifyDataSetChanged(); return }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = data[position]
            holder.title.text = row.title
            val h = resources.getDimensionPixelSize(if (row.wide) R.dimen.wide_h else R.dimen.poster_h) +
                (16 * resources.displayMetrics.density).toInt()
            holder.grid.layoutParams = holder.grid.layoutParams.apply { height = h }
            holder.grid.adapter = CardAdapter(row)
        }
    }

    inner class CardAdapter(private val row: Row) : RecyclerView.Adapter<CardAdapter.VH>() {
        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val image: ImageView = view.findViewById(R.id.image)
            val initial: TextView = view.findViewById(R.id.initial)
            val over: View = view.findViewById(R.id.over)
            val scrim: View = view.findViewById(R.id.scrim)
            val name: TextView = view.findViewById(R.id.name)
            val sub: TextView = view.findViewById(R.id.sub)
            val progress: ProgressBar = view.findViewById(R.id.progress)

            init {
                view.outlineProvider = ViewOutlineProvider.BACKGROUND
                view.clipToOutline = true
            }
        }

        override fun getItemCount() = row.items.size
        override fun getItemViewType(position: Int) = if (row.wide) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_card, parent, false)
            view.layoutParams = view.layoutParams.apply {
                width = resources.getDimensionPixelSize(if (viewType == 1) R.dimen.wide_w else R.dimen.poster_w)
                height = resources.getDimensionPixelSize(if (viewType == 1) R.dimen.wide_h else R.dimen.poster_h)
            }
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = row.items[position]
            val wide = row.wide
            holder.over.visibility = if (wide) View.VISIBLE else View.GONE
            holder.scrim.visibility = if (wide) View.VISIBLE else View.GONE
            holder.progress.visibility = if (item is Resume) View.VISIBLE else View.GONE
            val pic: String
            when (item) {
                is Vod -> {
                    pic = item.pic
                    holder.initial.text = item.name.take(1)
                    Focus.card(holder.itemView) { onVodFocused(item) }
                }
                is Resume -> {
                    pic = item.pic
                    holder.initial.text = item.name.take(1)
                    holder.name.text = item.name
                    holder.sub.text = "${item.episodeLabel} · 剩 ${item.leftMinutes} 分钟"
                    holder.progress.progress = item.percent
                    Focus.card(holder.itemView) { onResumeFocused(item) }
                }
                is Card -> {
                    pic = item.poster
                    holder.initial.text = item.title.take(1)
                    holder.progress.visibility = View.GONE
                    Focus.card(holder.itemView) { onCardFocused(item, row.title) }
                }
                is RemoteResume -> {
                    pic = item.still.ifEmpty { item.card.backdrop.ifEmpty { item.card.poster } }
                    holder.initial.text = item.card.title.take(1)
                    holder.name.text = item.card.title
                    holder.sub.text = "${item.episodeLabel} · 剩 ${item.leftMinutes} 分钟"
                    holder.progress.visibility = View.VISIBLE
                    holder.progress.progress = item.percent
                    Focus.card(holder.itemView) { onRemoteResumeFocused(item) }
                }
                is ListSummary -> {
                    pic = item.covers.firstOrNull() ?: ""
                    holder.initial.text = item.title.take(1)
                    holder.name.text = item.title
                    holder.sub.text = "${item.author} · ${item.count} 部"
                    holder.progress.visibility = View.GONE
                    Focus.card(holder.itemView) { onListFocused(item) }
                }
                else -> pic = ""
            }
            holder.itemView.setOnClickListener { open(item) }
            holder.itemView.setOnLongClickListener(if (item is RemoteResume) View.OnLongClickListener { askRemove(item); true } else null)
            holder.itemView.isLongClickable = item is RemoteResume
            holder.image.setImageDrawable(null)
            if (pic.isNotEmpty()) Glide.with(holder.image).load(pic).centerCrop().into(holder.image)
        }

        override fun onViewRecycled(holder: VH) {
            Glide.with(holder.image).clear(holder.image)
        }
    }
}

/** 舞台剧照：两张 ImageView 交叉淡化；同一时间内存里最多两张大图。 */
class Backdrop(private var front: ImageView, private var back: ImageView) {
    var empty = true
        private set
    private var frontTarget: CustomViewTarget<ImageView, Drawable>? = null
    private var backTarget: CustomViewTarget<ImageView, Drawable>? = null

    fun show(url: String) {
        // 后面那张还没显示出来就又换了：直接取消，不解码
        backTarget?.let { Glide.with(back).clear(it) }
        backTarget = null
        if (url.isEmpty()) return
        val incoming = back
        val target = object : CustomViewTarget<ImageView, Drawable>(incoming) {
            override fun onResourceReady(resource: Drawable, transition: Transition<in Drawable>?) {
                incoming.setImageDrawable(resource)
                incoming.animate().alpha(1f).setDuration(260).start()
                val outgoing = front
                val old = frontTarget
                outgoing.animate().alpha(0f).setDuration(260).withEndAction {
                    old?.let { Glide.with(outgoing).clear(it) } // 淡出完再释放旧图
                }.start()
                front = incoming
                back = outgoing
                frontTarget = this
                backTarget = null
                empty = false
            }

            override fun onLoadFailed(errorDrawable: Drawable?) {}
            override fun onResourceCleared(placeholder: Drawable?) { incoming.setImageDrawable(placeholder) }
        }
        backTarget = target
        Glide.with(incoming).load(url).centerCrop().into(target)
    }
}
