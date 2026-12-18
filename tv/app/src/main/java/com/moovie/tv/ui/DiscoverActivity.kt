package com.moovie.tv.ui

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.R
import com.moovie.tv.net.Card
import com.moovie.tv.net.NetError
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 发现：和网页端发现页同一套筛选（类型、类别、年代、排序），不用打字就能找「今晚看什么」。
 * 顶栏四个筛选，按 OK 从下面升起选项（不像网页那样把选项一行行摆开，电视上会把海报挤出屏幕）。
 * 上半屏是焦点那部片的舞台，下半屏 7 列海报墙，翻到底自动接下一页。上次选的条件记在本机。
 */
class DiscoverActivity : BaseActivity() {
    private enum class Filter(val title: String) { TYPE("类型"), GENRE("类别"), DECADE("年代"), SORT("排序") }

    private val types = listOf("" to "全部类型", "movie" to "电影", "tv" to "剧集", "anime" to "动漫", "show" to "综艺", "short" to "短剧")
    private val decades = listOf(0 to "全部年代", 2020 to "2020 年代", 2010 to "2010 年代", 2000 to "2000 年代", 1990 to "90 年代", 1980 to "80 年代")
    private val sorts = listOf("hot" to "最热", "rating" to "高分", "new" to "最新")

    private var type = ""
    private var genre = ""
    private var decade = 0
    private var sort = "hot"
    private var genres: List<String> = emptyList()

    private var offset = 0
    private var more = false
    private var loading = false
    private var token = 0
    private var firstLoad = true

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var backdrop: Backdrop
    private lateinit var grid: PosterGrid
    private lateinit var gridView: VerticalGridView
    private lateinit var status: TextView
    private lateinit var sheet: View
    private var sheetFor: Filter? = null
    private var pendingPic = ""
    private val swap = Runnable { backdrop.show(pendingPic) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_discover)
        backdrop = Backdrop(findViewById(R.id.backA), findViewById(R.id.backB))
        status = findViewById(R.id.status)
        sheet = findViewById(R.id.sheet)
        gridView = findViewById(R.id.grid)
        findViewById<TextView>(R.id.clock).text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        grid = PosterGrid(gridView, ::onCardFocused) { card -> startActivity(MediaActivity.intent(this, card)) }

