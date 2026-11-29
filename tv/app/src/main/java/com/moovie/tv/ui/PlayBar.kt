package com.moovie.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * 播放器的进度条：底轨、已缓冲、已播放，广告段标成金色。获得焦点（focused）时变粗并出现圆点，可以用 ← → 拖。
 * 焦点由 PlayerActivity 自己管（播放器里不用系统焦点），这里只按 focused 字段画。
 */
class PlayBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    var duration = 0L
    var position = 0L
    var buffered = 0L
    /** 广告段（秒）。 */
    var ads: List<Pair<Double, Double>> = emptyList()
    var focused = false
        set(value) { field = value; invalidate() }

    fun update(position: Long, buffered: Long, duration: Long) {
        this.position = position
        this.buffered = buffered
        this.duration = duration
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val h = (if (focused) 6f else 4f) * density
        val knob = 7.5f * density
        val left = knob
        val right = width - knob
        val top = (height - h) / 2
        val r = h / 2
        val span = right - left
        fun x(ms: Long) = left + span * (if (duration > 0) (ms.toFloat() / duration).coerceIn(0f, 1f) else 0f)

        paint.color = 0x40FFFFFF
        rect.set(left, top, right, top + h); canvas.drawRoundRect(rect, r, r, paint)
        paint.color = 0x59FFFFFF
        rect.set(left, top, x(buffered), top + h); canvas.drawRoundRect(rect, r, r, paint)
        paint.color = 0xFFFFFFFF.toInt()
        rect.set(left, top, x(position), top + h); canvas.drawRoundRect(rect, r, r, paint)
        if (duration > 0) {
            paint.color = 0xD9FFCC4D.toInt()
            for ((start, end) in ads) {
                val a = x((start * 1000).toLong())
                val b = maxOf(x((end * 1000).toLong()), a + 2 * density)
                canvas.drawRect(a, top, b, top + h, paint)
            }
        }
        if (focused) {
            paint.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(x(position), height / 2f, knob, paint)
        }
    }
}
