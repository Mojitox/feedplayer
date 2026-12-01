package com.selffeed.player

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 全屏「播放列表」：按文件夹分组的缩略图墙，每组一行标题 + 三列缩略图。
 *
 * 分组由 FolderIndex 算好再传进来，这里只负责画：
 *  - 标题行：文件夹路径 + 这一组多少条
 *  - 内容行：一行三个格子，点一个就跳到那一条接着播
 */
class PlaylistOverlay(context: Context) : FrameLayout(context) {

    /** 点了第几条（全局序号，和 MainActivity 的 allItems 对齐） */
    var onPick: ((Int) -> Unit)? = null

    /** 直接关掉，没选 */
    var onDismiss: (() -> Unit)? = null

    /** 点「＋图片」加一组图 */
    var onAddImages: (() -> Unit)? = null

    /** 点「＋范围」加一个绑定目录的范围格 */
    var onAddRange: (() -> Unit)? = null

    private val rows = ArrayList<Row>()
    private val listAdapter = RowAdapter()
    private val titleView = TextView(context)
    private val grid = RecyclerView(context)

    private val thumbs = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val durations = ConcurrentHashMap<String, Long>()

    init {
        visibility = GONE
        setBackgroundColor(0xF5000000.toInt())
        isClickable = true

        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(8), dp(8))
        }

        titleView.setTextColor(0xFFFFFFFF.toInt())
        titleView.textSize = 15f
        titleView.text = "播放列表"
        header.addView(
            titleView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        val addImages = TextView(context).apply {
            text = "＋图片"
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { onAddImages?.invoke() }
        }
        header.addView(addImages)

        val addRange = TextView(context).apply {
            text = "＋范围"
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { onAddRange?.invoke() }
        }
        header.addView(addRange)

        val close = TextView(context).apply {
            text = "关闭"
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                hide()
                onDismiss?.invoke()
            }
        }
        header.addView(close)

        grid.layoutManager = LinearLayoutManager(context)
        grid.adapter = listAdapter
        grid.setPadding(dp(6), 0, dp(6), dp(12))
        grid.clipToPadding = false

        column.addView(
            header,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        column.addView(
            grid,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** sections：已经按文件夹分好组的清单；startIndex 是当前正在看的那条的全局序号 */
    fun showSections(sections: List<FolderIndex.Section>, startIndex: Int) {
        rows.clear()
        sections.forEach { section ->
            rows.add(Row.Head(section.name, section.items.size))
            var from = 0
            while (from < section.items.size) {
                val to = minOf(from + 3, section.items.size)
                rows.add(
                    Row.Cells(
                        ArrayList(section.items.subList(from, to)),
                        ArrayList(section.positions.subList(from, to))
                    )
                )
                from = to
            }
        }

        val total = sections.sumOf { it.items.size }
        titleView.text = if (sections.size > 1) {
            "播放列表（$total · ${sections.size} 个文件夹）"
        } else {
            "播放列表（$total）"
        }

        listAdapter.notifyDataSetChanged()
        visibility = VISIBLE
        bringToFront()

        var target = 0
        for ((i, row) in rows.withIndex()) {
            if (row is Row.Cells && row.positions.contains(startIndex)) {
                target = i
                break
            }
        }
        grid.post { grid.scrollToPosition(target) }
    }

    fun hide() {
        visibility = GONE
    }

    fun isShowing(): Boolean = visibility == VISIBLE

    // ---------- 行模型 ----------

    private sealed class Row {
        class Head(val name: String, val count: Int) : Row()
        class Cells(val items: List<FeedItem>, val positions: List<Int>) : Row()
    }

    private inner class RowAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int =
            if (rows[position] is Row.Head) TYPE_HEAD else TYPE_CELLS

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == TYPE_HEAD) {
                val text = TextView(context).apply {
                    setTextColor(0xFFFFFFFF.toInt())
                    textSize = 13f
                    setPadding(dp(10), dp(16), dp(10), dp(8))
                }
                text.layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                return HeadHolder(text)
            }

            val line = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(158)
                )
            }
            val cells = List(3) {
                val cell = buildCell()
                line.addView(
                    cell.root,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        setMargins(dp(4), dp(4), dp(4), dp(4))
                    }
                )
                cell
            }
            return CellsHolder(line, cells)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Head -> {
                    (holder as HeadHolder).text.text = "${row.name}（${row.count}）"
                }

                is Row.Cells -> {
                    val cells = (holder as CellsHolder).cells
                    cells.forEachIndexed { i, cell ->
                        val item = row.items.getOrNull(i)
                        if (item == null) {
                            cell.root.visibility = View.INVISIBLE
                            cell.root.setOnClickListener(null)
                            cell.image.tag = null
                            cell.image.setImageDrawable(null)
                            cell.badge.text = ""
                            cell.time.text = ""
                            cell.name.text = ""
                        } else {
                            cell.root.visibility = View.VISIBLE
                            val globalIndex = row.positions[i]
                            cell.badge.text = (globalIndex + 1).toString()
                            cell.name.text = item.displayName
                            cell.root.setOnClickListener { onPick?.invoke(globalIndex) }
                            when (item) {
                                is FeedItem.Video -> bindVideoThumb(cell, item.uri)
                                is FeedItem.Album -> bindAlbumThumb(cell, item)
                                is FeedItem.Range -> bindRangeThumb(cell, item)
                            }
                        }
                    }
                }
            }
        }
    }

    private class HeadHolder(val text: TextView) : RecyclerView.ViewHolder(text)

    private class CellsHolder(val line: LinearLayout, val cells: List<CellViews>) :
        RecyclerView.ViewHolder(line)

    private class CellViews(
        val root: FrameLayout,
        val image: ImageView,
        val name: TextView,
        val time: TextView,
        val badge: TextView
    )

    /** 一个缩略图格子的骨架：底图 + 左上序号 + 右上时长 + 底部文件名 */
    private fun buildCell(): CellViews {
        val root = FrameLayout(context).apply {
            setBackgroundColor(0xFF161616.toInt())
        }

        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF161616.toInt())
        }
        root.addView(image, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val badge = TextView(context).apply {
            textSize = 10f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(5), dp(2), dp(5), dp(2))
        }
        root.addView(
            badge,
            LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
        )

        val time = TextView(context).apply {
            textSize = 10f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(5), dp(2), dp(5), dp(2))
        }
        root.addView(
            time,
            LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            )
        )

        val name = TextView(context).apply {
            textSize = 10f
            setTextColor(0xFFFFFFFF.toInt())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setBackgroundColor(0xB3000000.toInt())
            setPadding(dp(4), dp(3), dp(4), dp(3))
        }
        root.addView(
            name,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )

        return CellViews(root, image, name, time, badge)
    }

    // ---------- 缩略图 ----------

    /** 置顶格 / 范围格：拿它清单里第一条当封面，右上角标条数和走法 */
    private fun bindRangeThumb(cell: CellViews, item: FeedItem.Range) {
        cell.badge.text = "置顶格"
        val first = item.uris.firstOrNull()
        val label = "${item.uris.size} 条 · ${FeedItem.Range.modeLabel(item.mode)}"
        if (first == null) {
            cell.time.text = label
            return
        }
        bindVideoThumb(cell, first, label)
    }

    private fun bindVideoThumb(cell: CellViews, uri: Uri, fixedLabel: String? = null) {
        val key = uri.toString()
        cell.image.tag = key

        val cached = thumbs.get(key)
        if (cached != null) cell.image.setImageBitmap(cached) else cell.image.setImageDrawable(null)
        cell.time.text = fixedLabel ?: timeLabel(uri, durations[key])

        if (cached != null && durations.containsKey(key)) return

        THUMB_POOL.execute {
            var duration = durations[key]
            var bitmap: Bitmap? = null
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                bitmap = runCatching {
                    retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }.getOrNull()
            } catch (t: Throwable) {
                // 读不出来就当空白格，不影响点开看
            } finally {
                runCatching { retriever.release() }
            }

            val small = bitmap?.let { shrink(it) }
            if (small != null) thumbs.put(key, small)
            if (duration != null && duration > 0L) durations[key] = duration

            post {
                // 滚动太快时这一格已经换成别的片子了，丢掉这次结果
                if (cell.image.tag != key) return@post
                if (small != null) cell.image.setImageBitmap(small)
                cell.time.text = fixedLabel ?: timeLabel(uri, durations[key])
            }
        }
    }

    private fun bindAlbumThumb(cell: CellViews, item: FeedItem.Album) {
        val first = item.uris.firstOrNull()
        cell.time.text = "${item.uris.size} 张 · ${item.intervalMs / 1000}s"
        if (first == null) return
        cell.image.tag = first.toString()
        ImageLoader.load(context, first, THUMB_WIDTH) { bitmap ->
            if (cell.image.tag != first.toString()) return@load
            cell.image.setImageBitmap(bitmap)
        }
    }

    private fun shrink(src: Bitmap): Bitmap? {
        if (src.width <= THUMB_WIDTH) return src
        val ratio = THUMB_WIDTH.toFloat() / src.width
        val height = (src.height * ratio).toInt().coerceAtLeast(1)
        val small = runCatching { Bitmap.createScaledBitmap(src, THUMB_WIDTH, height, true) }
            .getOrNull() ?: return src
        if (small !== src) src.recycle()
        return small
    }

    private fun timeLabel(uri: Uri, duration: Long?): String {
        val saved = ProgressStore.position(context, uri)
        return when {
            saved > 0L -> "已看 ${mmss(saved)}"
            duration != null && duration > 0L -> mmss(duration)
            else -> ""
        }
    }

    private fun mmss(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        return String.format("%02d:%02d", total / 60, total % 60)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TYPE_HEAD = 0
        private const val TYPE_CELLS = 1
        private const val THUMB_WIDTH = 320

        /** 两条线程取缩略图，再多手机就热了 */
        private val THUMB_POOL = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "playlist-thumb").apply { isDaemon = true }
        }
    }
}
