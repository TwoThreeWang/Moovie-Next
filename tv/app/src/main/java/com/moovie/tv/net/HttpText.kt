package com.moovie.tv.net

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resumeWithException

/** 请求和读响应体都在 OkHttp 线程中，切换关键词或关闭页面时立即释放连接。 */
internal suspend fun Call.readText(authenticated: Boolean = false): String = suspendCancellableCoroutine { result ->
    result.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { result.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) {
            result.resumeWith(runCatching {
                response.use {
                    if (authenticated && it.code == 401) throw SignedOutException()
                    if (!it.isSuccessful) throw HttpStatusException(it.code, if (it.code == 409) it.body?.string() else null)
                    it.body?.string().orEmpty()
                }
            })
        }
    })
}
