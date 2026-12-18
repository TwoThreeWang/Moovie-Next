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
import java.io.File

/** 首页分区落盘；搜索、详情只保存在内存中。退出后旧请求无法写回新会话。 */
internal object PageCache {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private data class Entry(val at: Long, val raw: String)
    private val memory = LinkedHashMap<String, Entry>(32, 0.75f, true)
    private var bytes = 0
    @Volatile var progressVersion = 0L
        private set
    @Volatile private var resumeInvalid = false
    private val revisions = mutableMapOf<String, Long>()
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val disk = Mutex()
    @Volatile private var folder: File? = null

    @Synchronized fun reset(context: Context, token: String) {
        clearMemory()
        revisions.clear()
        progressVersion++
        resumeInvalid = false
        val root = File(context.cacheDir, "tv-pages-v1")
        folder = if (token.isBlank()) null else File(root, (BuildConfig.SITE_URL + "|" + token).encodeUtf8().sha256().hex())
        io.launch {
            disk.withLock {
                root.listFiles()?.filter { it != folder }?.forEach { it.deleteRecursively() }
            }
        }
    }

    @Synchronized fun clearMemory() {
        memory.clear()
        bytes = 0
    }

    @Synchronized private fun put(owner: String, key: String, entry: Entry) {
        if (owner.isEmpty() || owner != Account.token || entry.raw.length > MAX_BYTES / 4) return
        bytes -= (memory.put(key, entry)?.raw?.length ?: 0) * 2
        bytes += entry.raw.length * 2
        while (memory.size > 48 || bytes > MAX_BYTES) {
            bytes -= memory.remove(memory.keys.first())!!.raw.length * 2
        }
    }

    @Synchronized fun save(owner: String, key: String, value: String, version: Long = progressVersion) {
        // 保存进度前发出的 GET 即便晚到，也不能把旧进度写回。
        if (version != progressVersion && (key == "home-resume" || key.startsWith("media-"))) return
        val dir = folder ?: return
        if (owner != Account.token || value.length > MAX_BYTES / 4) return
        put(owner, key, Entry(System.currentTimeMillis(), value))
        if (!key.startsWith("home-")) return
        val revision = nextRevision(key)
        io.launch {
            disk.withLock {
                if (dir != folder || owner != Account.token || !current(key, revision)) return@withLock
                runCatching {
                    dir.mkdirs()
                    val tmp = File(dir, "$key.tmp")
                    tmp.writeText(value)
                    if (tmp.renameTo(File(dir, key)) && key == "home-resume") synchronized(this@PageCache) {
                        if (dir == folder && current(key, revision)) resumeInvalid = false
                    }
                }
            }
        }
    }

    private fun nextRevision(key: String) = ((revisions[key] ?: 0L) + 1).also { revisions[key] = it }
    @Synchronized private fun current(key: String, revision: Long) = revisions[key] == revision

    @Synchronized fun invalidateProgress(owner: String, id: Long) {
        if (owner != Account.token) return
        progressVersion++
        resumeInvalid = true // 删除磁盘文件之前，内存未命中也不能回读旧文件。
        val key = "home-resume"
        for (k in listOf(key, "media-$id")) bytes -= (memory.remove(k)?.raw?.length ?: 0) * 2
        val dir = folder ?: return
        val revision = nextRevision(key)
        io.launch {
            disk.withLock {
                if (current(key, revision) && dir == folder) File(dir, key).delete()
            }
        }
    }

    suspend fun read(key: String, ttl: Long): String? = withContext(Dispatchers.IO) {
        val version = progressVersion
        val owner = Account.token
        val dir = folder ?: return@withContext null
        val entry = synchronized(this@PageCache) { memory[key] }
            ?: if (key.startsWith("home-") && !(key == "home-resume" && resumeInvalid)) disk.withLock {
                runCatching {
                    val file = File(dir, key)
                    if (file.length() !in 1..MAX_BYTES.toLong()) return@runCatching null
                    Entry(file.lastModified(), file.readText())
                }.getOrNull()
            } else null
        if (version != progressVersion && (key == "home-resume" || key.startsWith("media-"))) return@withContext null
        entry?.takeIf { owner == Account.token && dir == folder && System.currentTimeMillis() - it.at in 0..ttl }?.raw
    }
}
