package com.moovie.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.R
import com.moovie.tv.net.NetError
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.launch

/** 片单：标题、作者、介绍，下面是片子的海报网格；焦点停在哪部，下面显示片单作者写的推荐语。 */
class ListActivity : BaseActivity() {
    companion object {
        private const val EXTRA_SLUG = "slug"
        private const val EXTRA_TITLE = "title"

        fun intent(context: Context, slug: String, title: String): Intent =
            Intent(context, ListActivity::class.java).putExtra(EXTRA_SLUG, slug).putExtra(EXTRA_TITLE, title)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_grid)
        val title = findViewById<TextView>(R.id.title)
        val sub = findViewById<TextView>(R.id.sub)
        val status = findViewById<TextView>(R.id.status)
        val tip = findViewById<TextView>(R.id.tip)
        title.text = intent.getStringExtra(EXTRA_TITLE) ?: "片单"
        status.text = "正在读取…"
        lifecycleScope.launch {
            val detail = try {
                TvApi.list(intent.getStringExtra(EXTRA_SLUG) ?: "")
            } catch (e: SignedOutException) {
                signedOut(); return@launch
            } catch (e: Exception) {
                status.text = "读取失败：${NetError.describe(e).text}"
                return@launch
            }
            title.text = detail.list.title
            sub.text = listOf("${detail.list.author} · ${detail.items.size} 部", detail.description).filter { it.isNotBlank() }.joinToString("\n")
            status.visibility = View.GONE
            val notes = detail.items.map { it.note }
            val grid = PosterGrid(findViewById<VerticalGridView>(R.id.grid), { card, index ->
                tip.text = listOf(cardLine(card), notes.getOrElse(index) { "" }).filter { it.isNotBlank() }.joinToString("　")
            }) { card -> startActivity(MediaActivity.intent(this@ListActivity, card.id)) }
            grid.items = detail.items.map { it.card }
            findViewById<View>(R.id.grid).requestFocus()
        }
    }
}
