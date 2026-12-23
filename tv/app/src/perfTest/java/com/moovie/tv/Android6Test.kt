package com.moovie.tv

import android.app.Application
import com.bumptech.glide.Glide
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import java.io.InputStream
import com.moovie.tv.data.Finder
import android.view.ContextThemeWrapper
import android.view.View
import androidx.leanback.widget.VerticalGridView
import com.moovie.tv.data.Account
import com.moovie.tv.data.Repo
import com.moovie.tv.data.Source
import com.moovie.tv.data.Vod
import com.moovie.tv.net.Card
import com.moovie.tv.net.PageCache
import com.moovie.tv.net.TvApi
import com.moovie.tv.ui.PosterGrid
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23], application = Application::class, qualifiers = "land-television")
class Android6Test : NetworkFixture() {
    private val app get() = RuntimeEnvironment.getApplication()
    @org.junit.Before fun resetAccount() = Account.clear(app)
    private fun login(owner: String) = Account.save(app, owner, "test", "")
    private fun client(handler: (okhttp3.Interceptor.Chain) -> String) {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(handler(chain).toResponseBody()).build()
        }.build()
        installClient(client)
    }

    @Test fun subscriptionAndSourceQueriesUseAuthenticatedRelay() = runBlocking {
        login("first")
        val subscription = "https://config.example/sub.json"
        val source = Source("one", "测试源", "https://source.example/api")
        val paths = mutableListOf<String>()
        client { chain ->
            val request = chain.request()
            assertEquals("Bearer first", request.header("Authorization"))
            paths.add(request.url.encodedPath)
            when (request.url.encodedPath) {
                "/api/tv/me" -> """{"subscription_migrated":true,"subscription":"$subscription"}"""
                "/api/tv/subscription/read" -> {
                    assertEquals(subscription, request.url.queryParameter("url"))
                    assertEquals("1", request.url.queryParameter("fresh"))
                    """{"sources":[{"key":"one","name":"测试源","api":"https://source.example/api"}],"errors":[]}"""
                }
                "/api/tv/relay" -> {
                    val target = request.url.queryParameter("url").orEmpty()
                    assertTrue(target.startsWith(source.api + "?ac=detail"))
                    """<rss><list><video><id>1</id><name>影片</name><dl><dd flag="主线"><![CDATA[正片${'$'}https://cdn.example/movie.m3u8]]></dd></dl></video></list></rss>"""
                }
                else -> error("unexpected ${request.url}")
            }
        }
        assertTrue(Account.refreshSubscription(app, force = true))
        assertEquals(listOf(source), Account.sources)
        val item = Repo.search(source, "影片", 10_000).single()
        assertEquals("https://cdn.example/movie.m3u8", item.lines.single().episodes.single().url)
        assertEquals(listOf("/api/tv/me", "/api/tv/subscription/read", "/api/tv/relay"), paths)
    }

    @Test fun subscriptionSyncDistinguishesMigrationMissingAndReadFailure() = runBlocking {
        login("older-wechat-account")
        var migrated = false
        var url = ""
        var readFails = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val code = if (request.url.encodedPath == "/api/tv/subscription/read" && readFails) 503 else 200
            val body = when (request.url.encodedPath) {
                "/api/tv/me" -> org.json.JSONObject().put("subscription_migrated", migrated)
                    .put("subscription", if (migrated) url else org.json.JSONObject.NULL).toString()
                "/api/tv/subscription/read" -> """{"sources":[{"key":"one","name":"源","api":"https://source.example/api"}]}"""
                else -> error("unexpected request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
                .body(body.toResponseBody()).build()
        }.build()
        installClient(client)
        assertFalse(Account.refreshSubscription(app, force = true))
        assertTrue(Account.subscriptionProblem.orEmpty().contains("尚未同步到服务器"))
        migrated = true
        assertFalse(Account.refreshSubscription(app, force = true))
        assertTrue(Account.subscriptionProblem.orEmpty().contains("尚未设置"))
        url = "https://config.example/sub.json"
        readFails = true
        assertFalse(Account.refreshSubscription(app, force = true))
        assertTrue(Account.subscriptionProblem.orEmpty().contains("账号已有订阅"))
        assertTrue(Account.subscriptionProblem.orEmpty().contains("503"))
        readFails = false
        assertTrue(Account.refreshSubscription(app, force = true))
        assertNull(Account.subscriptionProblem)
        assertEquals(1, Account.sources.size)
        assertEquals(url, Account.subscription)
    }

    @Test fun privateHistorySharesWebIdentityAndEpisodeNumbers() = runBlocking {
        login("private-history-owner")
        val source = Source("one", "源", "https://source.example/api")
        val vod = Vod(source, "123", "雾港", 2024, "电视剧", "", "", "", listOf(
            com.moovie.tv.data.Line("主线", listOf(com.moovie.tv.data.Episode("第2集", "https://cdn.example/2.m3u8"),
                com.moovie.tv.data.Episode("第3集", "https://cdn.example/3.m3u8")))
        ), kind = "series")
        val rid = "371147a60d1681f6c091ed0caea8dce542b11636a646cda80e9aed8fb84498c8"
        assertEquals(rid, com.moovie.tv.data.PrivateHistory.id(vod))
        client { chain ->
            assertEquals("Bearer private-history-owner", chain.request().header("Authorization"))
            if (chain.request().url.queryParameter("since") == "0") {
                """{"version":1,"items":[{"rid":"$rid","version":1,"data":{"title":"雾港","year":2024,"type":"series","source":"one","vodId":"123","line":"主线","ep":3,"pos":45,"dur":200,"at":12345}}]}"""
            } else """{"version":1,"items":[]}"""
        }
        com.moovie.tv.data.PrivateHistory.sync(app)
        val resume = requireNotNull(com.moovie.tv.data.PrivateHistory.get(app, vod))
        assertEquals(1, resume.episode)
        assertEquals(45_000L, resume.positionMs)
        login("different-owner")
        assertNull(com.moovie.tv.data.PrivateHistory.get(app, vod))
    }

    @Test fun privateHistoryFailuresDoNotBlockOtherRowsAndConflictsRetry() = runBlocking {
        val owner = "history-conflict-test"
        login(owner)
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(owner.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val prefs = app.getSharedPreferences("private_history_$hash", android.content.Context.MODE_PRIVATE)
        val failed = "11".repeat(32)
        val retry = "22".repeat(32)
        val remoteWins = "33".repeat(32)
        val normal = "44".repeat(32)
        fun data(at: Long) = org.json.JSONObject().put("title", "影片").put("at", at)
        prefs.edit().clear().apply()
        for (rid in listOf(failed, retry, remoteWins, normal)) {
            prefs.edit().putString(rid, org.json.JSONObject().put("data", data(200)).put("version", 1).put("dirty", true).toString()).apply()
        }
        val attempts = mutableMapOf<String, Int>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            var code = 200
            var body = """{"version":1,"items":[]}"""
            if (req.method == "PUT") {
                val rid = req.url.pathSegments.last()
                attempts[rid] = (attempts[rid] ?: 0) + 1
                val buffer = okio.Buffer()
                req.body!!.writeTo(buffer)
                val base = org.json.JSONObject(buffer.readUtf8()).getLong("base")
                when {
                    rid == failed -> { code = 503; body = "{}" }
                    (rid == retry || rid == remoteWins) && base == 1L -> {
                        code = 409
                        body = org.json.JSONObject().put("current", org.json.JSONObject().put("rid", rid).put("version", 2)
                            .put("data", data(if (rid == retry) 100 else 300))).toString()
                    }
                    else -> { if (rid == retry) assertEquals(2L, base); body = """{"version":3}""" }
                }
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("test")
                .body(body.toResponseBody()).build()
        }.build()
        installClient(client)
        com.moovie.tv.data.PrivateHistory.sync(app)
        assertEquals(1, attempts[failed])
        assertEquals(2, attempts[retry])
        assertEquals(1, attempts[remoteWins])
        assertEquals(1, attempts[normal])
        fun stored(rid: String) = org.json.JSONObject(prefs.getString(rid, ""))
        assertTrue(stored(failed).getBoolean("dirty"))
        assertFalse(stored(retry).getBoolean("dirty"))
        assertEquals(3L, stored(retry).getLong("version"))
        assertEquals(300L, stored(remoteWins).getJSONObject("data").getLong("at"))
        assertFalse(stored(normal).getBoolean("dirty"))
    }

    @Test fun fullPrivateHistoryPageProbesOnlyIfAnotherRowMayExist() = runBlocking {
        login("history-page-test")
        var calls = 0
        var hasRemote = false
        client { chain ->
            calls++
            assertEquals("history", chain.request().url.queryParameter("kind"))
            assertEquals("1", chain.request().url.queryParameter("limit"))
            assertEquals("0", chain.request().url.queryParameter("offset"))
            if (hasRemote) """{"continue":[{"id":1,"title":"影片","episode":1}],"more":false}"""
            else """{"continue":[],"more":false}"""
        }
        assertTrue(TvApi.hasMoreHistory(true, null))
        assertEquals(0, calls)
        assertFalse(TvApi.hasMoreHistory(false, null))
        hasRemote = true
        assertTrue(TvApi.hasMoreHistory(false, null))
        assertEquals(2, calls)
    }

    @Test fun oldServerAndAccountIsolation() = runBlocking {
        login("first")
        val calls = AtomicInteger()
        client {
            calls.incrementAndGet()
            when (it.request().url.encodedPath) {
                "/api/tv/home" -> """{"rows":[{"key":"movie","title":"热门电影","items":[{"id":1,"title":"影片"}]}]}"""
                "/api/tv/search" -> """{"items":[{"id":1,"title":"影片"}]}"""
                else -> """{"id":1,"positions":[{"episode":5}]}"""
            }
        }
        assertEquals("", TvApi.home("resume").part)
        assertFalse(TvApi.search("影片").fast)
        assertEquals(5, TvApi.positions(1).single().episode)
        repeat(1000) { assertEquals("影片", TvApi.cachedSearch("影片")!!.items.single().title) }
        assertEquals(3, calls.get())
        withTimeout(5000) {
            do {
                delay(20)
                PageCache.clearMemory()
            } while (TvApi.cachedHome("resume") == null)
        }
        assertEquals("movie", TvApi.cachedHome("resume")!!.rows.single().key)
        TvApi.search("影片")
        Account.clear(app)
        login("second")
        PageCache.save("first", "home-resume", "{}")
        assertNull(TvApi.cachedSearch("影片"))
        assertNull(TvApi.cachedHome("resume"))
        Account.clear(app)
    }

    @Test fun cancelAndLimitRequests() = runBlocking {
        login("test")
        val began = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        client {
            began.countDown()
            for (i in 1..500) {
                if (it.call().isCanceled()) { stopped.countDown(); break }
                Thread.sleep(5)
            }
            "{}"
        }
        val slow = launch(Dispatchers.IO) { TvApi.search("旧关键词") }
        assertTrue(began.await(5, TimeUnit.SECONDS))
        slow.cancelAndJoin()
        assertTrue(stopped.await(2, TimeUnit.SECONDS))
        assertNull(TvApi.cachedSearch("旧关键词"))
        val active = AtomicInteger()
        val peak = AtomicInteger()
        client {
            val current = active.incrementAndGet()
            synchronized(peak) { peak.set(maxOf(current, peak.get())) }
            Thread.sleep(12)
            active.decrementAndGet()
            """{"list":[]}"""
        }
        (1..80).map { n ->
            async { Repo.search(Source("$n", "源", "https://s$n.invalid/api"), "片名", 2000) }
        }.awaitAll()
        assertTrue(peak.get() in 2..DeviceProfile.current.parallel)
        Account.clear(app)
    }

    @Test fun recyclePostersAndBoundSources() {
        val ctx = ContextThemeWrapper(app, R.style.Theme_Moovie)
        val grid = VerticalGridView(ctx)
        val adapter = PosterGrid(grid, { _, _ -> }, showTitles = true) {}
        val card = Card(1, "movie", "这是一部有很长很长片名的电影", 2026, "", "", 0.0, 0, "", emptyList(), "", "")
        val holder = adapter.onCreateViewHolder(grid, 0)
        val label = requireNotNull(holder.title)
        val source = Source("s", "源", "https://source.invalid")
        repeat(200) { n ->
            adapter.items = listOf(card.copy(title = card.title + n))
            adapter.append((1..21).map { card.copy(id = -it.toLong(), title = "直接搜索$n-$it") })
            for (i in adapter.items.indices) {
                adapter.onBindViewHolder(holder, i)
                assertEquals(adapter.items[i].title, label.text.toString())
                Repo.remember(Vod(source, "$n-$i", "测试", 0, "", "", "", "", emptyList()))
            }
        }
        val lp = holder.itemView.layoutParams
        holder.itemView.measure(View.MeasureSpec.makeMeasureSpec(lp.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(lp.height, View.MeasureSpec.EXACTLY))
        holder.itemView.layout(0, 0, lp.width, lp.height)
        assertTrue(label.height > 0 && label.lineCount in 1..2)
        assertEquals(2, label.maxLines)
        assertNull(Repo.cached("s:0-0"))
        assertNotNull(Repo.cached("s:199-21"))
        val normal = PosterGrid(grid, { _, _ -> }) {}
        assertNull(normal.onCreateViewHolder(grid, 0).title)
    }

    private fun until(predicate: () -> Boolean) {
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        repeat(500) {
            main.idleFor(20, TimeUnit.MILLISECONDS)
            if (predicate()) return
            Thread.sleep(10)
        }
        fail("页面未在测试窗口内收到预期数据")
    }

    private fun configure() {
        Account.save(app, "test", "test", """{"sources":[{"name":"源","key":"test","api":"https://source.invalid/api"}]}""")
        com.moovie.tv.data.Config.load(app)
        com.moovie.tv.data.Updater.checked = true
    }

    @Test fun splitHomeLoadsOnceAndOnlyRefreshesResume() {
        configure()
        val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val release = CountDownLatch(1)
        client {
            val part = it.request().url.queryParameter("part")!!
            calls.add(part)
            if (part == "foryou") release.await(8, TimeUnit.SECONDS)
            val row = when (part) {
                "charts" -> "movie"
                "today", "foryou" -> part
                else -> ""
            }
            val rows = if (row.isEmpty()) "" else """{"key":"$row","title":"$row","items":[{"id":1,"title":"影片"}]}"""
            """{"part":"$part","rows":[$rows]}"""
        }
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.HomeActivity::class.java).setup()
        val grid = controller.get().findViewById<VerticalGridView>(R.id.rows)
        until { calls.size == 5 && grid.adapter!!.itemCount == 2 && grid.findViewHolderForAdapterPosition(0)?.itemView?.findViewById<android.widget.TextView>(R.id.rowTitle)?.text == "today" }
        release.countDown()
        until { grid.adapter!!.itemCount == 3 }
        assertEquals(1, calls.count { it == "resume" })
        val lists = controller.get().findViewById<View>(R.id.btnLists)
        lists.requestFocus()
        lists.performClick()
        assertEquals(com.moovie.tv.ui.CollectionsActivity::class.java.name,
            org.robolectric.Shadows.shadowOf(controller.get()).nextStartedActivity?.component?.className)
        controller.pause().stop().restart().start().resume()
        until { calls.size >= 6 }
        assertEquals(2, calls.count { it == "resume" })
        assertEquals(6, calls.size)
        assertTrue(lists.hasFocus())
        controller.pause().stop().destroy()
    }

    @Test fun slowFirstResumeDoesNotBlockOtherHomeSections() {
        configure()
        val release = CountDownLatch(1)
        val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
        client {
            val part = it.request().url.queryParameter("part")!!
            calls.add(part)
            if (part == "resume") release.await(8, TimeUnit.SECONDS)
            val rows = if (part == "charts") """{"key":"movie","title":"热门电影","items":[{"id":1,"title":"影片"}]}""" else ""
            """{"part":"$part","rows":[$rows]}"""
        }
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.HomeActivity::class.java).setup()
        try {
            val grid = controller.get().findViewById<VerticalGridView>(R.id.rows)
            until { calls.containsAll(TvApi.homeParts) && grid.adapter!!.itemCount == 1 }
            assertEquals(1L, release.count)
            assertEquals(1, calls.count { it == "resume" })
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test fun emptyLegacyHomeOverridesFailedSpeculativeSections() {
        configure()
        val release = CountDownLatch(1)
        val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
        client {
            val part = it.request().url.queryParameter("part")!!
            calls.add(part)
            if (part != "resume") throw java.io.IOException("旧服务端没有分区接口")
            release.await(8, TimeUnit.SECONDS)
            """{"continue":[],"rows":[],"lists":[]}"""
        }
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.HomeActivity::class.java).setup()
        try {
            val activity = controller.get()
            val grid = activity.findViewById<VerticalGridView>(R.id.rows)
            until { calls.containsAll(TvApi.homeParts) }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            release.countDown()
            until { grid.adapter!!.itemCount == 0 }
            assertNotEquals(com.moovie.tv.ui.ErrorActivity::class.java.name,
                org.robolectric.Shadows.shadowOf(activity).nextStartedActivity?.component?.className)
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test fun emptyLibraryRetryReturnsFocusToActiveTab() {
        configure()
        val calls = AtomicInteger()
        client {
            if (calls.incrementAndGet() <= 2) throw java.io.IOException("模拟断网")
            """{"items":[],"more":false}"""
        }
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.MeActivity::class.java).setup()
        try {
            val activity = controller.get()
            val panel = activity.findViewById<android.widget.LinearLayout>(R.id.panel)
            val navigation = panel.getChildAt(panel.childCount - 1) as android.widget.LinearLayout
            val retry = navigation.getChildAt(1) as android.widget.TextView
            val tabs = activity.findViewById<android.widget.LinearLayout>(R.id.tabs)
            until { retry.visibility == View.VISIBLE && retry.text == "重试" && retry.isEnabled }
            assertTrue(retry.requestFocus())
            retry.performClick()
            until { calls.get() == 2 && retry.isEnabled && retry.hasFocus() }
            retry.performClick()
            until { calls.get() == 3 && retry.visibility == View.GONE }
            assertTrue(tabs.getChildAt(0).hasFocus())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun historyRefreshesAfterReturningFromPlayback() {
        configure()
        val historyCalls = AtomicInteger()
        client {
            if (it.request().url.queryParameter("kind") == "history") {
                val position = if (historyCalls.incrementAndGet() == 1) 100 else 800
                """{"continue":[{"id":11,"title":"雾港","type":"movie","position":$position,"duration":1000}],"more":false}"""
            } else """{"items":[],"more":false}"""
        }
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.MeActivity::class.java).setup()
        try {
            val activity = controller.get()
            val tabs = activity.findViewById<android.widget.LinearLayout>(R.id.tabs)
            tabs.getChildAt(1).performClick()
            val panel = activity.findViewById<android.widget.LinearLayout>(R.id.panel)
            val scroll = panel.getChildAt(2) as android.widget.ScrollView
            val items = scroll.getChildAt(0) as android.widget.LinearLayout
            fun meta() = ((items.getChildAt(0) as? android.widget.LinearLayout)?.getChildAt(1) as? android.widget.TextView)?.text.toString()
            until { historyCalls.get() == 1 && meta().contains("10%") }
            controller.pause().stop().restart().start().resume()
            until { historyCalls.get() == 2 && meta().contains("80%") }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun sourceResultsAppearBeforeSlowSupplementAndOldQueryCannotOverwrite() {
        configure()
        val release = CountDownLatch(1)
        client {
            val url = it.request().url
            when {
                url.host == "source.invalid" ->
                    """{"list":[{"vod_id":"s","vod_name":"测试片","type_name":"电影","vod_play_url":"https://media.invalid/1.mp4"}]}"""
                url.queryParameter("q") == "新片" -> """{"items":[{"id":5,"title":"新片"},{"id":6},{"id":7}],"fast":true}"""
                url.queryParameter("fast") == "1" -> """{"items":[{"id":1,"title":"影片"}],"fast":true}"""
                else -> {
                    release.await(8, TimeUnit.SECONDS)
                    """{"items":[{"id":2,"title":"旧片"}]}"""
                }
            }
        }
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.SearchActivity::class.java).create()
        val activity = controller.get()
        val query = activity.findViewById<android.widget.EditText>(R.id.query)
        val grid = activity.findViewById<VerticalGridView>(R.id.grid).adapter as PosterGrid
        query.setText("旧片")
        until { grid.itemCount == 2 }
        assertEquals(listOf(1L,-1L), grid.items.map { it.id })
        query.setText("新片")
        release.countDown()
        until { grid.itemCount == 3 }
        assertEquals(5L, grid.items.first().id)
        controller.destroy()
    }

    @Test fun cachedDetailOnlyRefreshesPositionsAndDoesNotRebuildNavigation() {
        configure()
        val full = AtomicInteger()
        val partial = AtomicInteger()
        client {
            when {
                it.request().url.host == "source.invalid" -> """{"list":[]}"""
                it.request().url.queryParameter("part") == "positions" -> {
                    partial.incrementAndGet()
                    """{"id":11,"positions":[{"episode":3,"season":1,"position":120}]}"""
                }
                else -> {
                    full.incrementAndGet()
                    """{"id":11,"title":"详细片名","type":"tv","season":1,"episode_count":12}"""
                }
            }
        }
        runBlocking { TvApi.media(11) }
        val card = Card(11, "tv", "预览片名", 2026, "", "", 7.5, 12, "简介", emptyList(), "", "")
        val intent = com.moovie.tv.ui.MediaActivity.intent(app, card)
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.MediaActivity::class.java, intent)
            .create().start().resume()
        val activity = controller.get()
        until { partial.get() == 1 && activity.findViewById<android.widget.TextView>(R.id.title).text == "详细片名" }
        controller.pause().stop().restart().start().resume()
        until { partial.get() == 2 }
        assertEquals(1, full.get())
        controller.pause().stop().destroy()
    }

    @Test fun longHomeSessionKeepsNavigationAndDoesNotPoll() {
        configure()
        val calls = AtomicInteger()
        val cards = (1..18).joinToString(",") { """{"id":$it,"title":"影片$it"}""" }
        val rows = listOf("movie", "tv", "anime", "show").joinToString(",") {
            """{"key":"$it","title":"$it","items":[$cards]}"""
        }
        client {
            if (it.request().url.encodedPath == "/api/tv/home") calls.incrementAndGet()
            """{"rows":[$rows]}"""
        }
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.HomeActivity::class.java).setup()
        val grid = controller.get().findViewById<VerticalGridView>(R.id.rows)
        until { grid.adapter!!.itemCount == 4 && grid.childCount > 0 }
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        grid.requestFocus()
        // 虚拟时间 30 分钟，反复切换行并让延迟任务执行，不能替代物理设备的内存采样。
        repeat(180) { step ->
            val position = listOf(0, 1, 2, 3, 2, 1)[step % 6]
            grid.selectedPosition = position
            main.idleFor(10, TimeUnit.SECONDS)
            assertEquals(position, grid.selectedPosition)
            assertTrue(grid.childCount > 0)
        }
        assertEquals(1, calls.get())
        controller.pause().stop().destroy()
    }

    @Test fun completeSearchSurvivesQuickRefreshAndSkipsRepeatDiscovery() {
        configure()
        val full = AtomicInteger()
        val direct = AtomicInteger()
        client {
            val url = it.request().url
            when {
                url.host == "source.invalid" -> {
                    direct.incrementAndGet()
                    """{"list":[{"vod_id":"s","vod_name":"直搜结果","type_name":"电影","vod_play_url":"https://media.invalid/1.mp4"}]}"""
                }
                url.queryParameter("fast") == "1" -> """{"items":[],"fast":true}"""
                else -> {
                    full.incrementAndGet()
                    """{"items":[{"id":11,"title":"补搜结果"}]}"""
                }
            }
        }
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.SearchActivity::class.java).create()
        val query = controller.get().findViewById<android.widget.EditText>(R.id.query)
        val grid = controller.get().findViewById<VerticalGridView>(R.id.grid).adapter as PosterGrid
        val status = controller.get().findViewById<android.widget.TextView>(R.id.status)
        query.setText("测试")
        until { grid.itemCount == 2 }
        query.setText("")
        runBlocking {
            TvApi.search("测试", fast = true)
            assertFalse(TvApi.cachedSearch("测试")!!.fast)
        }
        query.setText("测试")
        until { direct.get() == 2 && grid.itemCount == 2 }
        assertEquals(1, full.get())
        assertTrue(status.text.contains("作品库 1 部，资源站里直接搜到 1 部"))
        controller.destroy()
    }

    @Test fun saveInvalidatesCachedMediaAndResumeAndRejectsLateWrites() = runBlocking {
        login("viewer")
        client { """{"id":11,"part":"resume","positions":[{"episode":3}]}""" }
        TvApi.media(11)
        TvApi.home("resume")
        val version = PageCache.progressVersion
        assertNotNull(TvApi.cachedMedia(11))
        assertNotNull(TvApi.cachedHome("resume"))
        TvApi.savePosition(11, 1, 44, 60.0, 3600.0, false, 1000)
        PageCache.save("viewer", "media-11", "{}", version)
        PageCache.save("viewer", "home-resume", "{}", version)
        assertNull(TvApi.cachedMedia(11))
        assertNull(TvApi.cachedHome("resume"))
        TvApi.home("resume")
        assertNotNull(TvApi.cachedHome("resume"))
    }

    @Test fun failedSectionRetriedWithoutReloadingSuccessfulRows() {
        configure()
        val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
        client {
            val part = it.request().url.queryParameter("part")!!
            calls.add(part)
            if (part == "charts" && calls.count { p -> p == "charts" } == 1) throw java.io.IOException("慢源")
            val key = when (part) { "today" -> "today"; "charts" -> "movie"; else -> "" }
            val rows = if (key.isEmpty()) "" else """{"key":"$key","title":"$key","items":[{"id":1,"title":"影片"}]}"""
            """{"part":"$part","rows":[$rows]}"""
        }
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.HomeActivity::class.java).setup()
        val grid = controller.get().findViewById<VerticalGridView>(R.id.rows)
        until { calls.size == 5 && grid.adapter!!.itemCount == 1 }
        controller.pause().stop().restart().start().resume()
        until { grid.adapter!!.itemCount == 2 }
        assertEquals(2, calls.count { it == "charts" })
        assertEquals(1, calls.count { it == "today" })
        controller.pause().stop().destroy()
    }

    @Test fun refreshedEpisodeMovesToSecondPageBeforeUserNavigation() {
        configure()
        val release = CountDownLatch(1)
        val playlist = (1..55).joinToString("#") { "第${it}集\$https://media.invalid/$it.mp4" }
        client {
            when {
                it.request().url.host == "source.invalid" ->
                    """{"list":[{"vod_id":"s","vod_name":"雾港","type_name":"电视剧","vod_play_url":"$playlist"}]}"""
                it.request().url.queryParameter("part") == "positions" -> {
                    release.await(8, TimeUnit.SECONDS)
                    """{"id":11,"positions":[{"episode":44,"season":1,"position":120}]}"""
                }
                else -> """{"id":11,"title":"雾港","type":"tv","season":1,"episode_count":55,"positions":[{"episode":2,"season":1}]}"""
            }
        }
        runBlocking { TvApi.media(11) }
        val intent = com.moovie.tv.ui.MediaActivity.intent(app, 11)
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.MediaActivity::class.java, intent)
            .create().start().resume()
        val grid = controller.get().findViewById<androidx.leanback.widget.HorizontalGridView>(R.id.episodes)
        until { grid.adapter?.itemCount == 30 && grid.selectedPosition == 1 }
        release.countDown()
        until { grid.adapter?.itemCount == 25 && grid.selectedPosition == 13 }
        controller.pause().stop().destroy()
    }

    @Test fun posterStartsWithCardDimensionsBeforeLayout() {
        val ctx = ContextThemeWrapper(app, R.style.Theme_Moovie)
        val grid = VerticalGridView(ctx)
        val adapter = PosterGrid(grid, { _, _ -> }, showTitles = true) {}
        val holder = adapter.onCreateViewHolder(grid, 0)
        val sizes = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Int>>()
        val url = "test-poster:card"
        Glide.get(ctx).registry.prepend(String::class.java, InputStream::class.java,
            object : ModelLoaderFactory<String, InputStream> {
                override fun build(factory: MultiModelLoaderFactory) = object : ModelLoader<String, InputStream> {
                    override fun handles(model: String) = model == url
                    override fun buildLoadData(model: String, width: Int, height: Int, options: Options): ModelLoader.LoadData<InputStream>? {
                        sizes[model] = width to height
                        return null
                    }
                }
                override fun teardown() {}
            })
        try {
            adapter.items = listOf(Card(1, "movie", "测试", 2026, url, "", 0.0, 0, "", emptyList(), "", ""))
            adapter.onBindViewHolder(holder, 0)
            until { sizes.containsKey(url) }
            assertEquals(0, holder.itemView.measuredWidth)
            assertEquals(ctx.resources.getDimensionPixelSize(R.dimen.poster_w) to
                ctx.resources.getDimensionPixelSize(R.dimen.poster_h), sizes[url])
        } finally {
            Glide.with(ctx).clear(holder.image)
            Glide.tearDown()
        }
    }

    @Test fun playbackHandoffRestoresAlternatesAfterEviction() {
        configure()
        Account.save(app, "test", "test", """{"sources":[{"name":"甲","key":"a","api":"https://a.invalid/api"},{"name":"乙","key":"b","api":"https://b.invalid/api"}]}""")
        com.moovie.tv.data.Config.load(app)
        client {
            when (it.request().url.host) {
                "a.invalid", "b.invalid" -> """{"list":[{"vod_id":"s","vod_name":"雾港","type_name":"电影","vod_play_url":"https://media.invalid/1.mp4"}]}"""
                else -> """{"id":11,"title":"雾港","type":"movie"}"""
            }
        }
        val intent = com.moovie.tv.ui.MediaActivity.intent(app, 11)
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.MediaActivity::class.java, intent)
            .create().start().resume()
        until { Finder.snapshot(11)?.found?.size == 2 }
        Repo.trim()
        repeat(10) { Finder.publish(100L + it, emptyList(), true) }
        assertNull(Finder.snapshot(11))
        controller.get().findViewById<View>(R.id.btnPlay).performClick()
        val restored = requireNotNull(Finder.snapshot(11)).found
        assertEquals(setOf("a", "b"), restored.map { it.source.key }.toSet())
        assertNotNull(Repo.cached(requireNotNull(restored.first().vod).key))
        controller.pause().stop().destroy()
    }

    @Test fun manualPlaybackCancelsPendingAutomaticResume() {
        configure()
        Account.save(app, "test", "test", """{"sources":[{"name":"甲","key":"a","api":"https://a.invalid/api"},{"name":"乙","key":"b","api":"https://b.invalid/api"}]}""")
        com.moovie.tv.data.Config.load(app)
        val release = CountDownLatch(1)
        val source = """{"list":[{"vod_id":"s","vod_name":"雾港","type_name":"电影","vod_play_url":"https://media.invalid/1.mp4"}]}"""
        client {
            when (it.request().url.host) {
                "a.invalid" -> source
                "b.invalid" -> { release.await(8, TimeUnit.SECONDS); source }
                else -> """{"id":11,"title":"雾港","type":"movie"}"""
            }
        }
        val card = Card(11, "movie", "雾港", 2026, "", "", 0.0, 0, "", emptyList(), "", "")
        val intent = com.moovie.tv.ui.MediaActivity.intent(app, card, autoPlay = true)
        val controller = org.robolectric.Robolectric.buildActivity(com.moovie.tv.ui.MediaActivity::class.java, intent).setup()
        try {
            until { Finder.snapshot(11)?.found?.size == 1 }
            val activity = controller.get()
            activity.findViewById<View>(R.id.btnPlay).performClick()
            val shadow = org.robolectric.Shadows.shadowOf(activity)
            assertEquals(com.moovie.tv.ui.PlayerActivity::class.java.name, shadow.nextStartedActivity?.component?.className)
            release.countDown()
            until { Finder.snapshot(11)?.done == true }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            assertNull(shadow.nextStartedActivity)
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }
}
