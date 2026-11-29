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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException

/** 一个源的查找结果：找到了（vod 不为空），或者没有、出错。 */
data class Found(val source: Source, val vod: Vod?, val ms: Long, val error: String = "")

/**
 * 在各个资源站里找同一部作品（网页端 sources.js 的 findForMedia）：每个源搜一次片名，挑最匹配的一条。
 * 电视直接访问资源站（没有浏览器的跨域限制），不经过影牛服务器。
 */
object Finder {
    private const val TIMEOUT_MS = 8_000L
    private const val MAX_CONCURRENT = 24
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

    /** 并行查所有源，每查完一个调一次 onUpdate（找到的在前，快的在前）。返回最终结果。 */
    suspend fun find(wanted: Wanted, sources: List<Source>, onUpdate: (List<Found>, Boolean) -> Unit): List<Found> = coroutineScope {
        val results = mutableListOf<Found>()
        val lock = Mutex()
        val gate = Semaphore(MAX_CONCURRENT)
        val keyword = Match.keyword(wanted)
        sources.map { source ->
            async {
                val found = gate.withPermit {
                    val started = System.currentTimeMillis()
                    try {
                        val items = withTimeout(TIMEOUT_MS) { search(source, keyword) }
                        Found(source, Match.best(wanted, items), System.currentTimeMillis() - started)
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                        Found(source, null, System.currentTimeMillis() - started, NetError.describe(e).text)
                    }
                }
                lock.withLock {
                    results += found
                    results.sortWith(compareBy<Found>({ if (it.vod != null) 0 else 1 }, { it.ms }))
                    val snapshot = results.toList()
                    withContext(Dispatchers.Main) { onUpdate(snapshot, snapshot.size == sources.size) }
                }
            }
        }.forEach { it.await() }
        results.toList()
    }

    private suspend fun search(source: Source, keyword: String): List<Vod> = withContext(Dispatchers.IO) {
        val url = Cms.searchUrl(source.api, keyword) ?: throw IOException("接口地址不对")
        Cms.parse(source, Repo.get(url)).onEach { Repo.remember(it) }
    }
}
