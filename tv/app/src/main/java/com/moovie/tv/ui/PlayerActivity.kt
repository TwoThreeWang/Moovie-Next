package com.moovie.tv.ui

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.ui.PlayerView
import com.moovie.tv.BuildConfig
import com.moovie.tv.R
import com.moovie.tv.data.Account
import com.moovie.tv.data.AdSkip
import com.moovie.tv.data.Config
import com.moovie.tv.data.Finder
import com.moovie.tv.data.Found
import com.moovie.tv.data.Issue
import com.moovie.tv.data.LineCheck
import com.moovie.tv.data.LineSpeed
import com.moovie.tv.data.Match
import com.moovie.tv.data.Prefs
import com.moovie.tv.data.Progress
import com.moovie.tv.data.Repo
import com.moovie.tv.data.Resume
import com.moovie.tv.data.SpeedStore
import com.moovie.tv.data.Vod
import com.moovie.tv.metrics.Metrics
import com.moovie.tv.net.Net
import com.moovie.tv.net.NetError
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * 播放器（设计稿 tv/design-demos/player.html）。
 *
 * 控制栏收起时：OK 暂停/继续，← → 快退快进 10 秒（按住 30 秒），↑ ↓ 呼出控制栏，菜单键换线路，返回两次退出。
 * 控制栏出来时：焦点先在进度条上，← → 拖进度；↓ 到按钮行（暂停 / 下一集 / 选集 …… 线路 / 倍速），OK 按下，返回收起。
 * 播放器里不用系统焦点，焦点在哪由这里自己记、自己画，按键行为是确定的。
 *
 * 线路：详情页找到的所有片源（Finder）都会交过来，每个片源的每一条播放列表算一条线路。
 * 起播超时或播放失败后，自动换下一条有这一集的线路（按速度排，先跳过检查判成播不了的）。
 *
 * 线路速度（规则见 LineSpeed，和网页端一样）：
 * - 播放时同时下 3 段（SegmentPrefetcher），边播边量这条线路的倍速，记在本机，下次排序用；
 * - 出画面以后检查其他线路（读清单、打开一段视频），线路面板里显示"2.6 倍速 / 可以播 / 播不了"，按速度排；
 * - 没有速度记录、排在前面的线路，缓冲充足时一条一条试下（最多 1.5 MB），一卡就停；
 * - 卡住时有已知明显更快的线路就提示，按 OK 才换；不知道的，试下一条（一分钟最多一次）。
 */
@OptIn(UnstableApi::class)
class PlayerActivity : BaseActivity() {
    companion object {
        private const val EXTRA_SOURCE = "source"
        private const val EXTRA_VOD = "vod"
        private const val EXTRA_LINE = "line"
        private const val EXTRA_EPISODE = "episode"
        private const val EXTRA_RESUME = "resume"
        private const val EXTRA_T0 = "t0"
        private const val EXTRA_MEDIA = "media"
        private const val EXTRA_SEASON = "season"
        private const val EXTRA_TYPE = "type"
        private const val EXTRA_START_MS = "start_ms"
        private const val EXTRA_OTHERS = "others"
        private const val HIDE_MS = 5_000L
        private val SPEEDS = floatArrayOf(0.75f, 1f, 1.25f, 1.5f, 2f)

        fun intent(context: Context, source: String, vod: String, line: Int, episode: Int, resume: Boolean): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_SOURCE, source).putExtra(EXTRA_VOD, vod)
                .putExtra(EXTRA_LINE, line).putExtra(EXTRA_EPISODE, episode)
                .putExtra(EXTRA_RESUME, resume)
                .putExtra(EXTRA_T0, SystemClock.uptimeMillis()) // 从按下 OK 开始计首帧时间

