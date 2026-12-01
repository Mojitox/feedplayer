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
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 全屏「播放列表」：三列缩略图墙，点一张就跳到那一条接着播。
 * 视频取首帧做缩略图，图片组直接读第一张图。
 */
class PlaylistOverlay(context: Context) : FrameLayout(context) {

    /** 点了第几条 */
    var onPick: ((Int) -> Unit)? = null

    /** 直接关掉，没选 */
    var onDismiss: (() -> Unit)? = null

    /** 点「＋图片」加一组图 */
    var onAddImages: (() -> Unit)? = null

    /** 点「＋范围」加一个绑定目录的范围格 */
    var onAddRange: (() -> Unit)? = null

    private var items: List<FeedItem> = emptyList()
    private val listAdapter = ThumbAdapter()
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

        grid.layoutManager = GridLayoutManager(context, 3)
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

    fun show(list: List<FeedItem>, startIndex: Int) {
        items = list
        titleView.text = "播放列表（${list.size}）"
        listAdapter.notifyDataSetChanged()
        visibility = VISIBLE
        bringToFront()
        val target = if (list.isEmpty()) 0 else startIndex.coerceIn(0, list.size - 1)
        grid.post { grid.scrollToPosition(target) }
    }

    fun hide() {
        visibility = GONE
    }

    fun isShowing(): Boolean = visibility == VISIBLE

    // ---------- 列表 ----------

    private inner class ThumbAdapter : RecyclerView.Adapter<Holder>() {

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val cell = FrameLayout(context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(158)
                ).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
            }

            val image = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF161616.toInt())
            }
            cell.addView(
                image,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            )

            val badge = TextView(context).apply {
                textSize = 10f
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundColor(0x99000000.toInt())
                setPadding(dp(5), dp(2), dp(5), dp(2))
            }
            cell.addView(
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
            cell.addView(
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
            cell.addView(
                name,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
            )

            return Holder(cell, image, name, time, badge)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.badge.text = (position + 1).toString()
            holder.name.text = item.displayName
            holder.root.setOnClickListener { onPick?.invoke(position) }
            when (item) {
                is FeedItem.Video -> bindVideoThumb(holder, item.uri)
                is FeedItem.Album -> bindAlbumThumb(holder, item)
                is FeedItem.Range -> bindRangeThumb(holder, item)
            }
        }

        override fun onViewRecycled(holder: Holder) {
            holder.image.tag = null
            holder.image.setImageDrawable(null)
            super.onViewRecycled(holder)
        }
    }

    private class Holder(
        val root: FrameLayout,
        val image: ImageView,
        val name: TextView,
        val time: TextView,
        val badge: TextView
    ) : RecyclerView.ViewHolder(root)

    // ---------- 缩略图 ----------

    /** 范围格：拿它范围里第一条当封面，右上角标条数和播法 */
    private fun bindRangeThumb(holder: Holder, item: FeedItem.Range) {
        holder.badge.text = "范围"
        val first = item.uris.firstOrNull()
        val label = "${item.uris.size} 条 · ${if (item.shuffle) "随机" else "顺序"}"
        if (first == null) {
            holder.time.text = label
            return
        }
        bindVideoThumb(holder, first, label)
    }

    private fun bindVideoThumb(holder: Holder, uri: Uri, fixedLabel: String? = null) {
        val key = uri.toString()
        holder.image.tag = key

        val cached = thumbs.get(key)
        if (cached != null) holder.image.setImageBitmap(cached) else holder.image.setImageDrawable(null)
        holder.time.text = fixedLabel ?: timeLabel(uri, durations[key])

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
                if (holder.image.tag != key) return@post
                if (small != null) holder.image.setImageBitmap(small)
                holder.time.text = fixedLabel ?: timeLabel(uri, durations[key])
            }
        }
    }

    private fun bindAlbumThumb(holder: Holder, item: FeedItem.Album) {
        val first = item.uris.firstOrNull()
        holder.time.text = "${item.uris.size} 张 · ${item.intervalMs / 1000}s"
        if (first == null) return
        holder.image.tag = first.toString()
        ImageLoader.load(context, first, THUMB_WIDTH) { bitmap ->
            if (holder.image.tag != first.toString()) return@load
            holder.image.setImageBitmap(bitmap)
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
        private const val THUMB_WIDTH = 320

        /** 两条线程取缩略图，再多手机就热了 */
        private val THUMB_POOL = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "playlist-thumb").apply { isDaemon = true }
        }
    }
}
