package com.moovie.tv.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.BuildConfig
import com.moovie.tv.R
import com.moovie.tv.data.Account
import com.moovie.tv.data.Config
import com.moovie.tv.net.NetError
import com.moovie.tv.net.PairApi
import com.moovie.tv.pair.Seal
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.KeyPair

/**
 * 扫码登录：屏幕上显示二维码和 6 位码，轮询服务器等手机确认。
 * 每次开会话都新生成一对密钥，私钥只在内存里；手机用公钥加密的订阅配置在这里解开。
 */
class PairActivity : BaseActivity() {
    companion object {
        private const val POLL_MS = 2000L
    }

    private lateinit var code: TextView
    private lateinit var status: TextView
    private lateinit var qr: ImageView
    private lateinit var qrLoading: View
    private lateinit var qrSpinner: View
    private lateinit var qrLoadingText: TextView
    private lateinit var scanned: TextView
    private lateinit var title: TextView
    private lateinit var modeGroup: View
    private lateinit var btnWeb: TextView
    private lateinit var btnWechat: TextView
    private lateinit var btnRefresh: View
    private lateinit var btnCheck: View
    private var job: Job? = null
    private var wechat = false
    private var qrLoadToken = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pair)
        code = findViewById(R.id.code)
        status = findViewById(R.id.status)
        qr = findViewById(R.id.qr)
        qrLoading = findViewById(R.id.qrLoading)
        qrSpinner = findViewById(R.id.qrSpinner)
        qrLoadingText = findViewById(R.id.qrLoadingText)
        scanned = findViewById(R.id.scanned)
        title = findViewById(R.id.title)
        modeGroup = findViewById(R.id.modeGroup)
        btnWeb = findViewById(R.id.btnWeb)
        btnWechat = findViewById(R.id.btnWechat)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnCheck = findViewById(R.id.btnCheck)
        findViewById<TextView>(R.id.manual).text =
            "扫不了码？在手机浏览器打开 ${BuildConfig.SITE_URL.removePrefix("https://")}/tv ，输入："
        btnRefresh.setOnClickListener { restart() }
        btnCheck.setOnClickListener { startActivity(Intent(this, CheckActivity::class.java)) }
        btnWeb.isSelected = true
        btnWechat.isSelected = false
        btnRefresh.nextFocusLeftId = btnWeb.id
        btnWeb.setOnFocusChangeListener { _, hasFocus -> if (hasFocus && wechat) setMode(false) }
        btnWechat.setOnFocusChangeListener { _, hasFocus -> if (hasFocus && !wechat) setMode(true) }
        btnWeb.setOnClickListener { if (wechat) setMode(false) }
        btnWechat.setOnClickListener { if (!wechat) setMode(true) }
        lifecycleScope.launch {
            val available = PairApi.wechatAvailable()
            modeGroup.visibility = if (available) View.VISIBLE else View.GONE
            if (available && (currentFocus == null || currentFocus == btnRefresh)) {
                btnWeb.requestFocus()
            }
        }
        btnRefresh.requestFocus()
    }

    private fun setMode(useWechat: Boolean) {
        wechat = useWechat
        btnWeb.isSelected = !useWechat
        btnWechat.isSelected = useWechat
        btnRefresh.nextFocusLeftId = if (useWechat) btnWechat.id else btnWeb.id
        title.text = if (useWechat) "用微信扫码\n登录这台电视" else "用手机扫码\n登录这台电视"
        restart()
    }

    override fun onStart() {
        super.onStart()
        restart()
    }

    override fun onStop() {
        job?.cancel() // 不在前台就不轮询；回来时重新开一个会话
        super.onStop()
    }

    private fun showQrLoading(text: String, showSpinner: Boolean = true) {
        qrSpinner.visibility = if (showSpinner) View.VISIBLE else View.GONE
        qrLoadingText.text = text
        qrLoading.visibility = View.VISIBLE
    }

    private fun restart() {
        job?.cancel()
        job = lifecycleScope.launch { run() }
    }

    private suspend fun run() {
        while (true) {
            val usingWechat = wechat
            val loadToken = ++qrLoadToken
            findViewById<TextView>(R.id.steps).text = if (usingWechat) "使用微信扫一扫，关注公众号后发送下方登录码。请使用已经绑定账号的微信。" else "用手机扫码，登录网页账号后允许连接电视。"
            findViewById<TextView>(R.id.manual).text = if (usingWechat) "微信登录码：" else "扫不了码？在手机浏览器打开 ${BuildConfig.SITE_URL.removePrefix("https://")}/tv ，输入："
            scanned.visibility = View.GONE
            com.bumptech.glide.Glide.with(qr).clear(qr)
            qr.setImageDrawable(null)
            showQrLoading("正在加载二维码…", true)
            status.text = "正在生成二维码…"
            var keys: KeyPair? = null
            val started: PairApi.Started
            try {
                started = if (usingWechat) PairApi.startWechat(deviceName()) else try {
                    PairApi.start("", deviceName())
                } catch (e: com.moovie.tv.net.HttpStatusException) {
                    if (e.code != 400) throw e
                    val legacyKeys = Seal.newKeyPair()
                    keys = legacyKeys
                    PairApi.start(Seal.publicKey(legacyKeys), deviceName())
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                showQrLoading("暂时无法获取二维码", false)
                status.text = "连不上影牛：${NetError.describe(e).text}，5 秒后重试"
                delay(5000)
                continue
            }
            code.text = started.code.substring(0, 3) + " " + started.code.substring(3)
            if (usingWechat) {
                status.text = "正在加载微信二维码…"
                showQrLoading("正在加载微信二维码…", true)
                com.bumptech.glide.Glide.with(qr)
                    .load(started.url)
                    .listener(object : com.bumptech.glide.request.RequestListener<android.graphics.drawable.Drawable> {
                        override fun onLoadFailed(
                            e: com.bumptech.glide.load.engine.GlideException?,
                            model: Any?,
                            target: com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable>,
                            isFirstResource: Boolean
                        ): Boolean {
                            if (loadToken == qrLoadToken) {
                                showQrLoading("二维码加载失败\n可按「换一个二维码」重试", false)
                                status.text = "二维码加载失败，可重试"
                            }
                            return false
                        }

                        override fun onResourceReady(
                            resource: android.graphics.drawable.Drawable,
                            model: Any,
                            target: com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable>?,
                            dataSource: com.bumptech.glide.load.DataSource,
                            isFirstResource: Boolean
                        ): Boolean {
                            if (loadToken == qrLoadToken) {
                                qrLoading.visibility = View.GONE
                                status.text = "等待微信扫码…"
                            }
                            return false
                        }
                    })
                    .into(qr)
            } else {
                com.bumptech.glide.Glide.with(qr).clear(qr)
                qr.setImageBitmap(Qr.bitmap(started.url, 512))
                qrLoading.visibility = View.GONE
                status.text = "等待手机扫码…"
            }
            if (poll(started, keys)) return
        }
    }

    /** 轮询到配对成功返回 true；过期返回 false（外层重新开会话）。 */
    private suspend fun poll(started: PairApi.Started, keys: KeyPair?): Boolean {
        val deadline = System.currentTimeMillis() + started.expiresIn * 1000L
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_MS)
            val result = try {
                PairApi.claim(started.poll, started.wechat)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                status.text = "网络不稳定：${NetError.describe(e).text}，正在重试"
                continue
            }
            when (result) {
                PairApi.Claim.Pending -> status.text = "等待手机扫码…"
                PairApi.Claim.Scanned -> { scanned.visibility = View.VISIBLE; status.text = "已扫码，请在手机上点「允许连接」" }
                PairApi.Claim.Expired -> return false
                is PairApi.Claim.Rejected -> { status.text = result.message; return true }
                is PairApi.Claim.Done -> { finishPairing(result, started.code, keys); return true }
            }
        }
        return false
    }

    /** 配对成功：先显示「正在同步」逐项打勾（设计稿 pair.html?step=syncing），再欢迎、进首页。 */
    private suspend fun finishPairing(done: PairApi.Claim.Done, pairCode: String, keys: KeyPair?) {
        scanned.visibility = View.GONE
        modeGroup.visibility = View.GONE
        for (v in listOf(btnRefresh, btnWeb, btnWechat, btnCheck)) v.isEnabled = false
        btnCheck.visibility = View.GONE
        findViewById<View>(R.id.qrPanel).visibility = View.GONE
        val steps = findViewById<TextView>(R.id.steps)
        title.text = "正在同步"
        code.text = ""
        findViewById<TextView>(R.id.manual).text = ""
        val lines = mutableListOf("✓  账号　${done.userName}")
        steps.text = lines.joinToString("\n")
        delay(350)
        val payload = if (done.sealed.isEmpty() || keys == null) "" else runCatching { Seal.open(keys.private, pairCode, done.sealed) }.getOrElse { "" }
        Account.save(this, done.token, done.userName, payload)
        Account.refreshSubscription(this, force = true)
        val problem = Config.load(this)
        lines += if (Account.sources.isNotEmpty()) "✓  播放源　${Account.sources.size} 个资源站" else "–  播放源　暂未同步"
        steps.text = lines.joinToString("\n")
        delay(350)
        // 第一次登录：自动跳广告跟着账号在网页上的设置走
        runCatching { com.moovie.tv.data.Prefs.setAdSkip(this, com.moovie.tv.net.TvApi.me().optBoolean("ad_skip", true)) }
        lines += "✓  播放设置"
        steps.text = lines.joinToString("\n")
        status.text = "播放源从账号同步，视频由电视直接加载。"
        delay(600)
        title.text = "欢迎，${done.userName.ifEmpty { "你好" }}"
        status.text = problem ?: "都同步好了，马上进首页"
        delay(if (problem == null) 900 else 4000)
        startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    /** 给手机确认页显示的电视名称：系统设置里的设备名，没有就用型号。 */
    private fun deviceName(): String {
        val named = if (Build.VERSION.SDK_INT >= 25) Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) else null
        return (named?.takeIf { it.isNotBlank() } ?: "${Build.MANUFACTURER} ${Build.MODEL}").take(40)
    }

}
