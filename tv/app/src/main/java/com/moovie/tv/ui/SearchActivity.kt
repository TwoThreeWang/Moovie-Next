package com.moovie.tv.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import com.moovie.tv.R
import com.moovie.tv.net.NetError
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 搜索：在影牛的作品库里按片名、原名、别名找（/api/tv/search），选中后进详情再去资源站找片源。
 * 输入用系统输入法（盒子上一般有拼音输入法，也能用遥控器语音）；停止输入半秒后自动搜。
 */
class SearchActivity : BaseActivity() {
    private lateinit var query: EditText
    private lateinit var status: TextView
    private lateinit var tip: TextView
    private lateinit var grid: PosterGrid
    private var job: Job? = null
    private var last = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_grid)
        findViewById<TextView>(R.id.title).text = "搜索"
        findViewById<View>(R.id.sub).visibility = View.GONE
        query = findViewById(R.id.query)
        status = findViewById(R.id.status)
        tip = findViewById(R.id.tip)
        query.visibility = View.VISIBLE
        status.text = "按 OK 打开输入法，输入片名；按 ↓ 到结果"
        grid = PosterGrid(findViewById<VerticalGridView>(R.id.grid), { card, _ -> tip.text = cardLine(card) }) { card ->
            startActivity(MediaActivity.intent(this, card.id))
        }
        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { search(s?.toString().orEmpty(), 500) }
        })
        query.setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                search(query.text.toString(), 0)
                if (grid.itemCount > 0) findViewById<View>(R.id.grid).requestFocus()
                true
            } else false
        }
        query.requestFocus()
    }

    private fun search(text: String, wait: Long) {
        val q = text.trim()
        if (q == last) return
        job?.cancel()
        job = lifecycleScope.launch {
            delay(wait)
            last = q
            if (q.isEmpty()) { grid.items = emptyList(); status.text = "按 OK 打开输入法，输入片名；按 ↓ 到结果"; return@launch }
            status.text = "正在搜「$q」…"
            try {
                val items = TvApi.search(q)
                grid.items = items
                status.text = if (items.isEmpty()) "没找到「$q」，换个写法试试（原名、别名也能搜）" else "「$q」找到 ${items.size} 部，按 ↓ 选择"
            } catch (e: SignedOutException) {
                signedOut()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                last = ""
                status.text = "搜索失败：${NetError.describe(e).text}"
            }
        }
    }
}
