package com.moovie.tv.data

import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 把播放进度同步到账号（/api/tv/positions），手机、网页上接着看。
 * 只保留每部作品最新的一条；网络不好时下次再交，不阻塞播放。
 */
object Sync {
    data class Item(val mediaId: Long, val season: Int, val episode: Int, val position: Double, val duration: Double, val completed: Boolean, val at: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = LinkedHashMap<Long, Item>()
    private val lock = Mutex()

    fun report(item: Item) {
        if (!Account.signedIn || item.mediaId <= 0) return
        scope.launch {
            lock.withLock {
                pending[item.mediaId] = item
                flushLocked()
            }
        }
    }

    private suspend fun flushLocked() {
        val iterator = pending.values.toList()
        for (item in iterator) {
            try {
                TvApi.savePosition(item.mediaId, item.season, item.episode, item.position, item.duration, item.completed, item.at)
                if (pending[item.mediaId] == item) pending.remove(item.mediaId)
            } catch (e: SignedOutException) {
                pending.clear()
                return
            } catch (e: Exception) {
                return // 网络不好：留着，下次再交
            }
        }
    }
}
