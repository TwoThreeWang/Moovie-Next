package com.moovie.tv.ui

import android.graphics.drawable.Drawable
import android.view.ViewGroup
import android.widget.ImageView
import com.bumptech.glide.Glide
import com.bumptech.glide.Priority
import com.bumptech.glide.request.target.Target
import com.moovie.tv.DeviceProfile
import com.moovie.tv.R

internal object PageImages {
    fun poster(view: ImageView, card: ViewGroup.LayoutParams, url: String) {
        val glide = Glide.with(view)
        if (url.isBlank()) glide.clear(view)
        // ImageView 本身是 MATCH_PARENT，根卡片在创建时已经有明确的像素尺寸。
        else glide.load(url).override(card.width, card.height)
            .centerCrop().priority(Priority.HIGH).into(view)
    }

    fun backdrop(view: ImageView, url: String) {
        val glide = Glide.with(view)
        if (url.isEmpty()) { glide.clear(view); return }
        val width = minOf((720 * view.resources.displayMetrics.density).toInt(), DeviceProfile.current.backdropWidth)
        glide.load(url).override(width, width * 9 / 16).centerCrop().into(view)
    }

    fun preload(activity: BaseActivity, urls: List<String>): List<Target<Drawable>> {
        val w = activity.resources.getDimensionPixelSize(R.dimen.poster_w)
        val h = activity.resources.getDimensionPixelSize(R.dimen.poster_h)
        val glide = Glide.with(activity.window.decorView)
        return urls.filter { it.isNotBlank() }.distinct().take(DeviceProfile.current.rows * 7).map {
            glide.load(it).override(w, h).centerCrop().priority(Priority.LOW).preload(w, h)
        }
    }
}
