package com.moovie.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.HorizontalGridView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.moovie.tv.R
import com.moovie.tv.data.Config
import com.moovie.tv.data.Account
import com.moovie.tv.data.Episode
import com.moovie.tv.data.Finder
import com.moovie.tv.data.Found
import com.moovie.tv.data.Issue
import com.moovie.tv.data.LineCheck
import com.moovie.tv.data.LineSpeed
import com.moovie.tv.data.Match
import com.moovie.tv.data.SpeedStore
import com.moovie.tv.data.Sync
import com.moovie.tv.net.Card
import com.moovie.tv.net.MediaDetail
import com.moovie.tv.net.NetError
import com.moovie.tv.net.PositionInfo
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 作品详情（登录后，设计稿 tv/design-demos/detail.html）：资料来自影牛，片源在各个资源站里现找（Finder）。
 * 开页焦点在主按钮上，按 OK 直接播；按 ↓ 进选集。
 * 片源不让人挑（遥控器在一长串源里挑太累）：默认用排第一的，在还没碰选集之前会跟着更好的结果换过去。
 * 播放时在「线路」面板里能换到任何一个找到的片源。超过 30 集的按「1–30」「31–60」分段，焦点停在分段上就切换。
 *
 * 片源按速度排（规则见 LineSpeed，和网页详情页一样）：
 * - 找到的片源都检查一次：要看的那一集，读清单、打开一段视频，看能不能播、视频服务器回应快不快；
 * - 有速度记录（以前播过或测过）的按倍速排；剧集没有要看的那一集的往后排；都一样时集数多的在前；
 * - 排在前面又没有速度记录的，最多 3 个，逐个试下（每个最多 1.5 MB）。停留 3 秒以上才开始，进播放器就停。
 */
class MediaActivity : BaseActivity() {
    companion object {
        private const val EXTRA_ID = "id"
        private const val EXTRA_AUTO_PLAY = "auto_play"
        private const val PAGE = 30

        fun intent(context: Context, card: Card, autoPlay: Boolean = false): Intent = intent(context, card.id)
            .putExtra(EXTRA_AUTO_PLAY, autoPlay)
            .putExtra("previewTitle", card.title)
            .putExtra("previewSummary", card.summary.take(800))
            .putExtra("previewPicture", card.backdrop.ifEmpty { card.poster })
            .putExtra("previewMeta", cardLine(card, includeTitle = false))
            .putExtra("openedAt", SystemClock.uptimeMillis())

        fun intent(context: Context, id: Long): Intent =
            Intent(context, MediaActivity::class.java).putExtra(EXTRA_ID, id)
    }

    private var media: MediaDetail? = null
    private var found: List<Found> = emptyList()
    private var findDone = false
    private var positionsReady = false
    private var autoPlay = false
    private var sourceKey = "" // 用的是哪个片源
    private var touched = false // 碰过选集以后，不再自动换片源（免得选集在手底下变）
    private var page = 0
    private var finder: Job? = null
    private var lastList: List<Found> = emptyList() // 所有资源站的结果（包括没找到的）
    private var sourceCount = 0

    // 测速
    private val checking = HashSet<String>() // 已经开始检查的片源
    private var pendingChecks = 0
    private var ranked = false
    private var prober: Job? = null
    private var checkRound = 0

