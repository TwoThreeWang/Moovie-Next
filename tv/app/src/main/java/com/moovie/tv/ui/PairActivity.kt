package com.moovie.tv.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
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
    private lateinit var scanned: TextView
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pair)
        code = findViewById(R.id.code)
        status = findViewById(R.id.status)
        qr = findViewById(R.id.qr)
        scanned = findViewById(R.id.scanned)
        findViewById<TextView>(R.id.manual).text =
            "扫不了码？在手机浏览器打开 ${BuildConfig.SITE_URL.removePrefix("https://")}/tv ，输入："
        findViewById<View>(R.id.btnRefresh).setOnClickListener { restart() }
        findViewById<View>(R.id.btnCheck).setOnClickListener { startActivity(Intent(this, CheckActivity::class.java)) }
        findViewById<View>(R.id.btnRefresh).requestFocus()
    }

    override fun onStart() {
        super.onStart()
        restart()
    }

    override fun onStop() {
        job?.cancel() // 不在前台就不轮询；回来时重新开一个会话
        super.onStop()
    }

    private fun restart() {
        job?.cancel()
        job = lifecycleScope.launch { run() }
    }

    private suspend fun run() {
        while (true) {
            scanned.visibility = View.GONE
            status.text = "正在生成二维码…"
            val keys: KeyPair
            val started: PairApi.Started
            try {
                keys = Seal.newKeyPair()
                started = PairApi.start(Seal.publicKey(keys), deviceName())
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                status.text = "连不上影牛：${NetError.describe(e).text}，5 秒后重试"
                delay(5000)
                continue
            }
            code.text = started.code.substring(0, 3) + " " + started.code.substring(3)
            qr.setImageBitmap(qrBitmap(started.url, 512))
            status.text = "等待手机扫码…"
            if (poll(started, keys)) return
        }
    }

    /** 轮询到配对成功返回 true；过期返回 false（外层重新开会话）。 */
    private suspend fun poll(started: PairApi.Started, keys: KeyPair): Boolean {
        val deadline = System.currentTimeMillis() + started.expiresIn * 1000L
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_MS)
            val result = try {
                PairApi.claim(started.poll)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                status.text = "网络不稳定：${NetError.describe(e).text}，正在重试"
                continue
            }
            when (result) {
                PairApi.Claim.Pending -> status.text = "等待手机扫码…"
                PairApi.Claim.Scanned -> { scanned.visibility = View.VISIBLE; status.text = "已扫码，请在手机上点「允许连接」" }
                PairApi.Claim.Expired -> return false
                is PairApi.Claim.Done -> { finishPairing(result, started.code, keys); return true }
            }
        }
        return false
    }

    private suspend fun finishPairing(done: PairApi.Claim.Done, pairCode: String, keys: KeyPair) {
        val payload = if (done.sealed.isEmpty()) "" else runCatching { Seal.open(keys.private, pairCode, done.sealed) }.getOrElse { "" }
        Account.save(this, done.token, done.userName, payload)
        val problem = Config.load(this)
        scanned.visibility = View.GONE
        findViewById<TextView>(R.id.title).text = "欢迎，${done.userName.ifEmpty { "你好" }}"
        status.text = problem ?: "播放源已经同步：${Account.sources.size} 个资源站"
        delay(if (problem == null) 1200 else 4000)
        startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    /** 给手机确认页显示的电视名称：系统设置里的设备名，没有就用型号。 */
    private fun deviceName(): String {
        val named = if (Build.VERSION.SDK_INT >= 25) Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) else null
        return (named?.takeIf { it.isNotBlank() } ?: "${Build.MANUFACTURER} ${Build.MODEL}").take(40)
    }

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val hints = mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.CHARACTER_SET to "UTF-8")
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val pixels = IntArray(size * size) { i -> if (matrix.get(i % size, i / size)) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.RGB_565)
    }
}
