package com.moovie.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.moovie.tv.R
import com.moovie.tv.data.Config
import com.moovie.tv.data.Progress
import com.moovie.tv.data.Repo
import com.moovie.tv.data.Resume
import com.moovie.tv.data.Vod
import com.moovie.tv.metrics.Metrics
import com.moovie.tv.net.Net
import com.moovie.tv.net.NetError
import kotlinx.coroutines.launch

/**
 * P0 播放器：验证 H.264/AAC 的 HLS 和 MP4 能不能在老盒子上稳定播放。
 * 记录：首帧时间、解码器（硬解还是软解）、分辨率、丢帧、缓冲、内存。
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
        private const val STARTUP_TIMEOUT_MS = 8_000L

        fun intent(context: Context, source: String, vod: String, line: Int, episode: Int, resume: Boolean): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_SOURCE, source).putExtra(EXTRA_VOD, vod)
                .putExtra(EXTRA_LINE, line).putExtra(EXTRA_EPISODE, episode)
                .putExtra(EXTRA_RESUME, resume)
                .putExtra(EXTRA_T0, SystemClock.uptimeMillis()) // 从按下 OK 开始计首帧时间

        /** 登录后的播放：带上影牛作品编号，进度同步到账号。episode 是线路里的序号，startMs 小于 0 表示从头。 */
        fun forMedia(context: Context, source: String, vod: String, line: Int, episode: Int, mediaId: Long, season: Int, type: String, startMs: Long): Intent =
            intent(context, source, vod, line, episode, false)
                .putExtra(EXTRA_MEDIA, mediaId).putExtra(EXTRA_SEASON, season).putExtra(EXTRA_TYPE, type).putExtra(EXTRA_START_MS, startMs)
    }

    // 登录后的播放：影牛作品编号、季、类型（没有时为 0 / 空，只记在本机）
    private var mediaId = 0L
    private var season = 1
    private var mediaType = ""
    private var numbers: List<Int> = emptyList()

    private var player: ExoPlayer? = null
    private lateinit var vod: Vod
    private var line = 0
    private var episode = 0
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var top: View
    private lateinit var bottom: View
    private lateinit var center: TextView
    private lateinit var stats: TextView
    private lateinit var seek: ProgressBar
    private lateinit var positionText: TextView
    private lateinit var durationText: TextView

    // 指标
    private var startedAt = 0L
    private var firstFrameMs = -1L
    private var dropped = 0
    private var decoder = ""
    private val triedLines = HashSet<Int>()
    private var backPressedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        top = findViewById(R.id.top)
        bottom = findViewById(R.id.bottom)
        center = findViewById(R.id.center)
        stats = findViewById(R.id.stats)
        seek = findViewById(R.id.seek)
        positionText = findViewById(R.id.position)
        durationText = findViewById(R.id.duration)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val now = SystemClock.uptimeMillis()
                if (now - backPressedAt < 2000) { saveProgress(); finish() } else { backPressedAt = now; toast("再按一次返回退出播放"); showBars() }
            }
        })

        if (Config.current == null) Config.load(this)
        val source = Config.source(intent.getStringExtra(EXTRA_SOURCE) ?: "")
        if (source == null) { finish(); return }
        startedAt = intent.getLongExtra(EXTRA_T0, SystemClock.uptimeMillis())
        mediaId = intent.getLongExtra(EXTRA_MEDIA, 0L)
        season = intent.getIntExtra(EXTRA_SEASON, 1).coerceAtLeast(1)
        mediaType = intent.getStringExtra(EXTRA_TYPE) ?: ""
        lifecycleScope.launch {
            val v = runCatching { Repo.detail(source, intent.getStringExtra(EXTRA_VOD) ?: "") }.getOrNull()
            if (v == null) { toast("读不到这部片的播放地址"); finish(); return@launch }
            vod = v
            line = intent.getIntExtra(EXTRA_LINE, 0).coerceIn(0, v.lines.size - 1)
            episode = intent.getIntExtra(EXTRA_EPISODE, 0).coerceIn(0, v.lines[line].episodes.size - 1)
            createPlayer()
            val start = intent.getLongExtra(EXTRA_START_MS, -1L)
            val saved = if (intent.getBooleanExtra(EXTRA_RESUME, false)) Progress.get(this@PlayerActivity, v.key) else null
            play(when {
                start >= 0 -> start
                saved != null && saved.line == line && saved.episode == episode -> saved.positionMs
                else -> 0L
            })
        }
        ui.post(tick)
    }

    private fun createPlayer() {
        // 视频分片也走同一个 OkHttp：Android 6 上和图片、接口一样用内置根证书
        val http = OkHttpDataSource.Factory(Net.client)
        val data = DefaultDataSource.Factory(this, http)
        // 老盒子内存小：缓冲最多 30 秒、32 MB
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 1_500, 3_000)
            .setTargetBufferBytes(32 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true) // 硬解初始化失败时退到软解
        val p = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(data))
            .setLoadControl(load)
            .build()
        findViewById<PlayerView>(R.id.video).player = p
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (firstFrameMs < 0) {
                    firstFrameMs = SystemClock.uptimeMillis() - startedAt
                    Metrics.event("first_frame_ms", "$firstFrameMs ${vod.source.key} ${host()}")
                }
                ui.removeCallbacks(startupWatchdog)
                hideCenter()
            }

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> showCenter("缓冲中…")
                    Player.STATE_READY -> if (p.playWhenReady) hideCenter()
                    Player.STATE_ENDED -> { saveProgress(); nextEpisode(auto = true) }
                    else -> {}
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying && p.playbackState == Player.STATE_READY) { showCenter("已暂停"); showBars(keep = true) }
            }

            override fun onPlayerError(error: PlaybackException) {
                val info = NetError.describe(error.cause ?: error)
                Metrics.event("play_error", "${error.errorCodeName} ${info.kind} ${host()}")
                failover("播放出错（${info.text}）")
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
            }
        })
        player = p
    }

    private fun current() = vod.lines[line].episodes[episode]

    /** 当前线路每一集在账号里记作什么：剧集是集数；综艺是期号编码（Issue，-1 表示片段）。 */
    private fun lineNumbers(): List<Int> {
        if (numbers.size != vod.lines[line].episodes.size) {
            numbers = if (mediaType == "show") {
                // 同一个片源的各条线路一起对齐，只有日期的集名能借别的线路的期号
                com.moovie.tv.data.Issue.assign(vod.lines.map { l -> l.episodes.map { it.label } })[line].map { it ?: -1 }
            } else {
                com.moovie.tv.data.Match.numberEpisodes(vod.lines[line].episodes.map { it.label })
            }
        }
        return numbers
    }

    /** 这一集在账号里记成第几集：电影记 1；认不出来的综艺片段返回 0（不上报）。 */
    private fun episodeNumber(): Int {
        if (mediaType == "movie") return 1
        val n = lineNumbers().getOrElse(episode) { episode + 1 }
        return if (n < 0) 0 else n
    }
    private fun host() = runCatching { android.net.Uri.parse(current().url).host ?: "" }.getOrDefault("")

    private fun play(startMs: Long) {
        val p = player ?: return
        firstFrameMs = -1
        dropped = 0
        findViewById<TextView>(R.id.title).text = vod.name
        val shown = if (mediaType == "show" && mediaId > 0) lineNumbers().getOrNull(episode)?.takeIf { it >= 0 }?.let { com.moovie.tv.data.Issue.label(it) } else null
        findViewById<TextView>(R.id.episode).text = listOf(
            if (vod.isSeries) (shown ?: current().label) else null, vod.lines[line].name, "${vod.source.name}",
        ).filterNotNull().joinToString(" · ")
        p.setMediaItem(MediaItem.fromUri(current().url), startMs)
        p.prepare()
        p.playWhenReady = true
        showCenter("正在连接 ${host()}…")
        showBars()
        ui.removeCallbacks(startupWatchdog)
        ui.postDelayed(startupWatchdog, STARTUP_TIMEOUT_MS)
    }

    /** 起播 8 秒还没出画面：换下一条有这一集的线路。 */
    private val startupWatchdog = Runnable {
        Metrics.event("startup_timeout", host())
        failover("8 秒没出画面")
    }

    private fun failover(reason: String) {
        triedLines += line
        val next = vod.lines.indices.firstOrNull { it !in triedLines && episode < vod.lines[it].episodes.size }
        if (next == null) {
            showCenter("$reason，所有线路都试过了。\n按返回键退出，可以在首页打开「连通性自检」看是哪一步不通。")
            return
        }
        toast("$reason，换到「${vod.lines[next].name}」")
        val position = player?.currentPosition ?: 0L
        line = next
        numbers = emptyList() // 换了线路，集数按新线路的集名重新认
        startedAt = SystemClock.uptimeMillis()
        play(position)
    }

    private fun nextEpisode(auto: Boolean) = switchEpisode(step(+1), auto)

    /** 下一集 / 上一集在线路里的序号。综艺按期号顺序走，跳过纯享、彩蛋这些片段。 */
    private fun step(direction: Int): Int {
        if (mediaType != "show" || mediaId <= 0) return episode + direction
        val nums = lineNumbers()
        val order = nums.indices.filter { nums[it] >= 0 }.sortedBy { nums[it] }
        val at = order.indexOf(episode)
        return if (at < 0) episode + direction else order.getOrElse(at + direction) { -1 }.let { if (it < 0) (if (direction > 0) Int.MAX_VALUE else -1) else it }
    }

    private fun switchEpisode(target: Int, auto: Boolean = false) {
        val list = vod.lines[line].episodes
        if (target !in list.indices) { if (auto) { toast("已经是最后一集"); finish() } else toast(if (target < 0) "已经是第一集" else "已经是最后一集"); return }
        saveProgress()
        episode = target
        triedLines.clear()
        startedAt = SystemClock.uptimeMillis()
        Metrics.event("switch_episode", list[target].label)
        play(0L)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val p = player
        if (p == null || event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (event.repeatCount == 0) { p.playWhenReady = !p.playWhenReady; if (p.playWhenReady) { hideCenter(); showBars() } }
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> seekBy(if (event.repeatCount > 0) -30_000L else -10_000L)
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seekBy(if (event.repeatCount > 0) 30_000L else 10_000L)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> if (event.repeatCount == 0) nextEpisode(false)
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if (event.repeatCount == 0) switchEpisode(step(-1))
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> stats.visibility = if (stats.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    private fun seekBy(ms: Long) {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        p.seekTo((p.currentPosition + ms).coerceIn(0, dur))
        showBars()
    }

    // ---------------- 界面 ----------------
    private val hideBars = Runnable { if (player?.playWhenReady == true) { top.visibility = View.GONE; bottom.visibility = View.GONE } }

    private fun showBars(keep: Boolean = false) {
        top.visibility = View.VISIBLE
        bottom.visibility = View.VISIBLE
        ui.removeCallbacks(hideBars)
        if (!keep) ui.postDelayed(hideBars, 4000)
    }

    private fun showCenter(text: String) { center.text = text; center.visibility = View.VISIBLE }
    private fun hideCenter() { center.visibility = View.GONE }

    private var lastSave = 0L
    private val tick = object : Runnable {
        override fun run() {
            val p = player
            if (p != null) {
                val pos = p.currentPosition
                val dur = p.duration
                if (dur > 0) seek.progress = (pos * 1000 / dur).toInt()
                positionText.text = time(pos)
                durationText.text = if (dur > 0) "剩 ${time(dur - pos)} · 共 ${time(dur)}" else ""
                val f = p.videoFormat
                stats.text = listOf(
                    "首帧 " + if (firstFrameMs >= 0) "%.1f 秒".format(firstFrameMs / 1000f) else "…",
                    if (f != null) "${f.width}×${f.height} · ${f.sampleMimeType?.removePrefix("video/") ?: ""}" else "",
                    "解码器 ${decoder.ifEmpty { "…" }}",
                    "丢帧 $dropped · 缓冲 ${((p.bufferedPosition - pos) / 1000).coerceAtLeast(0)} 秒",
                    "内存 ${Metrics.lastPssMb} MB",
                ).filter { it.isNotEmpty() }.joinToString("\n")
                // 每 15 秒存一次进度
                if (SystemClock.uptimeMillis() - lastSave > 15_000 && p.isPlaying) saveProgress()
            }
            ui.postDelayed(this, 1000)
        }
    }

    private fun time(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private fun saveProgress() {
        val p = player ?: return
        if (!::vod.isInitialized || p.duration <= 0) return
        lastSave = SystemClock.uptimeMillis()
        if (mediaId > 0) {
            if (episodeNumber() == 0) return
            val position = p.currentPosition / 1000.0
            val duration = p.duration / 1000.0
            com.moovie.tv.data.Sync.report(com.moovie.tv.data.Sync.Item(
                mediaId, season, episodeNumber(), position, duration, position / duration > 0.93, System.currentTimeMillis(),
            ))
            return
        }
        Progress.save(this, Resume(
            vod.source.key, vod.id, vod.name, vod.pic, line, episode,
            if (vod.isSeries) current().label else "电影", p.currentPosition, p.duration, System.currentTimeMillis(),
        ))
    }

    override fun onStop() {
        super.onStop()
        saveProgress()
        player?.playWhenReady = false
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }
}
