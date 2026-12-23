package com.moovie.tv.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
import androidx.core.graphics.ColorUtils
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import androidx.palette.graphics.Palette
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomViewTarget
import com.bumptech.glide.request.transition.Transition
import com.moovie.tv.DeviceProfile
import com.moovie.tv.R
import com.moovie.tv.data.Account
import com.moovie.tv.data.Config
import com.moovie.tv.data.Progress
import com.moovie.tv.data.PrivateHistory
import com.moovie.tv.data.Repo
import com.moovie.tv.data.Resume
import com.moovie.tv.data.Sync
import com.moovie.tv.data.Updater
import com.moovie.tv.data.Vod
import com.moovie.tv.metrics.Metrics
import com.moovie.tv.net.Card
import com.moovie.tv.net.HomeData
import com.moovie.tv.net.ListSummary
import com.moovie.tv.net.NetError
import com.moovie.tv.net.PageCache
import com.moovie.tv.net.RemoteResume
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** 读取时的占位卡片（骨架屏）。 */
object Placeholder

/** 一行内容：海报行，或者横版卡片行（继续观看、片单）。key 为 resume 的是继续观看。 */
class Row(val title: String, val wide: Boolean, val items: MutableList<Any>, val key: String = "")

class HomeActivity : BaseActivity() {
    private lateinit var rows: VerticalGridView
    private lateinit var kicker: TextView
    private lateinit var title: TextView
    private lateinit var meta: TextView
    private lateinit var summary: TextView
    private lateinit var hint: TextView
    private lateinit var status: TextView
    private lateinit var btnUpdate: TextView
    private lateinit var clock: TextView
    private lateinit var debug: TextView
    private lateinit var backdrop: Backdrop
    private lateinit var root: View
    private lateinit var stageScrim: View

