package com.moovie.tv.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 扫码配对后保存在本机的账号：电视凭证、用户名，以及手机交来的播放源订阅。
 * 存在 App 私有目录的 SharedPreferences 里（别的 App 读不到）；退出登录时一起清掉。
 */
object Account {
    private const val PREFS = "account"
    private val subscriptionLock = Mutex()

    @Volatile var token: String = ""
        private set
    @Volatile var userName: String = ""
        private set
    @Volatile var subscription: String = ""
        private set
    @Volatile var sources: List<Source> = emptyList()
        private set

    val signedIn get() = token.isNotEmpty()

    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = token
        token = prefs.getString("token", "") ?: ""
        if (previous != token || !signedIn) {
            com.moovie.tv.net.PageCache.reset(context, token)
            Sync.reset(context, token)
            Repo.clear()
            Finder.clear()
        }
        userName = prefs.getString("user_name", "") ?: ""
        subscription = prefs.getString("subscription", "") ?: ""
        sources = parseSources(prefs.getString("sources", "") ?: "")
    }

    /** 配对成功：保存凭证和解开的订阅配置（payload 为空表示手机上还没有订阅）。 */
    fun save(context: Context, token: String, userName: String, payload: String) {
        val config = payload.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
        val list = config?.optJSONArray("sources") ?: JSONArray()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("token", token)
            .putString("user_name", userName)
            .putString("subscription", config?.optString("subscription").orEmpty())
            .putString("sources", list.toString())
            .remove("refreshed_at")
            .apply()
        load(context)
    }

    /** 查询账号订阅，地址变化时立即更新，内容每六小时刷新。旧账号尚未迁移时保留本机订阅。 */
    suspend fun refreshSubscription(context: Context, force: Boolean = false): Boolean = subscriptionLock.withLock {
        refreshSubscriptionLocked(context, force)
    }

    private suspend fun refreshSubscriptionLocked(context: Context, force: Boolean): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val owner = token
        if (!signedIn) return false
        // The server explicitly distinguishes a legacy account from a cleared subscription.
        val remote = runCatching { com.moovie.tv.net.TvApi.me() }.getOrNull()
        if (owner != token) return false
        val managed = remote?.optBoolean("subscription_migrated", false) == true
        val url = if (managed) remote?.optString("subscription").orEmpty() else subscription
        if (managed && url.isEmpty()) {
            val changed = subscription.isNotEmpty() || sources.isNotEmpty()
            prefs.edit().putString("subscription", "").putString("sources", "[]").remove("refreshed_at").apply()
            subscription = ""
            sources = emptyList()
            if (changed) { Repo.clear(); Finder.clear() }
            return changed
        }
        if (url.isEmpty()) return false
        val changedAddress = url != subscription
        if (!force && !changedAddress && System.currentTimeMillis() - prefs.getLong("refreshed_at", 0) < 6 * 3600 * 1000L) return false
        val response = try {
            com.moovie.tv.net.TvApi.readSubscription(url, force, owner)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        if (owner != token) return false
        val list = parseSources(response.optJSONArray("sources")?.toString().orEmpty())
        if (list.isEmpty()) return false
        val json = JSONArray()
        list.forEach { json.put(JSONObject().put("key", it.key).put("name", it.name).put("api", it.api)) }
        prefs.edit().putString("subscription", url).putString("sources", json.toString()).putLong("refreshed_at", System.currentTimeMillis()).apply()
        subscription = url
        if (changedAddress || sources != list) { Repo.clear(); Finder.clear() }
        sources = list
        return true
    }

    /** 上次读订阅的时间（毫秒，没读过为 0）。 */
    fun refreshedAt(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("refreshed_at", 0)

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        load(context)
    }

    /** 和网页端的源列表同一个结构：{key, name, api}，网页端已经校验过，这里只挑出能用的。 */
    private fun parseSources(text: String): List<Source> {
        val list = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<Source>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val api = o.optString("api").trim()
            if (!api.startsWith("http://") && !api.startsWith("https://")) continue
            val key = o.optString("key").trim().ifEmpty { api.hashCode().toUInt().toString(16) }
            out += Source(key, o.optString("name").trim().ifEmpty { key }, api)
        }
        return out
    }
}
