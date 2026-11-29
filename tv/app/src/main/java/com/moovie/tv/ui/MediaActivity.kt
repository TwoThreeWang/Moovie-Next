package com.moovie.tv.ui

import android.content.Context
import android.content.Intent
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
import com.bumptech.glide.Glide
import com.moovie.tv.R
import com.moovie.tv.data.Config
import com.moovie.tv.data.Finder
import com.moovie.tv.data.Found
import com.moovie.tv.data.Issue
import com.moovie.tv.data.Match
import com.moovie.tv.net.MediaDetail
import com.moovie.tv.net.NetError
import com.moovie.tv.net.PositionInfo
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 作品详情（登录后）：资料来自影牛，片源在各个资源站里现找（Finder）。
 * 开页焦点在主按钮上，按 OK 直接播；按 ↓ 进选集。资源站的标签焦点停上去就切换。
 * 从「继续观看」进来时（autoplay），找到第一个片源就直接起播。
 */
class MediaActivity : BaseActivity() {
    companion object {
        private const val EXTRA_ID = "id"
        private const val EXTRA_AUTOPLAY = "autoplay"

        fun intent(context: Context, id: Long, autoplay: Boolean = false): Intent =
            Intent(context, MediaActivity::class.java).putExtra(EXTRA_ID, id).putExtra(EXTRA_AUTOPLAY, autoplay)
    }

    private var media: MediaDetail? = null
    private var found: List<Found> = emptyList()
    private var findDone = false
    private var selected = 0 // found 里第几个源
    private var autoplay = false
    private var finder: Job? = null