    private val data = mutableListOf<Row>()
    private val ui = Handler(Looper.getMainLooper())
    private var backPressedAt = 0L
    private var returnFromCollections = false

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
        root = findViewById(R.id.root)
        stageScrim = findViewById(R.id.stageScrim)
        rows = findViewById(R.id.rows)
        kicker = findViewById(R.id.kicker)
        title = findViewById(R.id.title)
        meta = findViewById(R.id.meta)
        summary = findViewById(R.id.summary)
        hint = findViewById(R.id.hint)
        status = findViewById(R.id.status)
        clock = findViewById(R.id.clock)
        debug = findViewById(R.id.debug)
        // 右上角的内存、按键响应只在开发版里有（菜单键开关）
        debug.visibility = if (com.moovie.tv.BuildConfig.DEV_TOOLS) View.VISIBLE else View.GONE
        backdrop = Backdrop(findViewById(R.id.backA), findViewById(R.id.backB))
        if (DeviceProfile.current != DeviceProfile.LOW) backdrop.onShown = ::ambient
        findViewById<View>(R.id.btnSearch).setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        findViewById<View>(R.id.btnMe).setOnClickListener { startActivity(Intent(this, MeActivity::class.java)) }
        findViewById<View>(R.id.btnDiscover).setOnClickListener { startActivity(Intent(this, DiscoverActivity::class.java)) }
        findViewById<View>(R.id.btnLists).setOnClickListener {
            returnFromCollections = true
            startActivity(Intent(this, CollectionsActivity::class.java))
        }
        btnUpdate = findViewById(R.id.btnUpdate)
        btnUpdate.setOnClickListener {
            val release = Updater.latest?.takeIf { it.newer } ?: return@setOnClickListener
            startActivity(UpdateActivity.intent(this, release))
        }
        refreshUpdateBadge()
        // 登录后才有搜索和「我的」；没登录（只推了测试配置）时还是 P0 的样子
        findViewById<View>(R.id.btnSearch).visibility = if (Account.signedIn) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnMe).visibility = if (Account.signedIn) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnDiscover).visibility = if (Account.signedIn) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnLists).visibility = if (Account.signedIn) View.VISIBLE else View.GONE

        // 焦点行对齐到内容区顶部
        rows.windowAlignment = BaseGridView.WINDOW_ALIGN_BOTH_EDGE
        rows.windowAlignmentOffset = 0
        rows.windowAlignmentOffsetPercent = 0f
        rows.itemAlignmentOffsetPercent = 0f
        rows.adapter = RowsAdapter()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (removeSheet.visibility == View.VISIBLE) { closeRemoveSheet(); return }
                if (stepBack()) return
                val now = SystemClock.uptimeMillis()
                if (now - backPressedAt < 2000) finish() else { backPressedAt = now; toast("再按一次返回键退出") }
            }
        })
        load()
        // 网页上改了订阅：6 小时内自己读一次，不用重新扫码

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
                status.text = "所有资源站都没取到内容：\n$errors\n按 OK 打开「连通性自检」看是哪一步出了问题。"
                status.isFocusable = true
                status.setOnClickListener { startActivity(Intent(this@HomeActivity, CheckActivity::class.java)) }
                status.requestFocus()
            } else {
                status.visibility = View.GONE
                if (errors.isNotEmpty()) toast(errors.toString().trim())
                previewFirstCard()
                rows.requestFocus()
            }
        }
    }

    private var homeJob: Job? = null
    // 分区成功后才从集合移除。返回首页只取进度和未完成（失败或被取消）的分区。
    private val pendingParts = TvApi.homeParts.drop(1).toMutableSet()
    private var serverSupportsParts: Boolean? = null
    private var resumeFailed = false
    private var offlineHintShown = false
    private var networkRegistered = false
    private var firstResume = true
    private var started = 0L
    private var hasContent = false
    private val sections = mutableMapOf<String, HomeData>()

    private val connectivity by lazy { getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!Account.signedIn) return
            Sync.flush()
            ui.post {
                if (!isDestroyed && homeJob?.isActive != true && (resumeFailed || pendingParts.isNotEmpty())) loadRemote()
            }
        }
    }

    private fun registerNetwork() {
        if (networkRegistered || !Account.signedIn) return
        val cm = connectivity ?: return
        runCatching {
            val req = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            cm.registerNetworkCallback(req, networkCallback)
            networkRegistered = true
        }
    }

    private fun unregisterNetwork() {
        if (!networkRegistered) return
        networkRegistered = false
        runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
    }

    /** 先展示离线/过期缓存与本地未同步进度，再并行请求 continue 与其他分区（兼容旧服务端）。 */
    private fun loadRemote() {
        started = SystemClock.uptimeMillis()
        status.visibility = View.GONE
        if (data.isEmpty() && !hasContent) {
            data += Row("　", true, MutableList<Any>(5) { Placeholder }, "skeleton")
            data += Row("　", false, MutableList<Any>(8) { Placeholder }, "skeleton")
            rows.adapter?.notifyDataSetChanged()
        }
        homeJob?.cancel()
        homeJob = lifecycleScope.launch {
            Sync.awaitLoaded()
            launch { PrivateHistory.sync(this@HomeActivity); renderHome() }
            if (!hasContent) {
                for (key in TvApi.homeParts) {
                    val cached = TvApi.cachedHome(key, allowStale = true) ?: continue
                    if (cached.part.isEmpty() && key != "resume") continue
                    if (serverSupportsParts == null) serverSupportsParts = cached.part.isNotEmpty()
                    applySection(cached)
                    if (cached.part.isEmpty()) break
                }
                renderHome(cached = true)
            } else {
                if (sections["resume"] == null) {
                    TvApi.cachedHome("resume", allowStale = true)?.let(::applySection)
                }
                renderHome()
            }
            try {
                var failure: Exception? = null
                var resumeError: Exception? = null
                suspend fun refreshResume(attempts: Int = 2): Boolean {
                    var lastErr: Exception? = null
                    for (attempt in 0 until attempts) {
                        try {
                            val home = TvApi.home("resume")
                            resumeFailed = false
                            offlineHintShown = false
                            if (failure === resumeError) failure = null
                            resumeError = null
                            val previouslySplit = serverSupportsParts
                            serverSupportsParts = home.part.isNotEmpty()
                            if (home.part.isEmpty()) {
                                pendingParts.clear()
                                failure = null
                            }
                            else if (previouslySplit == false) pendingParts.addAll(TvApi.homeParts.drop(1))
                            applySection(home)
                            renderHome()
                            return true
                        } catch (e: Exception) {
                            if (e is CancellationException || e is SignedOutException) throw e
                            lastErr = e
                            if (attempt + 1 < attempts) delay(2000)
                        }
                    }
                    resumeFailed = true
                    resumeError = lastErr
                    failure = lastErr
                    Metrics.event("home_part_error", "resume")
                    return false
                }
                coroutineScope {
                    val partJobs = mutableListOf<Job>()
                    // 首次连接给旧服务端一次短暂的完整首页响应机会，慢请求不阻塞其他分区。
                    val resumeJob = when (serverSupportsParts) {
                        true -> launch {
                            refreshResume()
                            if (serverSupportsParts == false) partJobs.forEach { it.cancel() }
                        }
                        false -> { refreshResume(); null }
                        null -> async {
                            refreshResume()
                            if (serverSupportsParts == false) partJobs.forEach { it.cancel() }
                        }.also { probe ->
                            // 只限制等待探测的时间，超时后原请求仍在后台完成。
                            withTimeoutOrNull(500L) { probe.await() }
                        }
                    }
                    if (serverSupportsParts != false) for (key in pendingParts.toList()) {
                        partJobs += launch {
                            try {
                                val home = TvApi.home(key)
                                applySection(home)
                                if (home.part.isEmpty()) {
                                    serverSupportsParts = false
                                    pendingParts.clear()
                                    resumeFailed = false
                                    resumeError = null
                                    failure = null
                                    resumeJob?.cancel()
                                    val currentJob = coroutineContext[Job]
                                    partJobs.filter { it !== currentJob }.forEach { it.cancel() }
                                } else {
                                    serverSupportsParts = true
                                    pendingParts.remove(key)
                                }
                                renderHome()
                            } catch (e: Exception) {
                                if (e is CancellationException || e is SignedOutException) throw e
                                failure = e
                                Metrics.event("home_part_error", key)
                            }
                        }
                    }
                }
                if (resumeFailed && hasContent && !offlineHintShown) {
                    offlineHintShown = true
                    val hasResume = sections["resume"]?.resume.orEmpty().isNotEmpty() || Sync.pendingResumes().isNotEmpty()
                    toast(if (hasResume) "网络不稳定，暂显示本地播放进度" else "网络不稳定，暂时无法读取继续观看")
                }
                if (!hasContent) {
                    (resumeError ?: failure)?.let { throw it }
                    renderHome(finished = true)
                }
                Metrics.event("home_load_ms", (SystemClock.uptimeMillis() - started).toString())
            } catch (e: SignedOutException) {
                signedOut()
            } catch (e: Exception) {
                if (e is CancellationException || hasContent) return@launch
                data.clear()
                rows.adapter?.notifyDataSetChanged()
                status.text = "读不到首页：${NetError.describe(e).text}"
                startActivity(ErrorActivity.intent(this@HomeActivity, e))
            }
        }
    }

    private fun applySection(home: HomeData) {
        val staleResume = home.resumeVersion != null && home.resumeVersion != PageCache.progressVersion
        if (home.part.isEmpty()) {
            val previousResume = sections["resume"]
            sections.clear()
            for (key in TvApi.homeParts) {
                if (key == "resume" && staleResume) {
                    if (previousResume != null) sections[key] = previousResume
                } else sections[key] = home
            }
        } else if (home.part != "resume" || !staleResume) sections[home.part] = home
    }

    // 每个分区独立到达，最终顺序和旧首页完全一致。保留已有行对象和横向选中位置。
    private fun renderHome(cached: Boolean = false, finished: Boolean = false) {
        val next = mutableListOf<Row>()
        val resumeSection = sections["resume"]
        val resume = (resumeItems(resumeSection?.resume.orEmpty(), resumeSection?.resumeVersion) + PrivateHistory.recent(this))
            .sortedByDescending { when (it) { is RemoteResume -> it.at; is Resume -> it.at; else -> 0L } }.toMutableList()
        if (resume.isNotEmpty()) next += Row("继续观看", true, resume, "resume")
        for (key in listOf("today", "foryou", "movie", "tv", "anime", "show")) {
            val part = if (key == "today" || key == "foryou") key else "charts"
            val row = sections[part]?.rows?.firstOrNull { it.key == key } ?: continue
            next += Row(row.title, false, row.items.toMutableList(), key)
        }
        val lists = sections["lists"]?.lists.orEmpty()
        if (lists.isNotEmpty()) next += Row("片单", true, lists.toMutableList(), "lists")
        if (next.isEmpty() && !finished && !hasContent) return
        val adapter = rows.adapter ?: return
        if (!hasContent) {
            val keepCollectionsFocus = currentFocus?.id == R.id.btnLists
            data.clear()
            data.addAll(next)
            adapter.notifyDataSetChanged()
            hasContent = true
            firstContent(if (cached) "home_cache" else "home_network", started)
            if (resume.isEmpty() && firstVisit()) showGuide()
            else { previewFirstCard(); rows.requestFocus() }
            if (keepCollectionsFocus) findViewById<View>(R.id.btnLists).requestFocus()
            return
        }
        for (i in data.indices.reversed()) {
            if (next.none { it.key == data[i].key }) {
                data.removeAt(i)
                adapter.notifyItemRemoved(i)
            }
        }
        next.forEachIndexed { index, row ->
            val old = data.getOrNull(index)
            if (old?.key != row.key) {
                data.add(index, row)
                adapter.notifyItemInserted(index)
            } else if (old.items != row.items) {
                old.items.clear()
                old.items.addAll(row.items)
                adapter.notifyItemChanged(index, "items")
            }
        }
    }

    // ---------------- 氛围色 ----------------
    private var ambientColor = 0
    private var ambientSample = 0

    /** 从已解码的剧照取色，背景和遮罩同时换色。 */
    private fun ambient(drawable: Drawable) {
        val sample = ++ambientSample
        val bitmap = (drawable as? BitmapDrawable)?.bitmap ?: return
        Palette.from(bitmap).resizeBitmapArea(4096).maximumColorCount(8).generate { palette ->
            if (isDestroyed || sample != ambientSample) return@generate
            val swatch = palette?.darkMutedSwatch ?: palette?.mutedSwatch ?: palette?.darkVibrantSwatch
            val base = getColor(R.color.bg)
            val color = if (swatch != null) ColorUtils.blendARGB(base, swatch.rgb, 0.22f) else base
            if (color == ambientColor) return@generate
            ambientColor = color
            root.setBackgroundColor(color)
            stageScrim.backgroundTintList = ColorStateList.valueOf(color)
        }
    }

    /** 第一次登录后打开首页（还没有继续观看）：舞台上放一段怎么用的说明，焦点先停在「搜索」。 */
    private fun firstVisit(): Boolean {
        val prefs = getSharedPreferences("home", MODE_PRIVATE)
        if (prefs.getBoolean("guided", false)) return false
        prefs.edit().putBoolean("guided", true).apply()
        return true
    }

    private fun showGuide() {
        val picture = data.firstOrNull { it.items.isNotEmpty() }?.items?.first()?.let(::stagePicture).orEmpty()
        stage("guide", "第一次用 Moovie 电视版", "欢迎，${Account.userName.ifEmpty { "你好" }}",
            "↑ ↓ ← → 浏览　OK 打开　返回键 回上一页",
            "按 ↓ 看推荐和热门；「搜索」可以用手机扫码输入片名；「发现」按条件筛片；「片单」浏览主题选片；「我的」里能改播放设置。看到一半的片子会出现在「继续观看」，手机、网页上接着看。", picture,
            "按 ↓ 浏览内容")
        if (data.any { it.items.isNotEmpty() }) rows.requestFocus() else findViewById<View>(R.id.btnDiscover).requestFocus()
    }

    /** 合并服务端继续观看与本地未同步快照（按作品 ID 去重，取更新时间较新的一条，过滤已播完）。 */
    private fun resumeItems(remote: List<RemoteResume>, responseVersion: Long?): MutableList<Any> {
        val merged = LinkedHashMap<Long, RemoteResume>()
        for (item in remote) {
            if (Sync.isRemoved(item.card.id, responseVersion)) continue
            val local = Sync.localPositions(item.card.id).maxByOrNull { it.at }
            if (local != null && local.completed && local.at >= item.at) continue
            merged[item.card.id] = item
        }
        for (local in Sync.pendingResumes()) {
            val existing = merged[local.card.id]
            if (existing == null || local.at >= existing.at) merged[local.card.id] = local
        }
        return merged.values.sortedByDescending { it.at }.toMutableList()
    }

    /** 长按继续观看里的一项：从下面升起一个小面板（查看详情 / 从继续观看移除 / 取消）。 */
    private val removeSheet by lazy { findViewById<View>(R.id.removeSheet) }
    private var removeFor: RemoteResume? = null
    private var removeLocalFor: Resume? = null
    private var removeFrom: View? = null

    private fun askRemove(item: RemoteResume, from: View) {
        removeFor = item
        removeLocalFor = null
        removeFrom = from
        findViewById<TextView>(R.id.removeTitle).text = item.card.title
        findViewById<TextView>(R.id.removeMeta).text = "${item.episodeLabel} · 剩 ${item.leftMinutes} 分钟"
        val art = findViewById<android.widget.ImageView>(R.id.removeArt)
        val pic = stagePicture(item)
        if (pic.isNotEmpty()) Glide.with(art).load(pic).centerCrop().into(art) else art.setImageDrawable(null)
        removeSheet.visibility = View.VISIBLE
        findViewById<View>(R.id.removeDetail).apply {
            visibility = View.VISIBLE
            setOnClickListener {
                closeRemoveSheet()
                startActivity(MediaActivity.intent(this@HomeActivity, item.card))
            }
        }
        findViewById<View>(R.id.removeYes).apply { setOnClickListener { removeResume() } }.requestFocus()
        findViewById<View>(R.id.removeNo).setOnClickListener { closeRemoveSheet() }
    }

    private fun askRemoveLocal(item: Resume, from: View) {
        removeFor = null
        removeLocalFor = item
        removeFrom = from
        findViewById<TextView>(R.id.removeTitle).text = item.name
        findViewById<TextView>(R.id.removeMeta).text = "${item.episodeLabel} · 剩 ${item.leftMinutes} 分钟"
        val art = findViewById<android.widget.ImageView>(R.id.removeArt)
        val pic = stagePicture(item)
        if (pic.isNotEmpty()) Glide.with(art).load(pic).centerCrop().into(art) else art.setImageDrawable(null)
        removeSheet.visibility = View.VISIBLE
        findViewById<View>(R.id.removeDetail).visibility = View.GONE
        findViewById<View>(R.id.removeYes).apply { setOnClickListener { removeResume() } }.requestFocus()
        findViewById<View>(R.id.removeNo).setOnClickListener { closeRemoveSheet() }
    }

    private fun closeRemoveSheet() {
        removeSheet.visibility = View.GONE
        removeFrom?.takeIf { it.isAttachedToWindow }?.requestFocus() ?: rows.requestFocus()
        removeFrom = null
    }

    private fun removeResume() {
        val local = removeLocalFor
        if (local != null) {
            removeLocalFor = null
            removeSheet.visibility = View.GONE
            rows.requestFocus()
            if (local.rid.isNotEmpty()) PrivateHistory.remove(this, local.rid) else Progress.remove(this, local.key)
            val index = data.indexOfFirst { it.wide }
            if (index >= 0) {
                data[index].items.remove(local)
                if (data[index].items.isEmpty()) { data.removeAt(index); rows.adapter?.notifyItemRemoved(index) }
                else rows.adapter?.notifyItemChanged(index, "items")
            }
            toast("已把《${local.name}》从继续观看移除")
            return
        }
        val item = removeFor ?: return
        removeSheet.visibility = View.GONE
        rows.requestFocus()
        lifecycleScope.launch {
            try {
                Sync.remove(item.card.id)
                homeJob?.cancel()
                sections["resume"]?.let { home ->
                    sections["resume"] = home.copy(resume = home.resume.filterNot { it.card.id == item.card.id })
                }
                val index = data.indexOfFirst { it.key == "resume" }
                if (index >= 0) {
                    data[index].items.removeAll { (it as? RemoteResume)?.card?.id == item.card.id }
                    if (data[index].items.isEmpty()) { data.removeAt(index); rows.adapter?.notifyItemRemoved(index) }
                    else rows.adapter?.notifyItemChanged(index, "items")
                }
                loadRemote()
                toast("已把《${item.card.title}》移除，账号进度将自动同步")
            } catch (e: SignedOutException) {
                signedOut()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                toast("没移除成功：${NetError.describe(e).text}")
            }
        }
    }

    /**
     * 返回键先往回走一步（设计稿 home.html）：下面的行 → 回到第一行；第一行往右翻过了 → 回到行首；都在开头了才「再按一次退出」。
     */
    private fun stepBack(): Boolean {
        var v: View? = currentFocus
        while (v != null && v !== rows) v = v.parent as? View
        if (v == null || data.isEmpty()) return false
        if (rows.selectedPosition > 0) { rows.setSelectedPositionSmooth(0); return true }
        val grid = rows.findViewHolderForAdapterPosition(0)?.itemView?.findViewById<HorizontalGridView>(R.id.grid) ?: return false
        if (grid.selectedPosition > 0) { grid.setSelectedPositionSmooth(0); return true }
        return false
    }

    override fun onStart() {
        super.onStart()
        checkSubscription()
        registerNetwork()
    }

    override fun onStop() {
        super.onStop()
        unregisterNetwork()
        homeJob?.cancel()
        subscriptionJob?.cancel()
        ui.removeCallbacks(tick)
    }

    override fun onResume() {
        super.onResume()
        if (!::rows.isInitialized) return
        ui.removeCallbacks(tick)
        tick.run()
        refreshUpdateBadge()
        if (firstResume) {
            firstResume = false
            if (Account.signedIn) Sync.flush()
            return
        }
        if (Account.signedIn) {
            if (returnFromCollections) {
                returnFromCollections = false
                findViewById<View>(R.id.btnLists).requestFocus()
            }
            offlineHintShown = false
            Sync.flush()
            loadRemote()
            return
        }
        if (data.isEmpty()) return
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

    override fun onUpdateChecked() = refreshUpdateBadge()

    private fun refreshUpdateBadge() {
        val release = Updater.latest?.takeIf { it.newer }
        if (release != null) {
            btnUpdate.text = "有更新 ${release.versionName}"
            btnUpdate.visibility = View.VISIBLE
        } else {
            btnUpdate.visibility = View.GONE
        }
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 菜单键：显示 / 隐藏右上角的调试信息（内存、按键响应）
        if (event.keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
            if (com.moovie.tv.BuildConfig.DEV_TOOLS) debug.visibility = if (debug.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private var subscriptionCheckAt = 0L
    private var subscriptionJob: kotlinx.coroutines.Job? = null
    private fun checkSubscription() {
        if (!Account.signedIn || subscriptionJob?.isActive == true) return
        subscriptionCheckAt = SystemClock.elapsedRealtime()
        subscriptionJob = lifecycleScope.launch {
            if (Account.refreshSubscription(this@HomeActivity)) Config.load(this@HomeActivity)
            PrivateHistory.sync(this@HomeActivity)
            if (hasContent) renderHome()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            clock.text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
            if (debug.visibility == View.VISIBLE) debug.text = Metrics.summary()
            if (SystemClock.elapsedRealtime() - subscriptionCheckAt >= 5 * 60 * 1000L) checkSubscription()
            ui.postDelayed(this, 2000)
        }
    }

    // ---------------- 舞台 ----------------
    private var stageKey = ""
    private val swap = Runnable { backdrop.show(pendingPic) }
    private var pendingPic = ""

    private fun stage(key: String, k: String, t: String, m: CharSequence, s: String, pic: String, h: String = "") {
        if (key == stageKey && title.text == t && meta.text == m && kicker.text == k && hint.text == h && pendingPic == pic && summary.text == s) return
        val firstPreview = stageKey.isEmpty()
        stageKey = key
        kicker.text = k; title.text = t; meta.text = m; summary.text = s; hint.text = h
        if (pic == pendingPic) return
        // 首张图立即加载，后续等焦点停稳。连按时取消还没显示的旧图。
        pendingPic = pic
        ui.removeCallbacks(swap)
        backdrop.cancelPending()
        if (pic.isNotEmpty()) ui.postDelayed(swap, if (firstPreview) 0L else 300L)
    }

    private fun previewFirstCard() {
        if (stageKey.isNotEmpty()) return
        val row = data.firstOrNull { it.items.isNotEmpty() } ?: return
        previewCard(row.items.first(), row.title)
    }

    private fun previewCard(item: Any, rowTitle: String) {
        when (item) {
            is Vod -> onVodFocused(item)
            is Card -> onCardFocused(item, rowTitle)
            is RemoteResume -> onRemoteResumeFocused(item)
            is ListSummary -> onListFocused(item)
            is Resume -> onResumeFocused(item)
        }
    }

    private fun stagePicture(item: Any): String = when (item) {
        is Vod -> item.pic
        is Card -> item.backdrop.ifEmpty { item.poster }
        is RemoteResume -> item.card.backdrop.ifEmpty { item.still.ifEmpty { item.card.poster } }
        is ListSummary -> item.covers.firstOrNull().orEmpty()
        is Resume -> item.pic
        else -> ""
    }

    private fun onVodFocused(v: Vod) {
        val eps = v.lines.maxOfOrNull { it.episodes.size } ?: 0
        val m = listOfNotNull(
            v.year.takeIf { it > 0 }?.toString(), v.typeName.ifEmpty { null },
            if (v.isSeries) "$eps 集" else null, "${v.lines.size} 条线路",
        ).joinToString(" · ")
        stage(v.key, "${v.source.name}${if (v.remarks.isNotEmpty()) " · ${v.remarks}" else ""}", v.name, m, v.summary, stagePicture(v),
            if (v.isSeries) "OK 查看详情与选集" else "OK 查看详情")
    }

    /** 片子的资料行：年份 · 类型 · 类别 · 集数 · 评分（金色）。 */
    private fun cardMeta(c: Card): CharSequence = Stage.meta(listOfNotNull(
        c.year.takeIf { it > 0 }?.toString(), c.typeLabel.ifEmpty { null }, c.genres.take(2).joinToString(" / ").ifEmpty { null },
        if (c.episodes > 0 && c.type != "movie") "${c.episodes} 集" else null,
    ), Stage.rating(c.rating, "评分"))

    private fun onCardFocused(c: Card, row: String) {
        stage("c:${c.id}", listOf(row, c.sub).filter { it.isNotEmpty() }.joinToString(" · "), c.title, cardMeta(c), c.summary, stagePicture(c),
            if (c.type == "movie") "OK 查看详情" else "OK 查看详情与选集")
    }

    private fun onRemoteResumeFocused(r: RemoteResume) {
        stage("r:${r.card.id}", "继续观看 · ${r.episodeLabel}", r.card.title, cardMeta(r.card), r.card.summary, stagePicture(r),
            "OK 直接续播 · 剩 ${r.leftMinutes} 分钟 · 看到 ${r.percent}%　长按 OK 查看详情或移除")
    }

    private fun onListFocused(l: ListSummary) {
        stage("l:${l.slug}", "片单 · ${l.author}", l.title, "${l.count} 部", "", stagePicture(l), "OK 打开片单")
    }

    private fun onResumeFocused(r: Resume) {
        val s = Repo.cached(r.key)?.summary ?: ""
        stage("r:" + r.key, "继续观看 · ${r.episodeLabel}", r.name, "", s, stagePicture(r), "OK 继续播放 · 剩 ${r.leftMinutes} 分钟 · 看到 ${r.percent}%")
    }

    private fun open(item: Any) {
        when (item) {
            is Vod -> startActivity(Intent(this, DetailActivity::class.java).also { Repo.remember(item) }
                .putExtra(DetailActivity.EXTRA_SOURCE, item.source.key).putExtra(DetailActivity.EXTRA_VOD, item.id))
            // 继续观看：直接起播，不经过详情页
            is Resume -> if (item.rid.isEmpty()) startActivity(PlayerActivity.intent(this, item.sourceKey, item.vodId, item.line, item.episode, resume = true)) else lifecycleScope.launch {
                val resume = PrivateHistory.resolve(this@HomeActivity, item)
                if (resume == null) { toast("找不到原播放源或集数，请重新搜索影片"); return@launch }
                startActivity(PlayerActivity.intent(this@HomeActivity, resume.sourceKey, resume.vodId, resume.line, resume.episode, resume = true))
            }
            is Card -> startActivity(MediaActivity.intent(this, item))
            // 继续观看：通过详情页找到可用片源后直接续播（复用同一套选源与进度合并逻辑）
            is RemoteResume -> startActivity(MediaActivity.intent(this, item.card, autoPlay = true))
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
            val badge: TextView = view.findViewById(R.id.badge)
            val rating: TextView = view.findViewById(R.id.rating)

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
            holder.badge.visibility = View.GONE
            holder.rating.visibility = View.GONE
            val pic: String
            when (item) {
                is Vod -> {
                    pic = item.pic
                    holder.initial.text = item.name.take(1)
                }
                is Resume -> {
                    pic = item.pic
                    holder.initial.text = item.name.take(1)
                    holder.name.text = item.name
                    holder.sub.text = "${item.episodeLabel} · 剩 ${item.leftMinutes} 分钟"
                    holder.progress.progress = item.percent
                }
                is Card -> {
                    pic = item.poster
                    holder.initial.text = item.title.take(1)
                    holder.progress.visibility = View.GONE
                    holder.badge.text = item.badge
                    holder.badge.visibility = if (item.badge.isNotEmpty()) View.VISIBLE else View.GONE
                    holder.rating.text = if (item.rating > 0) "%.1f".format(item.rating) else ""
                    holder.rating.visibility = if (item.rating > 0) View.VISIBLE else View.GONE
                }
                is RemoteResume -> {
                    pic = item.still.ifEmpty { item.card.backdrop.ifEmpty { item.card.poster } }
                    holder.initial.text = item.card.title.take(1)
                    holder.name.text = item.card.title
                    holder.sub.text = "${item.episodeLabel} · 剩 ${item.leftMinutes} 分钟"
                    holder.progress.visibility = View.VISIBLE
                    holder.progress.progress = item.percent
                }
                is ListSummary -> {
                    pic = item.covers.firstOrNull() ?: ""
                    holder.initial.text = item.title.take(1)
                    holder.name.text = item.title
                    holder.sub.text = "${item.author} · ${item.count} 部"
                    holder.progress.visibility = View.GONE
                }
                else -> { pic = ""; holder.initial.text = ""; holder.itemView.isFocusable = false } // 骨架占位：不能选
            }
            if (item !== Placeholder) Focus.card(holder.itemView) {
                previewCard(item, row.title)
                warm(if (item is RemoteResume) item.card else item as? Card) {
                    val start = data.indexOf(row) + 1
                    data.drop(start).take(DeviceProfile.current.rows).flatMap { next ->
                        next.items.take(7).filterIsInstance<Card>().map { it.poster }
                    }
                }
            }
            if (holder.itemView.hasFocus() && item !== Placeholder) previewCard(item, row.title)
            holder.itemView.setOnClickListener { open(item) }
            holder.itemView.setOnLongClickListener(when (item) {
                is RemoteResume -> View.OnLongClickListener { v -> askRemove(item, v); true }
                is Resume -> View.OnLongClickListener { v -> askRemoveLocal(item, v); true }
                else -> null
            })
            holder.itemView.isLongClickable = item is RemoteResume || item is Resume
            PageImages.poster(holder.image, holder.itemView.layoutParams, pic)
        }

        override fun onViewRecycled(holder: VH) {
            Glide.with(holder.image).clear(holder.image)
        }
    }
}

/** 舞台剧照：两张 ImageView 交叉淡化；同一时间内存里最多两张大图。 */
class Backdrop(private var front: ImageView, private var back: ImageView) {
    /** 新剧照显示出来时回调（取氛围色用）。 */
    var onShown: ((Drawable) -> Unit)? = null
    private var frontTarget: CustomViewTarget<ImageView, Drawable>? = null
    private var backTarget: CustomViewTarget<ImageView, Drawable>? = null

    fun cancelPending() {
        backTarget?.let { Glide.with(back).clear(it) }
        backTarget = null
    }

    fun show(url: String) {
        val duration = if (DeviceProfile.current == DeviceProfile.LOW) 120L else 260L
        val incoming = back
        val target = object : CustomViewTarget<ImageView, Drawable>(incoming) {
            override fun onResourceReady(resource: Drawable, transition: Transition<in Drawable>?) {
                incoming.setImageDrawable(resource)
                onShown?.invoke(resource)
                incoming.animate().alpha(1f).setDuration(duration).start()
                val outgoing = front
                val old = frontTarget
                outgoing.animate().alpha(0f).setDuration(duration).withEndAction {
                    old?.let { Glide.with(outgoing).clear(it) } // 淡出完再释放旧图
                }.start()
                front = incoming
                back = outgoing
                frontTarget = this
                backTarget = null
            }

            override fun onLoadFailed(errorDrawable: Drawable?) {}
            override fun onResourceCleared(placeholder: Drawable?) { incoming.setImageDrawable(placeholder) }
        }
        backTarget = target
        val width = minOf(incoming.resources.getDimensionPixelSize(R.dimen.backdrop_w), DeviceProfile.current.backdropWidth)
        Glide.with(incoming).load(url).override(width, width * 9 / 16).centerCrop().into(target)
    }
}
