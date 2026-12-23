package com.moovie.tv.data

import android.util.LruCache
import com.moovie.tv.net.NetError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 一个源的查找结果：找到了（vod 不为空），或者没有、出错。 */
data class Found(val source: Source, val vod: Vod?, val ms: Long, val error: String = "")

/**
 * 在各个资源站里找同一部作品（网页端 sources.js 的 findForMedia）：每个源搜一次片名，挑最匹配的一条。
 * 电视直接访问资源站（没有浏览器的跨域限制），不经过影牛服务器。
 */
object Finder {
    private const val TIMEOUT_MS = 10_000L
    private const val MAX_RESULTS_CACHE = 8

    data class Snapshot(val found: List<Found>, val done: Boolean)

    private val snapshots = LruCache<Long, Snapshot>(MAX_RESULTS_CACHE)
    private val updates = MutableSharedFlow<Long>(extraBufferCapacity = 64)

    fun snapshot(mediaId: Long): Snapshot? = snapshots.get(mediaId)

    fun publish(mediaId: Long, found: List<Found>, done: Boolean) {
        if (mediaId <= 0L) return
        snapshots.put(mediaId, Snapshot(found, done))
        updates.tryEmit(mediaId)
    }

    /** 先发出当前已找到的片源，再持续转发同一部片后续到达的结果，找完后结束。 */
    fun updatesFor(mediaId: Long): Flow<Snapshot> = flow {
        val initial = snapshot(mediaId)
        if (initial != null) {
            emit(initial)
            if (initial.done) return@flow
        }
        updates.first { id ->
            if (id != mediaId) return@first false
            val snap = snapshot(mediaId) ?: return@first false
            emit(snap)
            snap.done
        }
    }

    private data class Hit(val key: String, val at: Long, val ms: Long)
    private val matches = LruCache<Pair<Wanted, Source>, Hit>(128)

    fun clear() {
        matches.evictAll()
        snapshots.evictAll()
    }

    /** 只复用近期匹配成功、仍在内存里的片源，线路检查和测速照常进行。 */
    suspend fun find(wanted: Wanted, sources: List<Source>, onUpdate: (List<Found>, Boolean) -> Unit): List<Found> = coroutineScope {
        val results = mutableListOf<Found>()
        val lock = Mutex()
        val keyword = Match.keyword(wanted)
        val owner = Account.token
        Repo.ordered(sources).map { source ->
            async(Dispatchers.Default) {
                val key = wanted to source
                val hit = matches.get(key)?.takeIf { System.nanoTime() - it.at in 0..120_000_000_000L }
                val cached = hit?.let { Repo.cached(it.key) }?.takeIf { it.source == source }
                val started = System.nanoTime()
                fun elapsed() = (System.nanoTime() - started) / 1_000_000
                val found = if (cached != null) Found(source, cached, hit.ms) else try {
                    val vod = Match.best(wanted, Repo.search(source, keyword, TIMEOUT_MS))
                    Found(source, vod, elapsed())
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                    Found(source, null, elapsed(), NetError.describe(e).text)
                }
                lock.withLock {
                    results += found
                    results.sortWith(compareBy<Found>({ if (it.vod != null) 0 else 1 }, { it.ms }))
                    val snapshot = results.toList()
                    withContext(Dispatchers.Main) {
                        if (owner != Account.token) return@withContext
                        if (found.vod != null && cached == null) {
                            Repo.remember(found.vod)
                            matches.put(key, Hit(found.vod.key, System.nanoTime(), found.ms))
                        }
                        onUpdate(snapshot, snapshot.size == sources.size)
                    }
                }
            }
        }.forEach { it.await() }
        results.toList()
    }
}
