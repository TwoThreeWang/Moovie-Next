package com.moovie.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.R
import com.moovie.tv.data.Config
import com.moovie.tv.data.Match
import com.moovie.tv.data.Repo
import com.moovie.tv.data.Vod
import com.moovie.tv.net.Card
import com.moovie.tv.net.InputServer
import com.moovie.tv.net.NetError
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * 搜索：在影牛的作品库里按片名、原名、别名找（/api/tv/search），选中后进详情再去资源站找片源。
 * 三种输入方式，都不用改服务端：
 *   - 盒子自带的输入法（一般有拼音）：按 OK 打开；
 *   - 语音：盒子装了语音识别才显示按钮；
 *   - 手机：右上角二维码，手机连同一个 Wi-Fi 扫码后在手机上打字（InputServer，局域网直连）。
 * 停止输入片刻后自动搜；打开过的结果记进搜索记录，下次直接选。
 */
class SearchActivity : BaseActivity() {
    companion object {
        private const val PREFS = "search"
        private const val MAX_HISTORY = 8
        private const val HINT = "按 OK 打开输入法，或者用手机扫右上角的码输入；按 ↓ 到结果"
    }

    private lateinit var query: EditText
    private lateinit var status: TextView
    private lateinit var tip: TextView
    private lateinit var history: LinearLayout
    private lateinit var grid: PosterGrid
    private var job: Job? = null
    private var last = ""
    private var phoneJob: Job? = null
    /** 影牛作品库里没有、在资源站里直接搜到的（卡片编号是负数）。 */
    private val loose = LinkedHashMap<Long, Vod>()

