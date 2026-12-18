package com.moovie.tv

import android.app.Application
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.leanback.widget.VerticalGridView
import com.moovie.tv.data.Account
import com.moovie.tv.data.Config
import com.moovie.tv.ui.SearchActivity
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

/** 固定延迟下比较按下搜索到适配器收到首条数据的时长，不含 GPU 绘制时间。 */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [23], application = Application::class, qualifiers = "land-television")
class SearchLatencyTest : NetworkFixture() {
    @Test fun firstResult() {
        val app = RuntimeEnvironment.getApplication()
        Account.save(app, "benchmark", "test", """{"sources":[
            {"key":"a","api":"https://first.invalid/api"},{"key":"b","api":"https://last.invalid/api"}]}""")
        Config.load(app)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val body = when (url.host) {
                "first.invalid" -> {
                    Thread.sleep(60)
                    """{"list":[{"vod_id":"s","vod_name":"测试片","type_name":"电影","vod_play_url":"https://media.invalid/1.mp4"}]}"""
                }
                "last.invalid" -> { Thread.sleep(450); """{"list":[]}""" }
                else -> {
                    val fast = url.queryParameter("fast") == "1"
                    Thread.sleep(if (fast) 40 else 340)
                    """{"items":[],"fast":$fast}"""
                }
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        installClient(client)
        val controller = Robolectric.buildActivity(SearchActivity::class.java).create()
        val activity = controller.get()
        val query = activity.findViewById<EditText>(R.id.query)
        val grid = activity.findViewById<VerticalGridView>(R.id.grid).adapter!!
        val main = shadowOf(Looper.getMainLooper())
        val samples = mutableListOf<Long>()
        repeat(6) { n ->
            query.setText("测试片$n")
            val start = System.nanoTime()
            query.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            while ((System.nanoTime() - start) < 5_000_000_000L) {
                main.idleFor(2, TimeUnit.MILLISECONDS)
                val elapsed = (System.nanoTime() - start) / 1_000_000
                // 两版均等本轮网络请求结束，再换下一个词。旧版等待时会保留上一轮内容。
                val status = activity.findViewById<android.widget.TextView>(R.id.status).text
                if (grid.itemCount > 0 && status.contains("测试片$n") && status.contains("按 ↓")) {
                    if (n > 0) samples += elapsed
                    break
                }
                Thread.sleep(2)
            }
            Thread.sleep(500)
            main.idle()
        }
        assertTrue(samples.size == 5)
        println("search_adapter_ms=$samples median=${samples.sorted()[2]}")
        controller.destroy()
    }
}
