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
import com.moovie.tv.net.DiscoverOption
import com.moovie.tv.net.NetError
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 发现：和网页端发现页共用筛选条件，不用打字就能找「今晚看什么」。
 * 顶栏按 OK 从下面升起选项。
 * 上半屏是焦点那部片的舞台，下半屏 7 列海报墙，翻到底自动接下一页。上次选的条件记在本机。
 */
class DiscoverActivity : BaseActivity() {
    private enum class Filter(val title: String, val pillId: Int) {
        TYPE("类型", R.id.fType), GENRE("类别", R.id.fGenre), COUNTRY("地区", R.id.fCountry),
        PERIOD("年代", R.id.fDecade), SORT("排序", R.id.fSort)
    }

    private val types = listOf("" to "全部类型", "movie" to "电影", "tv" to "剧集", "anime" to "动漫", "show" to "综艺", "short" to "短剧")
    private val legacyPeriods = listOf(DiscoverOption("", "全部年代")) +
        listOf(2020, 2010, 2000, 1990, 1980).map {
            DiscoverOption("decade=$it", if (it == 1980 || it == 1990) "${it % 100}年代" else "${it}年代")
        }
    private val sorts = listOf("hot" to "最热", "rating" to "高分", "new" to "最新")

    private var type = ""
    private var genre = ""
    private var country = ""
    private var period = ""
    private var countries: List<DiscoverOption> = emptyList()
    private var periods: List<DiscoverOption> = legacyPeriods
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
    private lateinit var btnReset: View
    private lateinit var sheet: View
    private var sheetFor: Filter? = null
    private var sheetListsOpen = false
    private var listsJob: kotlinx.coroutines.Job? = null
    private var pendingPic = ""
    private val swap = Runnable { backdrop.show(pendingPic) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_discover)
        backdrop = Backdrop(findViewById(R.id.backA), findViewById(R.id.backB))
        status = findViewById(R.id.status)
        btnReset = findViewById(R.id.btnReset)
        sheet = findViewById(R.id.sheet)
        gridView = findViewById(R.id.grid)
        findViewById<TextView>(R.id.clock).text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        grid = PosterGrid(gridView, ::onCardFocused) { card -> startActivity(MediaActivity.intent(this, card)) }

