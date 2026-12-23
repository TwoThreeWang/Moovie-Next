package com.moovie.tv.data

import com.moovie.tv.DeviceProfile
import com.moovie.tv.net.Net
import com.moovie.tv.net.TvApi
import com.moovie.tv.net.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.Request
import java.io.IOException

/** 搜索结果包含整季的播放地址。按集数和条数双重限制，避免长时间浏览撑满堆。 */
object Repo {
    private val cache = LinkedHashMap<String, Vod>(64, 0.75f, true)
    private var episodes = 0
    private data class RecentSearch(val keys: List<String>, val at: Long)
    private val recent = LinkedHashMap<String, RecentSearch>()
    private val gate by lazy { Semaphore(DeviceProfile.current.parallel) }
    private val history = mutableMapOf<Source, Long>()
    @Volatile private var generation = 0
    private val Vod.size get() = lines.sumOf { it.episodes.size }

    @Synchronized fun cached(key: String) = cache[key]

    @Synchronized fun remember(vod: Vod) {
        episodes += vod.size - (cache.put(vod.key, vod)?.size ?: 0)
        val max = DeviceProfile.current.cacheMb * 512
        while (cache.size > 1 && (cache.size > 128 || episodes > max)) {
            episodes -= cache.remove(cache.keys.first())!!.size
        }
    }

    // 仅留编号，不再保留一份完整播放列表。列表被淘汰后自动变为未命中。
    @Synchronized fun rememberSearch(query: String, items: List<Vod>) {
        recent.remove(query)
        recent[query] = RecentSearch(items.map { it.key }, System.nanoTime())
        if (recent.size > 12) recent.remove(recent.keys.first())
    }

    @Synchronized fun cachedSearch(query: String): List<Vod> {
        val hit = recent[query] ?: return emptyList()
        if (System.nanoTime() - hit.at !in 0..120_000_000_000L) return emptyList()
        return hit.keys.mapNotNull { cache[it] }
    }

    @Synchronized fun trim() {
        cache.clear()
        recent.clear()
        episodes = 0
    }

    @Synchronized fun clear() {
        generation++
        trim()
        history.clear()
    }

    // 成功且快的源先查；未试过的源排在已失败的源之前，所有源仍有机会返回。
    @Synchronized fun ordered(sources: List<Source>) = sources.sortedBy { history[it] ?: 8000L }

    suspend fun search(source: Source, keyword: String, timeout: Long): List<Vod> = gate.withPermit {
        val epoch = generation
        val start = System.nanoTime()
        var cost = 16_000L
        try {
            val items = withTimeout(timeout) {
                val url = Cms.searchUrl(source.api, keyword) ?: throw IOException("接口地址不对")
                read(source, url)
            }
            cost = (System.nanoTime() - start) / 1_000_000 + if (items.isEmpty()) 4000 else 0
            items
        } finally {
            if (currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == true) synchronized(this) {
                if (epoch == generation) history[source] = ((history[source] ?: cost) + cost) / 2
            }
        }
    }

    suspend fun latest(source: Source): List<Vod> {
        val url = Cms.latestUrl(source.api) ?: throw IOException("接口地址不对：${source.api}")
        return read(source, url).onEach { remember(it) }
    }

    suspend fun detail(source: Source, id: String): Vod? {
        cached("${source.key}:$id")?.takeIf { it.source == source }?.let { return it }
        val url = Cms.detailUrl(source.api, id) ?: return null
        return read(source, url).firstOrNull()?.also { remember(it) }
    }

    private suspend fun read(source: Source, url: HttpUrl): List<Vod> {
        val epoch = generation
        val raw = if (Account.signedIn) {
            TvApi.relay(url.toString())
        } else {
            // 未登录的开发版 p0.json 测试源直接访问。
            val request = Request.Builder().url(url).header("Accept", "application/json").build()
            Net.client.newCall(request).readText()
        }
        val result = withContext(Dispatchers.Default) { Cms.parse(source, raw) }
        currentCoroutineContext().ensureActive()
        if (epoch != generation) throw IOException("订阅已变更")
        return result
    }
}
