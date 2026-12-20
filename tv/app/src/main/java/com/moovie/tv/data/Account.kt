package com.moovie.tv.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 扫码配对后保存在本机的账号：电视凭证、用户名，以及手机交来的播放源订阅。
 * 存在 App 私有目录的 SharedPreferences 里（别的 App 读不到）；退出登录时一起清掉。
 */
object Account {
    private const val PREFS = "account"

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
            .apply()
        load(context)
    }

    /**
     * 每 6 小时自己重新读一次订阅地址，网页上改了订阅不用重新扫码（和网页端一样的周期）。
     * 只认标准的 JSON 订阅；读不到、格式不认识（比如 TVBox 配置）就继续用扫码时手机交来的那份。
     * force 为 true 时不管上次什么时候读的（「我的 → 播放源 → 立即更新」）。返回是否更新了。
     */
    suspend fun refreshSubscription(context: Context, force: Boolean = false): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val owner = token
        val url = subscription
        if (!signedIn || url.isEmpty()) return false
        if (!force && System.currentTimeMillis() - prefs.getLong("refreshed_at", 0) < 6 * 3600 * 1000L) return false
        prefs.edit().putLong("refreshed_at", System.currentTimeMillis()).apply()
        val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val request = okhttp3.Request.Builder().url(url).build()
                com.moovie.tv.net.Net.client.newCall(request).execute().use { if (it.isSuccessful) it.body?.string() else null }
            }.getOrNull()
        } ?: return false
        if (owner != token) return false
        val list = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Config.parseSources(text) }
        if (owner != token) return false
        if (list.isEmpty()) return false
        val json = JSONArray()
        list.forEach { json.put(JSONObject().put("key", it.key).put("name", it.name).put("api", it.api)) }
        prefs.edit().putString("sources", json.toString()).apply()
        if (sources != list) { Repo.clear(); Finder.clear() }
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
            out += Source(key, o.optString("name").trim().ifEmpty { key }.take(20), api)
        }
        return out
    }
}
