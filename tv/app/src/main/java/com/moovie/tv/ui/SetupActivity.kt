package com.moovie.tv.ui

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import com.moovie.tv.R
import com.moovie.tv.data.Config

/** 还没推配置文件时的引导页：告诉测试的人用 adb 把 p0.json 推到哪里。 */
class SetupActivity : BaseActivity() {
    companion object {
        const val EXTRA_PROBLEM = "problem"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        findViewById<TextView>(R.id.problem).text = intent.getStringExtra(EXTRA_PROBLEM) ?: ""
        val path = Config.file(this)?.absolutePath ?: "/sdcard/Android/data/$packageName/files/${Config.FILE_NAME}"
        findViewById<TextView>(R.id.how).text =
            "播放源由测试的人自己提供，不打进安装包。在电脑上运行仓库里的 tv/p0/push-config.sh，" +
                "或者手动把配置推到盒子上：\n\nadb push p0.json $path\n\n推完以后按「重新读取」。"
        findViewById<TextView>(R.id.btnReload).setOnClickListener {
            val problem = Config.load(this)
            if (problem == null) {
                startActivity(Intent(this, HomeActivity::class.java))
                finish()
            } else {
                findViewById<TextView>(R.id.problem).text = problem
            }
        }
        findViewById<TextView>(R.id.btnCheck).setOnClickListener { startActivity(Intent(this, CheckActivity::class.java)) }
        findViewById<TextView>(R.id.btnReload).requestFocus()
    }
}
