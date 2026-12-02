package com.selffeed.player

import android.content.Context
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView

/**
 * 一页 = perPage 个条目（视频或单张图片）。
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

    /** 往末尾追加一屏（四宫格的「上滑换一屏」用），不重刷已有的页 */
    fun append(more: List<FeedItem>) {
        if (more.isEmpty()) return
        val from = items.size
        items = items + more
        notifyItemRangeInserted(from, more.size)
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

    /**
     * 按绝对下标换一条，同样不 notify。
     * 四宫格里某一格自己换了片，就把那一屏对应位置的数据一起改掉，
     * 下滑回到这一屏时挂上去的就是格内最后换到的那条，而不是这一屏刚铺时的旧内容。
     */
    fun replaceAt(index: Int, item: FeedItem) {
        if (index < 0 || index >= items.size) return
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
            it.clearPhoto()
        }
        super.onViewRecycled(holder)
    }

    class PageHolder(val page: PageView) : RecyclerView.ViewHolder(page)
}