    private val voice = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!text.isNullOrBlank()) setQuery(text.trim().trimEnd('。', '.', '？', '?'))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)
        query = findViewById(R.id.query)
        status = findViewById(R.id.status)
        tip = findViewById(R.id.tip)
        history = findViewById(R.id.history)
        status.text = HINT
        grid = PosterGrid(findViewById<VerticalGridView>(R.id.grid), { card, _ ->
            tip.text = if (card.id < 0) "${cardLine(card)} · 资源站「${loose[card.id]?.source?.name ?: ""}」，影牛没有这部的资料，进度只记在这台电视上" else cardLine(card)
        }, showTitles = true) { card ->
            remember(last)
            val vod = loose[card.id]
            if (vod != null) {
                Repo.remember(vod)
                startActivity(Intent(this, DetailActivity::class.java).putExtra(DetailActivity.EXTRA_SOURCE, vod.source.key).putExtra(DetailActivity.EXTRA_VOD, vod.id))
            } else startActivity(MediaActivity.intent(this, card))
        }
        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { search(s?.toString().orEmpty(), 280) }
        })
        query.setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                search(query.text.toString(), 0)
                if (grid.itemCount > 0) findViewById<View>(R.id.grid).requestFocus()
                true
            } else false
        }
        setupVoice()
        bindHistory()
        query.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        if (interrupted) {
            interrupted = false
            search(query.text.toString(), 0)
        }
        // 用手机输入：搜索页在前台时才开着
        val phone = findViewById<View>(R.id.phone)
        phone.visibility = View.GONE
        phoneJob = lifecycleScope.launch {
            val server = InputServer { text -> if (isActive) setQuery(text) }
            try {
                val bitmap = withContext(Dispatchers.IO) {
                    server.start()?.let { Qr.bitmap(it, 256) }
                } ?: return@launch
                findViewById<ImageView>(R.id.qr).setImageBitmap(bitmap)
                phone.visibility = View.VISIBLE
                awaitCancellation()
            } finally {
                server.stop()
            }
        }
    }

    private var interrupted = false
    override fun onStop() {
        if (job?.isActive == true) {
            job?.cancel()
            interrupted = true
            requested = ""
        }
        phoneJob?.cancel()
        super.onStop()
    }

    private fun setQuery(text: String) {
        if (text == query.text.toString()) return
        query.setText(text)
        query.setSelection(query.text.length)
    }

    /** 盒子上有语音识别（系统或者输入法提供）才显示语音按钮。 */
    private fun setupVoice() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "说出片名")
        val available = packageManager.queryIntentActivities(intent, 0).isNotEmpty()
        findViewById<View>(R.id.btnVoice).apply {
            visibility = if (available) View.VISIBLE else View.GONE
            setOnClickListener { runCatching { voice.launch(intent) }.onFailure { toast("这台盒子用不了语音输入") } }
        }
    }

    private var requested = ""
    private fun search(text: String, wait: Long) {
        val q = text.trim()
        if (q == requested && (last == q || wait > 0)) return
        job?.cancel()
        requested = q
        if (q != last) {
            last = ""
            grid.items = emptyList()
            loose.clear()
            tip.text = ""
        }
        if (q.isEmpty()) { status.text = HINT; return }
        job = lifecycleScope.launch {
            val started = SystemClock.uptimeMillis()
            val cached = TvApi.cachedSearch(q)
            val library = cached?.items.orEmpty()
            val direct = if (loose.isEmpty() && library.size < 3) {
                Repo.cachedSearch(q).map(::sourceCard)
            } else grid.items.filter { it.id < 0 }
            if (library.isNotEmpty() || direct.isNotEmpty()) {
                grid.items = library + direct
                last = q
                updateCount(q)
                firstContent("search_cache", started)
            } else {
                status.text = "正在搜「$q」…"
                delay(wait)
            }
            last = q
            val submitted = SystemClock.uptimeMillis()
            try {
                val page = cached ?: TvApi.search(q)
                if (cached == null && (page.items.isNotEmpty() || direct.isEmpty())) {
                    grid.items = page.items + direct
                    if (page.items.isNotEmpty() && direct.isEmpty()) firstContent("search_network", submitted)
                    updateCount(q)
                }
                if (page.items.size < 3) coroutineScope {
                    // 补搜被取消或失败时只留下快速结果，下次仍可重试。
                    if (page.fast && q.codePointCount(0, q.length) in 2..60) launch {
                        try {
                            val more = TvApi.search(q, fast = false).items
                            val first = grid.itemCount == 0 && more.isNotEmpty()
                            grid.items = more + grid.items.filter { it.id < 0 }
                            if (first) firstContent("search_network", submitted)
                            updateCount(q)
                        } catch (e: Exception) {
                            if (e is CancellationException || e is SignedOutException) throw e
                            // 保留已显示的快速结果和资源站结果。
                        }
                    }
                    searchSources(q, submitted)
                }
                updateCount(q, finished = true)
            } catch (e: SignedOutException) {
                signedOut()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                requested = ""
                status.text = if (grid.itemCount > 0) "已显示最近的搜索结果，按 ↓ 选择" else "搜索失败：${NetError.describe(e).text}"
            }
        }
    }

    private fun updateCount(q: String, finished: Boolean = false) {
        val count = grid.itemCount - loose.size
        status.text = when {
            grid.itemCount == 0 && !finished -> "正在搜「$q」…"
            grid.itemCount == 0 -> "没找到「$q」，换个写法试试（原名、别名也能搜）"
            loose.isEmpty() -> "「$q」找到 $count 部，按 ↓ 选择"
            else -> "「$q」：作品库 $count 部，资源站里直接搜到 ${loose.size} 部，按 ↓ 选择"
        }
    }

    private fun sourceCard(vod: Vod): Card {
        val id = -1L - loose.size
        loose[id] = vod
        val type = if (vod.kind == "movie") "movie" else if (vod.isSeries) "tv" else ""
        return Card(id, type, vod.name, vod.year, vod.pic, "", 0.0,
            vod.lines.maxOfOrNull { it.episodes.size } ?: 0, vod.summary, emptyList(), "", vod.source.name)
    }

    /** 各源独立返回。解析、标题归一化在后台做，主线程只负责合并和追加。 */
    private suspend fun searchSources(q: String, started: Long) = coroutineScope {
        val seen = loose.values.mapTo(HashSet()) { Match.normalizeTitle(it.name) + "|" + it.year }
        if (loose.size >= 21) return@coroutineScope
        val sources = Repo.ordered(Config.current?.sources.orEmpty())
        sources.forEach { source ->
            launch {
                val results = try {
                    withContext(Dispatchers.Default) {
                        Repo.search(source, q, 10_000).filter { Match.incompleteKind(it).isEmpty() }
                            .map { (Match.normalizeTitle(it.name) + "|" + it.year) to it }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    return@launch
                }
                val extra = ArrayList<Card>()
                for ((key, vod) in results) {
                    if (loose.size >= 21) break
                    if (!seen.add(key)) continue
                    Repo.remember(vod)
                    extra += sourceCard(vod)
                }
                if (extra.isNotEmpty()) {
                    if (grid.itemCount == 0) firstContent("search_source", started)
                    Repo.rememberSearch(q, loose.values.toList())
                    grid.append(extra)
                    updateCount(q)
                    if (loose.size >= 21) this@coroutineScope.coroutineContext.cancelChildren()
                }
            }
        }
    }

    // ---------------- 搜索记录 ----------------

    private fun loadHistory(): List<String> {
        val text = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("history", "[]") ?: "[]"
        val list = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until list.length()).map { list.optString(it) }.filter { it.isNotBlank() }
    }

    /** 打开了搜索结果才记：说明这个词搜得到想要的。 */
    private fun remember(word: String) {
        if (word.isBlank()) return
        val list = (listOf(word) + loadHistory().filter { it != word }).take(MAX_HISTORY)
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("history", JSONArray(list).toString()).apply()
        bindHistory()
    }

    private fun bindHistory() {
        val words = loadHistory()
        history.removeAllViews()
        history.visibility = if (words.isEmpty()) View.GONE else View.VISIBLE
        if (words.isEmpty()) return
        history.addView(TextView(this).apply {
            text = "搜过"
            setTextAppearance(R.style.Text_Dim)
            textSize = 12f
        })
        val density = resources.displayMetrics.density
        for (word in words) {
            val chip = TextView(this).apply {
                text = word
                textSize = 12f
                setTextColor(resources.getColorStateList(R.color.pill_text, theme))
                setBackgroundResource(R.drawable.bg_tab)
                gravity = android.view.Gravity.CENTER
                setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                isFocusable = true
                setOnClickListener { setQuery(word); search(word, 0) }
            }
            history.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (26 * density).toInt()).apply {
                marginStart = (8 * density).toInt()
            })
        }
    }
}
