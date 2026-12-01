package com.moovie.tv.net

import android.content.Context
import com.moovie.tv.BuildConfig
import com.moovie.tv.R
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.security.Security
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager

/** 全 App 唯一的 OkHttp：接口、图片（Glide）、视频分片（Media3）都用它。 */
object Net {
    lateinit var client: OkHttpClient
        private set

    /** 自检页上显示：TLS 用的是什么实现。 */
    var tlsProvider: String = ""
        private set

    private val siteHost = BuildConfig.SITE_URL.toHttpUrlOrNull()?.host

    const val USER_AGENT = "Mozilla/5.0 (Linux; Android 6.0; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36 MoovieTV/0.1"

    // 网页播放使用浏览器自身的 UA；TV 播放请求统一用项目的桌面 Chrome UA。
    const val PLAYBACK_USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"

    fun init(context: Context) {
        // 系统信任库要在插入 Conscrypt 之前取，取到的才是系统自己的那份
        val system = Tls.systemTrustManager()
        val provider = try {
            Conscrypt.newProvider().also { Security.insertProviderAt(it, 1) }
        } catch (t: Throwable) {
            null // 极少数 ROM 上原生库加载失败：退回系统 TLS，自检页会显示出来
        }
        tlsProvider = if (provider != null) "Conscrypt ${Conscrypt.version()?.let { "${it.major()}.${it.minor()}.${it.patch()}" } ?: ""}" else "系统自带（Conscrypt 加载失败）"

        val bundled = Tls.bundledTrustManager(context, intArrayOf(R.raw.isrg_root_x1, R.raw.isrg_root_x2))
        val trust = CompositeTrustManager(system, bundled)
        val ssl = if (provider != null) SSLContext.getInstance("TLS", provider) else SSLContext.getInstance("TLS")
        ssl.init(null, arrayOf<TrustManager>(trust), null)

        client = OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trust)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .addInterceptor { chain ->
                val request = chain.request()
                val builder = request.newBuilder()
                if (request.header("User-Agent") == null) builder.header("User-Agent", USER_AGENT)
                // 发给影牛的请求带上版本号：后台据此看各版本还有多少台、补资料的功能有没有在跑
                if (request.url.host == siteHost) builder.header("X-Moovie-Version", BuildConfig.VERSION_NAME)
                chain.proceed(builder.build())
            }
            .build()
    }
}