        getSharedPreferences("discover", Context.MODE_PRIVATE).run {
            type = getString("type", "") ?: ""
            genre = getString("genre", "") ?: ""
            decade = getInt("decade", 0)
            sort = getString("sort", "hot") ?: "hot"
        }
        pill(R.id.fType).setOnClickListener { openSheet(Filter.TYPE) }
        pill(R.id.fGenre).setOnClickListener { openSheet(Filter.GENRE) }
        pill(R.id.fDecade).setOnClickListener { openSheet(Filter.DECADE) }
        pill(R.id.fSort).setOnClickListener { openSheet(Filter.SORT) }
        renderPills()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (sheetFor != null) closeSheet(null) else finish() }
        })
        load(reset = true)
    }

    private fun pill(id: Int) = findViewById<TextView>(id)

    private fun renderPills() {
        pill(R.id.fType).text = types.firstOrNull { it.first == type }?.second ?: "全部类型"
        pill(R.id.fGenre).text = genre.ifEmpty { "全部类别" }
        pill(R.id.fDecade).text = decades.firstOrNull { it.first == decade }?.second ?: "全部年代"
        pill(R.id.fSort).text = sorts.firstOrNull { it.first == sort }?.second ?: "最热"
    }

    /** reset 为 true 时从头读（换了条件）；否则接着往下翻一页。 */
    private var pageJob: kotlinx.coroutines.Job? = null
    private fun load(reset: Boolean) {
        if (loading && !reset) return
        val mine = ++token
        loading = true
        if (reset) {
            offset = 0
            more = false
            status.visibility = View.GONE
            showLoading(true)
        }
        pageJob?.cancel()
        pageJob = lifecycleScope.launch {
            val page = try {
                TvApi.discover(type, genre, decade, sort, offset)
            } catch (e: SignedOutException) {
                signedOut(); return@launch
            } catch (e: Exception) {
                if (mine != token) return@launch
                loading = false
                if (reset) { showLoading(false); grid.items = emptyList(); status.visibility = View.VISIBLE; status.text = "读取失败：${NetError.describe(e).text}" } else toast("没读到下一页：${NetError.describe(e).text}")
                return@launch
            }
            if (mine != token) return@launch // 读的时候又换了条件
            loading = false
            if (reset) showLoading(false)
            if (page.genres.isNotEmpty()) genres = page.genres
            more = page.more
            offset += page.items.size
            if (!reset) { grid.append(page.items); return@launch }
            grid.items = page.items
            gridView.selectedPosition = 0
            if (page.items.isEmpty()) {
                firstLoad = false // 第一次查出来是空的：之后换条件拿到结果时，焦点留在筛选上，不再跳进海报墙
                status.visibility = View.VISIBLE
                status.text = "没有符合条件的片子，换个条件试试"
                clearStage()
                if (sheetFor == null && currentFocus == null) pill(R.id.fType).requestFocus()
                return@launch
            }
            status.visibility = View.GONE
            onCardFocused(page.items[0], 0)
            // 第一次进来焦点直接落在海报上；换条件时焦点留在筛选上
            if (firstLoad) { firstLoad = false; gridView.requestFocus() }
        }
    }

    private fun onCardFocused(card: Card, index: Int) {
        // 翻到最后两行时接下一页
        if (more && !loading && index >= grid.itemCount - 14) load(reset = false)
        findViewById<TextView>(R.id.count).text = "${index + 1} / ${grid.itemCount}${if (more) "+" else ""}"
        findViewById<TextView>(R.id.kicker).text = listOf(
            sorts.firstOrNull { it.first == sort }?.second, genre.ifEmpty { null }, types.firstOrNull { it.first == type && type.isNotEmpty() }?.second,
        ).filterNotNull().joinToString(" · ")
        findViewById<TextView>(R.id.title).text = card.title
        findViewById<TextView>(R.id.meta).text = Stage.meta(listOfNotNull(
            card.year.takeIf { it > 0 }?.toString(), card.typeLabel.ifEmpty { null }, card.genres.take(2).joinToString(" / ").ifEmpty { null },
            if (card.episodes > 0 && card.type != "movie") "${card.episodes} 集" else null,
        ), Stage.rating(card.rating, "评分"))
        findViewById<TextView>(R.id.summary).text = card.summary
        val pic = card.backdrop.ifEmpty { card.poster }
        if (pic == pendingPic) return
        val first = pendingPic.isEmpty()
        pendingPic = pic
        ui.removeCallbacks(swap)
        backdrop.cancelPending()
        if (pic.isNotEmpty()) ui.postDelayed(swap, if (first) 0L else 300L)
    }

    private fun clearStage() {
        for (id in listOf(R.id.count, R.id.kicker, R.id.title, R.id.meta, R.id.summary)) findViewById<TextView>(id).text = ""
    }

    // ---------------- 选项面板 ----------------

    private fun openSheet(filter: Filter) {
        val options: List<Pair<String, String>> = when (filter) {
            Filter.TYPE -> types
            Filter.GENRE -> listOf("" to "全部类别") + genres.map { it to it }
            Filter.DECADE -> decades.map { it.first.toString() to it.second }
            Filter.SORT -> sorts
        }
        val current = when (filter) {
            Filter.TYPE -> type
            Filter.GENRE -> genre
            Filter.DECADE -> decade.toString()
            Filter.SORT -> sort
        }
        sheetFor = filter
        findViewById<TextView>(R.id.sheetTitle).text = filter.title
        val chips = findViewById<LinearLayout>(R.id.sheetChips)
        chips.removeAllViews()
        val density = resources.displayMetrics.density
        var focus: View? = null
        options.forEachIndexed { i, (value, label) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 15f
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                minWidth = (58 * density).toInt()
                setPadding((14 * density).toInt(), 0, (14 * density).toInt(), 0)
                setTextColor(resources.getColorStateList(R.color.pill_text, theme))
                setBackgroundResource(R.drawable.bg_chip)
                isFocusable = true
                isSelected = value == current
                setOnClickListener { closeSheet { choose(filter, value) } }
            }
            chips.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (44 * density).toInt()).apply { if (i > 0) marginStart = (8 * density).toInt() })
            Focus.card(chip, 1.06f)
            if (value == current) focus = chip else if (focus == null) focus = chip
        }
        // 焦点关在面板里：后面的筛选和海报暂时不能选
        setBehindFocusable(false)
        sheet.visibility = View.VISIBLE
        focus?.requestFocus()
    }

    private fun closeSheet(then: (() -> Unit)?) {
        val from = sheetFor ?: return
        sheetFor = null
        sheet.visibility = View.GONE
        setBehindFocusable(true)
        pill(when (from) { Filter.TYPE -> R.id.fType; Filter.GENRE -> R.id.fGenre; Filter.DECADE -> R.id.fDecade; Filter.SORT -> R.id.fSort }).requestFocus()
        then?.invoke()
    }

    private fun setBehindFocusable(on: Boolean) {
        for (id in listOf(R.id.fType, R.id.fGenre, R.id.fDecade, R.id.fSort)) pill(id).isFocusable = on
        gridView.descendantFocusability = if (on) ViewGroup.FOCUS_AFTER_DESCENDANTS else ViewGroup.FOCUS_BLOCK_DESCENDANTS
    }

    private fun choose(filter: Filter, value: String) {
        when (filter) {
            Filter.TYPE -> {
                if (value == type) return
                // 短剧的类别和其他类型不一样，换进换出短剧时清掉类别
                if (value == "short" || type == "short") { genre = ""; genres = emptyList() }
                type = value
            }
            Filter.GENRE -> { if (value == genre) return; genre = value }
            Filter.DECADE -> { val d = value.toIntOrNull() ?: 0; if (d == decade) return; decade = d }
            Filter.SORT -> { if (value == sort) return; sort = value }
        }
        getSharedPreferences("discover", Context.MODE_PRIVATE).edit()
            .putString("type", type).putString("genre", genre).putInt("decade", decade).putString("sort", sort).apply()
        renderPills()
        load(reset = true)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
