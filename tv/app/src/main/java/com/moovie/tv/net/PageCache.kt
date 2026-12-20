package com.moovie.tv.net

import android.content.Context
import com.moovie.tv.BuildConfig
import com.moovie.tv.data.Account
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 首页分区落盘；搜索、详情只保存在内存中。退出后旧请求无法写回新会话。 */
internal object PageCache {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val RESUME_KEY = "home-resume"
    private const val STALE_RESUME_KEY = "home-resume-stale"
    private data class Entry(val at: Long, val raw: String)
    private val memory = LinkedHashMap<String, Entry>(32, 0.75f, true)
    private var bytes = 0
    @Volatile var progressVersion = 0L
        private set
    @Volatile private var removeVersion = 0L
    @Volatile private var resumeInvalid = false
    private val revisions = mutableMapOf<String, Long>()
    private var revisionSequence = 0L
    private val pendingDiskRemovals = mutableSetOf<Long>()
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val disk = Mutex()
    @Volatile private var folder: File? = null

    @Synchronized fun reset(context: Context, token: String) {
        clearMemory()
        revisions.clear()
        pendingDiskRemovals.clear()
        progressVersion++
        removeVersion++
        resumeInvalid = false
        val root = File(context.cacheDir, "tv-pages-v1")
        folder = if (token.isBlank()) null else File(root, (BuildConfig.SITE_URL + "|" + token).encodeUtf8().sha256().hex())
        io.launch {
            disk.withLock {
                root.listFiles()?.forEach { candidate ->
                    synchronized(this@PageCache) {
                        if (candidate != folder) candidate.deleteRecursively()
                    }
                }
            }
        }
    }

    @Synchronized fun clearMemory() {
        memory.clear()
        bytes = 0
    }

    suspend fun clearPages() = withContext(Dispatchers.IO) {
        disk.withLock {
            val dir = synchronized(this@PageCache) {
                clearMemory()
                revisions.clear()
                progressVersion++
                removeVersion++
                resumeInvalid = true
                pendingDiskRemovals.clear()
                folder
            }
            if (dir != null && !dir.deleteRecursively()) error("无法清除页面缓存")
            Unit
        }
    }

    @Synchronized private fun removeMemory(key: String): Entry? =
        memory.remove(key)?.also { bytes -= it.raw.length * 2 }

    @Synchronized private fun put(owner: String, key: String, entry: Entry) {
        if (owner.isEmpty() || owner != Account.token || entry.raw.length > MAX_BYTES / 4) return
        bytes -= (memory.put(key, entry)?.raw?.length ?: 0) * 2
        bytes += entry.raw.length * 2
        while (memory.size > 48 || bytes > MAX_BYTES) {
            bytes -= memory.remove(memory.keys.first())!!.raw.length * 2
        }
    }

    /** 继续观看在 IO 线程等待实际写盘，其余首页分区仍异步保存。 */
    suspend fun save(owner: String, key: String, value: String, version: Long = progressVersion): Boolean {
        val (dir, revision) = synchronized(this@PageCache) {
            // 保存进度前发出的 GET 即便晚到，也不能把旧进度写回。
            if (version != progressVersion && (key == RESUME_KEY || key.startsWith("media-"))) return false
            val currentFolder = folder ?: return false
            if (owner != Account.token || value.length > MAX_BYTES / 4) return false
            put(owner, key, Entry(System.currentTimeMillis(), value))
            if (key == RESUME_KEY) removeMemory(STALE_RESUME_KEY)
            if (!key.startsWith("home-")) return false
            currentFolder to nextRevision(key)
        }
        if (key == RESUME_KEY) return withContext(Dispatchers.IO) { write(owner, key, value, version, dir, revision) }
        io.launch { write(owner, key, value, version, dir, revision) }
        return false
    }

