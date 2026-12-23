package com.moovie.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.BuildConfig
import com.moovie.tv.R
import com.moovie.tv.data.Updater
import com.moovie.tv.net.NetError
import kotlinx.coroutines.launch

/**
 * 有新版本（设计稿 error.html?type=upgrade）：说明这一版改了什么，按 OK 下载安装。
 * 必须升级时（当前版本低于服务器要求的最低版本）没有「以后再说」，返回键直接退出 App。
 */
class UpdateActivity : BaseActivity() {
    companion object {
        private const val EXTRA = "release"

        fun intent(context: Context, r: Updater.Release): Intent = Intent(context, UpdateActivity::class.java).putExtra(EXTRA, arrayOf(
            r.versionCode.toString(), r.versionName, r.apkUrl, r.sha256, r.minVersionCode.toString(), r.notes,
        ))

        /** 到期才自动联网检查，有新版时显示更新页。 */
        suspend fun checkAndShow(context: Context): Boolean {
            Updater.check(automatic = true)
            val release = Updater.takeUpdatePrompt(allowOptional = context !is PlayerActivity) ?: return false
            if (!release.newer) return false
            context.startActivity(intent(context, release))
            return true
        }
    }

    private lateinit var release: Updater.Release
    private var downloading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_message)
        val a = intent.getStringArrayExtra(EXTRA) ?: run { finish(); return }
        release = Updater.Release(a[0].toInt(), a[1], a[2], a[3], a[4].toInt(), a[5])
        findViewById<TextView>(R.id.kicker).text = "当前版本 ${BuildConfig.VERSION_NAME}"
        findViewById<TextView>(R.id.title).text = if (release.required) "需要升级才能继续用" else "有新版本 ${release.versionName}"
        findViewById<TextView>(R.id.body).text = release.notes.ifEmpty { "修了一些问题，改进了体验。" }
        findViewById<TextView>(R.id.detail).text = if (release.required) "这个版本太旧了，服务器已经不再支持。升级只要一两分钟，账号和播放进度都会保留。" else "升级后账号和播放进度都会保留。"
        val primary = findViewById<TextView>(R.id.btnPrimary)
        val secondary = findViewById<TextView>(R.id.btnSecondary)
        primary.text = "立即升级"
        primary.setOnClickListener { start() }
        secondary.text = if (release.required) "退出" else "以后再说"
        secondary.setOnClickListener { if (release.required) finishAffinity() else finish() }
        primary.requestFocus()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (release.required) finishAffinity() else finish() }
        })
    }

    override fun onResume() {
        super.onResume()
        findViewById<View>(R.id.btnPrimary).isEnabled = true
    }

    private fun start() {
        if (downloading) return
        Updater.permissionIntent(this)?.let {
            toast("请允许「Moovie」安装应用，然后返回这里再按一次")
            runCatching { startActivity(it) }
            return
        }
        downloading = true
        val detail = findViewById<TextView>(R.id.detail)
        detail.text = "正在下载…"
        lifecycleScope.launch {
            try {
                val file = Updater.download(this@UpdateActivity, release) { pct -> detail.text = if (pct >= 0) "正在下载 $pct%" else "正在下载…" }
                detail.text = "下载好了，按提示安装"
                startActivity(Updater.installIntent(this@UpdateActivity, file))
            } catch (e: Exception) {
                detail.text = "下载失败：${NetError.describe(e).text}，按「立即升级」重试"
            } finally {
                downloading = false
            }
        }
    }
}
