package com.moovie.tv.data

import com.moovie.tv.net.HttpStatusException
import com.moovie.tv.net.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

object Repo {
    private val cache = ConcurrentHashMap<String, Vod>()

    fun cached(key: String): Vod? = cache[key]

    /** 搜索结果里已经带着完整的播放列表，记下来，起播时不用再请求一次。 */
    fun remember(vod: Vod) { cache[vod.key] = vod }

    suspend fun latest(source: Source): List<Vod> = withContext(Dispatchers.IO) {
        val url = Cms.latestUrl(source.api) ?: throw IOException("接口地址不对：${source.api}")
        Cms.parse(source, get(url)).onEach { cache[it.key] = it }
    }

    suspend fun detail(source: Source, id: String): Vod? {
        cache["${source.key}:$id"]?.let { return it }
        return withContext(Dispatchers.IO) {
            val url = Cms.detailUrl(source.api, id) ?: return@withContext null
            Cms.parse(source, get(url)).firstOrNull()?.also { cache[it.key] = it }
        }
    }

    fun get(url: HttpUrl): String {
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        Net.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            return response.body?.string() ?: ""
        }
    }
}