    private lateinit var episodes: HorizontalGridView
    private lateinit var header: LinearLayout
    private lateinit var tip: TextView
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)
        episodes = findViewById(R.id.episodes)
        header = findViewById(R.id.lines)
        tip = findViewById(R.id.tip)
        status = findViewById(R.id.source)
        findViewById<TextView>(R.id.clock).text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        episodes.windowAlignment = BaseGridView.WINDOW_ALIGN_BOTH_EDGE
        episodes.windowAlignmentOffset = resources.getDimensionPixelSize(R.dimen.safe_x)
        episodes.windowAlignmentOffsetPercent = 0f
        episodes.itemAlignmentOffsetPercent = 0f
        episodes.setHorizontalSpacing((8 * resources.displayMetrics.density).toInt())
        findViewById<View>(R.id.eps).visibility = View.INVISIBLE
        findViewById<View>(R.id.btnRestart).visibility = View.GONE
        findViewById<View>(R.id.btnCheck).setOnClickListener { startActivity(Intent(this, CheckActivity::class.java)) }
        autoPlay = intent.getBooleanExtra(EXTRA_AUTO_PLAY, false)
        // 资料读到之前按钮是空的：先藏起来（藏起来的也拿不到焦点），读到了 bindButtons 再显示；读取失败就一直藏着
        findViewById<View>(R.id.btnPlay).visibility = View.INVISIBLE
        if (Config.current == null) Config.load(this)
        SpeedStore.init(this)
        status.text = ""
        val preview = intent.getStringExtra("previewTitle")
        if (!preview.isNullOrEmpty()) {
            findViewById<TextView>(R.id.title).text = preview
            findViewById<TextView>(R.id.meta).text = intent.getStringExtra("previewMeta")
            findViewById<TextView>(R.id.summary).text = intent.getStringExtra("previewSummary")
            PageImages.backdrop(findViewById(R.id.backdrop), intent.getStringExtra("previewPicture").orEmpty())
            firstContent("detail_preview", intent.getLongExtra("openedAt", SystemClock.uptimeMillis()))
        }
        showLoading(preview.isNullOrEmpty())
        load(first = true)
    }

    override fun onStop() {
        super.onStop()
        metadata?.cancel()
        prober?.cancel() // 进播放器或离开就停止试下
    }

    override fun onRestart() {
        super.onRestart()
        load(first = false) // 从播放器回来：进度变了，按钮和选集上的「看到哪」要更新
    }

    override fun onResume() {
        super.onResume()
        maybeAutoPlay()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) maybeAutoPlay()
    }

    private var metadata: Job? = null
    private val episodeNumbers = java.util.IdentityHashMap<com.moovie.tv.data.Line, List<Int>>()

    private fun numbersFor(line: com.moovie.tv.data.Line) = episodeNumbers.getOrPut(line) {
        Match.numberEpisodes(line.episodes.map { it.label })
    }


    private fun load(first: Boolean) {
        val id = intent.getLongExtra(EXTRA_ID, 0L)
        val started = SystemClock.uptimeMillis()
        metadata?.cancel()
        metadata = lifecycleScope.launch {
            try {
                Sync.awaitLoaded()
                if (first || media == null) {
                    positionsReady = false
                    val cached = TvApi.cachedMedia(id)
                    val version = com.moovie.tv.net.PageCache.progressVersion
                    val loaded = cached ?: TvApi.media(id)
                    val m = loaded.copy(positions = mergePendingPosition(loaded, loaded.positions, if (cached == null) version else null))
                    media = m
                    showLoading(false)
                    bindInfo(m)
                    firstContent(if (cached == null) "detail_network" else "detail_cache", started)
                    startFinding(m)
                    if (cached == null) {
                        positionsReady = true
                        maybeAutoPlay()
                        return@launch
                    }
                } else {
                    media?.let { existing ->
                        val localPositions = mergePendingPosition(existing, existing.positions)
                        if (localPositions != existing.positions) {
                            media = existing.copy(positions = localPositions)
                            episodes.adapter?.notifyDataSetChanged()
                            bindButtons()
                        }
                    }
                }
                // 只在最近观看的集数发生变化、用户还没操作选集时重新定位。
                val version = com.moovie.tv.net.PageCache.progressVersion
                val remotePositions = TvApi.positions(id)
                val old = media ?: return@launch
                val positions = mergePendingPosition(old, remotePositions, version)
                val updated = old.copy(positions = positions)
                media = updated
                positionsReady = true
                if (!touched && !updated.isMovie && found.isNotEmpty() &&
                    old.lastPosition?.episode != updated.lastPosition?.episode) {
                    val previousSource = sourceKey
                    chooseSource()
                    if (sourceKey == previousSource) showEpisodes()
                    checkRound++
                    checking.clear()
                    pendingChecks = 0
                    ranked = false
                    prober?.cancel()
                    checkFound()
                    afterChecks()
                } else if (old.positions != positions) {
                    episodes.adapter?.notifyDataSetChanged()
                }
                bindButtons()
                updateStatus()
                maybeAutoPlay()
            } catch (e: SignedOutException) {
                signedOut()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (media == null) {
                    showLoading(false)
                    status.text = "读取失败：${NetError.describe(e).text}"
                    findViewById<View>(R.id.btnCheck).visibility = View.VISIBLE
                } else {
                    // 弱网/离线拉不到最新进度时，允许用缓存与本地待同步进度兜底续播。
                    positionsReady = true
                    maybeAutoPlay()
                }
            }
        }
    }

    private fun MediaDetail.toCard(): Card = Card(
        id = id, type = type, title = title, year = year, poster = poster, backdrop = backdrop,
        rating = rating, episodes = episodeCount, summary = summary, genres = genres, badge = "", sub = "",
    )

    private fun mergePendingPosition(m: MediaDetail, positions: List<PositionInfo>, responseVersion: Long? = null): List<PositionInfo> {
        val merged = (if (Sync.isRemoved(m.id, responseVersion)) emptyList() else positions)
            .associateBy { it.season to it.episode }.toMutableMap()
        for (pending in Sync.localPositions(m.id)) {
            val key = pending.season to pending.episode
            if ((merged[key]?.at ?: Long.MIN_VALUE) > pending.at) continue
            merged[key] = PositionInfo(pending.season, pending.episode, pending.position, pending.duration, pending.completed, pending.at)
        }
        return merged.values.toList()
    }

    private fun bindInfo(m: MediaDetail) {
        Sync.rememberCard(m.toCard())
        findViewById<TextView>(R.id.title).text = m.title
        val rating = if (m.rating > 0) "${m.ratingSource} %.1f".format(m.rating) else null
        findViewById<TextView>(R.id.meta).text = Stage.meta(listOfNotNull(
            m.year.takeIf { it > 0 }?.toString(), m.genres.take(2).joinToString(" / ").ifEmpty { null },
            m.countries.firstOrNull(), if (!m.isMovie && m.episodeCount > 0) "${m.episodeCount} 集" else null,
            if (m.isMovie && m.duration > 0) "${m.duration} 分钟" else null,
        ), rating)
        val credits = listOfNotNull(
            m.directors.takeIf { it.isNotEmpty() }?.joinToString(" ", prefix = "导演 "),
            m.actors.takeIf { it.isNotEmpty() }?.take(4)?.joinToString(" ", prefix = "主演 "),
        ).joinToString("　")
        findViewById<TextView>(R.id.summary).text = listOf(m.summary, credits).filter { it.isNotEmpty() }.joinToString("\n")
        val picture = m.backdrop.ifEmpty { m.poster }
        PageImages.backdrop(findViewById(R.id.backdrop), picture)
        bindButtons()
        bindSeasons(m)
        findViewById<View>(R.id.btnPlay).requestFocus()
    }

    /** 同一部剧的各季：当前这一季是选中的样子，按 OK 换过去（各季是不同的作品，要重新找片源，所以不是焦点一停就换）。 */
    private fun bindSeasons(m: MediaDetail) {
        val row = findViewById<LinearLayout>(R.id.seasons)
        row.removeAllViews()
        if (m.seasons.size < 2) { row.visibility = View.GONE; return }
        row.visibility = View.VISIBLE
        for (s in m.seasons) {
            row.addView(tab(if (s.season > 0) "第 ${s.season} 季" else s.title.take(8)).apply {
                isSelected = s.id == m.id
                setOnClickListener {
                    if (s.id == m.id) return@setOnClickListener
                    startActivity(MediaActivity.intent(this@MediaActivity, s.id))
                    finish()
                }
            }, tabParams())
        }
    }

    private fun tab(label: String) = TextView(this).apply {
        text = label
        textSize = 12f
        setTextColor(resources.getColorStateList(R.color.pill_text, theme))
        setBackgroundResource(R.drawable.bg_tab)
        gravity = android.view.Gravity.CENTER
        val pad = (12 * resources.displayMetrics.density).toInt()
        setPadding(pad, 0, pad, 0)
        isFocusable = true
    }

    private fun tabParams() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (26 * resources.displayMetrics.density).toInt()).apply {
        marginEnd = (6 * resources.displayMetrics.density).toInt()
    }

    private fun startFinding(m: MediaDetail) {
        val sources = Config.current?.sources.orEmpty()
        if (sources.isEmpty()) { status.text = Account.subscriptionProblem ?: "还没有同步播放源，请在「我的 → 播放源」立即更新。"; return }
        found = emptyList()
        findDone = false
        lastList = emptyList()
        sourceCount = sources.size
        episodeNumbers.clear()
        checking.clear()
        pendingChecks = 0
        ranked = false
        checkRound++
        prober?.cancel()
        Finder.publish(m.id, emptyList(), false)
        status.text = "正在 ${sources.size} 个资源站里找这部片…"
        bindButtons()
        finder?.cancel()
        finder = lifecycleScope.launch {
            Finder.find(m.wanted, sources) { list, done ->
                found = list.filter { it.vod != null }
                findDone = done
                lastList = list
                Finder.publish(m.id, found, done)
                if (found.isNotEmpty()) chooseSource()
                updateStatus()
                bindButtons()
                checkFound()
                afterChecks()
                maybeAutoPlay()
            }
        }
    }

    private fun maybeAutoPlay() {
        if (!autoPlay || touched || media == null || !positionsReady || !findDone) return
        if (!hasWindowFocus() || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
        autoPlay = false // 无论是否找到片源，自动续播机会只用一次；后续手动重试不再自动跳播。
        if (found.isEmpty() || isFinishing || isDestroyed) return
        play(resume = true)
    }

    private fun updateStatus() {
        val ok = found.size
        val chosen = found.getOrNull(selected)
        val speed = chosen?.let { SpeedStore.ratioFor(urlFor(it)) }?.takeIf { it > 0 }?.let { "（${LineSpeed.speedText(it)}）" } ?: ""
        status.text = when {
            ok > 0 && !findDone -> "找到 $ok 个片源，还在找…（${lastList.size}/$sourceCount）"
            ok > 1 -> "找到 $ok 个片源，默认用「${chosen?.source?.name}」$speed；播放时按 ↓ 在「线路」里可以换"
            ok == 1 -> "找到 1 个片源$speed"
            findDone -> "你的资源站里没有找到这部${hiddenReason(lastList)}"
            else -> "正在资源站里找这部片…（${lastList.size}/$sourceCount）"
        }
        findViewById<View>(R.id.btnCheck).visibility = if (findDone && ok == 0) View.VISIBLE else View.GONE
    }

    private fun hiddenReason(list: List<Found>): String =
        if (list.any { it.error.isNotEmpty() }) "（有 ${list.count { it.error.isNotEmpty() }} 个资源站没连上）" else ""

    private fun count(f: Found) = f.vod?.lines?.firstOrNull()?.episodes?.size ?: 0

    /** 这个片源第一条线路里要看的那一集：剧集按账号里的集数对（接着看的那集，没看过是第 1 集），对不上返回 null。 */
    private fun targetEpisode(f: Found): Episode? {
        val m = media ?: return null
        val line = f.vod?.lines?.firstOrNull() ?: return null
        if (m.isMovie || isShow || line.episodes.size <= 1) return line.episodes.firstOrNull() // 综艺的期号对齐复杂，只用来测服务器
        val want = lastWatched()?.episode ?: 1
        val at = numbersFor(line).indexOf(want)
        return line.episodes.getOrNull(at)
    }

    /** 检查、测速用的地址：要看的那一集，没有就用第一集（只用来测服务器）。 */
    private fun urlFor(f: Found): String = (targetEpisode(f) ?: f.vod?.lines?.firstOrNull()?.episodes?.firstOrNull())?.url.orEmpty()

    /** 片源按速度排好的顺序。都一样时集数多的在前（综艺比的也是第一条线路的条数），再按找到的先后。 */
    private fun rankedFound(): List<Found> {
        val m = media
        val byCount = found.withIndex().sortedByDescending { count(it.value) }.map { it.value.source.key }
        val infos = found.associate { f ->
            val check = LineCheck.cached(urlFor(f))
            f.source.key to LineSpeed.Info(
                dead = check?.status == LineCheck.Status.DEAD,
                missing = m != null && !m.isMovie && !isShow && targetEpisode(f) == null,
                ratio = SpeedStore.ratioFor(urlFor(f)),
                ttfb = check?.ttfb ?: 0,
                order = byCount.indexOf(f.source.key),
            )
        }
        return found.sortedWith { a, b -> LineSpeed.ORDER.compare(infos.getValue(a.source.key), infos.getValue(b.source.key)) }
    }

    /**
     * 选片源：用排第一的。碰过选集以后不再自动换（免得选集在手底下变）。
     * 结果陆续回来、检查和试下做完时都会再排一次。
     */
    private fun chooseSource() {
        if (found.isEmpty()) return
        val current = found.firstOrNull { it.source.key == sourceKey }
        val best = if (current != null && touched) current else rankedFound().first()
        if (best.source.key == sourceKey) return
        sourceKey = best.source.key
        showEpisodes()
    }

    /** 新找到的片源：检查一次（LineCheck 自己限制同时几条）。 */
    private fun checkFound() {
        val round = checkRound
        for (f in found) {
            if (!checking.add(f.source.key)) continue
            val url = urlFor(f)
            if (url.isEmpty()) continue
            pendingChecks++
            lifecycleScope.launch {
                runCatching { LineCheck.check(url) }
                if (round != checkRound) return@launch
                pendingChecks--
                afterChecks()
            }
        }
    }

    /** 都找完、都查完了：排一次序，然后试下排在前面、还没有速度的。 */
    private fun afterChecks() {
        if (!findDone || pendingChecks > 0 || ranked || found.isEmpty()) return
        ranked = true
        chooseSource()
        updateStatus()
        bindButtons()
        probeTop()
    }

    private fun probeTop() {
        prober?.cancel()
        val round = checkRound
        prober = lifecycleScope.launch {
            delay(3_000) // 快速翻过去的页面不试
            var tried = 0
            for (f in rankedFound().take(3)) {
                val url = urlFor(f)
                val check = LineCheck.cached(url)
                if (url.isEmpty() || check?.status == LineCheck.Status.DEAD || SpeedStore.ratioFor(url) > 0) continue
                val ratio = try { LineCheck.probe(url) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { 0.0 }
                if (ratio > 0) tried++
            }
            if (tried > 0 && round == checkRound) { chooseSource(); updateStatus(); bindButtons() }
        }
    }

    private val selected get() = found.indexOfFirst { it.source.key == sourceKey }.coerceAtLeast(0)

    /** 当前片源第一条线路。 */
    private fun currentLine() = found.getOrNull(selected)?.vod?.lines?.firstOrNull()
    private val isShow get() = media?.type == "show"

    /**
     * 当前线路每一集在账号里记作什么：剧集是集数；综艺是期号编码（Issue），各个片源一起投票对齐，片段为 null。
     */
    private fun numbers(): List<Int?> {
        val line = currentLine() ?: return emptyList()
        if (!isShow) return numbersFor(line)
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

    /** 换了片源：选集默认翻到看到的那一页、停在看到的那一集。 */
    private fun showEpisodes() {
        val m = media ?: return
        findViewById<View>(R.id.eps).visibility = if (m.isMovie) View.INVISIBLE else View.VISIBLE
        if (m.isMovie) return
        val all = entries()
        val last = lastWatched()?.let { indexOf(it.episode) } ?: -1
        val at = all.indexOf(last)
        page = if (at >= 0) at / PAGE else 0
        bindPages(all)
        episodes.adapter = EpisodeAdapter(all.drop(page * PAGE).take(PAGE))
        if (at >= 0 && at / PAGE == page) episodes.selectedPosition = at % PAGE
    }

    /** 超过 30 集：选集标题后面是「1–30」「31–60」分段，焦点停上去就换页。 */
    private fun bindPages(all: List<Int>) {
        while (header.childCount > 1) header.removeViewAt(1)
        if (all.size <= PAGE) return
        val nums = numbers()
        fun name(index: Int): String {
            val n = nums.getOrNull(index) ?: return (index + 1).toString()
            return if (isShow) Issue.issueOf(n).toString() else n.toString()
        }
        val pages = (all.size + PAGE - 1) / PAGE
        for (p in 0 until pages) {
            val first = all[p * PAGE]
            val last = all[minOf(all.size, (p + 1) * PAGE) - 1]
            header.addView(tab("${name(first)}–${name(last)}${if (isShow) " 期" else ""}").apply {
                isSelected = p == page
                setOnFocusChangeListener { _, has ->
                    if (!has || page == p) return@setOnFocusChangeListener
                    touched = true
                    page = p
                    for (i in 1 until header.childCount) header.getChildAt(i).isSelected = i - 1 == p
                    episodes.adapter = EpisodeAdapter(all.drop(p * PAGE).take(PAGE))
                }
            }, tabParams())
        }
    }

    private fun bindButtons() {
        val m = media ?: return
        val play = findViewById<TextView>(R.id.btnPlay)
        play.visibility = View.VISIBLE
        val restart = findViewById<TextView>(R.id.btnRestart)
        val last = lastWatched()?.takeIf { !it.completed && it.position > 30 }
        val label = when {
            last == null -> null
            m.isMovie -> ""
            m.type == "show" -> "${Issue.label(last.episode)} · "
            else -> "第 ${last.episode} 集 · "
        }
        val nothing = found.isEmpty() && findDone
        play.text = when {
            found.isEmpty() && !findDone -> "▶  正在找片源…"
            nothing -> "重新查找"
            last != null -> "▶  继续播放 · ${label}剩 ${((last.duration - last.position) / 60).toInt().coerceAtLeast(1)} 分钟"
            m.isMovie -> "▶  播放"
            else -> "▶  从第 1 集播放"
        }
        play.setOnClickListener {
            if (found.isEmpty() && findDone) {
                autoPlay = false
                startFinding(m)
            } else {
                play(resume = true)
            }
        }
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
        autoPlay = false
        // 从头：剧集是第 1 集，综艺是排在最前的一期（跳过片段）
        val target = index ?: (if (resume) lastWatched()?.let { indexOf(it.episode) }?.takeIf { it >= 0 } else null) ?: entries().firstOrNull() ?: 0
        // 接着看：电影看最近一条进度，剧集看这一集自己的进度；看完了、只看了开头的从头放
        val record = when {
            !resume -> null
            m.isMovie -> lastWatched()
            else -> numbers().getOrNull(target)?.let { n -> m.positions.filter { it.episode == n }.maxByOrNull { it.at } }
        }
        val startMs = record?.takeIf { !it.completed && it.position > 30 }?.let { (it.position * 1000).toLong() } ?: -1L
        // 当前片源排第一，其他找到的片源按速度跟在后面，都能在播放器里当线路换
        prober?.cancel()
        val ordered = listOf(f) + rankedFound().filter { it.source.key != f.source.key }
        // 长剧可能把早先的片源挤出 Repo。起播前把详情页仍持有的完整列表交给播放器。
        Finder.publish(m.id, ordered, findDone)
        Sync.rememberCard(m.toCard())
        com.moovie.tv.data.Repo.remember(vod)
        startActivity(PlayerActivity.forMedia(this, vod.source.key, vod.id, 0, target, m.id, m.season, m.type, startMs, ordered))
    }

    /** shown 是这一页要列出的集（线路里的序号）。 */
    inner class EpisodeAdapter(private val shown: List<Int>) : RecyclerView.Adapter<EpisodeAdapter.VH>() {
        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val text: TextView = view.findViewById(R.id.label)
            val progress: ProgressBar = view.findViewById(R.id.progress)
        }

        private val list = currentLine()?.episodes.orEmpty()
        private val nums = numbers()
        private val flat = Issue.flat(nums.filterNotNull())

        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_episode, parent, false))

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
            holder.itemView.isSelected = current
            // 看完的集字暗一点；看到一半的集底下一条进度
            holder.text.alpha = if (record?.completed == true && !current) 0.5f else 1f
            val percent = if (record != null && !record.completed && record.duration > 0) (record.position * 100 / record.duration).toInt() else 0
            holder.progress.visibility = if (percent in 1..99) View.VISIBLE else View.GONE
            holder.progress.progress = percent
            val name = if (isShow) Issue.label(number) else episode.label
            Focus.card(holder.itemView, 1.08f) {
                touched = true
                tip.text = when {
                    record?.completed == true -> "$name · 看过了，按 OK 重新看"
                    percent > 0 -> "$name · 看到 $percent%，按 OK 接着看"
                    else -> name
                }
            }
            holder.itemView.setOnClickListener { play(resume = record != null && !record.completed, index = index) }
        }
    }
}
