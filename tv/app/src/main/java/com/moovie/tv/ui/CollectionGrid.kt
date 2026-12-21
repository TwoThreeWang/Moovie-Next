package com.moovie.tv.ui

import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.VerticalGridView
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.moovie.tv.DeviceProfile
import com.moovie.tv.R
import com.moovie.tv.net.ListSummary

/** 复用 ViewHolder 与 Glide。优先读取服务端合成封面，缺失时才按需读至多四张海报。 */
internal class CollectionGrid(
    private val grid: VerticalGridView,
    private val onFocus: (Int) -> Unit,
    private val onClick: (ListSummary) -> Unit,
) : RecyclerView.Adapter<CollectionGrid.Holder>() {
    private val items = mutableListOf<ListSummary>()
    private val slugs = mutableSetOf<String>()
    private val density = grid.resources.displayMetrics.density
    private val gap = (14 * density).toInt()
    private val available = grid.resources.displayMetrics.widthPixels - grid.paddingLeft - grid.paddingRight
    val columns = if (available / density >= 800) 4 else 3
    private val cardWidth = ((available - gap * (columns - 1)) / columns).coerceAtLeast(1)
    private val coverWidth = (cardWidth - (8 * density).toInt()).coerceAtLeast(1)
    private val coverHeight = (coverWidth * 9 / 16).coerceAtLeast(1)
    // 低内存盒子即使输出 4K，也只解码 400px 宽的片单缩略图。
    private val decodeWidth = minOf(coverWidth, DeviceProfile.current.backdropWidth / 2)
    private val decodeHeight = (decodeWidth * 9 / 16).coerceAtLeast(1)

    init {
        grid.setNumColumns(columns)
        grid.setHorizontalSpacing(gap)
        grid.setVerticalSpacing((14 * density).toInt())
        grid.windowAlignment = BaseGridView.WINDOW_ALIGN_BOTH_EDGE
        grid.windowAlignmentOffset = grid.paddingTop
        grid.windowAlignmentOffsetPercent = 0f
        grid.itemAlignmentOffsetPercent = 0f
        grid.itemAnimator = null
        grid.adapter = this
    }

    fun clear() {
        val count = items.size
        items.clear()
        slugs.clear()
        if (count > 0) notifyItemRangeRemoved(0, count)
    }

    fun append(page: List<ListSummary>) {
        val start = items.size
        items += page.filter { slugs.add(it.slug) }
        if (items.size > start) notifyItemRangeInserted(start, items.size - start)
    }

    fun indexOf(slug: String): Int = items.indexOfFirst { it.slug == slug }
    fun slugAt(position: Int): String? = items.getOrNull(position)?.slug
    override fun getItemCount() = items.size

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val cover: View = view.findViewById(R.id.collectionCover)
        val composite: ImageView = view.findViewById(R.id.coverImage)
        val initial: TextView = view.findViewById(R.id.initial)
        val tiles: LinearLayout = view.findViewById(R.id.coverTiles)
        val images = List(tiles.childCount) { tiles.getChildAt(it) as ImageView }
        val title: TextView = view.findViewById(R.id.name)
        val meta: TextView = view.findViewById(R.id.sub)
        val description: TextView = view.findViewById(R.id.collectionDescription)
        var bound: ListSummary? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_collection, parent, false)
        view.layoutParams = view.layoutParams.apply { width = cardWidth }
        val holder = Holder(view)
        holder.cover.layoutParams = holder.cover.layoutParams.apply { height = coverHeight }
        Focus.card(view, 1.04f) {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) onFocus(position)
        }
        view.setOnClickListener { holder.bound?.let(onClick) }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        clearImages(holder)
        val item = items[position]
        holder.bound = item
        holder.initial.text = item.title.take(1)
        holder.title.text = item.title
        holder.meta.text = listOf("${item.count} 部", item.author).filter { it.isNotBlank() }.joinToString(" · ")
        holder.description.text = item.description
        if (item.coverImage.isEmpty()) {
            showTiles(holder, item)
            return
        }
        holder.composite.visibility = View.VISIBLE
        holder.tiles.visibility = View.GONE
        Glide.with(holder.composite).load(item.coverImage).override(decodeWidth, decodeHeight).centerCrop()
            .listener(object : RequestListener<Drawable> {
                override fun onLoadFailed(e: GlideException?, model: Any?, target: Target<Drawable>, isFirstResource: Boolean): Boolean {
                    // 合成图可能刚随片单更新而失效；Glide 回调结束后再发备用请求。
                    holder.itemView.post { if (holder.bound === item) showTiles(holder, item) }
                    return false
                }

                override fun onResourceReady(resource: Drawable, model: Any, target: Target<Drawable>?, dataSource: DataSource, isFirstResource: Boolean): Boolean = false
            }).into(holder.composite)
    }

    private fun showTiles(holder: Holder, item: ListSummary) {
        holder.composite.visibility = View.GONE
        val covers = item.covers.take(4)
        holder.tiles.visibility = if (covers.isEmpty()) View.GONE else View.VISIBLE
        for ((i, image) in holder.images.withIndex()) {
            val url = covers.getOrNull(i)
            image.visibility = if (url == null) View.GONE else View.VISIBLE
            if (url != null) Glide.with(image).load(url).override((decodeWidth / covers.size).coerceAtLeast(1), decodeHeight).centerCrop().into(image)
        }
    }

    private fun clearImages(holder: Holder) {
        holder.bound = null
        val glide = Glide.with(holder.itemView)
        glide.clear(holder.composite)
        for (image in holder.images) glide.clear(image)
    }

    override fun onViewRecycled(holder: Holder) {
        clearImages(holder)
        holder.itemView.animate().cancel()
        holder.itemView.scaleX = 1f
        holder.itemView.scaleY = 1f
        holder.itemView.alpha = 0.86f
        holder.itemView.translationZ = 0f
    }
}
