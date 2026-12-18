package com.moovie.tv

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.bumptech.glide.Glide
import com.bumptech.glide.GlideBuilder
import com.bumptech.glide.integration.okhttp3.OkHttpUrlLoader
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.cache.InternalCacheDiskCacheFactory
import com.bumptech.glide.load.engine.cache.LruResourceCache
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.request.RequestOptions
import com.moovie.tv.data.Account
import com.moovie.tv.data.Collector
import com.moovie.tv.metrics.Metrics
import com.moovie.tv.net.Net
import java.io.InputStream

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // 顺序要紧：先装好 TLS（Conscrypt + 内置根证书），再让 Glide 用同一个 OkHttp
        DeviceProfile.init(this)
        Net.init(this)
        initGlide()
        // 实机验证用的指标（内存、按键响应写 CSV）：只在开发版里记
        if (BuildConfig.DEV_TOOLS) Metrics.start(this)
        // 补全豆瓣资料只在 App 开在前台时做：数一下有几个页面在前台
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) = Collector.onStart()
            override fun onActivityStopped(activity: Activity) = Collector.onStop()
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        Account.load(this)
        Collector.start(this)
    }

    private fun initGlide() {
        // 老盒子内存小：内存缓存按设备分档、磁盘缓存 100 MB，默认解码成 RGB_565（每像素 2 字节）
        val builder = GlideBuilder()
            .setMemoryCache(LruResourceCache(DeviceProfile.current.cacheMb * 1024L * 1024))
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
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            com.moovie.tv.net.PageCache.clearMemory()
            com.moovie.tv.data.Repo.trim()
        }
    }
}