    private lateinit var episodes: HorizontalGridView
    private lateinit var tabs: LinearLayout
    private lateinit var tip: TextView
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)
        episodes = findViewById(R.id.episodes)
        tabs = findViewById(R.id.lines)
        tip = findViewById(R.id.tip)
        status = findViewById(R.id.source)
        (tabs.getChildAt(0) as TextView).text = "片源"
        findViewById<TextView>(R.id.clock).text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        episodes.windowAlignment = BaseGridView.WINDOW_ALIGN_BOTH_EDGE
        episodes.windowAlignmentOffset = resources.getDimensionPixelSize(R.dimen.safe_x)
        episodes.windowAlignmentOffsetPercent = 0f
        episodes.itemAlignmentOffsetPercent = 0f
        episodes.setHorizontalSpacing((8 * resources.displayMetrics.density).toInt())
        findViewById<View>(R.id.eps).visibility = View.INVISIBLE
        findViewById<View>(R.id.btnRestart).visibility = View.GONE
        autoplay = intent.getBooleanExtra(EXTRA_AUTOPLAY, false)
        if (Config.current == null) Config.load(this)
        status.text = "正在读取…"
        load(first = true)
    }

    override fun onRestart() {
        super.onRestart()
        autoplay = false
        load(first = false) // 从播放器回来：进度变了，按钮和选集上的「看到哪」要更新
    }

    private fun load(first: Boolean) {
        val id = intent.getLongExtra(EXTRA_ID, 0L)
        lifecycleScope.launch {
            val m = try {
                TvApi.media(id)
            } catch (e: SignedOutException) {
                signedOut(); return@launch
            } catch (e: Exception) {
                if (first) status.text = "读取失败：${NetError.describe(e).text}"
                return@launch
            }
            media = m
            if (first) { bindInfo(m); startFinding(m) } else { bindButtons(); episodes.adapter?.notifyDataSetChanged() }
        }
    }

    private fun bindInfo(m: MediaDetail) {
        findViewById<TextView>(R.id.title).text = m.title
        val rating = if (m.rating > 0) "${m.ratingSource} %.1f".format(m.rating) else null
        findViewById<TextView>(R.id.meta).text = listOfNotNull(
            m.year.takeIf { it > 0 }?.toString(), m.genres.take(2).joinToString(" / ").ifEmpty { null },
            m.countries.firstOrNull(), if (!m.isMovie && m.episodeCount > 0) "${m.episodeCount} 集" else null,
            if (m.isMovie && m.duration > 0) "${m.duration} 分钟" else null, rating,
        ).joinToString(" · ")
        val credits = listOfNotNull(
            m.directors.takeIf { it.isNotEmpty() }?.joinToString(" ", prefix = "导演 "),
            m.actors.takeIf { it.isNotEmpty() }?.take(4)?.joinToString(" ", prefix = "主演 "),
        ).joinToString("　")
        findViewById<TextView>(R.id.summary).text = listOf(m.summary, credits).filter { it.isNotEmpty() }.joinToString("\n")
        val picture = m.backdrop.ifEmpty { m.poster }
        if (picture.isNotEmpty()) Glide.with(this).load(picture).centerCrop().into(findViewById<ImageView>(R.id.backdrop))
        bindButtons()
        bindSeasons(m)
        findViewById<View>(R.id.btnPlay).requestFocus()
    }

    /** 同一部剧的各季：当前这一季是选中的样子，按 OK 换过去（换成那一季的详情页）。 */
    private fun bindSeasons(m: MediaDetail) {
        val row = findViewById<LinearLayout>(R.id.seasons)
        row.removeAllViews()
        if (m.seasons.size < 2) { row.visibility = View.GONE; return }
        row.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        for (s in m.seasons) {
            row.addView(TextView(this).apply {
                text = if (s.season > 0) "第 ${s.season} 季" else s.title.take(8)
                textSize = 12f
                setTextColor(resources.getColorStateList(R.color.pill_text, theme))
                setBackgroundResource(R.drawable.bg_tab)
                gravity = android.view.Gravity.CENTER
                setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                isFocusable = true
                isSelected = s.id == m.id
                setOnClickListener {
                    if (s.id == m.id) return@setOnClickListener
                    startActivity(MediaActivity.intent(this@MediaActivity, s.id))
                    finish()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (26 * density).toInt()).apply { marginEnd = (6 * density).toInt() })
        }
    }

    private fun startFinding(m: MediaDetail) {
        val sources = Config.current?.sources.orEmpty()
        if (sources.isEmpty()) { status.text = "还没有播放源：在手机网页的「设置 → 播放源」添加后重新扫码"; return }
        status.text = "正在 ${sources.size} 个资源站里找片源…"
        finder?.cancel()
        finder = lifecycleScope.launch {
            Finder.find(m.wanted, sources) { list, done ->
                val before = found.firstOrNull { it.vod != null }
                found = list.filter { it.vod != null }
                findDone = done
                val ok = found.size
                status.text = when {
                    ok > 0 && !done -> "找到 $ok 个片源，还在找…（${list.size}/${sources.size}）"
                    ok > 0 -> "找到 $ok 个片源"
                    done -> "所有资源站都没找到这部${hiddenReason(list)}"
                    else -> "正在找片源…（${list.size}/${sources.size}）"
                }
                if (ok > 0 && (before == null || tabs.childCount - 1 != ok)) bindTabs()
                bindButtons()
                if (autoplay && ok > 0) { autoplay = false; play(resume = true); finish() }
            }
        }
    }

    private fun hiddenReason(list: List<Found>): String =
        if (list.any { it.error.isNotEmpty() }) "（有 ${list.count { it.error.isNotEmpty() }} 个资源站没连上）" else ""

    /** 片源标签：焦点停上去就切换，不用按 OK。 */
    private fun bindTabs() {
        val keep = found.getOrNull(selected)?.source?.key
        selected = found.indexOfFirst { it.source.key == keep }.coerceAtLeast(0)
        while (tabs.childCount > 1) tabs.removeViewAt(1)
        found.forEachIndexed { i, f ->
            val tab = TextView(this).apply {
                text = f.source.name
                textSize = 12f
                setTextColor(resources.getColorStateList(R.color.pill_text, theme))
                setBackgroundResource(R.drawable.bg_tab)
                gravity = android.view.Gravity.CENTER
                val pad = (14 * resources.displayMetrics.density).toInt()
                setPadding(pad, 0, pad, 0)
                isFocusable = true
                isSelected = i == selected
                setOnFocusChangeListener { _, has -> if (has && selected != i) { selected = i; selectSource() } }
            }
            tabs.addView(tab, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (26 * resources.displayMetrics.density).toInt()).apply {
                marginEnd = (6 * resources.displayMetrics.density).toInt()
            })
        }
        findViewById<View>(R.id.eps).visibility = View.VISIBLE
        selectSource()
    }

    private fun selectSource() {
        for (i in 1 until tabs.childCount) tabs.getChildAt(i).isSelected = i - 1 == selected
        val m = media ?: return
        episodes.visibility = if (m.isMovie) View.GONE else View.VISIBLE
        episodes.adapter = EpisodeAdapter()
        val last = lastWatched()
        val index = last?.let { indexOf(it.episode) } ?: -1
        val position = entries().indexOf(index)
        if (position >= 0) episodes.selectedPosition = position
        tip.text = if (m.isMovie) "${found[selected].vod!!.lines.size} 条线路，起播慢会自动换线路" else ""
    }

    /** 当前片源第一条线路。 */
    private fun currentLine() = found.getOrNull(selected)?.vod?.lines?.firstOrNull()
    private val isShow get() = media?.type == "show"

    /**
     * 当前线路每一集在账号里记作什么：剧集是集数；综艺是期号编码（Issue），各个片源一起投票对齐，片段为 null。
     */
    private fun numbers(): List<Int?> {
        val line = currentLine() ?: return emptyList()
        if (!isShow) return Match.numberEpisodes(line.episodes.map { it.label })
        val lines = found.mapNotNull { it.vod?.lines?.firstOrNull() }
        return Issue.assign(lines.map { l -> l.episodes.map { it.label } }).getOrNull(selected).orEmpty()
    }

    /** 选集里列出的集（线路里的序号）：综艺去掉片段，按期号排。 */
    private fun entries(): List<Int> {
        val nums = numbers()
        val indices = nums.indices.filter { nums[it] != null }
        return if (isShow) indices.sortedBy { nums[it] } else indices
    }

    /** 账号里的集号对应线路里第几集；综艺的「第 n 期，哪段都行」换成实际有的段落。找不到返回 -1。 */
    private fun indexOf(episode: Int): Int {
        val nums = numbers()
        val target = if (isShow) Issue.resolve(episode, nums.filterNotNull()) else episode
        return nums.indexOf(target)
    }
    private fun lastWatched(): PositionInfo? = media?.lastPosition

    private fun bindButtons() {
        val m = media ?: return
        val play = findViewById<TextView>(R.id.btnPlay)
        val restart = findViewById<TextView>(R.id.btnRestart)
        val last = lastWatched()?.takeIf { !it.completed && it.position > 30 }
        val label = when {
            last == null -> null
            m.isMovie -> ""
            m.type == "show" -> "${Issue.label(last.episode)} · "
            else -> "第 ${last.episode} 集 · "
        }
        play.text = when {
            found.isEmpty() && !findDone -> "▶  正在找片源…"
            found.isEmpty() -> "没有可播的片源"
            last != null -> "▶  继续播放 · ${label}剩 ${((last.duration - last.position) / 60).toInt().coerceAtLeast(1)} 分钟"
            m.isMovie -> "▶  播放"
            else -> "▶  从第 1 集播放"
        }
        play.setOnClickListener { play(resume = true) }
        restart.visibility = if (last != null && found.isNotEmpty()) View.VISIBLE else View.GONE
        restart.text = if (m.isMovie) "从头播放" else "从第 1 集看"
        restart.setOnClickListener { play(resume = false) }
    }

    /** resume 为 true 时从上次看到的地方接着放；否则从头（剧集从第 1 集）。 */
    private fun play(resume: Boolean, index: Int? = null) {
        val m = media ?: return
        val f = found.getOrNull(selected)
        val vod = f?.vod
        if (vod == null) { toast(if (findDone) "没有可播的片源" else "还在找片源，请稍等"); return }
        // 从头：剧集是第 1 集，综艺是排在最前的一期（跳过片段）
        val target = index ?: (if (resume) lastWatched()?.let { indexOf(it.episode) }?.takeIf { it >= 0 } else null) ?: entries().firstOrNull() ?: 0
        // 接着看：电影看最近一条进度，剧集看这一集自己的进度；看完了、只看了开头的从头放
        val record = when {
            !resume -> null
            m.isMovie -> lastWatched()
            else -> numbers().getOrNull(target)?.let { n -> m.positions.filter { it.episode == n }.maxByOrNull { it.at } }
        }
        val startMs = record?.takeIf { !it.completed && it.position > 30 }?.let { (it.position * 1000).toLong() } ?: -1L
        startActivity(PlayerActivity.forMedia(this, vod.source.key, vod.id, 0, target, m.id, m.season, m.type, startMs, found))
    }

    inner class EpisodeAdapter : RecyclerView.Adapter<EpisodeAdapter.VH>() {
        inner class VH(val text: TextView) : RecyclerView.ViewHolder(text)

        private val list = currentLine()?.episodes.orEmpty()
        private val nums = numbers()
        private val shown = entries()
        private val flat = Issue.flat(nums.filterNotNull())

        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_episode, parent, false) as TextView)

        override fun onBindViewHolder(holder: VH, position: Int) {
            val index = shown[position] // 线路里的序号
            val episode = list[index]
            val number = nums.getOrNull(index) ?: (index + 1)
            val record = media?.positions?.filter { it.episode == number }?.maxByOrNull { it.at }
            val last = lastWatched()?.episode
            val current = last != null && (last == number || (isShow && Issue.resolve(last, nums.filterNotNull()) == number))
            holder.text.text = when {
                !isShow -> number.toString()
                Issue.issueOf(number) == 0 -> if (flat) "先导" else "先导 ${Issue.partName(number)}"
                flat -> Issue.issueOf(number).toString()
                Issue.variantOf(number) == 0 && Issue.halfOf(number) == 1 -> "${Issue.issueOf(number)}"
                else -> "${Issue.issueOf(number)} ${Issue.partName(number)}"
            }
            holder.text.isSelected = current
            holder.text.alpha = if (record?.completed == true && !current) 0.55f else 1f
            val name = if (isShow) Issue.label(number) else episode.label
            Focus.card(holder.text, 1.08f) {
                tip.text = when {
                    record?.completed == true -> "$name · 看过了"
                    record != null && record.duration > 0 -> "$name · 看到 ${(record.position * 100 / record.duration).toInt()}%，按 OK 接着看"
                    else -> name
                }
            }
            holder.text.setOnClickListener { play(resume = record != null && !record.completed, index = index) }
        }
    }

}
