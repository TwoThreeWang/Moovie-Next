package com.moovie.tv

import android.app.Application
import com.bumptech.glide.Glide
import com.bumptech.glide.GlideBuilder
import com.bumptech.glide.integration.okhttp3.OkHttpUrlLoader
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.cache.InternalCacheDiskCacheFactory
import com.bumptech.glide.load.engine.cache.LruResourceCache
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.request.RequestOptions
import com.moovie.tv.metrics.Metrics
import com.moovie.tv.net.Net
import java.io.InputStream

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // 顺序要紧：先装好 TLS（Conscrypt + 内置根证书），再让 Glide 用同一个 OkHttp
        Net.init(this)
        initGlide()
        Metrics.start(this)
    }

    private fun initGlide() {
        // 老盒子内存小：内存缓存 16 MB、磁盘缓存 100 MB，默认解码成 RGB_565（每像素 2 字节）
        val builder = GlideBuilder()
            .setMemoryCache(LruResourceCache(16L * 1024 * 1024))
            .setDiskCache(InternalCacheDiskCacheFactory(this, 100L * 1024 * 1024))
            .setDefaultRequestOptions(RequestOptions().format(DecodeFormat.PREFER_RGB_565).disallowHardwareConfig())
        @Suppress("VisibleForTests")
        Glide.init(this, builder)
        // 图片也走同一个 OkHttp，否则 Android 6 上封面图会单独报证书错误
        Glide.get(this).registry.replace(GlideUrl::class.java, InputStream::class.java, OkHttpUrlLoader.Factory(Net.client))
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Glide.get(this).trimMemory(level)
    }
}