        getSharedPreferences("discover", Context.MODE_PRIVATE).run {
            type = getString("type", "") ?: ""
            genre = getString("genre", "") ?: ""
            country = getString("country", "") ?: ""
            period = getString("period", null) ?: getInt("decade", 0).takeIf { it > 0 }?.let { "decade=$it" }.orEmpty()
            sort = getString("sort", "hot") ?: "hot"
        }
        for (filter in Filter.values()) pill(filter.pillId).setOnClickListener { openSheet(filter) }
        findViewById<View>(R.id.btnLists).setOnClickListener { openListsSheet() }
        btnReset.setOnClickListener { resetFilters() }
        renderPills()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (sheetFor != null || sheetListsOpen) closeSheet(null) else finish() }
        })
        load(reset = true)
    }

    private fun pill(id: Int) = findViewById<TextView>(id)

    private fun periodLabel(): String = periods.firstOrNull { it.key == period }?.label ?: when {
        period.startsWith("before=") -> "${period.substringAfter('=')}年前"
        period.startsWith("decade=") -> "${period.substringAfter('=')}年代"
        else -> "全部年代"
    }

    private fun renderPills() {
        pill(R.id.fType).text = types.firstOrNull { it.first == type }?.second ?: "全部类型"
        pill(R.id.fGenre).text = genre.ifEmpty { "全部类别" }
        pill(R.id.fCountry).text = country.ifEmpty { "全部地区" }
        val showCountry = type != "short" && (countries.isNotEmpty() || country.isNotEmpty())
        pill(R.id.fCountry).visibility = if (showCountry) View.VISIBLE else View.GONE
        pill(R.id.fDecade).text = periodLabel()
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
            btnReset.visibility = View.GONE
            showLoading(true)
        }
        pageJob?.cancel()
        pageJob = lifecycleScope.launch {
            val page = try {
                TvApi.discover(type, genre, country, period, sort, offset)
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
            countries = page.countries
            periods = page.periods.ifEmpty { legacyPeriods }
            // 旧服务端没有新增筛选能力，清掉曾经在新服务端选择的条件。
            if ((page.countries.isEmpty() && type != "short" && country.isNotEmpty()) ||
                (page.periods.isEmpty() && period.startsWith("before="))) {
                if (page.countries.isEmpty()) country = ""
                if (page.periods.isEmpty() && period.startsWith("before=")) period = ""
                getSharedPreferences("discover", Context.MODE_PRIVATE).edit()
                    .putString("country", country).putString("period", period).apply()
            }
            renderPills()
            more = page.more
            offset += page.items.size
            if (!reset) { grid.append(page.items); return@launch }
            grid.items = page.items
            gridView.selectedPosition = 0
            if (page.items.isEmpty()) {
                firstLoad = false // 第一次查出来是空的：之后换条件拿到结果时，焦点留在筛选上，不再跳进海报墙
                status.visibility = View.VISIBLE
                status.text = "没有符合条件的片子，换个条件试试"
                val filtered = type.isNotEmpty() || genre.isNotEmpty() || country.isNotEmpty() || period.isNotEmpty() || sort != "hot"
                btnReset.visibility = if (filtered) View.VISIBLE else View.GONE
                clearStage()
                if (sheetFor == null && !sheetListsOpen && currentFocus == null) {
                    if (filtered) btnReset.requestFocus() else pill(R.id.fType).requestFocus()
                }
                return@launch
            }
            status.visibility = View.GONE
            btnReset.visibility = View.GONE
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
            sorts.firstOrNull { it.first == sort }?.second,
            country.ifEmpty { null },
            period.ifEmpty { null }?.let { periodLabel() },
            genre.ifEmpty { null },
            types.firstOrNull { it.first == type && type.isNotEmpty() }?.second,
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

    private fun fillSheetChips(options: List<Pair<String, String>>, current: String, perRow: Int = 6, equalWidth: Boolean = false, onPick: (String) -> Unit): View? {
        val container = findViewById<LinearLayout>(R.id.sheetChips)
        container.removeAllViews()
        val density = resources.displayMetrics.density
        var focus: View? = null
        options.chunked(perRow).forEachIndexed { rowIndex, rowOptions ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
            }
            rowOptions.forEachIndexed { i, (value, label) ->
                val chip = TextView(this).apply {
                    text = label
                    textSize = 15f
                    paint.isFakeBoldText = true
                    gravity = Gravity.CENTER
                    minWidth = (58 * density).toInt()
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding((14 * density).toInt(), 0, (14 * density).toInt(), 0)
                    setTextColor(resources.getColorStateList(R.color.pill_text, theme))
                    setBackgroundResource(R.drawable.bg_chip)
                    isFocusable = true
                    isSelected = value == current
                    setOnClickListener { onPick(value) }
                }
                row.addView(chip, LinearLayout.LayoutParams(if (equalWidth) 0 else ViewGroup.LayoutParams.WRAP_CONTENT, (42 * density).toInt(), if (equalWidth) 1f else 0f).apply { if (i > 0) marginStart = (8 * density).toInt() })
                Focus.card(chip, 1.06f)
                if (value == current) focus = chip else if (focus == null) focus = chip
            }
            container.addView(row, LinearLayout.LayoutParams(if (equalWidth) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (rowIndex > 0) topMargin = (8 * density).toInt() })
        }
        return focus
    }

    private fun openSheet(filter: Filter) {
        val options: List<Pair<String, String>> = when (filter) {
            Filter.TYPE -> types
            Filter.GENRE -> listOf("" to "全部类别") + genres.map { it to it }
            Filter.COUNTRY -> countries.ifEmpty { listOf(DiscoverOption("", "全部地区")) }.map { it.key to it.label }
            Filter.PERIOD -> periods.map { it.key to it.label }
            Filter.SORT -> sorts
        }
        val current = when (filter) {
            Filter.TYPE -> type
            Filter.GENRE -> genre
            Filter.COUNTRY -> country
            Filter.PERIOD -> period
            Filter.SORT -> sort
        }
        sheetFor = filter
        sheetListsOpen = false
        findViewById<TextView>(R.id.sheetTitle).text = filter.title
        val focus = fillSheetChips(options, current) { value -> closeSheet { choose(filter, value) } }
        // 焦点关在面板里：后面的筛选和海报暂时不能选
        setBehindFocusable(false)
        sheet.visibility = View.VISIBLE
        focus?.requestFocus()
    }

    private fun openListsSheet(offset: Int = 0) {
        listsJob?.cancel()
        val pageSize = 12
        sheetFor = null
        sheetListsOpen = true
        findViewById<TextView>(R.id.sheetTitle).text = "片单 · 正在读取…"
        val container = findViewById<LinearLayout>(R.id.sheetChips)
        container.removeAllViews()
        setBehindFocusable(false)
        sheet.visibility = View.VISIBLE
        listsJob = lifecycleScope.launch {
            try {
                val page = TvApi.library("lists", offset, pageSize)
                val lists = page.lists
                if (!sheetListsOpen) return@launch
                if (lists.isEmpty() && offset == 0) { closeSheet(null); toast("还没有公开片单"); return@launch }
                findViewById<TextView>(R.id.sheetTitle).text = "片单 · 第 ${offset / pageSize + 1} 页"
                val bySlug = lists.associateBy { it.slug }
                val previous = "\u0000previous"
                val next = "\u0000next"
                val options = lists.map { it.slug to it.title }.toMutableList()
                if (offset > 0) options += previous to "上一页"
                if (page.more && lists.isNotEmpty()) options += next to "下一页"
                val focus = fillSheetChips(options, "", perRow = 2, equalWidth = true) { slug ->
                    when (slug) {
                        previous -> openListsSheet((offset - pageSize).coerceAtLeast(0))
                        next -> openListsSheet(offset + lists.size)
                        else -> closeSheet {
                            bySlug[slug]?.let { startActivity(ListActivity.intent(this@DiscoverActivity, it.slug, it.title)) }
                        }
                    }
                }
                focus?.requestFocus()
            } catch (e: SignedOutException) {
                signedOut()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (sheetListsOpen) { closeSheet(null); toast("读不到片单：${NetError.describe(e).text}") }
            }
        }
    }

    private fun closeSheet(then: (() -> Unit)?) {
        val from = sheetFor
        val wasLists = sheetListsOpen
        if (from == null && !wasLists) return
        sheetFor = null
        sheetListsOpen = false
        listsJob?.cancel()
        listsJob = null
        sheet.visibility = View.GONE
        setBehindFocusable(true)
        if (from != null) pill(from.pillId).requestFocus() else findViewById<View>(R.id.btnLists).requestFocus()
        then?.invoke()
    }

    private fun setBehindFocusable(on: Boolean) {
        for (filter in Filter.values()) pill(filter.pillId).isFocusable = on
        findViewById<View>(R.id.btnLists).isFocusable = on
        btnReset.isFocusable = on
        gridView.descendantFocusability = if (on) ViewGroup.FOCUS_AFTER_DESCENDANTS else ViewGroup.FOCUS_BLOCK_DESCENDANTS
    }

    private fun resetFilters() {
        type = ""; genre = ""; country = ""; period = ""; sort = "hot"; genres = emptyList()
        getSharedPreferences("discover", Context.MODE_PRIVATE).edit()
            .putString("type", type).putString("genre", genre).putString("country", country)
            .putString("period", period).putString("sort", sort).apply()
        renderPills()
        load(reset = true)
    }

    private fun choose(filter: Filter, value: String) {
        when (filter) {
            Filter.TYPE -> {
                if (value == type) return
                // 短剧的类别、地区和年代分布与其他类型不同，换进换出短剧时一并清空
                if (value == "short" || type == "short") { genre = ""; genres = emptyList(); country = ""; countries = emptyList(); period = "" }
                type = value
            }
            Filter.GENRE -> { if (value == genre) return; genre = value }
            Filter.COUNTRY -> { if (value == country) return; country = value }
            Filter.PERIOD -> { if (value == period) return; period = value }
            Filter.SORT -> { if (value == sort) return; sort = value }
        }
        getSharedPreferences("discover", Context.MODE_PRIVATE).edit()
            .putString("type", type).putString("genre", genre).putString("country", country)
            .putString("period", period).putString("sort", sort).apply()
        renderPills()
        load(reset = true)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
