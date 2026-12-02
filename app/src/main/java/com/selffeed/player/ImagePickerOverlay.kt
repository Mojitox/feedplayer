package com.selffeed.player

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * 相册批量选图：四列缩略图，点一下勾选，右上「全选」，底部显示已选数量。
 * 只负责选，选中之后怎么分组由外面决定。
 */
class ImagePickerOverlay(context: Context) : FrameLayout(context) {

    var onConfirm: ((List<Uri>) -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    private var items: List<Uri> = emptyList()
    private val selected = LinkedHashSet<Uri>()
    private val adapter = PickerAdapter()
    private val grid = RecyclerView(context)
    private val titleView = TextView(context)
    private val confirmView = TextView(context)

    init {
        visibility = GONE
        setBackgroundColor(0xF7000000.toInt())
        isClickable = true

        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(8), dp(8))
        }

        titleView.setTextColor(0xFFFFFFFF.toInt())
        titleView.textSize = 14f
        titleView.text = "选择图片"
        header.addView(
            titleView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        val selectAll = TextView(context).apply {
            text = "全选"
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 13f
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener {
                selected.addAll(items)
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
        header.addView(cancel)

        grid.layoutManager = GridLayoutManager(context, 4)
        grid.adapter = adapter
        grid.setPadding(dp(4), 0, dp(4), dp(8))
        grid.clipToPadding = false

        confirmView.apply {
            text = "导入"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF3D7EFF.toInt())
            isClickable = true
            setOnClickListener {
                if (selected.isEmpty()) return@setOnClickListener
                val picked = selected.toList()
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
            grid,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        column.addView(
            confirmView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
        )
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun show(list: List<Uri>) {
        items = list
        selected.clear()
        adapter.notifyDataSetChanged()
        refreshTitle()
        visibility = VISIBLE
        bringToFront()
        grid.scrollToPosition(0)
    }

    fun hide() {
        visibility = GONE
    }

    fun isShowing(): Boolean = visibility == VISIBLE

    private fun refreshTitle() {
        titleView.text = if (selected.isEmpty()) {
            "选择图片（共 ${items.size} 张）"
        } else {
            "已选 ${selected.size} 张"
        }
        confirmView.text = if (selected.isEmpty()) "导入" else "导入 ${selected.size} 张"
    }

    // ---------- 网格 ----------

    private inner class PickerAdapter : RecyclerView.Adapter<PickerHolder>() {

        override fun getItemCount(): Int = items.size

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
            cell.addView(
                check,
                LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END)
            )

            return PickerHolder(cell, image, check)
        }

        override fun onBindViewHolder(holder: PickerHolder, position: Int) {
            val uri = items[position]
            val picked = selected.contains(uri)
            holder.check.text = if (picked) "✓" else ""
            holder.check.setBackgroundColor(
                if (picked) 0xFF3D7EFF.toInt() else 0x66000000.toInt()
            )
            holder.root.setOnClickListener {
                // 再点一次取消，否则加进已选
                if (!selected.remove(uri)) selected.add(uri)
                notifyItemChanged(position)
                refreshTitle()
            }
            holder.image.tag = uri.toString()
            holder.image.setImageDrawable(null)
            ImageLoader.load(context, uri, 320) { bitmap ->
                if (holder.image.tag == uri.toString()) holder.image.setImageBitmap(bitmap)
            }
        }
    }

    private class PickerHolder(
        val root: FrameLayout,
        val image: ImageView,
        val check: TextView
    ) : RecyclerView.ViewHolder(root)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
