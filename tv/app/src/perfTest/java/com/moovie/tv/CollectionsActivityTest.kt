package com.moovie.tv

import android.app.Application
import android.os.Looper
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.leanback.widget.VerticalGridView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.moovie.tv.data.Account
import com.moovie.tv.net.ListSummary
import com.moovie.tv.ui.CollectionGrid
import com.moovie.tv.ui.CollectionsActivity
import com.moovie.tv.ui.ListActivity
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23], application = Application::class, qualifiers = "land-television")
class CollectionsActivityTest : NetworkFixture() {
    private val app get() = RuntimeEnvironment.getApplication()

    @After fun logout() = Account.clear(app)

    @Test fun navigationMovesFromDiscoverToHomeBeforeMe() {
        val inflater = LayoutInflater.from(ContextThemeWrapper(app, R.style.Theme_Moovie))
        val home = inflater.inflate(R.layout.activity_home, null)
        val lists = home.findViewById<View>(R.id.btnLists)
        val nav = lists.parent as ViewGroup
        assertEquals(R.id.btnDiscover, nav.getChildAt(nav.indexOfChild(lists) - 1).id)
        assertEquals(R.id.btnMe, nav.getChildAt(nav.indexOfChild(lists) + 1).id)
        assertNull(inflater.inflate(R.layout.activity_discover, null).findViewById<View>(R.id.btnLists))
    }