        /**
         * 登录后的播放：带上影牛作品编号，进度同步到账号。episode 是线路里的序号，startMs 小于 0 表示从头。
         * found 是详情页找到的所有片源（快的在前），都可以在播放器里当线路换。
         */
        fun forMedia(context: Context, source: String, vod: String, line: Int, episode: Int, mediaId: Long, season: Int, type: String, startMs: Long, found: List<Found>): Intent =
            intent(context, source, vod, line, episode, false)
                .putExtra(EXTRA_MEDIA, mediaId).putExtra(EXTRA_SEASON, season).putExtra(EXTRA_TYPE, type).putExtra(EXTRA_START_MS, startMs)
                .putStringArrayListExtra(EXTRA_OTHERS, ArrayList(found.mapNotNull { f -> f.vod?.let { "${f.source.key}\t${it.id}\t${f.ms}" } }))
    }

    /** 一条线路：某个片源里的某一条播放列表。ms 是查找时这个资源站的响应时间，没有时为 -1。 */
    private class Route(val vod: Vod, val line: Int, val ms: Long) {
        val episodes get() = vod.lines[line].episodes
    }

    private data class Btn(val id: String, val label: String, val small: String = "", val icon: Int = 0, val right: Boolean = false)

    private enum class Spot { BAR, BUTTONS }
    private enum class Sheet { NONE, EPISODES, LINES, SPEED, ASPECT }
    private val aspectLabels = listOf("适应", "填充", "拉伸")
    private val aspectModes = intArrayOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        AspectRatioFrameLayout.RESIZE_MODE_FILL,
    )
    private var aspectMode = 0
    private var allFailed = false
    private var playbackSession: com.moovie.tv.data.Sync.PlaybackSession? = null

    // 登录后的播放：影牛作品编号、季、类型（没有时为 0 / 空，只记在本机）
    private var mediaId = 0L
    private var playbackOwner = ""
    private var season = 1
    private var mediaType = ""

    private var routes: List<Route> = emptyList()
    private var route = 0
    private var episode = 0
    private var numbers: List<List<Int>> = emptyList() // 每条线路每一集在账号里记作什么（综艺 -1 表示片段）
    private val vod get() = routes[route].vod
    private val ready get() = routes.isNotEmpty()

    // 广告跳过（AdSkip）：当前这一集的候选片段，换集、换线路时作废
    private var ads: List<AdSkip.Candidate> = emptyList()
    private var adsToken = 0
    private var adSkipOn = true
    private val adUndone = HashSet<String>()
    private val adAsked = HashSet<String>()
    private val adYes = HashSet<String>()
    private var adText: String? = null
    private var adButton: String? = null // 控制栏出来时，提示变成按钮行里的这个按钮
    private var adAction: (() -> Unit)? = null

    // 下一集倒计时
    private var countdown = 0
    private var countdownNext = -1
    private val countdownRunnable = Runnable { tickCountdown(countdownNext) }

    // 控制栏和面板
    private var uiShown = false
    private var spot = Spot.BAR
    private var buttons: List<Btn> = emptyList()
    private var buttonIndex = 0
    private var sheet = Sheet.NONE
    private var sheetFrom = ""
    private var sheetItems: List<View> = emptyList()
    private var sheetValues: List<Int> = emptyList()
    private var sheetOn = -1
    private var sheetIndex = 0
    private var swallowBackUp = false
    private var speed = 1f

    private var player: ExoPlayer? = null
    private val ui = Handler(Looper.getMainLooper())
    private val density by lazy { resources.displayMetrics.density }
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.US)

    private lateinit var controls: View
    private lateinit var bar: PlayBar
    private lateinit var buttonRow: LinearLayout
    private lateinit var center: View
    private lateinit var centerText: TextView
    private lateinit var spinner: View
    private lateinit var pausemark: View
    private lateinit var adBox: TextView
    private lateinit var sheetView: View
    private lateinit var stats: TextView
    private lateinit var positionText: TextView
    private lateinit var durationText: TextView
    private lateinit var clock: TextView

    // 指标
    private var startedAt = 0L
    private var firstFrameMs = -1L
    private var dropped = 0
    private var lastDropSampleAt = 0L
    private var lastDropTotal = 0
    private var droppedPerSec = 0
    private var audioTrackSpeedOn = false
    private var speedStutterStreak = 0
    private var speedAudioHintShown = false
    private var decoder = ""
    private val triedRoutes = HashSet<Int>()
    private val streamFormats = LruCache<String, Boolean>(32)
    private var attemptNumber = 0
    private var attempt: PlaybackAttempt? = null
    private var probeCall: Call? = null
    private var retriedRoute = false

    // 线路速度
    private var prefetcher: SegmentPrefetcher? = null
    @Volatile private var meter = LineSpeed.BusyMeter()
    @Volatile private var segHost = "" // 正在播的线路的视频服务器
    private var meterUrl = "" // meter 量的是哪个播放地址（换线路时先记下上一条的，不能记到新线路头上）
    private var recordedAt = 0L
    private var lastBufferingAt = 0L
    private val checkedUrls = HashSet<String>() // 已经开始检查的地址
    private var probeJob: Job? = null
    private var probeUrl = ""
    private var probeUrgent = false
    private var urgentProbeAt = 0L
    private var probeTickAt = 0L
    private val probedHosts = HashSet<String>()
    private val linePrompt = LinePrompt()

    private class PlaybackAttempt(
        val id: String,
        val url: String,
        val positionMs: Long,
        val startup: PlaybackStartup,
    ) {
        var hls: Boolean? = null
    }
    private var backPressedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        controls = findViewById(R.id.controls)
        bar = findViewById(R.id.bar)
        buttonRow = findViewById(R.id.buttons)
        center = findViewById(R.id.center)
        centerText = findViewById(R.id.centerText)
        spinner = findViewById(R.id.spinner)
        pausemark = findViewById(R.id.pausemark)
        adBox = findViewById(R.id.adBox)
        sheetView = findViewById(R.id.sheet)
        stats = findViewById(R.id.stats)
        positionText = findViewById(R.id.position)
        durationText = findViewById(R.id.duration)
        clock = findViewById(R.id.clock)
        adSkipOn = Prefs.adSkip(this)
        SpeedStore.init(this)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val now = SystemClock.uptimeMillis()
                if (now - backPressedAt < 2000) { saveProgress(); finish() } else { backPressedAt = now; toast("再按一次返回退出播放") }
            }
        })

        if (Config.current == null) Config.load(this)
        val source = Config.source(intent.getStringExtra(EXTRA_SOURCE) ?: "")
        if (source == null) { finish(); return }
        startedAt = intent.getLongExtra(EXTRA_T0, SystemClock.uptimeMillis())
        mediaId = intent.getLongExtra(EXTRA_MEDIA, 0L)
        playbackOwner = Account.token
        playbackSession = com.moovie.tv.data.Sync.beginPlayback(mediaId)
        season = intent.getIntExtra(EXTRA_SEASON, 1).coerceAtLeast(1)
        mediaType = intent.getStringExtra(EXTRA_TYPE) ?: ""
        lifecycleScope.launch {
            val v = runCatching { Repo.detail(source, intent.getStringExtra(EXTRA_VOD) ?: "") }.getOrNull()
            if (v == null || v.lines.isEmpty()) { toast("读不到这部片的播放地址"); finish(); return@launch }
            buildRoutes(v)
            val wantedLine = intent.getIntExtra(EXTRA_LINE, 0)
            route = routes.indexOfFirst { it.vod === v && it.line == wantedLine }.coerceAtLeast(0)
            episode = intent.getIntExtra(EXTRA_EPISODE, 0).coerceIn(0, routes[route].episodes.size - 1)
            createPlayer()
            if (mediaId > 0) {
                lifecycleScope.launch {
                    Finder.updatesFor(mediaId).collect { snap -> mergeFoundRoutes(snap.found) }
                }
            }
            val start = intent.getLongExtra(EXTRA_START_MS, -1L)
            val saved = if (intent.getBooleanExtra(EXTRA_RESUME, false)) Progress.get(this@PlayerActivity, v) else null
            play(when {
                start >= 0 -> start
                saved != null && saved.line == routes[route].line && saved.episode == episode -> saved.positionMs
                else -> 0L
            })
        }
        ui.post(tick)
        ui.post(adTick)
    }

    /** 当前片源的各条播放列表在前，再接上详情页找到的其他片源（只用已经读到播放列表的，不再发请求）。 */
    private fun buildRoutes(v: Vod) {
        val others = intent.getStringArrayListExtra(EXTRA_OTHERS).orEmpty().mapNotNull { row ->
            val parts = row.split('\t')
            if (parts.size < 3) null else Triple(parts[0], parts[1], parts[2].toLongOrNull() ?: -1L)
        }
        val list = ArrayList<Route>()
        val mainMs = others.firstOrNull { it.first == v.source.key && it.second == v.id }?.third ?: -1L
        v.lines.indices.forEach { list += Route(v, it, mainMs) }
        val snapshot = Finder.snapshot(mediaId)?.found?.mapNotNull { it.vod }?.associateBy { it.key }
        for ((key, id, ms) in others) {
            if (key == v.source.key && id == v.id) continue
            val other = snapshot?.get("$key:$id") ?: Repo.cached("$key:$id") ?: continue
            other.lines.indices.forEach { list += Route(other, it, ms) }
        }
        routes = list.filter { it.episodes.isNotEmpty() }.ifEmpty { list }
        numbers = if (mediaType == "show") {
            // 各条线路一起对齐，只有日期的集名能借别的线路的期号
            Issue.assign(routes.map { r -> r.episodes.map { it.label } }).map { l -> l.map { it ?: -1 } }
        } else {
            routes.map { r -> Match.numberEpisodes(r.episodes.map { it.label }) }
        }
    }

    /** 详情页继续找到新片源时，追加到末尾（不改动当前线路序号），并即时刷新已打开的线路面板。 */
    private fun mergeFoundRoutes(foundList: List<Found>) {
        if (!ready || foundList.isEmpty()) return
        val existing = HashSet<String>(routes.size)
        for (r in routes) existing += "${r.vod.source.key}:${r.vod.id}"
        val added = ArrayList<Route>()
        for (f in foundList) {
            val v = f.vod ?: continue
            if (!existing.add("${v.source.key}:${v.id}")) continue
            added += v.lines.indices.map { Route(v, it, f.ms) }.filter { it.episodes.isNotEmpty() }
        }
        if (added.isEmpty()) return
        routes = routes + added
        numbers = if (mediaType == "show") {
            Issue.assign(routes.map { r -> r.episodes.map { it.label } }).map { l -> l.map { it ?: -1 } }
        } else {
            numbers + added.map { r -> Match.numberEpisodes(r.episodes.map { it.label }) }
        }
        if (sheet == Sheet.LINES) {
            val keepIndex = sheetIndex
            openSheet(Sheet.LINES, sheetFrom)
            sheetIndex = keepIndex.coerceIn(0, (sheetItems.size - 1).coerceAtLeast(0))
            renderSheet()
        }
    }

    private fun createPlayer() {
        // 视频分片也走同一个 OkHttp：Android 6 上和图片、接口一样用内置根证书
        audioTrackSpeedOn = Prefs.audioTrackSpeed(this)
        aspectMode = Prefs.aspectMode(this)
        val renderers = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true) // 硬解初始化失败时退到软解
            .setEnableAudioTrackPlaybackParams(audioTrackSpeedOn)
        if (Prefs.softwareDecoder(this)) {
            renderers.setMediaCodecSelector { mime, secure, tunneling ->
                val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
                all.sortedByDescending { it.name.startsWith("OMX.google.", ignoreCase = true) ||
                    it.name.startsWith("c2.android.", ignoreCase = true) || it.name.startsWith("c2.google.", ignoreCase = true) }
            }
        }
        val p = ExoPlayer.Builder(this, renderers)
            .setLoadControl(loadControl())
            .build()
        p.setPlaybackSpeed(speed)
        applySpeedConstraints(p)
        findViewById<PlayerView>(R.id.video).apply {
            resizeMode = aspectModes[aspectMode]
            player = p
        }
        p.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                val active = attempt ?: return
                val manifest = p.currentManifest as? HlsManifest
                if (p.currentMediaItem?.mediaId == active.id && manifest != null) {
                    active.startup.playlistLoaded(SystemClock.uptimeMillis())
                    prefetcher?.update(manifest.mediaPlaylist) // 同时下几段要知道后面是哪几段
                }
            }

            override fun onRenderedFirstFrame() {
                val active = attempt ?: return
                if (p.currentMediaItem?.mediaId != active.id) return
                if (firstFrameMs < 0) {
                    firstFrameMs = SystemClock.uptimeMillis() - startedAt
                    Metrics.event("first_frame_ms", "$firstFrameMs ${vod.source.key} ${host()}")
                }
                stopStartup()
                hideCenter()
                startChecks()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) linePrompt.playing()
            }

            override fun onPlaybackStateChanged(state: Int) {
                com.moovie.tv.data.Collector.setPlaybackReady(state == Player.STATE_READY)
                when (state) {
                    Player.STATE_BUFFERING -> {
                        showCenter("正在缓冲 · 线路 ${route + 1}")
                        lastBufferingAt = SystemClock.uptimeMillis()
                        if (!probeUrgent) cancelProbe() // 播放一卡，主动试下马上停
                        if (firstFrameMs >= 0 && p.playWhenReady && linePrompt.buffering()) {
                            if (routes.size > 1 && !offerFaster()) maybeProbe(urgent = true)
                        }
                    }
                    Player.STATE_READY -> hideCenter()
                    Player.STATE_ENDED -> finishEpisode()
                    else -> {}
                }
                updatePauseMark()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) linePrompt.reset()
                if (uiShown) { renderButtons(); scheduleHide() }
                updatePauseMark()
            }

            override fun onPlayerError(error: PlaybackException) {
                com.moovie.tv.data.Collector.setPlaybackReady(false)
                val active = attempt ?: return
                if (p.currentMediaItem?.mediaId != active.id) return
                val status = generateSequence<Throwable>(error) { it.cause }.take(12)
                    .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
                val info = NetError.describe(error.cause ?: error)
                Metrics.event("play_error", "${error.errorCodeName} ${info.kind} ${host()} ${status ?: ""}".trimEnd())
                val liveWindow = error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                val temporary = when (error.errorCode) {
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                        info.kind !in arrayOf(NetError.Kind.CLOCK, NetError.Kind.EXPIRED, NetError.Kind.UNTRUSTED, NetError.Kind.TLS)
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> status in listOf(408, 500, 502, 503, 504)
                    else -> false
                }
                val now = SystemClock.uptimeMillis()
                val duringStartup = active.startup.watching
                val deadline = if (duringStartup) active.startup.hardDeadline else now + PlaybackStartup.MAX_MS
                if (!retriedRoute && (temporary || liveWindow) && now < deadline) {
                    retriedRoute = true
                    if (!duringStartup) startedAt = now
                    Metrics.event("play_retry", "${error.errorCodeName} ${host()}")
                    val position = if (liveWindow) C.TIME_UNSET else p.currentPosition
                    startAttempt(position, p.playWhenReady, deadline, active.hls)
                } else {
                    val reason = status?.let { "服务器返回 HTTP $it" } ?: info.text
                    failover("播放出错（$reason）")
                }
            }
        })
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                dropped += droppedFrames
            }

            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                decoder = decoderName
                Metrics.event("decoder", decoderName)
            }

            override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: androidx.media3.common.Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
                Metrics.event("video_format", "${format.width}x${format.height} ${format.sampleMimeType} ${format.codecs ?: ""}")
                if (uiShown) renderButtons() // 线路按钮上的清晰度
            }
        })
        player = p
    }

    /**
     * 往前多缓冲一些（网页端 hls.js 是 60 秒）：慢的源下载速度只比码率快一点时，多攒的缓冲能扛过网络的低谷，少卡几次。
     * min 和 max 设成一样，边播边补满，不会攒满了停下、等快耗光了再突然猛下。
     * 内存小的盒子少缓冲一点；总量还受字节数限制，高码率的片子先碰到字节上限。
     */
    /** 内存够不够：不够的盒子少缓冲、少提前下一点。 */
    private fun roomy(): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return !am.isLowRamDevice && memory.totalMem >= 1_500L * 1024 * 1024
    }

    private fun loadControl(): DefaultLoadControl {
        val roomy = roomy()
        val ahead = if (roomy) 90_000 else 50_000
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(ahead, ahead, 1_500, 4_000) // 起播只要 1.5 秒；卡住以后攒 4 秒再接着放，免得刚放就又卡
            .setTargetBufferBytes((if (roomy) 96 else 40) * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(if (roomy) 20_000 else 0, true) // 往回退一小段不用重新下载
            .build()
    }

    private fun current() = routes[route].episodes[episode]
    private fun host() = runCatching { android.net.Uri.parse(current().url).host ?: "" }.getOrDefault("")
    private val isSeries get() = mediaType != "movie" && routes[route].episodes.size > 1

    /** 这一集在账号里记成第几集：电影记 1；认不出来的综艺片段返回 0（不上报）。 */
    private fun episodeNumber(): Int {
        if (mediaType == "movie") return 1
        val n = numbers.getOrNull(route)?.getOrNull(episode) ?: (episode + 1)
        return if (n < 0) 0 else n
    }

    /** 当前这一集在另一条线路里是第几个；那条线路没有这一集时返回 -1。 */
    private fun episodeIn(target: Int): Int {
        val list = routes[target].episodes
        if (!isSeries) return if (episode < list.size) episode else 0
        val n = numbers.getOrNull(route)?.getOrNull(episode) ?: return -1
        if (n < 0) return -1
        return numbers.getOrNull(target)?.indexOf(n) ?: -1
    }

    private fun episodeLabel(): String {
        if (!isSeries) return listOfNotNull(vod.year.takeIf { it > 0 }?.toString(), vod.typeName.ifEmpty { null }).joinToString(" · ")
        val n = numbers.getOrNull(route)?.getOrNull(episode) ?: -1
        val name = when {
            mediaType == "show" && n >= 0 -> Issue.label(n)
            mediaType != "show" && n > 0 && mediaId > 0 -> "第 $n 集"
            else -> current().label
        }
        return if (season > 1) "第 $season 季 · $name" else name
    }

    private fun play(startMs: Long) {
        retriedRoute = false
        resetAds()
        val deadline = SystemClock.uptimeMillis() + PlaybackStartup.MAX_MS
        startAttempt(startMs, true, deadline)
    }

    private fun startAttempt(positionMs: Long, autoPlay: Boolean, deadline: Long, knownHls: Boolean? = null) {
        val p = player ?: return
        allFailed = false
        stopStartup()
        // 换线路、换集、重试：取消上一次的测速并重置卡顿状态，免得抢新线路起播的带宽、弹出过时的提示
        cancelProbe()
        recordLine(force = true) // 上一条线路量到的速度先记下来
        meter = LineSpeed.BusyMeter()
        segHost = ""
        meterUrl = current().url
        linePrompt.reset()
        val active = PlaybackAttempt((++attemptNumber).toString(), current().url, positionMs,
            PlaybackStartup(SystemClock.uptimeMillis(), deadline))
        attempt = active
        p.stop()
        p.playWhenReady = autoPlay
        firstFrameMs = -1
        dropped = 0
        lastDropSampleAt = 0L
        lastDropTotal = 0
        droppedPerSec = 0
        speedStutterStreak = 0
        findViewById<TextView>(R.id.title).text = vod.name
        findViewById<TextView>(R.id.episode).text = episodeLabel()
        showCenter("正在连接 · 线路 ${route + 1}")
        if (uiShown) renderButtons()
        ui.post(startupWatchdog)

        val uri = Uri.parse(active.url)
        val extension = uri.lastPathSegment.orEmpty().substringAfterLast('.', "").lowercase(Locale.ROOT)
        val hls = knownHls ?: streamFormats.get(active.url) ?: when (extension) {
            "m3u8" -> true
            "mp4", "m4v", "webm", "mkv", "mov", "mpd", "ts", "mp3", "aac" -> false
            else -> null
        }
        if (hls != null || (uri.scheme != "http" && uri.scheme != "https")) {
            prepareSource(active, hls)
        } else {
            probeStream(active)
        }
    }

    /** CMS 有时给出没有扩展名的播放地址。只读响应的开头，缓存这个完整地址的格式。 */
    private fun probeStream(active: PlaybackAttempt) {
        val url = active.url.toHttpUrlOrNull()
        if (url == null) {
            prepareSource(active, null)
            return
        }
        val request = Request.Builder().url(url)
            .header("User-Agent", Net.PLAYBACK_USER_AGENT)
            .header("Range", "bytes=0-511").build()
        val call = Net.client.newCall(request)
        probeCall = call
        call.timeout().timeout(3, TimeUnit.SECONDS)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = useFormat(null)

            override fun onResponse(call: Call, response: Response) {
                val hls = response.use {
                    if (!it.isSuccessful) null else try {
                        detectHls(it.header("Content-Type"), it.peekBody(512L).string())
                    } catch (_: IOException) {
                        null
                    }
                }
                useFormat(hls)
            }

            private fun useFormat(hls: Boolean?) {
                ui.post {
                    if (attempt !== active || probeCall !== call) return@post
                    probeCall = null
                    if (hls != null) streamFormats.put(active.url, hls)
                    prepareSource(active, hls)
                }
            }
        })
    }

    private fun prepareSource(active: PlaybackAttempt, hls: Boolean?) {
        val p = player ?: return
        active.hls = hls
        active.startup.requiresPlaylist = hls == true
        val http = OkHttpDataSource.Factory(Net.client).setUserAgent(Net.PLAYBACK_USER_AGENT)
        val data = DefaultDataSource.Factory(this, http).setTransferListener(object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                if (active.startup.watching) active.startup.bytesReceived(SystemClock.uptimeMillis())
            }
        })
        val item = MediaItem.Builder().setUri(active.url).setMediaId(active.id)
        val errors = DefaultLoadErrorHandlingPolicy(6)
        // 同时下 3 段（「我的 → 播放设置」里可以关）。每次起播一个新的，换线路、换集时停用上一个、作废它提前下的
        prefetcher?.disable()
        val pf = if (hls == true && Prefs.parallelSegments(this)) SegmentPrefetcher(
            maxHeldBytes = if (roomy()) 24L shl 20 else 8L shl 20,
            allowed = SpeedStore::parallelAllowed,
            onNetwork = { start, end, bytes, seconds, url ->
                if (attempt === active) { meter.add(start, end, bytes, seconds); if (segHost.isEmpty()) segHost = LineSpeed.hostOf(url) }
            },
            onBytes = { if (active.startup.watching) active.startup.bytesReceived(SystemClock.uptimeMillis()) },
            onRefused = { host, persistent -> if (persistent) SpeedStore.blockParallel(host) },
        ) else null
        prefetcher = pf
        val factory = if (hls == true) {
            item.setMimeType(MimeTypes.APPLICATION_M3U8)
            val metadata = DefaultDataSource.Factory(this, http)
            // 清单刷新和密钥下载不算分片进度。
            HlsMediaSource.Factory(HlsDataSourceFactory { type ->
                if (type == C.DATA_TYPE_MEDIA) data.createDataSource().let { pf?.wrap(it) ?: it } else metadata.createDataSource()
            }).setLoadErrorHandlingPolicy(errors)
        } else {
            DefaultMediaSourceFactory(data).setLoadErrorHandlingPolicy(errors)
        }
        p.setMediaSource(factory.createMediaSource(item.build()), active.positionMs)
        p.prepare()
        if (hls == true && !retriedRoute) prepareAds(active.url)
    }

    private val startupWatchdog = object : Runnable {
        override fun run() {
            val tracker = attempt?.startup ?: return
            if (!tracker.watching) return
            val now = SystemClock.uptimeMillis()
            val timeout = tracker.timeout(now)
            if (timeout != null) {
                Metrics.event("startup_timeout", "${host()} ${timeout.name.lowercase(Locale.ROOT)}")
                failover(when (timeout) {
                    PlaybackStartup.Timeout.OPENING -> "打开播放地址超时"
                    PlaybackStartup.Timeout.STALLED -> "起播时连续 10 秒没有播放数据"
                    PlaybackStartup.Timeout.TOTAL -> "40 秒内没出画面"
                })
                return
            }
            ui.postDelayed(this, minOf(1_000L, tracker.hardDeadline - now))
        }
    }

    private fun stopStartup() {
        attempt?.startup?.stop()
        ui.removeCallbacks(startupWatchdog)
        probeCall?.cancel()
        probeCall = null
    }

    private fun positionForSwitch(): Long {
        val active = attempt ?: return player?.currentPosition ?: 0L
        val p = player ?: return 0L
        return if (p.currentMediaItem?.mediaId == active.id) p.currentPosition else active.positionMs.coerceAtLeast(0L)
    }

    private fun failover(reason: String) {
        stopStartup()
        cancelProbe()
        triedRoutes += route
        // 按速度排好的顺序往下换；检查判成播不了的排在最后，都不行时仍然会试（检查也可能看错）
        val next = rankedRoutes().firstOrNull { it !in triedRoutes && episodeIn(it) >= 0 }
        if (next == null) {
            attempt = null
            allFailed = true
            player?.stop()
            showCenter("$reason，所有线路都试过了。\n按 OK 打开「连通性自检」，按返回键退出。", spin = false)
            return
        }
        allFailed = false
        toast("$reason，换到线路 ${next + 1}")
        switchRoute(next, keepPosition = true)
    }

    private fun switchRoute(target: Int, keepPosition: Boolean) {
        val mapped = episodeIn(target)
        val position = if (mapped >= 0 && keepPosition) positionForSwitch() else 0L
        route = target
        episode = if (mapped >= 0) mapped else episode.coerceIn(0, routes[route].episodes.size - 1)
        startedAt = SystemClock.uptimeMillis()
        play(position)
    }

    /** 下一集 / 上一集在线路里的序号。综艺按期号顺序走，跳过纯享、彩蛋这些片段。 */
    private fun step(direction: Int): Int {
        if (mediaType != "show" || mediaId <= 0) return episode + direction
        val nums = numbers.getOrNull(route).orEmpty()
        val order = nums.indices.filter { nums[it] >= 0 }.sortedBy { nums[it] }
        val at = order.indexOf(episode)
        return if (at < 0) episode + direction else order.getOrElse(at + direction) { -1 }.let { if (it < 0) (if (direction > 0) Int.MAX_VALUE else -1) else it }
    }

    private fun hasNext() = ready && isSeries && step(+1) in routes[route].episodes.indices

    private fun switchEpisode(target: Int, auto: Boolean = false) {
        val list = routes[route].episodes
        if (target !in list.indices) { if (auto) { toast("已经是最后一集"); finish() } else toast(if (target < 0) "已经是第一集" else "已经是最后一集"); return }
        saveProgress()
        episode = target
        triedRoutes.clear()
        startedAt = SystemClock.uptimeMillis()
        Metrics.event("switch_episode", list[target].label)
        play(0L)
    }

    // ---------------- 按键 ----------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val p = player
        if (p == null || event.action != KeyEvent.ACTION_DOWN) {
            // 返回键关掉了面板或控制栏：抬起时也吃掉，免得触发「再按一次退出」
            if (event.keyCode == KeyEvent.KEYCODE_BACK && swallowBackUp) { if (event.action == KeyEvent.ACTION_UP) swallowBackUp = false; return true }
            return super.dispatchKeyEvent(event)
        }
        val key = event.keyCode
        val confirm = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
        val first = event.repeatCount == 0
        if (sheet != Sheet.NONE) { sheetKey(key, confirm, first); return true }
        if (allFailed && !uiShown && confirm && first) {
            startActivity(Intent(this, CheckActivity::class.java))
            return true
        }
        if (key == KeyEvent.KEYCODE_BACK && uiShown) { if (first) hideUi(); swallowBackUp = true; return true }

        when (key) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (first) togglePlay(); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(if (first) -10_000L else -30_000L); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(if (first) 10_000L else 30_000L); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> { if (first) switchEpisode(step(+1)); return true }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (first) switchEpisode(step(-1)); return true }
            KeyEvent.KEYCODE_MENU -> { if (first) openSheet(Sheet.LINES, "line"); return true }
            KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_PROG_BLUE -> {
                if (first) toggleStats()
                return true
            }
        }

        if (!uiShown) {
            // 提示框（撤销广告、跳过广告、播下一集）显示时，OK 先给它
            adAction?.let { action -> if (confirm && first) { runAdAction(action); return true } }
            if (countdown > 0 && key == KeyEvent.KEYCODE_DPAD_LEFT) { cancelCountdown(); toast("已取消自动播放下一集"); return true }
            when (key) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE -> if (first) togglePlay()
                KeyEvent.KEYCODE_DPAD_LEFT -> seekBy(if (first) -10_000L else -30_000L)
                KeyEvent.KEYCODE_DPAD_RIGHT -> seekBy(if (first) 10_000L else 30_000L)
                KeyEvent.KEYCODE_DPAD_UP -> if (first) showUi(Spot.BAR)
                KeyEvent.KEYCODE_DPAD_DOWN -> if (first) showUi(Spot.BUTTONS, "play")
                else -> return super.dispatchKeyEvent(event)
            }
            return true
        }

        scheduleHide()
        if (spot == Spot.BAR) {
            when (key) {
                KeyEvent.KEYCODE_DPAD_LEFT -> seekBy(if (first) -10_000L else -30_000L)
                KeyEvent.KEYCODE_DPAD_RIGHT -> seekBy(if (first) 10_000L else 30_000L)
                KeyEvent.KEYCODE_DPAD_DOWN -> { spot = Spot.BUTTONS; buttonIndex = 0; renderFocus() }
                KeyEvent.KEYCODE_DPAD_UP -> {}
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE -> if (first) togglePlay()
                else -> return super.dispatchKeyEvent(event)
            }
            return true
        }
        when (key) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { buttonIndex = (buttonIndex - 1).coerceAtLeast(0); renderButtons() }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { buttonIndex = (buttonIndex + 1).coerceAtMost(buttons.size - 1); renderButtons() }
            KeyEvent.KEYCODE_DPAD_UP -> { spot = Spot.BAR; renderFocus() }
            KeyEvent.KEYCODE_DPAD_DOWN -> {}
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE -> if (first) buttons.getOrNull(buttonIndex)?.let { press(it.id) }
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    /** 暂停 / 继续。不管是 OK、遥控器的播放暂停键还是按钮，暂停时都把控制栏叫出来（焦点在「播放」上），暂停期间不自动收起。 */
    private fun togglePlay() {
        val p = player ?: return
        p.playWhenReady = !p.playWhenReady
        if (!p.playWhenReady && !uiShown) showUi(Spot.BUTTONS, "play")
    }

    // seekTo 可能同步进入缓冲；命中本地缓存时也可能一直保持播放。
    private fun ExoPlayer.seekWithoutPrompt(positionMs: Long) {
        linePrompt.seek()
        seekTo(positionMs)
    }

    private fun seekBy(ms: Long) {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        p.seekWithoutPrompt((p.currentPosition + ms).coerceIn(0, dur))
        updateBar()
        if (!uiShown) showSeekStrip()
    }

    // 控制栏收起时快进快退：只出现时间和细进度条（设计稿的 .seek），不把整个控制栏叫出来挡画面
    private val seekStrip by lazy { findViewById<View>(R.id.seekStrip) }
    private val hideSeekStrip = Runnable { seekStrip.visibility = View.GONE }

    private fun showSeekStrip() {
        val p = player ?: return
        val dur = p.duration.coerceAtLeast(0)
        findViewById<TextView>(R.id.seekTime).text = if (dur > 0) "${time(p.currentPosition)} / ${time(dur)}" else time(p.currentPosition)
        findViewById<PlayBar>(R.id.seekBar).apply { ads = bar.ads; update(p.currentPosition, p.bufferedPosition, dur) }
        seekStrip.visibility = View.VISIBLE
        ui.removeCallbacks(hideSeekStrip)
        ui.postDelayed(hideSeekStrip, 1500)
    }

    private fun press(id: String) {
        when (id) {
            "play" -> togglePlay()
            "next" -> switchEpisode(step(+1))
            "eps" -> openSheet(Sheet.EPISODES, id)
            "line" -> openSheet(Sheet.LINES, id)
            "speed" -> openSheet(Sheet.SPEED, id)
            "aspect" -> openSheet(Sheet.ASPECT, id)
            "stats" -> toggleStats()
            "ad" -> adAction?.let { runAdAction(it) }
        }
    }

    // ---------------- 控制栏 ----------------

    private val hideRunnable = Runnable { if (player?.playWhenReady == true && sheet == Sheet.NONE) hideUi() }

    private fun scheduleHide() {
        ui.removeCallbacks(hideRunnable)
        ui.postDelayed(hideRunnable, HIDE_MS)
    }

    private fun showUi(at: Spot, buttonId: String? = null) {
        if (!ready) return
        ui.removeCallbacks(hideSeekStrip)
        seekStrip.visibility = View.GONE
        uiShown = true
        spot = at
        controls.visibility = View.VISIBLE
        renderButtons()
        if (buttonId != null) buttonIndex = buttons.indexOfFirst { it.id == buttonId }.coerceAtLeast(0)
        renderFocus()
        updateBar()
        updateAdBox()
        updatePauseMark()
        scheduleHide()
    }

    private fun hideUi() {
        uiShown = false
        controls.visibility = View.GONE
        ui.removeCallbacks(hideRunnable)
        updateAdBox()
        updatePauseMark()
    }

    private fun quality(): String {
        val h = player?.videoFormat?.height ?: return ""
        return when {
            h <= 0 -> ""
            h >= 2000 -> "4K"
            h >= 1000 -> "1080P"
            h >= 700 -> "720P"
            h >= 470 -> "480P"
            else -> "${h}P"
        }
    }

    private fun speedLabel(v: Float) = if (v == 1f) "正常" else "${if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()}×"

    /** 按钮行：左边暂停、下一集、选集（还有提示框变成的按钮），右边线路和倍速。保持焦点在同一个按钮上。 */
    private fun renderButtons() {
        if (!ready) return
        val keep = buttons.getOrNull(buttonIndex)?.id
        val playing = player?.playWhenReady == true
        val list = ArrayList<Btn>()
        list += Btn("play", if (playing) "暂停" else "播放", icon = if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        if (hasNext()) list += Btn("next", "下一集")
        if (isSeries) list += Btn("eps", "选集")
        adButton?.let { if (adAction != null) list += Btn("ad", it) }
        list += Btn("line", "线路 ${route + 1}", quality(), right = true)
        list += Btn("aspect", "比例", aspectLabels[aspectMode], right = true)
        list += Btn("speed", "倍速", speedLabel(speed), right = true)
        list += Btn("stats", "信息", if (stats.visibility == View.VISIBLE) "开" else "", right = true)
        buttons = list
        buttonIndex = list.indexOfFirst { it.id == keep }.takeIf { it >= 0 } ?: buttonIndex.coerceIn(0, list.size - 1)

        buttonRow.removeAllViews()
        var spacer = false
        list.forEachIndexed { i, b ->
            if (b.right && !spacer) { spacer = true; buttonRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
            val focused = uiShown && spot == Spot.BUTTONS && i == buttonIndex
            buttonRow.addView(buttonView(b, focused), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                if (i > 0) marginStart = dp(7)
            })
        }
    }

    private fun buttonView(b: Btn, focused: Boolean): TextView = TextView(this).apply {
        val fg = if (focused) 0xFF0A0A0C.toInt() else 0xFFF5F5F7.toInt()
        val text = SpannableStringBuilder(b.label)
        if (b.small.isNotEmpty()) {
            val start = text.length
            text.append("  ").append(b.small)
            text.setSpan(RelativeSizeSpan(0.85f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(ForegroundColorSpan((fg and 0x00FFFFFF) or 0xB0000000.toInt()), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        this.text = text
        textSize = 13f
        includeFontPadding = false
        paint.isFakeBoldText = true
        setTextColor(fg)
        gravity = Gravity.CENTER
        setPadding(dp(15), 0, dp(15), 0)
        background = rounded(if (focused) 0xFFF5F5F7.toInt() else 0x24FFFFFF, 17f)
        if (b.icon != 0) {
            val icon = resources.getDrawable(b.icon, theme).mutate()
            icon.setTint(fg)
            icon.setBounds(0, 0, dp(14), dp(14))
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(6)
        }
        scaleX = if (focused) 1.05f else 1f
        scaleY = scaleX
    }

    private fun renderFocus() {
        bar.focused = uiShown && spot == Spot.BAR
        renderButtons()
    }

    private fun updateBar() {
        val p = player ?: return
        val pos = p.currentPosition
        val dur = p.duration
        bar.update(pos, p.bufferedPosition, dur.coerceAtLeast(0))
        positionText.text = time(pos)
        durationText.text = if (dur > 0) "剩 ${time(dur - pos)} · 共 ${time(dur)}" else ""
    }

    private fun updatePauseMark() {
        val p = player
        val paused = p != null && !p.playWhenReady && p.playbackState == Player.STATE_READY
        pausemark.visibility = if (paused && !uiShown && sheet == Sheet.NONE) View.VISIBLE else View.GONE
    }

    private fun showCenter(text: String, spin: Boolean = true) {
        centerText.text = text
        spinner.visibility = if (spin) View.VISIBLE else View.GONE
        center.visibility = View.VISIBLE
    }

    private fun hideCenter() { center.visibility = View.GONE }

    // ---------------- 面板：选集 / 线路 / 倍速 ----------------

    private fun openSheet(kind: Sheet, from: String) {
        if (!ready) return
        sheet = kind
        sheetFrom = from
        ui.removeCallbacks(hideRunnable)
        val title = findViewById<TextView>(R.id.sheetTitle)
        val hint = findViewById<TextView>(R.id.sheetHint)
        val row = findViewById<HorizontalScrollView>(R.id.sheetRow)
        val col = findViewById<ScrollView>(R.id.sheetCol)
        val chips = findViewById<LinearLayout>(R.id.sheetChips)
        val lines = findViewById<LinearLayout>(R.id.sheetLines)
        chips.removeAllViews()
        lines.removeAllViews()
        val items = ArrayList<View>()
        val values = ArrayList<Int>()
        when (kind) {
            Sheet.EPISODES -> {
                val nums = numbers.getOrNull(route).orEmpty()
                val show = mediaType == "show"
                val shown = if (show) nums.indices.filter { nums[it] >= 0 }.sortedBy { nums[it] } else routes[route].episodes.indices.toList()
                val flat = show && Issue.flat(nums.filter { it >= 0 })
                title.text = "选集"
                hint.text = listOfNotNull(if (season > 1) "第 $season 季" else null, if (show) "共 ${shown.size} 期" else "共 ${shown.size} 集").joinToString(" · ")
                for (index in shown) {
                    val n = nums.getOrNull(index) ?: (index + 1)
                    val label = when {
                        !show -> (if (n > 0) n else index + 1).toString()
                        Issue.issueOf(n) == 0 -> if (flat) "先导" else "先导 ${Issue.partName(n)}"
                        flat || (Issue.variantOf(n) == 0 && Issue.halfOf(n) == 1) -> Issue.issueOf(n).toString()
                        else -> "${Issue.issueOf(n)} ${Issue.partName(n)}"
                    }
                    items += chip(label).also { chips.addView(it, chipParams(chips.childCount)) }
                    values += index
                }
                sheetOn = values.indexOf(episode)
            }
            Sheet.LINES -> {
                title.text = "线路"
                hint.text = if (routes.size > 1) "共 ${routes.size} 条 · 按速度排序 · 起播慢或出错会自动换下一条" else "这部片只找到一条线路"
                // 打开时排一次，面板开着时不再动，免得焦点跳走
                rankedRoutes().forEachIndexed { at, i ->
                    items += lineRow(i, routes[i]).also { lines.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply { if (at > 0) topMargin = dp(6) }) }
                    values += i
                }
                sheetOn = values.indexOf(route)
            }
            Sheet.SPEED -> {
                title.text = "倍速"
                hint.text = ""
                SPEEDS.forEachIndexed { i, v ->
                    items += chip(speedLabel(v)).also { chips.addView(it, chipParams(i)) }
                    values += i
                }
                sheetOn = SPEEDS.indexOfFirst { it == speed }
            }
            Sheet.ASPECT -> {
                title.text = "画面比例"
                hint.text = ""
                aspectLabels.forEachIndexed { i, label ->
                    items += chip(label).also { chips.addView(it, chipParams(i)) }
                    values += i
                }
                sheetOn = aspectMode
            }
            Sheet.NONE -> return
        }
        val vertical = kind == Sheet.LINES
        row.visibility = if (vertical) View.GONE else View.VISIBLE
        col.visibility = if (vertical) View.VISIBLE else View.GONE
        if (vertical) col.layoutParams = col.layoutParams.apply { height = if (items.size > 6) dp(6 * 46) else ViewGroup.LayoutParams.WRAP_CONTENT }
        sheetItems = items
        sheetValues = values
        sheetIndex = sheetOn.coerceAtLeast(0)
        sheetView.visibility = View.VISIBLE
        controls.visibility = View.GONE
        adBox.visibility = View.GONE
        updatePauseMark()
        renderSheet()
    }

    private fun closeSheet() {
        sheet = Sheet.NONE
        sheetView.visibility = View.GONE
        if (uiShown) {
            controls.visibility = View.VISIBLE
            spot = Spot.BUTTONS
            renderButtons()
            buttonIndex = buttons.indexOfFirst { it.id == sheetFrom }.coerceAtLeast(0)
            renderFocus()
            scheduleHide()
        }
        updateAdBox()
        updatePauseMark()
    }

    private fun sheetKey(key: Int, confirm: Boolean, first: Boolean) {
        val vertical = sheet == Sheet.LINES
        when {
            key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_MENU -> { if (first) closeSheet(); if (key == KeyEvent.KEYCODE_BACK) swallowBackUp = true }
            confirm -> if (first) chooseInSheet(sheetValues.getOrNull(sheetIndex) ?: return)
            key == (if (vertical) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_LEFT) -> { sheetIndex = (sheetIndex - 1).coerceAtLeast(0); renderSheet() }
            key == (if (vertical) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_RIGHT) -> { sheetIndex = (sheetIndex + 1).coerceAtMost(sheetItems.size - 1); renderSheet() }
        }
    }

    private fun chooseInSheet(value: Int) {
        val kind = sheet
        closeSheet()
        when (kind) {
            Sheet.EPISODES -> if (value != episode) switchEpisode(value)
            Sheet.LINES -> if (value != route || allFailed) {
                allFailed = false
                saveProgress()
                triedRoutes.clear()
                switchRoute(value, keepPosition = true)
                toast("已换到线路 ${value + 1}" + (player?.currentPosition?.takeIf { it > 1000 }?.let { "，从 ${time(it)} 接着播" } ?: ""))
            }
            Sheet.SPEED -> {
                speed = SPEEDS[value]
                if (speed <= 1f) speedStutterStreak = 0
                player?.let {
                    it.setPlaybackSpeed(speed)
                    applySpeedConstraints(it)
                }
                renderButtons()
            }
            Sheet.ASPECT -> {
                aspectMode = value.coerceIn(0, aspectModes.lastIndex)
                Prefs.setAspectMode(this, aspectMode)
                findViewById<PlayerView>(R.id.video).resizeMode = aspectModes[aspectMode]
                renderButtons()
            }
            Sheet.NONE -> {}
        }
    }

    private fun renderSheet() {
        sheetItems.forEachIndexed { i, item ->
            val focused = i == sheetIndex
            val on = i == sheetOn
            if (item is TextView) styleChip(item, focused, on) else styleLine(item as LinearLayout, focused, on)
        }
        val item = sheetItems.getOrNull(sheetIndex) ?: return
        item.post {
            if (sheet == Sheet.LINES) {
                val col = findViewById<ScrollView>(R.id.sheetCol)
                col.smoothScrollTo(0, (item.top - col.height / 2 + item.height / 2).coerceAtLeast(0))
            } else {
                val row = findViewById<HorizontalScrollView>(R.id.sheetRow)
                row.smoothScrollTo((item.left - row.width / 2 + item.width / 2).coerceAtLeast(0), 0)
            }
        }
    }

    private fun chip(label: String) = TextView(this).apply {
        text = label
        textSize = 15f
        includeFontPadding = false
        paint.isFakeBoldText = true
        gravity = Gravity.CENTER
        minWidth = dp(58)
        setPadding(dp(13), 0, dp(13), 0)
    }

    private fun chipParams(index: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { if (index > 0) marginStart = dp(8) }

    private fun styleChip(view: TextView, focused: Boolean, on: Boolean) {
        view.setTextColor(if (focused) 0xFF0A0A0C.toInt() else 0xFFF5F5F7.toInt())
        view.background = when {
            focused -> rounded(0xFFF5F5F7.toInt(), 7f)
            on -> rounded(0xFF34343D.toInt(), 7f, 0x80FFFFFF.toInt())
            else -> rounded(0xFF24242B.toInt(), 7f)
        }
        view.scaleX = if (focused) 1.06f else 1f
        view.scaleY = view.scaleX
    }

    /** 线路一行：「线路 2 · 资源站名」「40 集 · 2.6 倍速」「正在用」。 */
    private fun lineRow(index: Int, r: Route) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(15), 0, dp(15), 0)
        val name = listOfNotNull("线路 ${index + 1}", r.vod.source.name, r.vod.lines[r.line].name.takeIf { r.vod.lines.size > 1 }).joinToString(" · ")
        val info = SpannableStringBuilder()
        if (isSeries) info.append("${r.episodes.size} 集")
        val label = routeLabel(index)
        if (label.text.isNotEmpty()) {
            if (info.isNotEmpty()) info.append(" · ")
            val start = info.length
            info.append(label.text)
            toneColor(label.tone)?.let { info.setSpan(ForegroundColorSpan(it), start, info.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
        val state = when {
            index == route -> "正在用"
            index in triedRoutes -> "刚才没播成"
            isSeries && episodeIn(index) < 0 -> "没有这一集"
            else -> ""
        }
        addView(TextView(context).apply { text = name; textSize = 14f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(TextView(context).apply { text = info; textSize = 12f }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(15) })
        addView(TextView(context).apply { text = state; textSize = 11f; paint.isFakeBoldText = true; gravity = Gravity.END; minWidth = dp(60) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(15) })
    }

    private fun styleLine(row: LinearLayout, focused: Boolean, on: Boolean) {
        row.background = rounded(if (focused) 0xFFF5F5F7.toInt() else 0xFF24242B.toInt(), 8f)
        (row.getChildAt(0) as TextView).setTextColor(if (focused) 0xFF0A0A0C.toInt() else 0xFFF5F5F7.toInt())
        (row.getChildAt(1) as TextView).setTextColor(if (focused) 0x990A0A0C.toInt() else 0xADF5F5F7.toInt())
        (row.getChildAt(2) as TextView).setTextColor(when {
            on -> if (focused) 0xFF12822F.toInt() else 0xFF30D158.toInt()
            else -> if (focused) 0x990A0A0C.toInt() else 0x75F5F5F7
        })
    }

    private fun rounded(color: Int, radiusDp: Float, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusDp * density
        if (stroke != 0) setStroke((1.5f * density).roundToInt(), stroke)
    }

    private fun dp(v: Int) = (v * density).roundToInt()

    private fun toggleStats() {
        stats.visibility = if (stats.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (stats.visibility == View.VISIBLE) player?.let { updateStats(it) }
        if (uiShown) renderButtons()
    }

    private fun applySpeedConstraints(p: ExoPlayer) {
        // 多码率流开倍速时把最高清晰度压到 720p，减轻老盒子解码和带宽压力；切回正常或慢放时放开
        val builder = p.trackSelectionParameters.buildUpon()
        if (speed > 1f) builder.setMaxVideoSize(1280, 720) else builder.clearVideoSizeConstraints()
        p.trackSelectionParameters = builder.build()
    }

    private fun totalDropped(p: ExoPlayer): Int = maxOf(dropped, p.videoDecoderCounters?.droppedBufferCount ?: 0)

    private fun sampleDropped(p: ExoPlayer) {
        val now = SystemClock.uptimeMillis()
        val total = totalDropped(p)
        if (lastDropSampleAt == 0L) {
            lastDropSampleAt = now
            lastDropTotal = total
            droppedPerSec = 0
            return
        }
        val elapsedMs = now - lastDropSampleAt
        if (elapsedMs < 1000L) return
        val delta = (total - lastDropTotal).coerceAtLeast(0)
        droppedPerSec = ((delta * 1000.0) / elapsedMs).roundToInt()
        lastDropSampleAt = now
        lastDropTotal = total
        if (speed > 1f && !audioTrackSpeedOn && !speedAudioHintShown && p.playbackState == Player.STATE_READY && p.isPlaying) {
            if (droppedPerSec >= 6) {
                speedStutterStreak++
                if (speedStutterStreak >= 3) {
                    speedAudioHintShown = true
                    Toast.makeText(this, "倍速掉帧较多，可到「我的 → 播放设置」开启系统音频变速", Toast.LENGTH_LONG).show()
                }
            } else {
                speedStutterStreak = 0
            }
        } else {
            speedStutterStreak = 0
        }
    }

    private fun updateStats(p: ExoPlayer) {
        val f = p.videoFormat
        stats.text = listOf(
            "首帧 " + if (firstFrameMs >= 0) "%.1f 秒".format(firstFrameMs / 1000f) else "…",
            if (f != null) "${f.width}×${f.height} · ${f.sampleMimeType?.removePrefix("video/") ?: ""}" else "",
            "解码器 ${decoder.ifEmpty { "…" }}",
            "丢帧 $droppedPerSec/秒（共 ${totalDropped(p)}） · 缓冲 ${((p.bufferedPosition - p.currentPosition) / 1000).coerceAtLeast(0)} 秒",
            if (Metrics.lastPssMb > 0) "内存 ${Metrics.lastPssMb} MB" else "",
        ).filter { it.isNotEmpty() }.joinToString("\n")
    }

    // ---------------- 线路速度 ----------------

    /** 第 i 条线路上，当前这一集的地址（没有这一集时用它的第一集，只用来查服务器）。 */
    private fun routeUrl(i: Int): String {
        val list = routes[i].episodes
        return (list.getOrNull(episodeIn(i)) ?: list.firstOrNull())?.url.orEmpty()
    }

    /** 第 i 条线路排序用的信息。正在播的线路，边播边量的速度比记录新。 */
    private fun routeInfo(i: Int): LineSpeed.Info {
        val url = routeUrl(i)
        val check = LineCheck.cached(url)
        val live = if (i == route && meter.known) meter.value() else 0.0
        return LineSpeed.Info(
            dead = check?.status == LineCheck.Status.DEAD,
            missing = isSeries && episodeIn(i) < 0,
            ratio = if (live > 0) live else SpeedStore.ratioFor(url),
            ttfb = check?.ttfb ?: 0,
            order = i,
        )
    }

    /** 线路按速度排好的顺序（线路序号）。 */
    private fun rankedRoutes(): List<Int> {
        val infos = routes.indices.associateWith { routeInfo(it) }
        return routes.indices.sortedWith { a, b -> LineSpeed.ORDER.compare(infos.getValue(a), infos.getValue(b)) }
    }

    private fun routeLabel(i: Int): LineSpeed.Label {
        val url = routeUrl(i)
        val check = LineCheck.cached(url)
        val info = routeInfo(i)
        return LineSpeed.label(
            dead = info.dead, ratio = info.ratio, probing = probeJob != null && probeUrl == url,
            ok = check?.status == LineCheck.Status.OK, checking = check == null && url in checkedUrls,
        )
    }

    private fun toneColor(tone: LineSpeed.Tone): Int? = when (tone) {
        LineSpeed.Tone.FAST -> 0xFF1FA34A.toInt()
        LineSpeed.Tone.OK -> 0xFFD9A400.toInt()
        LineSpeed.Tone.SLOW, LineSpeed.Tone.BAD -> 0xFFE5483E.toInt()
        LineSpeed.Tone.MUTED -> null
    }

    /** 出画面以后检查其他线路（读清单、打开一段视频，每条几十 KB）。换集后新的地址再查，查过的不重复。 */
    private fun startChecks() {
        if (routes.size < 2) return
        val urls = routes.indices.filter { it != route }.map { routeUrl(it) }.filter { it.isNotEmpty() && checkedUrls.add(it) }
        if (urls.isEmpty()) return
        lifecycleScope.launch {
            for (url in urls) launch { runCatching { LineCheck.check(url) } } // LineCheck 自己限制同时几条
        }
    }

    /** 把正在播的线路实测的速度记下来（最多 30 秒一次）。 */
    private fun recordLine(force: Boolean = false) {
        if (!ready || segHost.isEmpty() || !meter.known) return
        val now = SystemClock.uptimeMillis()
        if (!force && now - recordedAt < 30_000) return
        recordedAt = now
        SpeedStore.record(segHost, meter.value(), meterUrl)
    }

    private fun bufferedMs(p: ExoPlayer) = (p.bufferedPosition - p.currentPosition).coerceAtLeast(0)

    /** 该试下哪条：排在前 3 位（按不同的视频服务器算）、还没有速度、这次没试过的。 */
    private fun probeCandidate(): String? {
        val seen = hashSetOf(segHost.ifEmpty { SpeedStore.segmentHostFor(routeUrl(route)) })
        var counted = 0
        for (i in rankedRoutes()) {
            if (counted >= 3) break
            if (i == route || i in triedRoutes || episodeIn(i) < 0) continue
            val url = routeUrl(i)
            if (LineCheck.cached(url)?.status == LineCheck.Status.DEAD) continue
            val host = SpeedStore.segmentHostFor(url)
            if (!seen.add(host)) continue
            counted++
            if (SpeedStore.ratioFor(url) <= 0 && host !in probedHosts) return url
        }
        return null
    }

    /**
     * 主动试下一条线路。平时要满足：正在播、缓冲 30 秒以上、10 秒内没卡过，一次只试一条；
     * urgent（当前线路偏慢或卡住）时不看缓冲，但一分钟最多一次。
     */
    private fun maybeProbe(urgent: Boolean = false) {
        val p = player ?: return
        if (probeJob != null || routes.size < 2 || firstFrameMs < 0) return
        val now = SystemClock.uptimeMillis()
        if (urgent) {
            if (now - urgentProbeAt < 60_000) return
        } else if (!p.isPlaying || p.playbackState != Player.STATE_READY || bufferedMs(p) < 30_000 || now - lastBufferingAt < 10_000) return
        val url = probeCandidate() ?: return
        val host = SpeedStore.segmentHostFor(url)
        probedHosts += host
        if (urgent) urgentProbeAt = now
        probeUrl = url
        probeUrgent = urgent
        probeJob = lifecycleScope.launch {
            val ratio = try {
                LineCheck.probe(url)
            } catch (e: kotlinx.coroutines.CancellationException) {
                probedHosts -= host // 被打断：之后还可以再试（cancelProbe 已经清好了状态）
                throw e
            } catch (e: Exception) {
                0.0
            }
            if (ratio <= 0) probedHosts -= host // 测不出来：之后还可以再试
            probeJob = null
            probeUrl = ""
            if (linePrompt.stalled) offerFaster()
        }
    }

    private fun cancelProbe() {
        probeJob?.cancel()
        probeJob = null
        probeUrl = ""
    }

    /** 返回是否有明显更快的线路。只有播放中卡顿才提示，按 OK 才换。 */
    private fun offerFaster(): Boolean {
        val current = if (meter.known) meter.value() else 0.0
        val need = maxOf(current * LineSpeed.SWITCH, speed * LineSpeed.SWITCH)
        val target = rankedRoutes().firstOrNull { i ->
            i != route && i !in triedRoutes && episodeIn(i) >= 0 && !routeInfo(i).dead && SpeedStore.ratioFor(routeUrl(i)) >= need
        } ?: return false
        // 流畅时仍按原来的阈值判断是否需要继续测速，只有实际卡顿时才显示。
        if (!linePrompt.tryOffer(player?.playbackState == Player.STATE_BUFFERING, adText != null)) return true
        val ratio = SpeedStore.ratioFor(routeUrl(target))
        val times = if (current > 0) "快 ${String.format(Locale.US, "%.1f", ratio / current)} 倍" else LineSpeed.speedText(ratio)
        showAdBox("当前线路偏慢，线路 ${target + 1}（${routes[target].vod.source.name}）$times · 按 OK 换过去", 15_000, "换到线路 ${target + 1}") {
            saveProgress()
            triedRoutes.clear()
            switchRoute(target, keepPosition = true)
        }
        return true
    }

    /** 每 2 秒：缓冲够了就试下，缓冲掉下去就停；当前线路偏慢时看看有没有更快的。 */
    private fun speedTick(p: ExoPlayer) {
        val now = SystemClock.uptimeMillis()
        if (now - probeTickAt < 2_000) return
        probeTickAt = now
        recordLine()
        if (probeJob != null && !probeUrgent && bufferedMs(p) < 15_000) cancelProbe()
        else if (meter.isSlow(speed) && p.isPlaying && routes.size > 1) { if (!offerFaster()) maybeProbe(urgent = true) }
        else maybeProbe()
    }

    // ---------------- 每秒 ----------------

    private var lastSave = 0L
    private val tick = object : Runnable {
        override fun run() {
            val p = player
            if (p != null) {
                if (linePrompt.seeking && p.isPlaying) linePrompt.samplePlaying(p.currentPosition)
                sampleDropped(p)
                if (uiShown) { updateBar(); clock.text = clockFormat.format(Date()) }
                if (stats.visibility == View.VISIBLE) updateStats(p)
                // 每 15 秒存一次进度
                if (SystemClock.uptimeMillis() - lastSave > 15_000 && p.isPlaying) saveProgress()
                if (ready) speedTick(p)
            }
            ui.postDelayed(this, 500)
        }
    }

    private fun time(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private fun saveProgress() {
        val p = player ?: return
        if (!ready || p.duration <= 0) return
        lastSave = SystemClock.uptimeMillis()
        if (mediaId > 0) {
            if (episodeNumber() == 0) return
            val position = p.currentPosition / 1000.0
            val duration = p.duration / 1000.0
            playbackSession?.let { session ->
                com.moovie.tv.data.Sync.report(com.moovie.tv.data.Sync.Item(
                    mediaId, season, episodeNumber(), position, duration, position / duration > 0.93, System.currentTimeMillis(),
                ), session)
            }
            return
        }
        if (playbackOwner != Account.token) return
        Progress.save(this, Resume(
            vod.source.key, vod.id, vod.name, vod.pic, routes[route].line, episode,
            if (vod.isSeries) current().label else "电影", p.currentPosition, p.duration, System.currentTimeMillis(),
        ), vod)
    }

    // ---------------- 广告 ----------------

    private fun resetAds() {
        adsToken++
        ads = emptyList()
        bar.ads = emptyList()
        hideAdBox()
        cancelCountdown()
    }

    private fun prepareAds(url: String) {
        val token = adsToken
        lifecycleScope.launch {
            val found = runCatching { AdSkip.prepare(this@PlayerActivity, url) }.getOrDefault(emptyList())
            if (token != adsToken) return@launch
            ads = found
            bar.ads = found.filter { it.status == "confirmed" }.map { it.start to it.end }
            bar.invalidate()
        }
    }

    private val adTick = object : Runnable {
        override fun run() {
            player?.let { if (it.isPlaying) checkAds(it.currentPosition / 1000.0) }
            ui.postDelayed(this, 250)
        }
    }

    private fun checkAds(t: Double) {
        if (ads.isEmpty()) return
        val c = ads.firstOrNull { t >= it.start && t < it.end - 0.3 } ?: return
        val confirmed = c.status == "confirmed" || c.hex in adYes
        if (confirmed && adSkipOn && c.hex !in adUndone) { skipAd(c, announce = true); return }
        // 结构上很像广告，但还没有足够多的人确认：问一句，同一段只问一次。登录了才能投票
        if (c.status != "unknown" || confirmed || c.hex in adAsked || c.hex in adUndone || !Account.signedIn) return
        adAsked += c.hex
        showAdBox("这一段像是广告 · 按 OK 跳过", 10_000, "跳过这段广告") {
            lifecycleScope.launch { TvApi.voteAd(c.hex, "confirm") }
            adYes += c.hex
            skipAd(c, announce = false)
        }
    }

    /** 跳过一段广告。片尾广告后面没有正片，停在正片最后、当作这一集播完。 */
    private fun skipAd(c: AdSkip.Candidate, announce: Boolean) {
        val p = player ?: return
        val dur = p.duration
        if (dur > 0 && c.end * 1000 >= dur - 1500) {
            p.playWhenReady = false
            p.seekWithoutPrompt(((c.start - 0.1) * 1000).toLong().coerceAtLeast(0))
            toast("已跳过片尾 ${c.dur.roundToInt()} 秒广告")
            finishEpisode()
            return
        }
        p.seekWithoutPrompt((c.end * 1000 + 200).toLong())
        if (!announce) return
        showAdBox("已跳过 ${c.dur.roundToInt()} 秒广告 · 按 OK 撤销", 6000, "撤销跳过广告") {
            adUndone += c.hex
            p.seekWithoutPrompt((c.start * 1000).toLong())
            p.playWhenReady = true
            if (Account.signedIn) showAdBox("跳错了吗？按 OK 标记「这段不是广告」", 8000, "这段不是广告") {
                lifecycleScope.launch { TvApi.voteAd(c.hex, "reject") }
                toast("谢谢，已记下")
            }
        }
    }

    private fun runAdAction(action: () -> Unit) {
        hideAdBox()
        action()
    }

    private val hideAd = Runnable { hideAdBox() }

    /** 提示框：控制栏收起时显示在左下角，按 OK 执行；控制栏出来时变成按钮行里的 button 按钮。ms 为 0 表示不自动消失。 */
    private fun showAdBox(text: String, ms: Long, button: String?, action: (() -> Unit)?) {
        adText = text
        adButton = button
        adAction = action
        ui.removeCallbacks(hideAd)
        if (ms > 0) ui.postDelayed(hideAd, ms)
        updateAdBox()
        if (uiShown) renderButtons()
    }

    private fun hideAdBox() {
        val had = adAction != null || adText != null
        adText = null
        adButton = null
        adAction = null
        ui.removeCallbacks(hideAd)
        updateAdBox()
        if (had && uiShown) renderButtons()
        // 先让广告动作完成（可能跳转、换集或弹出撤销），再判断是否仍在卡顿。
        if (had && linePrompt.stalled) ui.post {
            if (adText == null && linePrompt.stalled && player?.playbackState == Player.STATE_BUFFERING) offerFaster()
        }
    }

    private fun updateAdBox() {
        val text = adText
        adBox.text = text ?: ""
        adBox.visibility = if (text != null && !uiShown && sheet == Sheet.NONE) View.VISIBLE else View.GONE
    }

    // ---------------- 播完 ----------------

    /** 一集播完：有下一集就倒数 5 秒自动播（可以按 OK 立即播、按 ← 取消）；关了自动播放就等按 OK。 */
    private fun finishEpisode() {
        saveProgress()
        val next = step(+1)
        if (next !in routes[route].episodes.indices) { showCenter("全部播完了，按返回键退出", spin = false); showUi(Spot.BUTTONS, "play"); return }
        if (!Prefs.autoNext(this)) { showAdBox("这一集播完了 · 按 OK 播放下一集", 0, null) { switchEpisode(next) }; return }
        countdown = 5
        tickCountdown(next)
    }

    private fun tickCountdown(next: Int) {
        if (countdown <= 0) { hideAdBox(); switchEpisode(next, auto = true); return }
        countdownNext = next
        showAdBox("$countdown 秒后播放下一集 · 按 OK 立即播放 · 按 ← 取消", 0, null) { cancelCountdown(); switchEpisode(next) }
        countdown--
        ui.postDelayed(countdownRunnable, 1000)
    }

    private fun cancelCountdown() {
        if (countdown > 0 || countdownNext >= 0) hideAdBox()
        countdown = 0
        countdownNext = -1
        ui.removeCallbacks(countdownRunnable)
    }

    override fun onResume() {
        super.onResume()
        adSkipOn = Prefs.adSkip(this)
        // 补全豆瓣资料：稳定播放 1 分钟以后才做，缓冲、出错时停
        com.moovie.tv.data.Collector.setInPlayer(true, player?.playbackState == Player.STATE_READY)
    }

    override fun onPause() {
        com.moovie.tv.data.Collector.setInPlayer(false)
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        saveProgress()
        recordLine(force = true)
        cancelProbe()
        player?.playWhenReady = false
    }

    override fun onDestroy() {
        com.moovie.tv.data.Sync.endPlayback(playbackSession)
        playbackSession = null
        stopStartup()
        prefetcher?.disable()
        ui.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }
}
