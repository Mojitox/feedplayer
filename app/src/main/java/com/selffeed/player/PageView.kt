package com.selffeed.player

import android.annotation.SuppressLint
import android.content.Context
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * 一页内容容器。
 *
 * 内部固定是「两行 × 两格」的结构，靠显隐切换出三种布局，
 * 好处是切布局时 VideoCell 不会被重新挂载，Surface 不会重建：
 *
 *  - 1 格：只显示 row0 + cell0        → 竖屏单列 / 横屏单列
 *  - 2 格：只显示 row0（cell0 | cell1）→ 横屏左右分屏
 *  - 4 格：row0 + row1 全显示          → 竖屏 2×2 宫格
 */
@SuppressLint("ViewConstructor")
class PageView(context: Context) : FrameLayout(context) {

    val cells: List<VideoCell> = List(MAX_CELLS) { VideoCell(context) }

    private val row0 = LinearLayout(context)
    private val row1 = LinearLayout(context)

    var onCellClick: ((Int) -> Unit)? = null

    var paneCount: Int = 0
        private set

    init {
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        row0.orientation = LinearLayout.HORIZONTAL
        row1.orientation = LinearLayout.HORIZONTAL

        row0.addView(cells[0], cellParams())
        row0.addView(cells[1], cellParams())
        row1.addView(cells[2], cellParams())
        row1.addView(cells[3], cellParams())

        column.addView(row0, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        column.addView(row1, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        cells.forEachIndexed { index, cell ->
            cell.setOnClickListener { onCellClick?.invoke(index) }
        }

        setPaneCount(1)
    }

    /** count 只能是 1 / 2 / 4 */
    fun setPaneCount(count: Int) {
        val safe = when {
            count >= 4 -> 4
            count == 2 || count == 3 -> 2
            else -> 1
        }
        if (safe == paneCount) return
        paneCount = safe

        row1.visibility = if (safe == 4) VISIBLE else GONE
        cells.forEachIndexed { index, cell ->
            cell.visibility = if (index < safe) VISIBLE else GONE
        }
    }

    private fun cellParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
            setMargins(dp(1), dp(1), dp(1), dp(1))
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val MAX_CELLS = 4
    }
}
