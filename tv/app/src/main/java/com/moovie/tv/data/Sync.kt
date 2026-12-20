package com.moovie.tv.data

import android.content.Context
import com.moovie.tv.BuildConfig
import com.moovie.tv.net.Card
import com.moovie.tv.net.RemoteResume
import com.moovie.tv.net.PageCache
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import android.util.Log
import java.io.IOException
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把播放进度同步到账号（/api/tv/positions），手机、网页上接着看。
 * 每集保留最新待提交进度，首页每部作品只保留最近一次观看快照。
 */
object Sync {
    private const val MAX_SNAPSHOTS = 20
    private const val MAX_CARDS = 40

    data class Item(
        val mediaId: Long, val season: Int, val episode: Int,
        val position: Double, val duration: Double, val completed: Boolean, val at: Long,
    )

    /** 一个播放器实例的有效上报凭证，删除作品会使旧会话失效，与设备时钟无关。 */
    class PlaybackSession internal constructor(val mediaId: Long, internal val owner: String)

    private class Deletion(val pending: Boolean)

    private data class PositionKey(val mediaId: Long, val season: Int, val episode: Int)
    private val Item.key get() = PositionKey(mediaId, season, episode)

    private data class Snapshot(
        val card: Card, val season: Int, val episode: Int,
        val position: Double, val duration: Double, val completed: Boolean, val at: Long, val still: String = "",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val diskLock = Mutex()
    private val networkLock = Mutex()
    private val flushRequested = AtomicBoolean(false)
    private val pending = LinkedHashMap<PositionKey, Item>()
    private val deletions = LinkedHashMap<Long, Deletion>()
    private val sessions = mutableMapOf<Long, PlaybackSession>()
    private val snapshots = LinkedHashMap<Long, Snapshot>()
    private val cards = LinkedHashMap<Long, Card>(MAX_CARDS, 0.75f, true)
    @Volatile private var ownerToken = ""
    @Volatile private var storageFile: File? = null
    @Volatile private var loadedFor: File? = null

    fun reset(context: Context, token: String) {
        val root = File(context.filesDir, "tv-sync-v1")
        val file = if (token.isBlank()) null else File(root, (BuildConfig.SITE_URL + "|" + token).encodeUtf8().sha256().hex() + ".json")
        synchronized(stateLock) {
            ownerToken = token
            storageFile = file
            loadedFor = null
            pending.clear()
            snapshots.clear()
            cards.clear()
            deletions.clear()
            sessions.clear()
        }
        scope.launch {
            diskLock.withLock {
                // 也清理上次进程退出前未删除的旧账号文件，当前账号的队列始终保留。
                root.listFiles()?.forEach { candidate ->
                    synchronized(stateLock) {
                        if (candidate != storageFile) runCatching { candidate.delete() }
                    }
                }
                val activeFile = synchronized(stateLock) {
                    if (ownerToken != token || storageFile !== file) return@withLock
                    storageFile
                }
                if (activeFile != null) ensureLoadedLocked(token, activeFile)
            }
        }
    }

    suspend fun awaitLoaded() {
        val owner: String
        val file: File
        synchronized(stateLock) {
            owner = ownerToken
            file = storageFile ?: return
            if (loadedFor === file) return
        }
        withContext(Dispatchers.IO) { diskLock.withLock { ensureLoadedLocked(owner, file) } }
    }

    fun rememberCard(card: Card) {
        if (card.id <= 0) return
        synchronized(stateLock) {
            cards[card.id] = card
            while (cards.size > MAX_CARDS) {
                val first = cards.keys.firstOrNull() ?: break
                cards.remove(first)
            }
        }
    }

    fun pendingPositions(mediaId: Long): List<Item> = synchronized(stateLock) {
        if (ownerToken != Account.token || ownerToken.isEmpty()) emptyList()
        else pending.values.filter { it.mediaId == mediaId }
    }

    fun localPositions(mediaId: Long): List<Item> = synchronized(stateLock) {
        if (ownerToken != Account.token || ownerToken.isEmpty()) return@synchronized emptyList()
        val items = pending.values.filter { it.mediaId == mediaId }.associateBy { it.key }.toMutableMap()
        snapshots[mediaId]?.let { snap ->
            val item = Item(mediaId, snap.season, snap.episode, snap.position, snap.duration, snap.completed, snap.at)
            if ((items[item.key]?.at ?: Long.MIN_VALUE) < item.at) items[item.key] = item
        }
        items.values.toList()
    }

    fun beginPlayback(mediaId: Long, owner: String = Account.token): PlaybackSession? = synchronized(stateLock) {
        if (mediaId <= 0 || !active(owner, storageFile)) return@synchronized null
        PlaybackSession(mediaId, owner).also { sessions[mediaId] = it }
    }

    fun endPlayback(session: PlaybackSession?) {
        if (session == null) return
        synchronized(stateLock) {
            if (sessions[session.mediaId] === session) sessions.remove(session.mediaId)
        }
    }

    /** 待删除的远端记录始终隐藏，已提交的删除只保护旧缓存。 */
    fun isRemoved(mediaId: Long, responseVersion: Long? = null): Boolean = synchronized(stateLock) {
        ownerToken == Account.token && deletions[mediaId]?.let {
            it.pending || responseVersion != PageCache.progressVersion
        } == true
    }

    fun pendingResumes(): List<RemoteResume> {
        if (!Account.signedIn) return emptyList()
        return synchronized(stateLock) {
            if (ownerToken != Account.token) return@synchronized emptyList()
            snapshots.values
                .filter { !it.completed && (it.duration <= 0.0 || it.position / it.duration <= 0.93) }
                .sortedByDescending { it.at }
                .map { s -> RemoteResume(s.card, s.season, s.episode, s.position, s.duration, s.still, s.at) }
        }
    }

    fun report(item: Item, session: PlaybackSession) {
        if (item.mediaId != session.mediaId) return
        val owner: String
        val file: File?
        synchronized(stateLock) {
            if (!active(session.owner, storageFile) || sessions[item.mediaId] !== session) return
            owner = ownerToken
            file = storageFile
            // 调用顺序就是本次播放会话的顺序，时间回拨不能把新进度变成旧进度。
            pending.remove(item.key)
            pending[item.key] = item
            val card = cards[item.mediaId] ?: snapshots[item.mediaId]?.card
            if (card != null) {
                val still = snapshots[item.mediaId]?.still?.ifEmpty { card.backdrop } ?: card.backdrop
                snapshots.remove(item.mediaId)
                snapshots[item.mediaId] = Snapshot(card, item.season, item.episode, item.position, item.duration, item.completed, item.at, still)
                trimSnapshotsLocked()
            }
        }
        scope.launch {
            persist(owner, file)
            flushInBackground(owner, file)
        }
    }

    /** 先落盘删除操作，再与补交请求串行提交。断网时下次接续删除。 */
    suspend fun remove(mediaId: Long, owner: String = Account.token) = withContext(Dispatchers.IO) {
        require(mediaId > 0)
        val file = synchronized(stateLock) { storageFile } ?: throw CancellationException("账号已变更")
        diskLock.withLock {
            ensureLoadedLocked(owner, file)
            val previousItems: List<Item>
            val previousSnapshot: Snapshot?
            val previousDeletion: Deletion?
            val previousSession: PlaybackSession?
            synchronized(stateLock) {
                if (!active(owner, file)) throw CancellationException("账号已变更")
                previousItems = pending.values.filter { it.mediaId == mediaId }
                previousSnapshot = snapshots[mediaId]
                previousDeletion = deletions[mediaId]
                previousSession = sessions.remove(mediaId)
                pending.keys.removeAll { it.mediaId == mediaId }
                snapshots.remove(mediaId)
                deletions[mediaId] = Deletion(pending = true)
            }
            if (!persistLocked(owner, file)) {
                synchronized(stateLock) {
                    if (active(owner, file)) {
                        for (item in previousItems) {
                            if (item.key !in pending) pending[item.key] = item
                        }
                        if (previousSnapshot != null && mediaId !in snapshots) {
                            snapshots[mediaId] = previousSnapshot
                        }
                        if (previousDeletion == null) deletions.remove(mediaId) else deletions[mediaId] = previousDeletion
                        if (previousSession != null && mediaId !in sessions) sessions[mediaId] = previousSession
                    }
                }
                throw IOException("无法保存待同步删除记录")
            }
        }
        PageCache.invalidateProgress(owner, mediaId, removeResumeId = mediaId)
        scope.launch { flushInBackground(owner, file) }
        Unit
    }

    /** 此次首页网络响应若已经安全落盘，便可一并清理已完成的删除操作。 */
    suspend fun reconcileHome(owner: String, requestVersion: Long, persisted: Boolean): Unit = withContext(Dispatchers.IO) {
        val file = synchronized(stateLock) { storageFile } ?: return@withContext
        diskLock.withLock {
            ensureLoadedLocked(owner, file)
            val confirmed: Map<Long, Deletion>
            val acknowledged: Map<Long, Snapshot>
            synchronized(stateLock) {
                if (!active(owner, file) || requestVersion != PageCache.progressVersion) return@withLock
                confirmed = if (persisted) deletions.filterValues { !it.pending } else emptyMap()
                acknowledged = snapshots.filterKeys { id -> pending.keys.none { it.mediaId == id } }
                deletions.keys.removeAll(confirmed.keys)
                snapshots.keys.removeAll(acknowledged.keys)
            }
            if ((confirmed.isNotEmpty() || acknowledged.isNotEmpty()) && !persistLocked(owner, file)) {
                synchronized(stateLock) {
                    if (active(owner, file)) {
                        for ((id, deletion) in confirmed) if (id !in deletions) deletions[id] = deletion
                        for ((id, snap) in acknowledged) if (id !in snapshots && id !in deletions) snapshots[id] = snap
                    }
                }
            }
            Unit
        }
    }

    fun flush() {
        if (!Account.signedIn) return
        val owner: String
        val file: File?
        synchronized(stateLock) {
            owner = ownerToken
            file = storageFile
        }
        scope.launch {
            persist(owner, file)
            flushInBackground(owner, file)
        }
    }

    // 弱网时多个上报只唤醒一个提交协程，避免堆积等待请求的任务。
    private suspend fun flushInBackground(owner: String, file: File?) {
        if (!active(owner, file)) return
        flushRequested.set(true)
        if (!networkLock.tryLock()) return
        try {
            while (flushRequested.getAndSet(false)) {
                val (currentOwner, currentFile) = synchronized(stateLock) { ownerToken to storageFile }
                if (!active(currentOwner, currentFile)) continue
                if (!persist(currentOwner, currentFile)) continue
                try {
                    flushLocked(currentOwner, currentFile)
                } catch (e: CancellationException) {
                    if (active(currentOwner, currentFile)) throw e
                }
            }
        } finally {
            networkLock.unlock()
            if (flushRequested.get()) flush()
        }
    }

    private fun trimSnapshotsLocked() {
        while (snapshots.size > MAX_SNAPSHOTS) snapshots.remove(snapshots.keys.first())
    }

    private fun active(owner: String, file: File?) = owner.isNotEmpty() && owner == Account.token && owner == ownerToken && file === storageFile

    private suspend fun persist(owner: String, file: File?) = diskLock.withLock {
        if (file != null) ensureLoadedLocked(owner, file)
        persistLocked(owner, file)
    }

    private fun ensureLoadedLocked(owner: String, file: File) {
        if (!active(owner, file) || loadedFor === file) return
        val root = runCatching { if (file.isFile) JSONObject(file.readText()) else null }.getOrNull()
        synchronized(stateLock) {
            if (!active(owner, file) || loadedFor === file) return
            loadedFor = file
            if (root == null) return
            val legacyCutoffs = mutableMapOf<Long, Long>()
            val savedDeletions = root.optJSONArray("deletions")
            if (savedDeletions != null) {
                for (i in 0 until savedDeletions.length()) {
                    val entry = savedDeletions.optJSONObject(i) ?: continue
                    val id = entry.optLong("media_id")
                    if (id > 0) deletions[id] = Deletion(entry.optBoolean("pending"))
                }
            } else {
                // 旧版文件可含两张时间戳表，迁移时只对旧文件中的进度使用它们。
                for (key in listOf("removals", "removed")) {
                    val old = root.optJSONArray(key) ?: continue
                    for (i in 0 until old.length()) {
                        val entry = old.optJSONObject(i) ?: continue
                        val id = entry.optLong("media_id")
                        if (id <= 0) continue
                        val pendingDelete = key == "removals" || deletions[id]?.pending == true
                        deletions[id] = Deletion(pendingDelete)
                        legacyCutoffs[id] = maxOf(legacyCutoffs[id] ?: Long.MIN_VALUE, entry.optLong("at"))
                    }
                }
            }
            val items = root.optJSONArray("pending")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i)?.let(::decodeItem) ?: continue
                    if (item.at <= (legacyCutoffs[item.mediaId] ?: Long.MIN_VALUE)) continue
                    if (item.key !in pending) pending[item.key] = item
                }
            }
            val snaps = root.optJSONArray("snapshots")
            if (snaps != null) {
                val live = snapshots.toMap()
                snapshots.clear()
                for (i in 0 until snaps.length()) {
                    val snap = snaps.optJSONObject(i)?.let(::decodeSnapshot) ?: continue
                    if (snap.at > (legacyCutoffs[snap.card.id] ?: Long.MIN_VALUE)) snapshots[snap.card.id] = snap
                }
                for ((id, snap) in live) {
                    snapshots.remove(id)
                    snapshots[id] = snap
                }
                trimSnapshotsLocked()
            }
        }
    }

    private fun persistLocked(owner: String, file: File?): Boolean {
        if (file == null || !active(owner, file)) return false
        val text = synchronized(stateLock) {
            if (!active(owner, file)) return false
            if (pending.isEmpty() && snapshots.isEmpty() && deletions.isEmpty()) return@synchronized ""
            val root = JSONObject()
            val pendingArray = JSONArray()
            for (item in pending.values) pendingArray.put(encodeItem(item))
            val snapArray = JSONArray()
            for (snap in snapshots.values) snapArray.put(encodeSnapshot(snap))
            val deletedArray = JSONArray()
            for ((id, deletion) in deletions) deletedArray.put(JSONObject().put("media_id", id).put("pending", deletion.pending))
            root.put("pending", pendingArray).put("snapshots", snapArray).put("deletions", deletedArray).toString()
        }
        return runCatching {
            if (text.isEmpty()) {
                return@runCatching synchronized(stateLock) { active(owner, file) && (!file.exists() || file.delete()) }
            }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            synchronized(stateLock) {
                if (!active(owner, file)) {
                    tmp.delete()
                    return@runCatching false
                }
                check(tmp.renameTo(file)) { "无法替换进度文件" }
            }
            true
        }.onFailure { Log.w("MoovieSync", "无法保存播放进度队列", it) }.getOrDefault(false)
    }

    private suspend fun flushLocked(owner: String, file: File?) {
        if (!active(owner, file)) return
        try {
            // 删除优先。已发出的旧 POST 会在 DELETE 前结束；删除之后的新播放进度仍待上报。
            val deletes = diskLock.withLock { synchronized(stateLock) { deletions.filterValues { it.pending } } }
            for ((id, deletion) in deletes) {
                if (!active(owner, file)) return
                if (synchronized(stateLock) { deletions[id] !== deletion }) continue
                TvApi.removePosition(id, owner)
                synchronized(stateLock) {
                    if (active(owner, file)) {
                        // 让请求版本与删除确认处于同一个状态临界区。
                        PageCache.invalidateProgress(owner, id, removeResumeId = id)
                        if (deletions[id] === deletion) deletions[id] = Deletion(pending = false)
                    }
                }
                if (!persist(owner, file)) return
            }
            val items = synchronized(stateLock) { pending.values.toList() }
            for (item in items) {
                if (!active(owner, file)) return
                if (synchronized(stateLock) { pending[item.key] !== item || deletions[item.mediaId]?.pending == true }) continue
                TvApi.savePosition(item.mediaId, item.season, item.episode, item.position, item.duration, item.completed, item.at, owner)
                synchronized(stateLock) {
                    if (active(owner, file) && pending[item.key] === item) pending.remove(item.key)
                }
                if (!persist(owner, file)) return
            }
        } catch (_: SignedOutException) {
            // 等界面重新登录，已落盘的操作不会发给新的账号。
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 网络失败：待提交操作已经落盘，下次继续。
        }
    }

    private fun encodeItem(item: Item): JSONObject = JSONObject()
        .put("media_id", item.mediaId)
        .put("season", item.season)
        .put("episode", item.episode)
        .put("position", item.position)
        .put("duration", item.duration)
        .put("completed", item.completed)
        .put("at", item.at)

    private fun decodeItem(o: JSONObject): Item? {
        val mediaId = o.optLong("media_id")
        if (mediaId <= 0) return null
        return Item(
            mediaId = mediaId,
            season = o.optInt("season", 1).coerceAtLeast(1),
            episode = o.optInt("episode", 0),
            position = o.optDouble("position", 0.0),
            duration = o.optDouble("duration", 0.0),
            completed = o.optBoolean("completed", false),
            at = o.optLong("at", 0L),
        )
    }

    private fun encodeCard(card: Card): JSONObject = JSONObject()
        .put("id", card.id)
        .put("type", card.type)
        .put("title", card.title)
        .put("year", card.year)
        .put("poster", card.poster)
        .put("backdrop", card.backdrop)
        .put("rating", card.rating)
        .put("episodes", card.episodes)
        .put("summary", card.summary.take(400))
        .put("genres", JSONArray(card.genres))
        .put("badge", card.badge)
        .put("sub", card.sub)

    private fun decodeCard(o: JSONObject): Card? {
        val id = o.optLong("id")
        if (id <= 0) return null
        val genres = o.optJSONArray("genres")
        val genreList = if (genres == null) emptyList() else (0 until genres.length()).map { genres.optString(it) }.filter { it.isNotEmpty() }
        return Card(
            id = id,
            type = o.optString("type"),
            title = o.optString("title"),
            year = o.optInt("year"),
            poster = o.optString("poster"),
            backdrop = o.optString("backdrop"),
            rating = o.optDouble("rating", 0.0),
            episodes = o.optInt("episodes"),
            summary = o.optString("summary"),
            genres = genreList,
            badge = o.optString("badge"),
            sub = o.optString("sub"),
        )
    }

    private fun encodeSnapshot(snap: Snapshot): JSONObject = JSONObject()
        .put("card", encodeCard(snap.card))
        .put("season", snap.season)
        .put("episode", snap.episode)
        .put("position", snap.position)
        .put("duration", snap.duration)
        .put("completed", snap.completed)
        .put("at", snap.at)
        .put("still", snap.still)

    private fun decodeSnapshot(o: JSONObject): Snapshot? {
        val card = o.optJSONObject("card")?.let(::decodeCard) ?: return null
        return Snapshot(
            card = card,
            season = o.optInt("season", 1).coerceAtLeast(1),
            episode = o.optInt("episode", 0),
            position = o.optDouble("position", 0.0),
            duration = o.optDouble("duration", 0.0),
            completed = o.optBoolean("completed", false),
            at = o.optLong("at", 0L),
            still = o.optString("still"),
        )
    }
}
