package com.moovie.tv.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.content.FileProvider
import com.moovie.tv.BuildConfig
import com.moovie.tv.net.HttpStatusException
import com.moovie.tv.net.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * 自动更新（服务端见 internal/app/tv_update.go）：盒子上一般没有应用商店。
 * 检查新版本 → 下载安装包 → 核对 SHA-256 → 调起系统安装器。版本号低于 min_version_code 时必须升级才能继续用。
 */
object Updater {
    private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L
    private val checkLock = Mutex()
    @Volatile private var lastCheckedAt: Long? = null

    fun nextCheckDelay(): Long = lastCheckedAt?.let {
        (CHECK_INTERVAL_MS - (SystemClock.elapsedRealtime() - it)).coerceAtLeast(0L)
    } ?: 0L

    /** 最近一次查到的版本信息，用来在菜单栏提示有更新。 */
    @Volatile var latest: Release? = null
    @Volatile private var pendingPrompt: Release? = null

    /** 播放中先记住普通更新，返回其他页面再提示；强制更新始终有效。 */
    fun takeUpdatePrompt(allowOptional: Boolean): Release? {
        val release = latest?.takeIf { it.required && it.newer } ?: pendingPrompt?.takeIf { allowOptional } ?: return null
        pendingPrompt = null
        return release
    }

    data class Release(val versionCode: Int, val versionName: String, val apkUrl: String, val sha256: String, val minVersionCode: Int, val notes: String) {
        val newer get() = versionCode > BuildConfig.VERSION_CODE
        val required get() = BuildConfig.VERSION_CODE < minVersionCode
    }

    /** 自动检查每六小时一次（连接失败也计入）；手动检查不受间隔限制。 */
    suspend fun check(automatic: Boolean = false): Release? = checkLock.withLock {
        if (automatic && nextCheckDelay() > 0) return@withLock null
        lastCheckedAt = SystemClock.elapsedRealtime()
        withContext(Dispatchers.IO) {
            runCatching {
                Net.client.newCall(Request.Builder().url(BuildConfig.SITE_URL + "/api/tv/version").build()).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    val o = JSONObject(r.body?.string().orEmpty())
                    if (o.optInt("version_code") <= 0) {
                        latest = null
                        pendingPrompt = null
                        return@use null
                    }
                    Release(o.optInt("version_code"), o.optString("version_name"), o.optString("apk_url"), o.optString("sha256").lowercase(),
                        o.optInt("min_version_code"), o.optString("notes")).also {
                        latest = it
                        pendingPrompt = it.takeIf { release -> automatic && release.newer }
                    }
                }
            }.getOrNull()
        }
    }

    /** 下载并核对安装包，onProgress 报百分比（0～100，不知道总大小时为 -1）。核对不上抛异常。 */
    suspend fun download(context: Context, release: Release, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        // Android 7 起用 FileProvider 交给安装器；6 的安装器只认 file://，要放在它读得到的外部目录
        val dir = if (Build.VERSION.SDK_INT >= 24) File(context.cacheDir, "update") else (context.externalCacheDir ?: context.cacheDir)
        dir.mkdirs()
        val file = File(dir, "moovie-tv.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        Net.client.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { r ->
            if (!r.isSuccessful) throw HttpStatusException(r.code)
            val body = r.body ?: throw IOException("安装包是空的")
            val total = body.contentLength()
            var done = 0L
            var last = -2
            file.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else -1
                        if (pct != last) { last = pct; withContext(Dispatchers.Main) { onProgress(pct) } }
                    }
                }
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        if (hex != release.sha256) { file.delete(); throw IOException("安装包校验不对（可能下载不完整），请重试") }
        if (Build.VERSION.SDK_INT < 24) file.setReadable(true, false)
        file
    }

    /** Android 8 起要用户允许这个 App 安装应用；没允许时返回去设置页的 Intent。 */
    fun permissionIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()) return null
        return Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))
    }

    fun installIntent(context: Context, file: File): Intent {
        val uri = if (Build.VERSION.SDK_INT >= 24) FileProvider.getUriForFile(context, context.packageName + ".files", file) else Uri.fromFile(file)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