    @Test fun longTitlesPaginateAndReturnToOriginalFocus() {
        Account.save(app, "collection-gallery-test", "test", "")
        val requests = CopyOnWriteArrayList<Pair<String, Int>>()
        installClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val sort = request.url.queryParameter("sort") ?: ""
            val start = request.url.queryParameter("offset")!!.toInt()
            requests += sort to start
            val lists = JSONArray()
            val count = if (sort == "hot") 3 else if (start == 0) 24 else 4
            for (i in start until start + count) {
                lists.put(JSONObject().put("slug", "$sort-$i").put("title", "片单 $i " + "超长片单标题".repeat(15))
                    .put("author", "Evan").put("count", 21).put("description", "很长的片单简介".repeat(20)))
            }
            val body = JSONObject().put("sort", sort).put("lists", lists).put("more", sort == "new" && start == 0).toString()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build())
        val controller = Robolectric.buildActivity(CollectionsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val grid = activity.findViewById<VerticalGridView>(R.id.grid)
            val adapter = grid.adapter as CollectionGrid
            until { adapter.itemCount == 24 && grid.childCount > 0 }
            assertTrue(adapter.columns in 3..4)
            val first = adapter.onCreateViewHolder(grid, 0)
            adapter.onBindViewHolder(first, 0)
            val view = first.itemView
            view.measure(View.MeasureSpec.makeMeasureSpec(view.layoutParams.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            assertTrue(first.title.measuredWidth > 0)
            assertEquals(2, first.title.maxLines)
            assertEquals(2, first.description.maxLines)
            assertEquals(TextUtils.TruncateAt.END, first.description.ellipsize)
            assertEquals("21 部 · Evan", first.meta.text.toString())
            adapter.onViewRecycled(first)

            grid.requestFocus()
            grid.selectedPosition = 20
            until { adapter.itemCount == 28 && grid.findViewHolderForAdapterPosition(20) != null }
            assertEquals(listOf("new" to 0, "new" to 24), requests.toList())
            val selected = grid.findViewHolderForAdapterPosition(20)!!.itemView
            selected.requestFocus()
            selected.performClick()
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(ListActivity::class.java.name, intent.component?.className)
            assertEquals("new-20", intent.getStringExtra("slug"))
            controller.pause().stop().restart().start().resume()
            until { grid.selectedPosition == 20 && grid.findViewHolderForAdapterPosition(20)?.itemView?.hasFocus() == true }
            assertEquals(2, requests.size)

            val hot = activity.findViewById<TextView>(R.id.sortHot)
            hot.requestFocus()
            hot.performClick()
            until { adapter.itemCount == 3 && requests.last() == ("hot" to 0) }
            assertTrue(hot.isSelected)
            assertTrue(hot.hasFocus())
            assertEquals("hot-0", adapter.slugAt(0))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun fallbackLoadsAtMostFourSmallImagesAndRecyclesHolder() {
        val context = ContextThemeWrapper(app, R.style.Theme_Moovie)
        val grid = VerticalGridView(context)
        val adapter = CollectionGrid(grid, {}) {}
        val holder = adapter.onCreateViewHolder(grid, 0)
        val sizes = ConcurrentHashMap<String, Pair<Int, Int>>()
        val covers = List(5) { "test-collection:tile-$it" }
        Glide.get(context).registry.prepend(String::class.java, InputStream::class.java,
            object : ModelLoaderFactory<String, InputStream> {
                override fun build(factory: MultiModelLoaderFactory) = object : ModelLoader<String, InputStream> {
                    override fun handles(model: String) = model.startsWith("test-collection:")
                    override fun buildLoadData(model: String, width: Int, height: Int, options: Options): ModelLoader.LoadData<InputStream>? {
                        sizes[model] = width to height
                        return null
                    }
                }
                override fun teardown() {}
            })
        try {
            adapter.append(listOf(ListSummary("tiles", "片单", "Evan", 20, covers)))
            adapter.onBindViewHolder(holder, 0)
            until { covers.take(4).all(sizes::containsKey) }
            assertEquals(covers.take(4).toSet(), sizes.keys)
            val coverWidth = holder.itemView.layoutParams.width - (8 * context.resources.displayMetrics.density).toInt()
            val decodeWidth = minOf(coverWidth, DeviceProfile.current.backdropWidth / 2)
            assertTrue(sizes.values.all { it == (decodeWidth / 4 to decodeWidth * 9 / 16) })
            adapter.onViewRecycled(holder)
            assertNull(holder.bound)
        } finally {
            Glide.tearDown()
        }
    }

    @Test fun failedPrefetchAllowsDownToReachLoadedLastRowAndRetriesOnlyThere() {
        Account.save(app, "collection-retry-test", "test", "")
        val requests = CopyOnWriteArrayList<Int>()
        installClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val start = request.url.queryParameter("offset")!!.toInt()
            requests += start
            val attempt = requests.count { it == 23 }
            val code = if (start != 23 || attempt > 2) 200 else if (attempt == 1) 503 else 502
            val lists = JSONArray()
            val count = if (start == 0) 23 else 4
            for (i in start until start + count) {
                lists.put(JSONObject().put("slug", "list-$i").put("title", "片单 $i"))
            }
            val body = JSONObject().put("sort", "new").put("lists", lists).put("more", start == 0).toString()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message(if (code == 200) "OK" else "Unavailable")
                .body(body.toResponseBody()).build()
        }.build())
        val controller = Robolectric.buildActivity(CollectionsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val grid = activity.findViewById<VerticalGridView>(R.id.grid)
            val adapter = grid.adapter as CollectionGrid
            until { adapter.itemCount == 23 && grid.childCount > 0 }
            val lastRowStart = (adapter.itemCount - 1) / adapter.columns * adapter.columns
            val previousRowStart = lastRowStart - adapter.columns
            grid.requestFocus()
            grid.selectedPosition = previousRowStart
            until { requests.count { it == 23 } == 1 && ShadowToast.getTextOfLatestToast()?.contains("读取失败") == true }
            assertEquals(previousRowStart, grid.selectedPosition)
            until { grid.findViewHolderForAdapterPosition(previousRowStart) != null }
            assertTrue(grid.findViewHolderForAdapterPosition(previousRowStart)!!.itemView.requestFocus())
            until { grid.findViewHolderForAdapterPosition(previousRowStart)?.itemView?.hasFocus() == true }

            fun down(): Boolean {
                val focus = grid.findViewHolderForAdapterPosition(grid.selectedPosition)?.itemView
                val handled = activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
                // ViewRootImpl 在 Activity 未消费方向键时继续做默认的焦点搜索。
                val target = if (!handled) focus?.focusSearch(View.FOCUS_DOWN) else null
                target?.requestFocus()
                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN))
                return handled
            }

            assertFalse(down())
            until { grid.selectedPosition == lastRowStart || requests.count { it == 23 } > 1 }
            assertEquals("失败的预取不可阻断已加载的最后一行", lastRowStart, grid.selectedPosition)
            assertEquals(listOf(0, 23), requests.toList())

            // 末行未填满时，倒数第二行的最后一列仍然不是重试入口。
            grid.selectedPosition = lastRowStart - 1
            until { grid.selectedPosition == lastRowStart - 1 && grid.findViewHolderForAdapterPosition(lastRowStart - 1)?.itemView?.hasFocus() == true }
            assertFalse(down())
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertEquals(listOf(0, 23), requests.toList())

            grid.selectedPosition = lastRowStart
            until { grid.findViewHolderForAdapterPosition(lastRowStart)?.itemView?.hasFocus() == true }
            assertTrue(down())
            until { requests.count { it == 23 } == 2 && ShadowToast.getTextOfLatestToast()?.contains("502") == true }
            assertEquals(lastRowStart, grid.selectedPosition)
            // 网络恢复以后，仅追加成功页，保持当前焦点。
            assertTrue(down())
            until { adapter.itemCount == 27 }
            assertEquals(listOf(0, 23, 23, 23), requests.toList())
            assertEquals(lastRowStart, grid.selectedPosition)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun until(predicate: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        repeat(500) {
            main.idleFor(20, TimeUnit.MILLISECONDS)
            if (predicate()) return
            Thread.sleep(10)
        }
        fail("等待片单广场加载超时")
    }
}
