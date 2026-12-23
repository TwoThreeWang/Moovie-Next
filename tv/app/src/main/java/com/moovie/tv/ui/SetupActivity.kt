package com.moovie.tv.ui

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.BuildConfig
import com.moovie.tv.R
import kotlinx.coroutines.launch
import com.moovie.tv.data.Account
import com.moovie.tv.data.Config

/** 账号未配置播放源或开发版未推 p0.json 时的引导页。 */
class SetupActivity : BaseActivity() {
    companion object {
        const val EXTRA_PROBLEM = "problem"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        findViewById<TextView>(R.id.problem).text = intent.getStringExtra(EXTRA_PROBLEM) ?: ""
        val reload = findViewById<TextView>(R.id.btnReload)
        if (BuildConfig.DEV_TOOLS) {
            val path = Config.file(this)?.absolutePath ?: "/sdcard/Android/data/$packageName/files/${Config.FILE_NAME}"
            findViewById<TextView>(R.id.how).text =
                "播放源由测试的人自己提供，不打进安装包。在电脑上运行仓库里的 tv/p0/push-config.sh，" +
                    "或者手动把配置推到盒子上：\n\nadb push p0.json $path\n\n推完以后按「重新读取」。"
            reload.setOnClickListener {
                val problem = Config.load(this)
                if (problem == null) {
                    startActivity(Intent(this, HomeActivity::class.java))
                    finish()
                } else {
                    findViewById<TextView>(R.id.problem).text = problem
                }
            }
        } else {
            reload.visibility = android.view.View.GONE
            findViewById<TextView>(R.id.how).text = "请先在手机浏览器打开影牛，到「设置 → 播放源」添加订阅，再回到电视登录。"
        }
        findViewById<TextView>(R.id.btnCheck).setOnClickListener { startActivity(Intent(this, CheckActivity::class.java)) }
        // 扫码登录（正式用法）。登录着但账号里没有播放源时，先退出再扫，手机那边加好订阅后重新同步过来
        findViewById<TextView>(R.id.btnPair).apply {
            text = if (Account.signedIn) "退出并重新扫码" else "扫码登录"
            setOnClickListener {
                lifecycleScope.launch {
                    if (Account.signedIn) com.moovie.tv.net.TvApi.logout() // 服务器上的凭证也删掉
                    Account.clear(this@SetupActivity)
                    startActivity(Intent(this@SetupActivity, PairActivity::class.java))
                    finish()
                }
            }
        }
        if (Account.signedIn) {
            reload.visibility = android.view.View.VISIBLE
            reload.text = "立即同步"
            reload.setOnClickListener {
                reload.isEnabled = false
                val status = findViewById<TextView>(R.id.problem)
                status.text = "正在同步账号播放源…"
                lifecycleScope.launch {
                    try {
                        Account.refreshSubscription(this@SetupActivity, force = true)
                        val problem = Config.load(this@SetupActivity)
                        if (problem == null) {
                            startActivity(Intent(this@SetupActivity, HomeActivity::class.java))
                            finish()
                        } else status.text = problem
                    } finally { reload.isEnabled = true }
                }
            }
            findViewById<TextView>(R.id.title).text = "同步账号播放源"
            findViewById<TextView>(R.id.how).text = "请在网页「设置 → 播放源」确认订阅已保存。如果网页可以播放但电视没有播放源，请选择「修复播放源同步」，然后在电视上点击「立即同步」。"
            reload.requestFocus()
            return
        }
        if (BuildConfig.DEV_TOOLS) reload.requestFocus() else findViewById<TextView>(R.id.btnPair).requestFocus()
    }
}
