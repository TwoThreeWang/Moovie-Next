package com.moovie.tv.ui

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan

/** 舞台（首页、详情、片单上方的大字区）共用的文字格式。 */
object Stage {
    private const val GOLD = 0xFFFFCC4D.toInt()

    /** 「2024 · 剧情 · 30 集 · 豆瓣 8.6」：评分的数字是金色的（设计稿的 .score）。rating 形如「豆瓣 8.6」。 */
    fun meta(parts: List<String>, rating: String?): CharSequence {
        val text = SpannableStringBuilder(parts.filter { it.isNotEmpty() }.joinToString(" · "))
        if (rating.isNullOrEmpty()) return text
        if (text.isNotEmpty()) text.append(" · ")
        val start = text.length + (rating.lastIndexOf(' ') + 1)
        text.append(rating)
        text.setSpan(ForegroundColorSpan(GOLD), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(StyleSpan(android.graphics.Typeface.BOLD), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    /** 评分来源和分数：「豆瓣 8.6」；没有评分时为 null。 */
    fun rating(value: Double, source: String = "豆瓣"): String? = if (value > 0) "${source.ifEmpty { "评分" }} %.1f".format(value) else null
}
