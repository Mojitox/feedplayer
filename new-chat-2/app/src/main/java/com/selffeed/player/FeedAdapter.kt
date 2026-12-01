package com.selffeed.player

import android.content.Context
import android.net.Uri
import androidx.recyclerview.widget.RecyclerView
import android.view.ViewGroup

/**
 * 一页 = perPage 个视频。
 * perPage：竖屏单列 1、竖屏宫格 4、横屏分屏 2。
 */
class FeedAdapter(
    private val context: Context,
    private val onPageBound: (Int, PageView, List<Uri>) -> Unit
) : RecyclerView.Adapter<FeedAdapter.PageHolder>() {

    var perPage: Int = 1
        set(value) {
            field = value.coerceIn(1, PageView.MAX_CELLS)
        }

    private var items: List<Uri> = emptyList()

    fun submit(list: List<Uri>) {
        items = list
        notifyDataSetChanged()
    }

    fun urisFor(position: Int): List<Uri> {
        if (items.isEmpty() || position < 0 || position >= itemCount) return emptyList()
        val from = position * perPage
        val to = minOf(from + perPage, items.size)
        if (from >= to) return emptyList()
        return items.subList(from, to).toList()
    }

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
        val uris = urisFor(position)
        holder.page.setPaneCount(if (uris.isEmpty()) 1 else minOf(perPage, uris.size))
        holder.page.onCellClick = null
        onPageBound(position, holder.page, uris)
    }

    override fun onViewRecycled(holder: PageHolder) {
        holder.page.cells.forEach { it.player = null }
        super.onViewRecycled(holder)
    }

    class PageHolder(val page: PageView) : RecyclerView.ViewHolder(page)
}
