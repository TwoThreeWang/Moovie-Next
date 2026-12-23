package com.moovie.tv.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.HorizontalGridView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.moovie.tv.R
import com.moovie.tv.data.Cms
import com.moovie.tv.data.Account
import com.moovie.tv.data.PrivateHistory
import com.moovie.tv.data.Config
import com.moovie.tv.data.Progress
import com.moovie.tv.data.Repo
import com.moovie.tv.data.Resume
import com.moovie.tv.data.Vod
import com.moovie.tv.net.NetError
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 详情与选集。开页焦点在主按钮上，按 OK 直接播；按 ↓ 进选集，焦点落在看到的那一集。 */
class DetailActivity : BaseActivity() {
    companion object {
        const val EXTRA_SOURCE = "source"
        const val EXTRA_VOD = "vod"
    }

    private lateinit var vod: Vod
    private var resume: Resume? = null
    private var line = 0
    private lateinit var episodes: HorizontalGridView
    private lateinit var tip: TextView
    private lateinit var lines: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)
        episodes = findViewById(R.id.episodes)
        tip = findViewById(R.id.tip)
        lines = findViewById(R.id.lines)
        findViewById<TextView>(R.id.clock).text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        episodes.windowAlignment = BaseGridView.WINDOW_ALIGN_BOTH_EDGE
        episodes.windowAlignmentOffset = resources.getDimensionPixelSize(R.dimen.safe_x)
        episodes.windowAlignmentOffsetPercent = 0f
        episodes.itemAlignmentOffsetPercent = 0f
        episodes.setHorizontalSpacing((8 * resources.displayMetrics.density).toInt())

        if (Config.current == null) Config.load(this) // 进程被系统回收后直接回到这一页的情况
        val source = Config.source(intent.getStringExtra(EXTRA_SOURCE) ?: "")
        val id = intent.getStringExtra(EXTRA_VOD) ?: ""
        if (source == null) { toast("找不到这个资源站，可能配置改过了"); finish(); return }
        // 读到之前按钮是空的、选集一行也是空的：先藏起来（藏起来的也拿不到焦点），读到了 bind 再显示；读取失败就一直藏着
        findViewById<View>(R.id.btnPlay).visibility = View.INVISIBLE
        findViewById<View>(R.id.btnRestart).visibility = View.GONE
        findViewById<View>(R.id.eps).visibility = View.INVISIBLE
        showLoading(true)
        lifecycleScope.launch {
            val result = runCatching { Repo.detail(source, id) }
            val v = result.getOrNull()
            showLoading(false)
            if (v == null) {
                val why = result.exceptionOrNull()?.let { NetError.describe(it).text } ?: "资源站里没有这一部了"
                findViewById<TextView>(R.id.source).text = "读取失败：$why"
                return@launch
            }
            vod = v
            bind()
            if (Account.signedIn) lifecycleScope.launch {
                PrivateHistory.sync(this@DetailActivity)
                resume = Progress.get(this@DetailActivity, vod)
                bindButtons()
                episodes.adapter?.notifyDataSetChanged()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从播放器回来：按钮上的「看到哪」要更新
        if (::vod.isInitialized) { resume = Progress.get(this, vod); bindButtons(); episodes.adapter?.notifyDataSetChanged() }
    }

    private fun bind() {
        resume = Progress.get(this, vod)
        line = (resume?.line ?: 0).coerceIn(0, vod.lines.size - 1)
        findViewById<TextView>(R.id.title).text = vod.name
        val eps = vod.lines.maxOf { it.episodes.size }
        findViewById<TextView>(R.id.meta).text = listOfNotNull(
            vod.year.takeIf { it > 0 }?.toString(), vod.typeName.ifEmpty { null },
            if (vod.isSeries) "$eps 集" else null, vod.remarks.ifEmpty { null },
        ).joinToString(" · ")
        findViewById<TextView>(R.id.summary).text = vod.summary
        findViewById<TextView>(R.id.source).text = "${vod.source.name} · ${vod.lines.size} 条线路"
        PageImages.backdrop(findViewById(R.id.backdrop), vod.pic)
        bindButtons()
        bindLines()
        val eps1 = findViewById<View>(R.id.eps)
        eps1.visibility = if (vod.isSeries || vod.lines.size > 1) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnPlay).requestFocus()
    }

    private fun bindButtons() {
        val r = resume
        val playButton = findViewById<TextView>(R.id.btnPlay)
        playButton.visibility = View.VISIBLE
        val restartButton = findViewById<TextView>(R.id.btnRestart)
        playButton.text = when {
            r != null -> "▶  继续播放 · ${if (vod.isSeries) r.episodeLabel + " · " else ""}剩 ${r.leftMinutes} 分钟"
            vod.isSeries -> "▶  从第 1 集播放"
            else -> "▶  播放"
        }
        playButton.setOnClickListener {
            if (r != null) play(r.line, r.episode, true) else play(line, 0, false)
        }
        restartButton.visibility = if (r != null) View.VISIBLE else View.GONE
        restartButton.text = if (vod.isSeries) "从第 1 集看" else "从头播放"
        restartButton.setOnClickListener { play(line, 0, false) }
    }

    /** 线路标签：焦点停上去就切换，不用按 OK。 */
    private fun bindLines() {
        while (lines.childCount > 1) lines.removeViewAt(1)
        vod.lines.forEachIndexed { i, l ->
            val tab = TextView(this).apply {
                text = l.name
                textSize = 12f
                setTextColor(resources.getColorStateList(R.color.pill_text, theme))
                setBackgroundResource(R.drawable.bg_tab)
                gravity = android.view.Gravity.CENTER
                val pad = (14 * resources.displayMetrics.density).toInt()
                setPadding(pad, 0, pad, 0)
                isFocusable = true
                isSelected = i == line
                setOnFocusChangeListener { _, has -> if (has && line != i) { line = i; selectLine() } }
            }
            lines.addView(tab, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (26 * resources.displayMetrics.density).toInt()))
        }
        selectLine()
    }

    private fun selectLine() {
        for (i in 1 until lines.childCount) lines.getChildAt(i).isSelected = i - 1 == line
        episodes.adapter = EpisodeAdapter()
        val r = resume
        if (r != null && r.line == line) episodes.selectedPosition = r.episode.coerceIn(0, vod.lines[line].episodes.size - 1)
    }

    private fun play(line: Int, episode: Int, resume: Boolean) {
        startActivity(PlayerActivity.intent(this, vod.source.key, vod.id, line, episode, resume))
    }

    inner class EpisodeAdapter : RecyclerView.Adapter<EpisodeAdapter.VH>() {
        inner class VH(view: View) : RecyclerView.ViewHolder(view) { val text: TextView = view.findViewById(R.id.label) }

        private val list get() = vod.lines[line].episodes
        override fun getItemCount() = list.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_episode, parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ep = list[position]
            val r = resume
            val current = r != null && r.line == line && r.episode == position
            holder.text.text = Cms.shortLabel(ep.label)
            holder.itemView.isSelected = current
            Focus.card(holder.itemView, 1.08f) {
                tip.text = if (current) "${ep.label} · 看到 ${r!!.percent}%，按 OK 接着看" else ep.label
            }
            holder.itemView.setOnClickListener { play(line, position, current) }
        }
    }
}
