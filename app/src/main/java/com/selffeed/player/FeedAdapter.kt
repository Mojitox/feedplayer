package com.selffeed.player

import android.content.Context
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView

/**
 * 一页 = perPage 个条目（视频或图片组）。
 * perPage：竖屏单列 1、竖屏宫格 4、横屏分屏 2。
 */
class FeedAdapter(
    private val context: Context,
    private val onPageBound: (Int, PageView, List<FeedItem>) -> Unit
) : RecyclerView.Adapter<FeedAdapter.PageHolder>() {

    var perPage: Int = 1
        set(value) {
            field = value.coerceIn(1, PageView.MAX_CELLS)
        }

    private var items: List<FeedItem> = emptyList()

    fun submit(list: List<FeedItem>) {
        items = list
        notifyDataSetChanged()
    }

    fun itemsFor(position: Int): List<FeedItem> {
        if (items.isEmpty() || position < 0 || position >= itemCount) return emptyList()
        val from = position * perPage
        val to = minOf(from + perPage, items.size)
        if (from >= to) return emptyList()
        return items.subList(from, to).toList()
    }

    /**
     * 同一位置换一条：条数和顺序都不变，所以不 notify、不重排、不重载整页。
     * 改了某一格的走法/清单之后用，翻页回来还是新数据。
     */
    fun replaceQuietly(oldKey: String, item: FeedItem) {
        val index = items.indexOfFirst { it.key == oldKey }
        if (index < 0) return
        val copy = items.toMutableList()
        copy[index] = item
        items = copy
    }

    /** 给列表页用的完整清单 */
    fun allItems(): List<FeedItem> = items

    override fun getItemCount(): Int {
        if (items.isEmpty()) return 0
        return (items.size + perPage - 1) / perPage
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
        val page = PageView(parent.context)
        page.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        return PageHolder(page)
    }

    override fun onBindViewHolder(holder: PageHolder, position: Int) {
        val pageItems = itemsFor(position)
        holder.page.setPaneCount(if (pageItems.isEmpty()) 1 else minOf(perPage, pageItems.size))
        holder.page.onCellTap = null
        holder.page.onCellDoubleTap = null
        holder.page.onCellMenu = null
        onPageBound(position, holder.page, pageItems)
    }

    override fun onViewRecycled(holder: PageHolder) {
        holder.page.cells.forEach {
            it.player = null
            it.clearAlbum()
        }
        super.onViewRecycled(holder)
    }

    class PageHolder(val page: PageView) : RecyclerView.ViewHolder(page)
}
