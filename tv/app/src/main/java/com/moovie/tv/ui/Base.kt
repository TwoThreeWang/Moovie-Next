package com.moovie.tv.ui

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
    private val drawListener = ViewTreeObserver.OnDrawListener { Metrics.onDraw() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.viewTreeObserver.addOnDrawListener(drawListener)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode in DPAD_KEYS) Metrics.onKey(event.eventTime)
        return super.dispatchKeyEvent(event)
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
