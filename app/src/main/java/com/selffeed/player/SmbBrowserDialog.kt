package com.selffeed.player

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * SMB 浏览页。
 *
 * 普通状态：点文件夹进去，点视频/图片从这条开始播；点「多选」进勾选状态。
 * 勾选状态：文件夹可以一次勾好几个「加入目录」，也可以和文件一起「播放所选」
 * （勾中的文件夹会递归扫里面的视频/图片），文件还能「加入随机池」，不再靠长按，全部是显式按钮。
 *
 * 视图是 Windows 资源管理器那种大图标网格：文件夹/视频/图片都给一块缩略图，
 * 文件名和大小排在下面；缩略图只读远端，不做任何写操作。
 */
class SmbBrowserDialog(
    private val activity: Activity,
    private val dir: Uri,
    private val onSetDir: (Uri) -> Unit,
    private val onPlayFolder: (Uri, String?) -> Unit,
    private val onPlayPicked: (List<Uri>, List<Uri>) -> Unit,
    private val onAddFolders: (List<Uri>) -> Unit,
    private val onAddToPool: (List<Uri>) -> Unit,
    /** 临时队列模式：点单条视频/图片直接进队列，文件夹可整夹勾选 */
    private val tempMode: Boolean = false,
    private val onAddTemp: ((List<Uri>, List<Uri>) -> Unit)? = null
) {

    private sealed class Row {
        data class Up(val parent: Uri) : Row()
        data class Dir(val entry: Smb.Entry) : Row()
        data class File(val entry: Smb.Entry) : Row()
        data class Hint(val text: String) : Row()
    }

    private class TileViews(
        val frame: FrameLayout,
        val preview: ImageView,
        val check: CheckBox,
        val play: TextView,
        val name: TextView,
        val size: TextView
    )

    private val dialog = Dialog(activity)
    private val density = activity.resources.displayMetrics.density

    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var recycler: RecyclerView
    private lateinit var btnColumns: Button
    private lateinit var btnMulti: Button
    private lateinit var btnPlayFolder: Button
    private lateinit var btnSetDir: Button
    private lateinit var btnClose: Button
    private lateinit var btnSelectAll: Button
    private lateinit var btnClear: Button
    private lateinit var btnCancelMulti: Button
    private lateinit var btnAddDirs: Button
    private lateinit var btnPlayPicked: Button
    private lateinit var btnAddPool: Button
    private lateinit var btnAddTemp: Button
    private lateinit var normalRow1: LinearLayout
    private lateinit var normalRow2: LinearLayout
    private lateinit var multiRow1: LinearLayout
    private lateinit var multiRow2: LinearLayout

    private var entries: List<Smb.Entry> = emptyList()
    private val rows = ArrayList<Row>()
    private val selected = LinkedHashSet<String>()
    private var multi = false
    private lateinit var adapter: TileAdapter
    private var spanCount = 2
    private var canFour = false
    private lateinit var columnPrefs: SharedPreferences

    fun show() {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFF1C1C20.toInt())
            }
            setPadding(dp(10), dp(12), dp(10), dp(8))
        }

        val headRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), dp(2))
        }
        titleView = TextView(activity).apply {
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFF2FFFFFF.toInt())
            setPadding(0, 0, dp(6), 0)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        btnColumns = Button(activity).apply {
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setTextColor(0xFFD6E4FF.toInt())
            backgroundTintList = android.content.res.ColorStateList.valueOf(0x2E7AA7FF)
        }
        headRow.addView(
            titleView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        headRow.addView(
            btnColumns,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        subtitleView = TextView(activity).apply {
            textSize = 12f
            setTextColor(0xFF8E8E96.toInt())
            setPadding(dp(10), 0, dp(10), dp(8))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }

        val widthDp = activity.resources.displayMetrics.widthPixels / density
        canFour = widthDp >= 600f
        columnPrefs = activity.getSharedPreferences("feed_player_smb", Context.MODE_PRIVATE)
        val savedColumns = columnPrefs.getInt("browser_cols", if (widthDp >= 600f) 3 else 2)
        spanCount = savedColumns.coerceIn(2, if (canFour) 4 else 3)
        recycler = RecyclerView(activity).apply {
            layoutManager = buildGridLayout()
            itemAnimator = null
            setPadding(dp(2), dp(2), dp(2), dp(2))
            clipToPadding = false
        }
        val listHeight = minOf(
            dp(430),
            (activity.resources.displayMetrics.heightPixels * 0.55f).toInt()
        )
        val listWrap = FrameLayout(activity).apply {
            addView(
                recycler,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    listHeight
                )
            )
        }

        normalRow1 = buttonRow()
        btnMulti = addButton(normalRow1, "多选")
        btnPlayFolder = addButton(normalRow1, "播放本文件夹")
        btnSetDir = addButton(normalRow1, "设为本目录")

        normalRow2 = buttonRow()
        btnClose = addButton(normalRow2, "关闭")

        multiRow1 = buttonRow()
        btnSelectAll = addButton(multiRow1, "全选")
        btnClear = addButton(multiRow1, "清空")
        btnCancelMulti = addButton(multiRow1, "取消多选")

        multiRow2 = buttonRow()
        btnAddDirs = addButton(multiRow2, "加入目录 0")
        btnPlayPicked = addButton(multiRow2, "播放所选 0")
        btnAddPool = addButton(multiRow2, "加入池 0")
        btnAddTemp = addButton(multiRow2, "加入队列 0")

        // 临时队列模式：不设本目录、不播放/进池，只往这一格的队列里加
        if (tempMode) {
            btnSetDir.visibility = View.GONE
            btnAddDirs.visibility = View.GONE
            btnPlayPicked.visibility = View.GONE
            btnAddPool.visibility = View.GONE
        } else {
            btnAddTemp.visibility = View.GONE
        }

        root.addView(headRow)
        root.addView(subtitleView)
        root.addView(
            listWrap,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        root.addView(normalRow1)
        root.addView(normalRow2)
        root.addView(multiRow1)
        root.addView(multiRow2)

        adapter = TileAdapter()
        recycler.adapter = adapter

        btnColumns.setOnClickListener { cycleColumns() }
        btnMulti.setOnClickListener { setMulti(true) }
        btnCancelMulti.setOnClickListener { setMulti(false) }
        btnSelectAll.setOnClickListener {
            entries.forEach { if (it.isDir || Smb.isMedia(it.name)) selected.add(it.uri.toString()) }
            refreshSelection()
        }
        btnClear.setOnClickListener {
            selected.clear()
            refreshSelection()
        }
        btnClose.setOnClickListener { dialog.dismiss() }
        btnSetDir.setOnClickListener {
            dialog.dismiss()
            onSetDir(dir)
        }
        btnPlayFolder.setOnClickListener {
            dialog.dismiss()
            onPlayFolder(dir, null)
        }
        btnAddDirs.setOnClickListener {
            val dirs = entries.filter { it.isDir && selected.contains(it.uri.toString()) }.map { it.uri }
            if (dirs.isEmpty()) {
                toast("先勾几个文件夹")
                return@setOnClickListener
            }
            dialog.dismiss()
            onAddFolders(dirs)
        }
        btnPlayPicked.setOnClickListener {
            val dirs = entries.filter { it.isDir && selected.contains(it.uri.toString()) }.map { it.uri }
            val files = entries.filter {
                !it.isDir && Smb.isMedia(it.name) && selected.contains(it.uri.toString())
            }.map { it.uri }
            if (dirs.isEmpty() && files.isEmpty()) {
                toast("先勾文件夹或视频/图片")
                return@setOnClickListener
            }
            dialog.dismiss()
            onPlayPicked(dirs, files)
        }
        btnAddPool.setOnClickListener {
            val files = entries.filter {
                !it.isDir && Smb.isMedia(it.name) && selected.contains(it.uri.toString())
            }.map { it.uri }
            if (files.isEmpty()) {
                toast("先勾几个视频或图片")
                return@setOnClickListener
            }
            dialog.dismiss()
            onAddToPool(files)
        }
        btnAddTemp.setOnClickListener {
            val dirs = entries.filter { it.isDir && selected.contains(it.uri.toString()) }.map { it.uri }
            val files = entries.filter {
                !it.isDir && Smb.isMedia(it.name) && selected.contains(it.uri.toString())
            }.map { it.uri }
            if (dirs.isEmpty() && files.isEmpty()) {
                toast("先勾文件夹或视频/图片")
                return@setOnClickListener
            }
            dialog.dismiss()
            onAddTemp?.invoke(dirs, files)
        }

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val width = (activity.resources.displayMetrics.widthPixels * 0.94f).toInt()
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        setMulti(false)
        updateTitle()
        updateColumnButton()
        dialog.show()
        load()
    }

    private fun load() {
        subtitleView.text = "正在读 ${Smb.display(dir)} · 只读 …"
        (activity as? LifecycleOwner)?.lifecycleScope?.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { Smb.list(activity, dir) }
            }
            if (!dialog.isShowing) return@launch
            result.onSuccess {
                entries = it
                rebuildRows()
                updateTitle()
                refreshSelection()
            }.onFailure {
                dialog.dismiss()
                Toast.makeText(
                    activity,
                    "连不上：${it.message ?: "检查地址、共享名、账号密码"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun open(target: Uri) {
        dialog.dismiss()
        SmbBrowserDialog(
            activity,
            target,
            onSetDir,
            onPlayFolder,
            onPlayPicked,
            onAddFolders,
            onAddToPool,
            tempMode,
            onAddTemp
        ).show()
    }

    private fun rebuildRows() {
        rows.clear()
        Smb.parent(dir)?.let { rows.add(Row.Up(it)) }
        entries.filter { it.isDir }.forEach { rows.add(Row.Dir(it)) }
        entries.filter { !it.isDir && Smb.isMedia(it.name) }.forEach { rows.add(Row.File(it)) }
        if (rows.isEmpty() || (rows.size == 1 && rows[0] is Row.Up)) {
            rows.add(Row.Hint("（这个文件夹里没有子文件夹、视频或图片）"))
        }
    }

    private fun onRowClick(row: Row) {
        when (row) {
            is Row.Up -> open(row.parent)
            is Row.Dir -> if (multi) toggle(row.entry) else open(row.entry.uri)
            is Row.File -> if (multi) {
                toggle(row.entry)
            } else if (tempMode) {
                dialog.dismiss()
                onAddTemp?.invoke(emptyList(), listOf(row.entry.uri))
            } else {
                dialog.dismiss()
                onPlayFolder(dir, row.entry.name)
            }
            else -> Unit
        }
    }

    // ---------- 大图标网格 ----------

    private inner class TileAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int =
            when (rows[position]) {
                is Row.Hint -> TYPE_HINT
                is Row.Up -> TYPE_UP
                else -> TYPE_TILE
            }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (viewType) {
                TYPE_HINT -> HintVH(buildHintView())
                TYPE_UP -> UpVH(buildUpView())
                else -> {
                    val (view, tile) = buildTileView()
                    TileVH(view, tile)
                }
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is HintVH -> (rows[position] as? Row.Hint)?.let { holder.text.text = it.text }
                is UpVH -> (rows[position] as? Row.Up)?.let { up ->
                    holder.name.text = "上一层"
                    holder.path.text = Smb.display(up.parent)
                    holder.itemView.setOnClickListener { onRowClick(up) }
                }
                is TileVH -> bindTile(holder, rows[position])
            }
        }
    }

    private inner class HintVH(val text: TextView) : RecyclerView.ViewHolder(text)

    private inner class UpVH(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = (view as ViewGroup).getChildAt(1) as TextView
        val path: TextView = (view as ViewGroup).getChildAt(2) as TextView
    }

    private inner class TileVH(view: View, val tile: TileViews) : RecyclerView.ViewHolder(view)

    private fun buildHintView(): TextView = TextView(activity).apply {
        textSize = 13f
        setTextColor(0xFF8E8E96.toInt())
        gravity = Gravity.CENTER
        setPadding(dp(6), dp(22), dp(6), dp(22))
        layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun buildUpView(): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        row.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_smb_up)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        })
        row.addView(TextView(activity).apply {
            text = "上一层"
            textSize = 14f
            setTextColor(0xFFF2FFFFFF.toInt())
            setPadding(dp(8), 0, 0, 0)
        })
        row.addView(TextView(activity).apply {
            textSize = 11f
            setTextColor(0xFF8E8E96.toInt())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(10), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun buildTileView(): Pair<View, TileViews> {
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        val frame = FrameLayout(activity).apply {
            background = tileBackground(0xFF15151A.toInt())
        }
        val preview = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0x00000000)
        }
        frame.addView(
            preview,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val play = TextView(activity).apply {
            text = "▶"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = resources.getDrawable(R.drawable.bg_circle, null)
            visibility = View.GONE
        }
        frame.addView(
            play,
            FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
        )

        val check = CheckBox(activity).apply {
            isClickable = false
            isFocusable = false
            visibility = View.GONE
            buttonTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
        }
        frame.addView(
            check,
            FrameLayout.LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.START).apply {
                setMargins(dp(2), dp(2), 0, 0)
            }
        )

        val previewHeight = when (spanCount) {
            2 -> dp(108)
            3 -> dp(88)
            else -> dp(96)
        }
        wrap.addView(
            frame,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                previewHeight
            )
        )

        val name = TextView(activity).apply {
            textSize = if (spanCount >= 3) 11f else 12f
            setTextColor(0xFFF2FFFFFF.toInt())
            maxLines = if (spanCount >= 3) 1 else 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        wrap.addView(
            name,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val size = TextView(activity).apply {
            textSize = if (spanCount >= 3) 9f else 10f
            setTextColor(0xFF8E8E96.toInt())
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, 0)
        }
        wrap.addView(
            size,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        return Pair(
            wrap,
            TileViews(frame, preview, check, play, name, size)
        )
    }

    private fun bindTile(holder: TileVH, row: Row) {
        val entry = when (row) {
            is Row.Dir -> row.entry
            is Row.File -> row.entry
            else -> return
        }
        val tile = holder.tile
        tile.name.text = entry.name
        tile.check.visibility = if (multi) View.VISIBLE else View.GONE
        tile.check.isChecked = selected.contains(entry.uri.toString())
        tile.check.setOnClickListener { onRowClick(row) }
        tile.preview.contentDescription = entry.name

        if (row is Row.Dir) {
            tile.preview.tag = null
            tile.frame.background = tileBackground(0xFF1D2A44.toInt())
            tile.preview.setPadding(dp(18), dp(18), dp(18), dp(18))
            tile.preview.scaleType = ImageView.ScaleType.CENTER_INSIDE
            tile.preview.setImageResource(R.drawable.ic_smb_folder)
            tile.play.visibility = View.GONE
            tile.size.visibility = View.GONE
        } else {
            tile.frame.background = tileBackground(0xFF15151A.toInt())
            tile.size.visibility = View.VISIBLE
            tile.size.text = Vault.sizeText(entry.size)
            tile.play.visibility = if (Smb.isImage(entry.name)) View.GONE else View.VISIBLE
            val image = Smb.isImage(entry.name)
            SmbThumbLoader.load(
                activity,
                entry.uri,
                image,
                dp(160),
                tile.preview,
                if (image) R.drawable.ic_smb_image else R.drawable.ic_smb_video,
                fallbackPaddingPx = dp(28)
            )
        }
        holder.itemView.setOnClickListener { onRowClick(row) }
    }

    private fun tileBackground(color: Int): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(10).toFloat()
        setColor(color)
    }

    // ---------- 勾选 ----------

    private fun toggle(entry: Smb.Entry) {
        val key = entry.uri.toString()
        if (selected.contains(key)) selected.remove(key) else selected.add(key)
        refreshSelection()
    }

    private fun refreshSelection() {
        if (this::adapter.isInitialized) adapter.notifyDataSetChanged()
        val dirCount = entries.count { it.isDir && selected.contains(it.uri.toString()) }
        val fileCount = entries.count {
            !it.isDir && Smb.isMedia(it.name) && selected.contains(it.uri.toString())
        }
        btnAddDirs.text = "加入目录 $dirCount"
        btnAddDirs.isEnabled = dirCount > 0
        btnPlayPicked.text = "播放所选 ${dirCount + fileCount}"
        btnPlayPicked.isEnabled = dirCount + fileCount > 0
        btnAddPool.text = "加入池 $fileCount"
        btnAddPool.isEnabled = fileCount > 0
        btnAddTemp.text = "加入队列 ${dirCount + fileCount}"
        btnAddTemp.isEnabled = dirCount + fileCount > 0
        val columnText = when (spanCount) {
            2 -> "2 列"
            3 -> "3 列紧凑"
            else -> "4 列"
        }
        subtitleView.text = when {
            multi && tempMode ->
                "只读 · 点缩略图勾选；文件夹整夹按顺序加入，文件单条加入；已选 ${dirCount + fileCount} 项 · $columnText"
            multi ->
                "只读 · 点缩略图勾选；文件夹可递归播放/加目录，文件可单播/进池；已选 ${dirCount + fileCount} 项 · $columnText"
            tempMode ->
                "只读 · 点文件夹进入，点视频/图片直接加进这一格的临时队列 · $columnText"
            else ->
                "只读 · 点文件夹进入，点视频/图片从这条开始播；点「多选」后可点缩略图勾选 · $columnText"
        }
    }

    private fun setMulti(on: Boolean) {
        multi = on
        if (!on) selected.clear()
        normalRow1.visibility = if (on) View.GONE else View.VISIBLE
        normalRow2.visibility = if (on) View.GONE else View.VISIBLE
        multiRow1.visibility = if (on) View.VISIBLE else View.GONE
        multiRow2.visibility = if (on) View.VISIBLE else View.GONE
        if (this::adapter.isInitialized) adapter.notifyDataSetChanged()
        refreshSelection()
    }

    private fun updateTitle() {
        // 只读是硬约束：这里只列目录、开读流，界面也把这句话摆在标题上
        titleView.text = "SMB · 只读 · ${Smb.display(dir)}"
    }

    private fun buildGridLayout(): GridLayoutManager =
        GridLayoutManager(activity, spanCount).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    when (rows.getOrNull(position)) {
                        is Row.Up, is Row.Hint -> spanCount
                        else -> 1
                    }
            }
        }

    /**
     * 手机：2 列 ⇄ 3 列紧凑；平板/横屏（宽 ≥600dp）：2 ⇄ 3 ⇄ 4 列。
     * 4 列在手机上不给，否则每格只有 70 多 dp，图片只剩色块。
     */
    private fun cycleColumns() {
        val next = when (spanCount) {
            2 -> 3
            3 -> if (canFour) 4 else 2
            4 -> 2
            else -> 2
        }
        applyColumns(next)
    }

    private fun applyColumns(next: Int) {
        val max = if (canFour) 4 else 3
        val target = next.coerceIn(2, max)
        if (target == spanCount) return
        val first = (recycler.layoutManager as? GridLayoutManager)
            ?.findFirstVisibleItemPosition() ?: 0
        spanCount = target
        recycler.layoutManager = buildGridLayout()
        // 3/4 列的预览块高度和文件名行数不同，直接换一套 tile
        adapter = TileAdapter()
        recycler.adapter = adapter
        if (first > 0) recycler.scrollToPosition(first)
        columnPrefs.edit().putInt("browser_cols", target).apply()
        updateColumnButton()
        refreshSelection()
    }

    private fun updateColumnButton() {
        btnColumns.text = when (spanCount) {
            2 -> "2 列"
            3 -> "3 列"
            else -> "4 列"
        }
        btnColumns.contentDescription = when (spanCount) {
            2 -> "当前两列，点击切换三列紧凑"
            3 -> "当前三列紧凑，点击切换下一档"
            else -> "当前四列，点击切回两列"
        }
    }

    private fun buttonRow(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(6), 0, 0)
    }

    private fun addButton(row: LinearLayout, label: String): Button {
        val button = Button(activity).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(4), dp(8), dp(4), dp(8))
            setTextColor(0xFFD6E4FF.toInt())
            backgroundTintList = android.content.res.ColorStateList.valueOf(0x2E7AA7FF)
        }
        row.addView(
            button,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            }
        )
        return button
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private fun toast(text: String) {
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TYPE_HINT = 0
        private const val TYPE_UP = 1
        private const val TYPE_TILE = 2
    }
}
