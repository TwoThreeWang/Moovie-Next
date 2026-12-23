package com.moovie.tv.data

import android.content.Context
import android.content.SharedPreferences
import com.moovie.tv.net.TvApi
import com.moovie.tv.net.HttpStatusException
import com.moovie.tv.net.SignedOutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.security.MessageDigest

/** Same record identity, seconds, episode numbers and version protocol as the web account history. */
object PrivateHistory {
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val VERSION = "version"

    private fun hash(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    fun type(vod: Vod) = vod.kind.ifEmpty { if ((vod.lines.firstOrNull()?.episodes?.size ?: 0) > 1) "series" else "movie" }
    fun id(vod: Vod) = hash("${Match.normalizeTitle(vod.name)}|${vod.year}|${type(vod)}")

    private fun prefs(context: Context, owner: String): SharedPreferences =
        context.getSharedPreferences("private_history_${hash(owner)}", Context.MODE_PRIVATE)

    private fun record(prefs: SharedPreferences, rid: String): JSONObject? =
        prefs.getString(rid, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun write(prefs: SharedPreferences, rid: String, data: JSONObject?, version: Long, dirty: Boolean) {
        prefs.edit().putString(rid, JSONObject().put("data", data ?: JSONObject.NULL)
            .put("version", version).put("dirty", dirty).toString()).apply()
    }

    @Synchronized fun save(context: Context, vod: Vod, r: Resume): Boolean {
        val owner = Account.token
        if (owner.isEmpty()) return false
        val prefs = prefs(context, owner)
        val rid = id(vod)
        val old = record(prefs, rid)
        if ((old?.optJSONObject("data")?.optLong("at") ?: 0L) > r.at) return false
        val line = vod.lines.getOrNull(r.line) ?: return false
        val ep = if (type(vod) == "movie") 1 else Match.numberEpisodes(line.episodes.map { it.label }).getOrElse(r.episode) { r.episode + 1 }
        val data = JSONObject().put("title", vod.name).put("year", vod.year).put("type", type(vod))
            .put("pic", vod.pic).put("source", vod.source.key).put("vodId", vod.id).put("line", line.name)
            .put("ep", ep).put("pos", r.positionMs / 1000.0).put("dur", r.durationMs / 1000.0)
            .put("done", r.durationMs > 0 && r.positionMs.toDouble() / r.durationMs > 0.93).put("at", r.at)
        write(prefs, rid, data, old?.optLong("version") ?: 0L, true)
        flush(context)
        return true
    }

    @Synchronized fun remove(context: Context, rid: String) {
        val owner = Account.token
        if (owner.isEmpty()) return
        val prefs = prefs(context, owner)
        val old = record(prefs, rid) ?: return
        write(prefs, rid, null, old.optLong("version"), true)
        flush(context)
    }

    private fun flush(context: Context) {
        val app = context.applicationContext
        scope.launch { sync(app) }
    }

    @Synchronized fun recent(context: Context, includeCompleted: Boolean = false): List<Resume> {
        val owner = Account.token
        if (owner.isEmpty()) return emptyList()
        val prefs = prefs(context, owner)
        return prefs.all.keys.filter { it != VERSION }.mapNotNull { rid ->
            val data = record(prefs, rid)?.optJSONObject("data") ?: return@mapNotNull null
            if (!includeCompleted && data.optBoolean("done")) return@mapNotNull null
            resume(rid, data)
        }.sortedByDescending { it.at }.let { if (includeCompleted) it else it.take(12) }
    }

    private fun resume(rid: String, data: JSONObject): Resume {
        val number = data.optInt("ep", 1).coerceAtLeast(1)
        return Resume(data.optString("source"), data.optString("vodId"), data.optString("title"), data.optString("pic"),
            0, number - 1, if (data.optString("type") == "movie") "电影" else "第 $number 集",
            (data.optDouble("pos", 0.0) * 1000).toLong(), (data.optDouble("dur", 0.0) * 1000).toLong(),
            data.optLong("at"), rid)
    }

    /** Map the shared episode number and line name back to the current source's indices. */
    @Synchronized fun get(context: Context, vod: Vod): Resume? {
        val owner = Account.token
        if (owner.isEmpty()) return null
        val rid = id(vod)
        val data = record(prefs(context, owner), rid)?.optJSONObject("data") ?: return null
        val number = data.optInt("ep", 1)
        val preferred = vod.lines.indexOfFirst { it.name == data.optString("line") }
        val candidates = vod.lines.indices.sortedBy { if (it == preferred) 0 else 1 }
        for (index in candidates) {
            val line = vod.lines[index]
            val episode = if (type(vod) == "movie") 0 else Match.numberEpisodes(line.episodes.map { it.label }).indexOf(number)
            if (episode in line.episodes.indices) return resume(rid, data).copy(sourceKey = vod.source.key, vodId = vod.id,
                line = index, episode = episode, episodeLabel = line.episodes[episode].label,
                positionMs = if (data.optBoolean("done")) 0 else (data.optDouble("pos", 0.0) * 1000).toLong())
        }
        return null
    }

    /** Import only records that can be resolved to a current source and a valid episode. */
    suspend fun importLegacy(context: Context): Int {
        val owner = Account.token
        if (owner.isEmpty()) return 0
        sync(context)
        var imported = 0
        for (old in Progress.legacyRecords(context)) {
            if (Account.token != owner) break
            val source = Config.source(old.sourceKey) ?: continue
            val vod = try { Repo.detail(source, old.vodId) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null } ?: continue
            if (Account.token != owner) break
            val line = vod.lines.getOrNull(old.line) ?: continue
            if (old.episode !in line.episodes.indices) continue
            val current = synchronized(this) { record(prefs(context, owner), id(vod)) }
            // A newer record or a synchronized deletion takes precedence over old device-only history.
            if (current != null && (current.optJSONObject("data") == null || current.optJSONObject("data")!!.optLong("at") >= old.at)) continue
            if (save(context, vod, old)) imported++
        }
        sync(context)
        return imported
    }

    /** Recover the original source or an exact matching work on another configured source. */
    suspend fun resolve(context: Context, item: Resume): Resume? {
        val original = Config.source(item.sourceKey)?.let { source ->
            try { Repo.detail(source, item.vodId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
        if (original != null) get(context, original)?.let { return it }
        val list = Config.current?.sources.orEmpty()
        val matches = coroutineScope {
            list.map { source -> async {
                try { Repo.search(source, item.name, 10_000).firstOrNull { id(it) == item.rid } }
                catch (e: kotlinx.coroutines.TimeoutCancellationException) { null }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            } }.awaitAll()
        }
        for (vod in matches.filterNotNull()) {
            val resumed = get(context, vod) ?: continue
            Repo.remember(vod)
            return resumed
        }
        return null
    }

    /** Pull first, reconcile dirty rows, then send them. Network failures leave durable pending records. */
    suspend fun sync(context: Context) = lock.withLock {
        val owner = Account.token
        if (owner.isEmpty()) return@withLock
        val prefs = prefs(context, owner)
        try {
            var since = prefs.getLong(VERSION, 0)
            while (true) {
                val page = TvApi.privateHistory(since, owner)
                if (Account.token != owner) return@withLock
                val items = page.getJSONArray("items")
                synchronized(this) {
                    for (i in 0 until items.length()) {
                        val item = items.getJSONObject(i)
                        val rid = item.getString("rid")
                        val version = item.getLong("version")
                        reconcile(prefs, rid, version, item.optJSONObject("data"))
                    }
                    prefs.edit().putLong(VERSION, page.getLong("version")).apply()
                }
                val next = page.getLong("version")
                if (items.length() < 500 || next <= since) break
                since = next
            }
            for (rid in prefs.all.keys.filter { it != VERSION }) {
                if (Account.token != owner) break
                try {
                    push(prefs, rid, owner)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SignedOutException) {
                    break
                } catch (_: Exception) {
                    // Keep this record pending; a failure must not block other works.
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* retry on next progress save or home refresh */ }
    }

    /** Merge a server row using the same policy for pull and optimistic-write conflicts. */
    @Synchronized private fun reconcile(prefs: SharedPreferences, rid: String, version: Long, remote: JSONObject?) {
        val local = record(prefs, rid)
        if (local != null && local.optLong("version") >= version) return
        val localData = local?.optJSONObject("data")
        val keep = local?.optBoolean("dirty") == true && remote != null &&
            (localData == null || localData.optLong("at") >= remote.optLong("at"))
        write(prefs, rid, if (keep) localData else remote, version, keep)
    }

    private suspend fun push(prefs: SharedPreferences, rid: String, owner: String) {
        // Retry one time with the latest version. A second conflict remains queued.
        repeat(2) {
            if (Account.token != owner) return
            val pending = synchronized(this) { record(prefs, rid) } ?: return
            if (!pending.optBoolean("dirty")) return
            try {
                val version = TvApi.savePrivateHistory(rid, pending.optJSONObject("data"), pending.optLong("version"), owner)
                synchronized(this) {
                    val latest = record(prefs, rid) ?: return@synchronized
                    val unchanged = latest.toString() == pending.toString()
                    write(prefs, rid, latest.optJSONObject("data"), version, !unchanged)
                }
                return
            } catch (e: HttpStatusException) {
                if (e.code != 409) throw e
                val current = e.responseBody?.let { JSONObject(it).optJSONObject("current") } ?: return
                val version = current.optLong("version")
                // An account awaiting migration returns an empty conflict, not a row.
                if (current.optString("rid") != rid || version <= pending.optLong("version")) return
                reconcile(prefs, rid, version, current.optJSONObject("data"))
            }
        }
    }

}
