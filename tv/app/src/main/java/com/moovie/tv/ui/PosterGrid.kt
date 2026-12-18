package com.moovie.tv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.TextView
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.VerticalGridView
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.moovie.tv.R
import com.moovie.tv.net.Card

/** 海报网格（搜索、片单）：7 列，焦点卡和首页一样放大加白边。 */
class PosterGrid(
    private val grid: VerticalGridView,
    private val onFocus: (Card, Int) -> Unit,
    private val showTitles: Boolean = false,
    private val onClick: (Card) -> Unit,
) : RecyclerView.Adapter<PosterGrid.VH>() {
    private var data: List<Card> = emptyList()
    var items: List<Card>
        get() = data
        set(value) {
            if (data == value) return
            val old = data
            data = value
            // 补搜结果可能插入已有资源站卡片之前，按编号保留遥控器焦点。
            val diff = androidx.recyclerview.widget.DiffUtil.calculateDiff(object : androidx.recyclerview.widget.DiffUtil.Callback() {
                override fun getOldListSize() = old.size
                override fun getNewListSize() = value.size
                override fun areItemsTheSame(i: Int, j: Int) = old[i].id == value[j].id
                override fun areContentsTheSame(i: Int, j: Int) = old[i] == value[j]
            })
            diff.dispatchUpdatesTo(this)
        }

    /** 往下翻到底时接上下一页，焦点不动。 */
    fun append(more: List<Card>) {
        if (more.isEmpty()) return
        val start = data.size
        data = data + more
        notifyItemRangeInserted(start, more.size)
    }

    init {
        grid.setNumColumns(7)
        val density = grid.resources.displayMetrics.density
        grid.setHorizontalSpacing((14 * density).toInt())
        grid.setVerticalSpacing((16 * density).toInt())
        // 焦点行的顶边停在网格顶部（留出上内边距给放大的焦点卡），不是行的中线对齐顶部——那样第一行会被切掉一半
        grid.windowAlignment = BaseGridView.WINDOW_ALIGN_LOW_EDGE
        grid.windowAlignmentOffset = grid.paddingTop
        grid.windowAlignmentOffsetPercent = 0f
        grid.itemAlignmentOffsetPercent = 0f
        grid.adapter = this
    }

    class VH(view: View, showTitles: Boolean) : RecyclerView.ViewHolder(view) {
        val image: ImageView = view.findViewById(R.id.image)
        val initial: TextView = view.findViewById(R.id.initial)
        val title: TextView? = if (showTitles) view.findViewById(R.id.name) else null

        init {
            view.outlineProvider = ViewOutlineProvider.BACKGROUND
            view.clipToOutline = true
            if (title != null) {
                view.findViewById<View>(R.id.sub).visibility = View.GONE
                view.findViewById<View>(R.id.scrim).setBackgroundResource(R.drawable.scrim_search_title)
                title.maxLines = 2
                title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, view.resources.getDimension(R.dimen.fs_label))
            } else {
                view.findViewById<View>(R.id.over).visibility = View.GONE
                view.findViewById<View>(R.id.scrim).visibility = View.GONE
            }
            view.findViewById<View>(R.id.progress).visibility = View.GONE
        }
    }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_card, parent, false)
        view.layoutParams = view.layoutParams.apply {
            width = parent.resources.getDimensionPixelSize(R.dimen.poster_w)
            height = parent.resources.getDimensionPixelSize(R.dimen.poster_h)
        }
        return VH(view, showTitles)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val card = items[position]
        holder.title?.text = card.title
        holder.initial.text = card.title.take(1)
        PageImages.poster(holder.image, holder.itemView.layoutParams, card.poster)
        Focus.card(holder.itemView) {
            val index = holder.bindingAdapterPosition
            if (index != RecyclerView.NO_POSITION) {
                onFocus(card, index)
                (grid.context as? BaseActivity)?.warm(card) {
                    var last = index
                    for (i in 0 until grid.childCount) last = maxOf(last, grid.getChildAdapterPosition(grid.getChildAt(i)))
                    val start = (last / 7 + 1) * 7
                    val end = minOf(data.size, start + com.moovie.tv.DeviceProfile.current.rows * 7)
                    (start until end).map { data[it].poster }
                }
            }
        }
        holder.itemView.setOnClickListener { onClick(card) }
    }

    override fun onViewRecycled(holder: VH) {
        Glide.with(holder.image).clear(holder.image)
    }
}

/** 网格下面那一行说明：片名 · 年份 · 类型 · 评分。 */
fun cardLine(card: Card, includeTitle: Boolean = true): String = listOfNotNull(
    card.title.takeIf { includeTitle }, card.year.takeIf { it > 0 }?.toString(), card.typeLabel.ifEmpty { null },
    card.genres.take(2).joinToString(" / ").ifEmpty { null }, if (card.rating > 0) "%.1f 分".format(card.rating) else null,
).joinToString(" · ")
