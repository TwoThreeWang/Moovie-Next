package com.moovie.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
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
import com.moovie.tv.net.InputServer
import com.moovie.tv.net.NetError
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray

/**
 * 搜索：在影牛的作品库里按片名、原名、别名找（/api/tv/search），选中后进详情再去资源站找片源。
 * 三种输入方式，都不用改服务端：
 *   - 盒子自带的输入法（一般有拼音）：按 OK 打开；
 *   - 语音：盒子装了语音识别才显示按钮；
 *   - 手机：右上角二维码，手机连同一个 Wi-Fi 扫码后在手机上打字（InputServer，局域网直连）。
 * 停止输入半秒后自动搜；打开过的结果记进搜索记录，下次直接选。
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
    private var server: InputServer? = null
    /** 影牛作品库里没有、在资源站里直接搜到的（卡片编号是负数）。 */
    private val loose = HashMap<Long, com.moovie.tv.data.Vod>()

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
        }) { card ->
            remember(last)
            val vod = loose[card.id]
            if (vod != null) startActivity(Intent(this, DetailActivity::class.java).putExtra(DetailActivity.EXTRA_SOURCE, vod.source.key).putExtra(DetailActivity.EXTRA_VOD, vod.id))
            else startActivity(MediaActivity.intent(this, card.id))
        }
        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { search(s?.toString().orEmpty(), 500) }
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
        // 用手机输入：搜索页在前台时才开着
        val s = InputServer { text -> setQuery(text) }
        val url = s.start()
        server = s
        val phone = findViewById<View>(R.id.phone)
        if (url == null) { phone.visibility = View.GONE; return }
        findViewById<ImageView>(R.id.qr).setImageBitmap(Qr.bitmap(url, 256))
        phone.visibility = View.VISIBLE
    }

    override fun onStop() {
        server?.stop()
        server = null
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

    private fun search(text: String, wait: Long) {
        val q = text.trim()
        if (q == last) return
        job?.cancel()
        job = lifecycleScope.launch {
            delay(wait)
            last = q
            if (q.isEmpty()) { grid.items = emptyList(); status.text = HINT; return@launch }
            status.text = "正在搜「$q」…"
            try {
                val items = TvApi.search(q)
                grid.items = items
                status.text = if (items.isEmpty()) "作品库里没有「$q」，正在资源站里直接找…" else "「$q」找到 ${items.size} 部，按 ↓ 选择"
                // 作品库里很少：再去资源站直接搜（影牛没有资料的片子也能看，进度只记在本机）
                if (items.size < 3) {
                    val extra = searchSources(q)
                    if (last != q) return@launch
                    grid.items = items + extra
                    status.text = when {
                        items.isEmpty() && extra.isEmpty() -> "没找到「$q」，换个写法试试（原名、别名也能搜）"
                        extra.isEmpty() -> "「$q」找到 ${items.size} 部，按 ↓ 选择"
                        else -> "「$q」：作品库 ${items.size} 部，资源站里直接搜到 ${extra.size} 部，按 ↓ 选择"
                    }
                }
            } catch (e: SignedOutException) {
                signedOut()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                last = ""
                status.text = "搜索失败：${NetError.describe(e).text}"
            }
        }
    }

    /** 在各个资源站里直接搜片名，每个源最多等 6 秒；同名同年的只留一条。 */
    private suspend fun searchSources(q: String): List<com.moovie.tv.net.Card> = kotlinx.coroutines.coroutineScope {
        val sources = com.moovie.tv.data.Config.current?.sources.orEmpty()
        val gate = Semaphore(24)
        val found = sources.map { source ->
            async {
                gate.withPermit {
                    runCatching {
                        kotlinx.coroutines.withTimeout(6_000) {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                val url = com.moovie.tv.data.Cms.searchUrl(source.api, q) ?: return@withContext emptyList()
                                com.moovie.tv.data.Cms.parse(source, com.moovie.tv.data.Repo.get(url)).onEach { com.moovie.tv.data.Repo.remember(it) }
                            }
                        }
                    }.getOrDefault(emptyList())
                }
            }
        }.flatMap { it.await() }
        val seen = HashSet<String>()
        loose.clear()
        found.filter { com.moovie.tv.data.Match.incompleteKind(it).isEmpty() && seen.add(com.moovie.tv.data.Match.normalizeTitle(it.name) + "|" + it.year) }
            .take(21)
            .mapIndexed { i, vod ->
                val id = -1L - i
                loose[id] = vod
                com.moovie.tv.net.Card(id, if (vod.kind == "movie") "movie" else if (vod.isSeries) "tv" else "", vod.name, vod.year, vod.pic, "", 0.0,
                    vod.lines.maxOfOrNull { it.episodes.size } ?: 0, vod.summary, emptyList(), "", vod.source.name)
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
