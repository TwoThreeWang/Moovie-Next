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
        token = prefs.getString("token", "") ?: ""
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
