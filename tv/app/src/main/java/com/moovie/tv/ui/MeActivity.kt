package com.moovie.tv.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.BuildConfig
import com.moovie.tv.R
import com.moovie.tv.data.Account
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.launch

/** 我的：账号、播放源、版本，连通性自检和退出登录。 */
class MeActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_me)
        findViewById<TextView>(R.id.name).text = Account.userName.ifEmpty { "已登录" }
        val sources = Account.sources
        findViewById<TextView>(R.id.sources).text = if (sources.isEmpty()) "还没有播放源：在手机网页的「设置 → 播放源」添加订阅后，退出并重新扫码"
        else "播放源 ${sources.size} 个：" + sources.take(8).joinToString("、") { it.name } + if (sources.size > 8) " 等" else ""
        findViewById<TextView>(R.id.about).text =
            "站点 ${BuildConfig.SITE_URL.removePrefix("https://")} · 版本 ${BuildConfig.VERSION_NAME}\n" +
                "播放源在手机上加密后交给这台电视，影牛服务器看不到订阅地址。要更新播放源，在手机上改好后退出并重新扫码。"
        findViewById<View>(R.id.btnCheck).setOnClickListener { startActivity(Intent(this, CheckActivity::class.java)) }
        findViewById<View>(R.id.btnLogout).setOnClickListener {
            lifecycleScope.launch {
                TvApi.logout()
                Account.clear(this@MeActivity)
                startActivity(Intent(this@MeActivity, PairActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
            }
        }
        findViewById<View>(R.id.btnCheck).requestFocus()
    }
}
