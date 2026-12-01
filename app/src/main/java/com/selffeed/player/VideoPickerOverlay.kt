package com.selffeed.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

/**
 * 相册选片：四列缩略图，点一下勾选，顶部按相册筛选，底部确认后才真正加入播放列表。
 *
 * 相册这里是「全量清单」，用户不勾选就什么都不加——不会像以前那样一点「相册」就把
 * 手机里几百条视频全灌进流里。
 */
class VideoPickerOverlay(context: Context) : FrameLayout(context) {

    /** 确认后把选中的地址按原顺序吐出去 */
    var onConfirm: ((List<Uri>) -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    private var all: List<VideoRepo.MediaVideo> = emptyList()
    private var shown: List<VideoRepo.MediaVideo> = emptyList()

    /** null = 全部相册 */
    private var bucket: String? = null
    private val selected = LinkedHashSet<Uri>()

    private val adapter = PickerAdapter()
    private val grid = RecyclerView(context)
    private val titleView = TextView(context)
    private val confirmView = TextView(context)
    private val chipBar = LinearLayout(context)

    private val thumbs = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    init {
        visibility = GONE
        setBackgroundColor(0xF7000000.toInt())
        isClickable = true

        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(8), dp(4))
        }

        titleView.setTextColor(0xFFFFFFFF.toInt())
        titleView.textSize = 14f
        titleView.text = "选择视频"
        header.addView(
            titleView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        val cancel = TextView(context).apply {
            text = "取消"
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 14f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                hide()
                onCancel?.invoke()
            }
        }

        // 全选 / 全不选：只管当前这个相册（shown），切到「全部」时就是全量
        val selectAll = TextView(context).apply {
            text = "全选"
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 13f
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener {
                shown.forEach { selected.add(it.uri) }
                adapter.notifyDataSetChanged()
                refreshTitle()
            }
        }
        header.addView(selectAll)

        val selectNone = TextView(context).apply {
            text = "全不选"
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 13f
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener {
                selected.clear()
                adapter.notifyDataSetChanged()
                refreshTitle()
            }
        }
        header.addView(selectNone)
        header.addView(cancel)

