package com.moovie.tv.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.R
import com.moovie.tv.net.ListSummary
import com.moovie.tv.net.NetError
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 片单广场：独立网格页，按遥控器焦点分页，进入详情后保留原卡片与滚动位置。 */
class CollectionsActivity : BaseActivity() {
    private lateinit var grid: VerticalGridView
    private lateinit var cards: CollectionGrid
    private lateinit var status: TextView
    private lateinit var retry: View
    private var sort = "new"
    private var offset = 0
    private var more = false
    private var loading = false
    private var retryNext = false
    private var pageJob: Job? = null
    private var generation = 0
    private var focusOnLoad = true
    private var savedSlug: String? = null
    private var savedPosition = 0
    private var returnSlug: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_collections)
        grid = findViewById(R.id.grid)
        status = findViewById(R.id.status)
        retry = findViewById(R.id.btnRetry)
        cards = CollectionGrid(grid, ::onCardFocused, ::open)
        sort = savedInstanceState?.getString("sort") ?: "new"
        savedSlug = savedInstanceState?.getString("focusSlug")
        savedPosition = savedInstanceState?.getInt("focusPosition", 0) ?: 0
        focusOnLoad = savedInstanceState == null || savedSlug != null

        findViewById<TextView>(R.id.clock).text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        findViewById<View>(R.id.sortNew).setOnClickListener { select("new") }
        findViewById<View>(R.id.sortHot).setOnClickListener { select("hot") }
        retry.setOnClickListener {
            selectedTab().requestFocus()
            focusOnLoad = true
            load(reset = true)
        }
        renderSort()
        selectedTab().requestFocus()
        load(reset = true)
    }

    private fun selectedTab(): View = findViewById(if (sort == "hot") R.id.sortHot else R.id.sortNew)

    private fun renderSort() {
        findViewById<View>(R.id.sortNew).isSelected = sort == "new"
        findViewById<View>(R.id.sortHot).isSelected = sort == "hot"
    }

    private fun select(order: String) {
        if (sort == order) return
        sort = order
        focusOnLoad = false
        savedSlug = null
        renderSort()
        load(reset = true)
    }

    private fun load(reset: Boolean) {
        if (!reset && (loading || !more)) return
        if (reset) {
            pageJob?.cancel()
            offset = 0
            more = false
            cards.clear()
            grid.selectedPosition = 0
            grid.isFocusable = false
            status.visibility = View.GONE
            retry.visibility = View.GONE
            showLoading(true)
        }
        val mine = ++generation
        loading = true
        retryNext = false
        pageJob = lifecycleScope.launch {
            val page = try {
                TvApi.library("lists", offset, PAGE_SIZE, sort)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignedOutException) {
                if (mine == generation) signedOut()
                return@launch
            } catch (e: Exception) {
                if (mine == generation) failed("读取失败：${NetError.describe(e).text}")
                return@launch
            }
            if (mine != generation) return@launch
            if (sort == "hot" && page.sort != "hot") {
                failed("当前服务端暂不支持热门片单")
                return@launch
            }

            loading = false
            showLoading(false)
            offset += page.lists.size
            more = page.more && page.lists.isNotEmpty()
            cards.append(page.lists)
            grid.isFocusable = cards.itemCount > 0
            if (cards.itemCount == 0) {
                status.text = "还没有公开片单"
                status.visibility = View.VISIBLE
                selectedTab().requestFocus()
                focusOnLoad = false
                return@launch
            }

            // 进程重建时恢复之前的片单。普通详情返回直接复用已加载的网格。
            val slug = savedSlug
            if (slug != null && focusOnLoad) {
                val found = cards.indexOf(slug)
                if (found < 0 && more && savedPosition >= cards.itemCount) {
                    load(reset = false)
                    return@launch
                }
                savedSlug = null
                focusOnLoad = false
                focusCard(if (found >= 0) found else savedPosition.coerceIn(0, cards.itemCount - 1))
            } else if (focusOnLoad) {
                focusOnLoad = false
                focusCard(0)
            }
        }
    }

    private fun failed(message: String) {
        loading = false
        showLoading(false)
        if (cards.itemCount == 0) {
            status.text = message
            status.visibility = View.VISIBLE
            retry.visibility = View.VISIBLE
            if (focusOnLoad || currentFocus == null) retry.requestFocus()
        } else {
            retryNext = true
            toast("$message，浏览到底后按 ↓ 重试")
        }
    }

    private fun onCardFocused(position: Int) {
        if (!loading && !retryNext && more && position >= cards.itemCount - cards.columns * 2) load(reset = false)
    }

    private fun isFocusedOnLastRow(): Boolean {
        val position = grid.selectedPosition
        // 末行可能没有填满，必须按实际行号判断，不能用总数减列数。
        return grid.hasFocus() && position in 0 until cards.itemCount && position / cards.columns == (cards.itemCount - 1) / cards.columns
    }

    private fun open(list: ListSummary) {
        returnSlug = list.slug
        startActivity(ListActivity.intent(this, list.slug, list.title))
    }

    private fun focusCard(position: Int) {
        if (position !in 0 until cards.itemCount) return
        // 已经附着的卡片可直接拿回焦点，避免返回时再次滚动。
        val child = grid.findViewHolderForAdapterPosition(position)?.itemView
        if (child != null && child.requestFocus()) return
        grid.selectedPosition = position
        grid.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        val slug = returnSlug ?: return
        returnSlug = null
        focusCard(cards.indexOf(slug))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("sort", sort)
        val position = grid.selectedPosition
        val slug = returnSlug ?: if (grid.hasFocus()) cards.slugAt(position) else savedSlug
        if (slug != null) {
            outState.putString("focusSlug", slug)
            outState.putInt("focusPosition", cards.indexOf(slug).takeIf { it >= 0 } ?: savedPosition)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && retryNext && isFocusedOnLastRow()) {
                load(reset = false)
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                // 读列表时用户已经主动选中其他控件，异步响应不得抢焦点。
                focusOnLoad = false
                savedSlug = null
            }
        }
        return super.dispatchKeyEvent(event)
    }

    companion object {
        private const val PAGE_SIZE = 24
    }
}
