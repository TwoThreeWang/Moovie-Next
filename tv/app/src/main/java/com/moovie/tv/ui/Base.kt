package com.moovie.tv.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.Target
import com.moovie.tv.BuildConfig
import com.moovie.tv.metrics.Metrics
import com.moovie.tv.net.Card
import com.moovie.tv.net.SignedOutException
import com.moovie.tv.net.TvApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import com.moovie.tv.data.Updater

/** 所有页面的基类：记录遥控器响应时间。 */
abstract class BaseActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Screen.wrap(newBase))
    }

    private var warmJob: Job? = null
    private var preloads = emptyList<Target<Drawable>>()

    /** 焦点连续变化时不发预取请求。只取资料与小海报，不触发搜源、测速或写进度。 */
    internal fun warm(card: Card?, nextPosters: () -> List<String>) {
        cancelWarm()
        val focus = currentFocus ?: return
        warmJob = lifecycleScope.launch {
            delay(400)
            if (!focus.hasFocus() || !hasWindowFocus()) return@launch
            preloads = PageImages.preload(this@BaseActivity, nextPosters())
            if (card != null && card.id > 0 && TvApi.cachedMedia(card.id) == null) {
                try {
                    TvApi.media(card.id)
                } catch (_: SignedOutException) {
                    signedOut()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }
    }

    private fun cancelWarm() {
        warmJob?.cancel()
        if (preloads.isNotEmpty()) {
            val glide = Glide.with(window.decorView)
            preloads.forEach { glide.clear(it) }
            preloads = emptyList()
        }
    }

    private var updateJob: Job? = null

    override fun onResume() {
        super.onResume()
        if (this is UpdateActivity) return
        updateJob?.cancel()
        updateJob = lifecycleScope.launch {
            while (isActive) {
                val shown = UpdateActivity.checkAndShow(this@BaseActivity)
                onUpdateChecked()
                if (shown) break
                delay(Updater.nextCheckDelay().coerceAtLeast(1000L))
            }
        }
    }

    protected open fun onUpdateChecked() {}

    override fun onPause() {
        updateJob?.cancel()
        updateJob = null
        super.onPause()
    }

    override fun onStop() {
        cancelWarm()
        super.onStop()
    }

    protected fun firstContent(name: String, start: Long) {
        if (BuildConfig.DEV_TOOLS) window.decorView.doOnPreDraw {
            Metrics.event("${name}_ms", (SystemClock.uptimeMillis() - start).toString())
        }
    }

    private val drawListener = ViewTreeObserver.OnDrawListener { Metrics.onDraw() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEV_TOOLS) window.decorView.viewTreeObserver.addOnDrawListener(drawListener)
    }

    // 这是 Activity 的公开遥控器入口。保留 AndroidX 的事件分发链，让子控件和返回键照常工作。
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (BuildConfig.DEV_TOOLS && event.action == KeyEvent.ACTION_DOWN && event.keyCode in DPAD_KEYS) Metrics.onKey(event.eventTime)
        if (event.action == KeyEvent.ACTION_DOWN) com.moovie.tv.data.Collector.touch() // 有人在用：补全资料先停
        return super.dispatchKeyEvent(event)
    }

    /** 屏幕正中的加载转圈（布局里 id 为 loading 的那个，没有就不管）：整页还没有内容时用。 */
    fun showLoading(on: Boolean) {
        (findViewById<View>(com.moovie.tv.R.id.loading) as View?)?.visibility = if (on) View.VISIBLE else View.GONE
    }

    /** 凭证失效：清掉本机账号，回到扫码页。 */
    fun signedOut() {
        com.moovie.tv.data.Account.clear(this)
        toast("登录已经失效，请重新扫码")
        startActivity(android.content.Intent(this, PairActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    private var toast: Toast? = null
    fun toast(text: String) {
        toast?.cancel()
        toast = Toast.makeText(this, text, Toast.LENGTH_SHORT).also { it.show() }
    }

    companion object {
        private val DPAD_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        )
    }
}

/**
 * 画布固定为 540dp 高（设计稿 1920×1080 ÷ 2）：按屏幕短边换算密度，
 * 1080p 盒子是 320dpi、720p 盒子是 213dpi，标错密度的盒子和手机也能显示成同一个版式。
 */
object Screen {
    private const val CANVAS_H_DP = 540

    fun wrap(base: Context): Context {
        val dm = base.resources.displayMetrics
        val shortPx = minOf(dm.widthPixels, dm.heightPixels)
        val longPx = maxOf(dm.widthPixels, dm.heightPixels)
        if (shortPx <= 0) return base
        val dpi = Math.round(shortPx * 160f / CANVAS_H_DP)
        val cfg = Configuration(base.resources.configuration)
        if (cfg.densityDpi == dpi) return base
        cfg.densityDpi = dpi
        cfg.screenHeightDp = CANVAS_H_DP
        cfg.screenWidthDp = longPx * 160 / dpi
        cfg.smallestScreenWidthDp = CANVAS_H_DP
        return base.createConfigurationContext(cfg)
    }
}

/** 焦点效果：放大 + 不透明度。和设计稿一致：只动 scale 和 alpha，200ms，同一条缓动曲线。 */
object Focus {
    val EASE = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)

    fun card(view: View, scale: Float = 1.07f, onFocused: (() -> Unit)? = null) {
        view.isFocusable = true
        view.alpha = 0.86f
        view.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) scale else 1f).scaleY(if (has) scale else 1f)
                .alpha(if (has) 1f else 0.86f).setDuration(200).setInterpolator(EASE).start()
            v.translationZ = if (has) 4f else 0f
            if (has) onFocused?.invoke()
        }
    }
}
