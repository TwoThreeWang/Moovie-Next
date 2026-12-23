package com.moovie.tv.net

import com.moovie.tv.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** 扫码配对用的两个接口（服务端见 internal/app/tv.go）。 */
object PairApi {
    private val JSON = "application/json; charset=utf-8".toMediaType()

    class Started(val code: String, val poll: String, val url: String, val expiresIn: Int, val wechat: Boolean = false)

    sealed class Claim {
        object Pending : Claim()
        object Scanned : Claim()
        object Expired : Claim()
        class Rejected(val message: String) : Claim()
        class Done(val token: String, val userName: String, val sealed: String) : Claim()
    }

    /** 开一个配对会话。key 是电视临时公钥（SPKI，base64），device 是给手机看的电视名称。 */
    suspend fun start(key: String, device: String): Started = withContext(Dispatchers.IO) {
        val body = JSONObject().put("key", key).put("device", device).toString().toRequestBody(JSON)
        val request = Request.Builder().url("${BuildConfig.SITE_URL}/api/tv/pair").post(body).build()
        Net.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            val o = JSONObject(response.body?.string().orEmpty())
            Started(o.getString("code"), o.getString("poll"), BuildConfig.SITE_URL + o.getString("path"), o.optInt("expires_in", 600))
        }
    }

    /** 轮询一次配对结果。 */
    suspend fun wechatAvailable(): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${BuildConfig.SITE_URL}/api/tv/login-options").build()
        runCatching { Net.client.newCall(request).execute().use { it.isSuccessful && JSONObject(it.body?.string().orEmpty()).optBoolean("wechat") } }.getOrDefault(false)
    }

    suspend fun startWechat(device: String): Started = withContext(Dispatchers.IO) {
        val body = JSONObject().put("device", device).toString().toRequestBody(JSON)
        val request = Request.Builder().url("${BuildConfig.SITE_URL}/api/tv/wechat/start").post(body).build()
        Net.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            val o = JSONObject(response.body?.string().orEmpty())
            Started(o.getString("code"), o.getString("poll"), o.getString("qr_url"), o.optInt("expires_in", 600), true)
        }
    }

    suspend fun claim(poll: String, wechat: Boolean = false): Claim = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${BuildConfig.SITE_URL}/api/tv/${if (wechat) "wechat" else "pair"}/claim")
            .header("Authorization", "Bearer $poll")
            .post(ByteArray(0).toRequestBody(null))
            .build()
        Net.client.newCall(request).execute().use { response ->
            when (response.code) {
                200 -> {
                    val o = JSONObject(response.body?.string().orEmpty())
                    Claim.Done(o.getString("token"), o.optJSONObject("user")?.optString("name").orEmpty(), o.optString("sealed"))
                }
                202 -> if (JSONObject(response.body?.string().orEmpty()).optString("status") == "scanned") Claim.Scanned else Claim.Pending
                410 -> Claim.Expired
                403 -> Claim.Rejected(JSONObject(response.body?.string().orEmpty()).optString("error", "账号无法登录"))
                else -> throw HttpStatusException(response.code)
            }
        }
    }
}
