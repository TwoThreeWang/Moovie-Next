package com.moovie.tv.ui

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.moovie.tv.metrics.Metrics

/** 所有页面的基类：记录遥控器响应时间。 */
abstract class BaseActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Screen.wrap(newBase))
    }

    private val drawListener = ViewTreeObserver.OnDrawListener { Metrics.onDraw() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.viewTreeObserver.addOnDrawListener(drawListener)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode in DPAD_KEYS) Metrics.onKey(event.eventTime)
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
