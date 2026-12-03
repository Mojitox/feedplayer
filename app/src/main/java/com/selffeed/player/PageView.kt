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

    var onCellTap: ((Int) -> Unit)? = null
    var onCellDoubleTap: ((Int) -> Unit)? = null
    var onCellMenu: ((Int) -> Unit)? = null

    /** 多格时每格自己的 ♥ 和播法按钮 */
    var onCellFav: ((Int) -> Unit)? = null
    var onCellMode: ((Int) -> Unit)? = null

    /** 多格时每格自己的 ☰ 列表按钮（图片才显示） */
    var onCellList: ((Int) -> Unit)? = null

    /** 每格自己的旋转按钮：只转这一格的画面 */
    var onCellRotate: ((Int) -> Unit)? = null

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
            cell.onTap = { onCellTap?.invoke(index) }
            cell.onDoubleTap = { onCellDoubleTap?.invoke(index) }
            cell.onMenuClick = { onCellMenu?.invoke(index) }
            cell.onFavClick = { onCellFav?.invoke(index) }
            cell.onModeClick = { onCellMode?.invoke(index) }
            cell.onListClick = { onCellList?.invoke(index) }
            cell.onRotateClick = { onCellRotate?.invoke(index) }
        }

        setPaneCount(1)
    }

    /**
     * 按当前格数和用户设置决定每格是铺满还是留黑：
     *  - 自动：1 格时完整显示（横视频不被放大裁切，最清晰），2/4 格时铺满
     *  - 一直铺满 / 一直完整：用户手动指定的优先
     */
    fun applyFillMode() {
        val fill = when (Settings.frameMode) {
            Settings.FRAME_FILL -> true
            Settings.FRAME_FIT -> false
            else -> paneCount > 1
        }
        cells.forEach { it.setFillMode(fill) }
    }

    /** 锐化只在单列开：四路各走一遍 GL 会让中端机直接掉帧发热 */
    fun applySharpenMode() {
        val on = Settings.sharpen && paneCount == 1
        cells.forEach { it.setSharpenMode(on) }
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
            // 只有单列才保留贴边调亮度/音量：多格时格子小，边带占半格，翻页必误触
            cell.edgeAdjust = safe == 1
            // 单列 / 双列 / 宫格都露出右上角那一列（☰ / ♥ / 音 / 播法）
            cell.setCellActionsVisible(true)
            // 单列时 ♥ 和播法归右侧竖排，格内只留 ☰ 和 音/静，避免同一动作两个入口
            cell.setCompactActions(safe == 1)
        }
        // 格数一变，「自动」模式的铺满/完整结论也可能变
        applyFillMode()
        applySharpenMode()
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