    private suspend fun write(owner: String, key: String, value: String, version: Long, dir: File, revision: Long): Boolean = disk.withLock {
        if (dir !== folder || owner != Account.token || !current(key, revision)) return@withLock false
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "$key.tmp")
            tmp.writeText(value)
            synchronized(this@PageCache) {
                if (dir !== folder || owner != Account.token || !current(key, revision) ||
                    (key == RESUME_KEY && version != progressVersion)) {
                    tmp.delete()
                    return@synchronized false
                }
                if (!tmp.renameTo(File(dir, key))) return@synchronized false
                if (key == RESUME_KEY) {
                    File(dir, STALE_RESUME_KEY).delete()
                    resumeInvalid = false
                    pendingDiskRemovals.clear()
                }
                true
            }
        }.getOrDefault(false)
    }

    private fun nextRevision(key: String) = (++revisionSequence).also { revisions[key] = it }
    @Synchronized private fun current(key: String, revision: Long) = revisions[key] == revision

    private fun filterContinue(raw: String, removeIds: Set<Long>): String {
        if (removeIds.isEmpty()) return raw
        return runCatching {
            val root = JSONObject(raw)
            val list = root.optJSONArray("continue") ?: return raw
            val filtered = JSONArray()
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                if (item.optLong("id") !in removeIds) filtered.put(item)
            }
            root.put("continue", filtered).toString()
        }.getOrDefault(raw)
    }

    @Synchronized fun invalidateProgress(owner: String, id: Long, removeResumeId: Long = 0L) {
        if (owner != Account.token) return
        progressVersion++
        if (removeResumeId > 0) {
            removeVersion++
            pendingDiskRemovals.add(removeResumeId)
        }
        resumeInvalid = true // 删除磁盘文件之前，内存未命中也不能回读旧的“新鲜”缓存。
        removeMemory("media-$id")
        val previous = removeMemory(RESUME_KEY)
        if (previous != null) {
            val kept = if (removeResumeId > 0) previous.copy(raw = filterContinue(previous.raw, setOf(removeResumeId))) else previous
            put(owner, STALE_RESUME_KEY, kept)
        } else if (removeResumeId > 0) {
            memory[STALE_RESUME_KEY]?.let { stale ->
                put(owner, STALE_RESUME_KEY, stale.copy(raw = filterContinue(stale.raw, setOf(removeResumeId))))
            }
        }
        val dir = folder ?: return
        val revision = nextRevision(RESUME_KEY)
        io.launch {
            disk.withLock {
                val removed = synchronized(this@PageCache) {
                    if (!current(RESUME_KEY, revision) || dir !== folder) return@withLock
                    pendingDiskRemovals.toSet()
                }
                runCatching {
                    val fresh = File(dir, RESUME_KEY)
                    val stale = File(dir, STALE_RESUME_KEY)
                    val source = when {
                        fresh.exists() -> fresh
                        removed.isNotEmpty() && stale.exists() -> stale
                        else -> null
                    }
                    if (source != null) {
                        if (removed.isNotEmpty()) {
                            val updated = filterContinue(source.readText(), removed)
                            val tmp = File(dir, "$STALE_RESUME_KEY.tmp")
                            tmp.writeText(updated)
                            tmp.renameTo(stale)
                        } else if (source === fresh) {
                            stale.delete()
                            fresh.renameTo(stale)
                        }
                    }
                    fresh.delete()
                }
            }
        }
    }

    suspend fun read(key: String, ttl: Long, allowStale: Boolean = false): String? = withContext(Dispatchers.IO) {
        val version = progressVersion
        val deletedVersion = removeVersion
        val owner = Account.token
        val dir = folder ?: return@withContext null
        val entry = synchronized(this@PageCache) {
            memory[key] ?: if (allowStale && key == RESUME_KEY) memory[STALE_RESUME_KEY] else null
        } ?: if (key.startsWith("home-")) disk.withLock {
            runCatching {
                val readFile = { name: String ->
                    val file = File(dir, name)
                    if (file.length() in 1..MAX_BYTES.toLong()) Entry(file.lastModified(), file.readText()) else null
                }
                when {
                    key == RESUME_KEY && !resumeInvalid -> readFile(key) ?: if (allowStale) readFile(STALE_RESUME_KEY) else null
                    key == RESUME_KEY && allowStale -> readFile(STALE_RESUME_KEY) ?: readFile(key)
                    key == RESUME_KEY -> null
                    else -> readFile(key)
                }
            }.getOrNull()
        } else null
        val found = entry ?: return@withContext null
        if (!allowStale && version != progressVersion && (key == RESUME_KEY || key.startsWith("media-"))) return@withContext null
        // 并发删除了继续观看项时，即使是过期兜底读也不返回旧快照，避免已删条目复活。
        if (key == RESUME_KEY && deletedVersion != removeVersion) return@withContext null
        if (owner != Account.token || dir !== folder) return@withContext null
        if (!allowStale && System.currentTimeMillis() - found.at !in 0..ttl) return@withContext null
        if (key == RESUME_KEY) synchronized(this@PageCache) {
            if (deletedVersion != removeVersion || owner != Account.token || dir !== folder) return@withContext null
            filterContinue(found.raw, pendingDiskRemovals)
        } else found.raw
    }
}
