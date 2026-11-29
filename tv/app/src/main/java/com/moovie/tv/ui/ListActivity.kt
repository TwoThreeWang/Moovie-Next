package com.moovie.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.R
import com.moovie.tv.net.Card
import com.moovie.tv.net.NetError
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 片单（设计稿 tv/design-demos/list.html）：上半屏是焦点那部片的舞台——剧照、第几部、资料，
 * 整理者给这部写了推荐语就显示推荐语，没写就显示简介；下半屏是 7 列海报墙。剧照等焦点停稳 300 毫秒再换。
 */
class ListActivity : BaseActivity() {
    companion object {
        private const val EXTRA_SLUG = "slug"
        private const val EXTRA_TITLE = "title"

        fun intent(context: Context, slug: String, title: String): Intent =
            Intent(context, ListActivity::class.java).putExtra(EXTRA_SLUG, slug).putExtra(EXTRA_TITLE, title)
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var backdrop: Backdrop
    private var pendingPic = ""
    private val swap = Runnable { backdrop.show(pendingPic) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_list)
        backdrop = Backdrop(findViewById(R.id.backA), findViewById(R.id.backB))
        val name = findViewById<TextView>(R.id.name)
        val sub = findViewById<TextView>(R.id.sub)
        val status = findViewById<TextView>(R.id.status)
        findViewById<TextView>(R.id.clock).text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        name.text = intent.getStringExtra(EXTRA_TITLE) ?: "片单"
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
            name.text = detail.list.title
            sub.text = listOf("${detail.items.size} 部", "${detail.list.author} 整理".takeIf { detail.list.author.isNotBlank() }, detail.description.ifBlank { null })
                .filterNotNull().joinToString(" · ")
            if (detail.items.isEmpty()) { status.text = "这个片单里还没有片子"; return@launch }
            status.visibility = View.GONE
            val total = detail.items.size
            val gridView = findViewById<VerticalGridView>(R.id.grid)
            // 焦点行停在海报墙顶部，上面的舞台不被挡住
            gridView.windowAlignment = BaseGridView.WINDOW_ALIGN_LOW_EDGE
            gridView.windowAlignmentOffsetPercent = 0f
            val grid = PosterGrid(gridView, { card, index -> show(card, index, total, detail.items[index].note) }) { card ->
                startActivity(MediaActivity.intent(this@ListActivity, card.id))
            }
            grid.items = detail.items.map { it.card }
            gridView.requestFocus()
            show(detail.items[0].card, 0, total, detail.items[0].note)
        }
    }

    private fun show(card: Card, index: Int, total: Int, note: String) {
        findViewById<TextView>(R.id.count).text = "${index + 1} / $total"
        findViewById<TextView>(R.id.kicker).text = "第 ${index + 1} 部"
        findViewById<TextView>(R.id.title).text = card.title
        findViewById<TextView>(R.id.meta).text = Stage.meta(listOfNotNull(
            card.year.takeIf { it > 0 }?.toString(), card.typeLabel.ifEmpty { null }, card.genres.take(2).joinToString(" / ").ifEmpty { null },
        ), Stage.rating(card.rating, "评分"))
        findViewById<TextView>(R.id.summary).text = if (note.isNotBlank()) "「${note.trim()}」" else card.summary
        val pic = card.backdrop.ifEmpty { card.poster }
        if (pic == pendingPic) return
        val first = pendingPic.isEmpty()
        pendingPic = pic
        ui.removeCallbacks(swap)
        backdrop.cancelPending()
        if (pic.isNotEmpty()) ui.postDelayed(swap, if (first) 0L else 300L)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