        // 相册筛选：一条横向滚动的胶囊，全部 / Camera / Movies …
        val chipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        chipBar.orientation = LinearLayout.HORIZONTAL
        chipBar.setPadding(dp(12), dp(0), dp(12), dp(6))
        chipScroll.addView(
            chipBar,
            HorizontalScrollView.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        grid.layoutManager = GridLayoutManager(context, 4)
        grid.adapter = adapter
        grid.setPadding(dp(4), 0, dp(4), dp(8))
        grid.clipToPadding = false

        confirmView.apply {
            text = "加入列表"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF3D7EFF.toInt())
            isClickable = true
            setOnClickListener {
                if (selected.isEmpty()) {
                    android.widget.Toast.makeText(context, "还没选视频", android.widget.Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val picked = all.filter { it.uri in selected }.map { it.uri }
                hide()
                onConfirm?.invoke(picked)
            }
        }

        column.addView(
            header,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        column.addView(
            chipScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        column.addView(
            grid,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        column.addView(
            confirmView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
        )
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** list：媒体库全量清单；preselect：上次已经加进列表的那些，重新打开时勾上 */
    fun show(list: List<VideoRepo.MediaVideo>, preselect: Set<Uri> = emptySet()) {
        all = list
        bucket = null
        selected.clear()
        selected.addAll(list.map { it.uri }.filter { it in preselect })
        rebuildChips()
        applyFilter()
        visibility = VISIBLE
        bringToFront()
        grid.scrollToPosition(0)
    }

    fun hide() {
        visibility = GONE
    }

    fun isShowing(): Boolean = visibility == VISIBLE

    private fun applyFilter() {
        shown = if (bucket == null) all else all.filter { it.bucket == bucket }
        adapter.notifyDataSetChanged()
        refreshTitle()
        grid.scrollToPosition(0)
    }

    private fun refreshTitle() {
        titleView.text = if (selected.isEmpty()) {
            "选择视频（共 ${shown.size} 条）"
        } else {
            "已选 ${selected.size} / 共 ${shown.size} 条"
        }
        confirmView.text = if (selected.isEmpty()) "加入列表" else "加入列表 ${selected.size} 条"
    }

    private fun rebuildChips() {
        chipBar.removeAllViews()
        val names = ArrayList<String>()
        names.add("全部")
        all.map { it.bucket }.distinct().forEach { names.add(it) }

        names.forEach { name ->
            val isAll = name == "全部"
            val active = if (isAll) bucket == null else bucket == name
            val chip = TextView(context).apply {
                text = if (isAll) "全部（${all.size}）" else {
                    val count = all.count { it.bucket == name }
                    "$name（$count）"
                }
                textSize = 12f
                setTextColor(if (active) Color.WHITE else 0xCCFFFFFF.toInt())
                setBackgroundColor(if (active) 0xFF3D7EFF.toInt() else 0x33FFFFFF)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setOnClickListener {
                    bucket = if (isAll) null else name
                    rebuildChips()
                    applyFilter()
                }
            }
            val params = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            params.setMargins(dp(4), dp(2), dp(4), dp(2))
            chipBar.addView(chip, params)
        }
    }

    // ---------- 网格 ----------

    private inner class PickerAdapter : RecyclerView.Adapter<PickerHolder>() {

        override fun getItemCount(): Int = shown.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PickerHolder {
            val cell = FrameLayout(context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(96)
                ).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
            }

            val image = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF1A1A1A.toInt())
            }
            cell.addView(image, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

            val check = TextView(context).apply {
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setBackgroundColor(0x66000000.toInt())
            }
            cell.addView(check, LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END))

            val duration = TextView(context).apply {
                textSize = 10f
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundColor(0x99000000.toInt())
                setPadding(dp(4), dp(1), dp(4), dp(1))
            }
            cell.addView(
                duration,
                LayoutParams(
                    LayoutParams.WRAP_CONTENT,
                    LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END
                )
            )

            return PickerHolder(cell, image, check, duration)
        }

        override fun onBindViewHolder(holder: PickerHolder, position: Int) {
            val video = shown[position]
            val uri = video.uri
            val picked = selected.contains(uri)

            holder.check.text = if (picked) "✓" else ""
            holder.check.setBackgroundColor(
                if (picked) 0xFF3D7EFF.toInt() else 0x66000000.toInt()
            )
            holder.duration.text = mmss(video.durationMs)

            holder.root.setOnClickListener {
                if (!selected.remove(uri)) selected.add(uri)
                notifyItemChanged(position)
                refreshTitle()
            }

            val key = uri.toString()
            holder.image.tag = key
            val cached = thumbs.get(key)
            holder.image.setImageBitmap(cached)
            if (cached != null) return

            THUMB_POOL.execute {
                val bitmap = loadFrame(uri, video.durationMs)
                if (bitmap != null) thumbs.put(key, bitmap)
                post {
                    if (holder.image.tag != key) return@post
                    if (bitmap != null) holder.image.setImageBitmap(bitmap)
                }
            }
        }

        override fun onViewRecycled(holder: PickerHolder) {
            holder.image.tag = null
            holder.image.setImageDrawable(null)
            super.onViewRecycled(holder)
        }
    }

    private class PickerHolder(
        val root: FrameLayout,
        val image: ImageView,
        val check: TextView,
        val duration: TextView
    ) : RecyclerView.ViewHolder(root)

    /** 取 1 秒处（不到 1 秒的取 0）的关键帧，缩到格子大小 */
    private fun loadFrame(uri: Uri, durationMs: Long): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val timeUs = if (durationMs in 1..999L) 0L else 1_000_000L
            val full = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        THUMB_SIZE,
                        THUMB_SIZE
                    )
                } else {
                    retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
            }.getOrNull() ?: return null

            if (full.width <= THUMB_SIZE) {
                full
            } else {
                val ratio = THUMB_SIZE.toFloat() / full.width
                val small = Bitmap.createScaledBitmap(
                    full,
                    THUMB_SIZE,
                    (full.height * ratio).toInt().coerceAtLeast(1),
                    true
                )
                if (small !== full) full.recycle()
                small
            }
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun mmss(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        return String.format("%02d:%02d", total / 60, total % 60)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val THUMB_SIZE = 320

        /** 两条线程取帧，再多手机就热了 */
        private val THUMB_POOL = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "video-picker-thumb").apply { isDaemon = true }
        }
    }
}
