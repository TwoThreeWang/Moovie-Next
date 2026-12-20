package com.moovie.tv

import android.app.Application
import android.os.Looper
import android.text.TextUtils
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.moovie.tv.data.Account
import com.moovie.tv.ui.DiscoverActivity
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23], application = Application::class, qualifiers = "land-television")
class DiscoverListsTest : NetworkFixture() {
    private val app get() = RuntimeEnvironment.getApplication()

    @After fun logout() = Account.clear(app)

    @Test fun longTitlesStayWithinGridAndNextPageIsReachable() {
        Account.save(app, "discover-lists-test", "test", "")
        val offset = AtomicInteger(-1)
        installClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = if (request.url.encodedPath == "/api/tv/library") {
                val start = request.url.queryParameter("offset")!!.toInt()
                offset.set(start)
                val lists = JSONArray()
                for (i in start until (if (start == 0) 12 else start + 1)) {
                    lists.put(JSONObject().put("slug", "list-$i").put("title", "片单 $i " + "超长片单标题".repeat(15)))
                }
                JSONObject().put("lists", lists).put("more", start == 0).toString()
            } else """{"items":[],"more":false,"genres":[],"periods":[],"countries":[]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build())
        val controller = Robolectric.buildActivity(DiscoverActivity::class.java).setup()
        try {
            val activity = controller.get()
            val container = activity.findViewById<LinearLayout>(R.id.sheetChips)
            activity.findViewById<View>(R.id.btnLists).performClick()
            until { offset.get() == 0 && container.childCount >= 7 }
            val row = container.getChildAt(0) as LinearLayout
            row.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.AT_MOST))
            val first = row.getChildAt(0) as TextView
            val second = row.getChildAt(1) as TextView
            assertTrue(first.measuredWidth > 0 && second.measuredWidth > 0)
            assertTrue(first.measuredWidth + second.measuredWidth <= 800)
            assertEquals(TextUtils.TruncateAt.END, first.ellipsize)
            assertEquals(TextUtils.TruncateAt.END, second.ellipsize)
            val nextRow = container.getChildAt(container.childCount - 1) as LinearLayout
            assertEquals("下一页", (nextRow.getChildAt(0) as TextView).text.toString())
            nextRow.getChildAt(0).performClick()
            until {
                offset.get() == 12 && activity.findViewById<TextView>(R.id.sheetTitle).text.toString().contains("第 2 页")
            }
            assertTrue((container.getChildAt(0) as LinearLayout).getChildAt(0).isFocusable)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun until(predicate: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        repeat(300) {
            main.idleFor(20, TimeUnit.MILLISECONDS)
            if (predicate()) return
            Thread.sleep(10)
        }
        fail("等待发现页片单加载超时")
    }
}
