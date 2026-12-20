package com.moovie.tv

import android.app.Application
import com.moovie.tv.data.Account
import com.moovie.tv.data.Sync
import com.moovie.tv.net.PageCache
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23], application = Application::class)
class SyncConsistencyTest : NetworkFixture() {
    private val app get() = RuntimeEnvironment.getApplication()

    @After fun logout() = Account.clear(app)

    private suspend fun login(token: String) {
        Account.save(app, token, "test", "")
        Sync.awaitLoaded()
    }

    private fun client(handler: (Request) -> Unit) {
        installClient(OkHttpClient.Builder().addInterceptor { chain ->
            handler(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("{}".toResponseBody()).build()
        }.build())
    }

    private fun item(id: Long, episode: Int) = Sync.Item(id, 1, episode, 100.0, 1000.0, false, System.currentTimeMillis())

    private fun queueFile(owner: String) = File(app.filesDir, "tv-sync-v1/" + (BuildConfig.SITE_URL + "|" + owner).encodeUtf8().sha256().hex() + ".json")

    private fun posted(request: Request): JSONObject {
        val buffer = Buffer()
        request.body!!.writeTo(buffer)
        return JSONObject(buffer.readUtf8()).getJSONArray("items").getJSONObject(0)
    }

    private suspend fun await(predicate: () -> Boolean) = withTimeout(7000) {
        while (!predicate()) delay(20)
    }

    @Test fun savesEveryEpisodeToDiskWhileAnotherRequestIsSlow() = runBlocking {
        val owner = "episode-owner"
        login(owner)
        val session = requireNotNull(Sync.beginPlayback(101, owner))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val episodes = CopyOnWriteArrayList<Int>()
        client { request ->
            episodes.add(posted(request).getInt("episode"))
            if (entered.count > 0) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            Sync.report(item(101, 1), session)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Sync.report(item(101, 2), session)
            val file = queueFile(owner)
            await { runCatching { JSONObject(file.readText()).getJSONArray("pending").length() == 2 }.getOrDefault(false) }
            assertEquals(setOf(1, 2), Sync.pendingPositions(101).map { it.episode }.toSet())
            withTimeout(1000) { Sync.awaitLoaded() }
        } finally {
            release.countDown()
        }
        await { Sync.pendingPositions(101).isEmpty() }
        assertEquals(listOf(1, 2), episodes.toList())
    }

    @Test fun queuedDeletionFollowsInflightProgressAndSurvivesMultipleCacheRemovals() = runBlocking {
        val owner = "delete-owner"
        login(owner)
        val version = PageCache.progressVersion
        assertTrue(PageCache.save(owner, "home-resume", """{"continue":[{"id":201},{"id":202},{"id":203}]}""", version))
        val session = requireNotNull(Sync.beginPlayback(201, owner))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<String>()
        val old = item(201, 1)
        client { request ->
            if (request.method == "POST") {
                calls.add("POST ${posted(request).getLong("media_id")}")
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            } else if (request.method == "DELETE") calls.add("DELETE ${request.url.pathSegments.last()}")
        }
        try {
            Sync.report(old, session)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            withTimeout(3000) {
                Sync.remove(201, owner)
                Sync.remove(202, owner)
            }
            assertTrue(Sync.pendingPositions(201).isEmpty())
            assertTrue(Sync.isRemoved(201))
            Sync.report(old, session)
            assertTrue(Sync.pendingPositions(201).isEmpty())
            PageCache.clearMemory()
            val cached = cachedResumeIds() // 从磁盘读取过期首页，连续删除应保留第三项。
            assertEquals(listOf(203L), cached)
        } finally {
            release.countDown()
        }
        await { calls.contains("DELETE 201") && calls.contains("DELETE 202") }
        assertEquals(listOf("POST 201", "DELETE 201", "DELETE 202"), calls.toList())
        val file = queueFile(owner)
        await { runCatching {
            val entries = JSONObject(file.readText()).getJSONArray("deletions")
            entries.length() == 2 && (0 until entries.length()).none { entries.getJSONObject(it).getBoolean("pending") }
        }.getOrDefault(false) }
        assertTrue(Sync.isRemoved(201))
        // 由首页请求等待缓存落盘并统一清理已经确认的删除，不需要额外回调。
        TvApi.home("resume")
        assertFalse(Sync.isRemoved(201))
        assertFalse(Sync.isRemoved(202))
        assertTrue(!file.exists() || JSONObject(file.readText()).getJSONArray("deletions").length() == 0)
        Sync.report(old.copy(at = System.currentTimeMillis() + 1000), session)
        assertTrue(Sync.pendingPositions(201).isEmpty())
        val newSession = requireNotNull(Sync.beginPlayback(201, owner))
        Sync.report(item(201, 2).copy(at = old.at - 365L * 24 * 60 * 60 * 1000), newSession)
        await { calls.count { it == "POST 201" } == 2 && Sync.pendingPositions(201).isEmpty() }
    }

    @Test fun newPlaybackAfterDeletionSurvivesClockRollbackAndOlderSessionCannotReport() = runBlocking {
        val owner = "rollback-owner"
        login(owner)
        val firstSession = requireNotNull(Sync.beginPlayback(401, owner))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val positions = CopyOnWriteArrayList<Long>()
        client { request ->
            if (request.method == "DELETE") {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            } else if (request.method == "POST") positions.add(posted(request).getLong("at"))
        }
        val future = System.currentTimeMillis() + 365L * 24 * 60 * 60 * 1000
        val corrected = System.currentTimeMillis() - 365L * 24 * 60 * 60 * 1000
        try {
            Sync.remove(401, owner)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Sync.report(item(401, 1).copy(at = future), firstSession)
            assertTrue(Sync.pendingPositions(401).isEmpty())
            val newSession = requireNotNull(Sync.beginPlayback(401, owner))
            Sync.report(item(401, 1).copy(at = future), newSession)
            Sync.report(item(401, 1).copy(at = corrected), newSession)
            assertEquals(corrected, Sync.pendingPositions(401).single().at)
            Sync.report(item(401, 1).copy(at = future + 1), firstSession)
            assertEquals(corrected, Sync.pendingPositions(401).single().at)
            val file = queueFile(owner)
            await { runCatching {
                JSONObject(file.readText()).getJSONArray("pending").getJSONObject(0).getLong("at") == corrected
            }.getOrDefault(false) }
            // 重载新格式的队列，校时后的进度仍须保留，旧删除会先补交。
            Sync.reset(app, owner)
            Sync.awaitLoaded()
            assertEquals(corrected, Sync.pendingPositions(401).single().at)
            Sync.flush()
        } finally {
            release.countDown()
        }
        await { positions.isNotEmpty() && Sync.pendingPositions(401).isEmpty() }
        assertEquals(listOf(corrected), positions.toList())
    }

    @Test fun reloadRejectsPendingItemsAtOrBeforeDeletion() = runBlocking {
        val owner = "legacy-deletion"
        login(owner)
        val file = queueFile(owner)
        file.parentFile?.mkdirs()
        file.writeText("""{
            "pending":[
                {"media_id":501,"season":1,"episode":1,"position":100,"duration":1000,"at":10},
                {"media_id":501,"season":1,"episode":2,"position":100,"duration":1000,"at":20},
                {"media_id":501,"season":1,"episode":3,"position":100,"duration":1000,"at":21}
            ],
            "removals":[{"media_id":501,"at":20}],
            "removed":[{"media_id":501,"at":15}]
        }""")
        Sync.reset(app, owner)
        Sync.awaitLoaded()
        assertEquals(listOf(3), Sync.pendingPositions(501).map { it.episode })
        assertTrue(Sync.isRemoved(501))
    }

    @Test fun oldPlaybackNeverUsesNewAccountToken() = runBlocking {
        login("first-owner")
        val first = requireNotNull(Sync.beginPlayback(301, "first-owner"))
        val second = requireNotNull(Sync.beginPlayback(302, "first-owner"))
        val third = requireNotNull(Sync.beginPlayback(303, "first-owner"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<Pair<String?, Long>>()
        client { request ->
            val id = posted(request).getLong("media_id")
            calls.add(request.header("Authorization") to id)
            if (id == 301L) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            Sync.report(item(301, 1), first)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Sync.report(item(302, 1), second)
            login("second-owner")
            Sync.report(item(303, 1), third)
            Sync.report(item(304, 1), requireNotNull(Sync.beginPlayback(304, "second-owner")))
        } finally {
            release.countDown()
        }
        await { calls.any { it.second == 304L } && Sync.pendingPositions(304).isEmpty() }
        assertEquals(listOf("Bearer first-owner" to 301L, "Bearer second-owner" to 304L), calls.toList())
    }

    private suspend fun cachedResumeIds(): List<Long> {
        val raw = PageCache.read("home-resume", 86_400_000, allowStale = true) ?: return emptyList()
        val list = JSONObject(raw).getJSONArray("continue")
        return (0 until list.length()).map { list.getJSONObject(it).getLong("id") }
    }
}
