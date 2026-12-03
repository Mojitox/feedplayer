package com.selffeed.player

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * SMB 浏览页。
 *
 * 普通状态：点文件夹进去，点视频/图片从这条开始播；点「多选」进勾选状态。
 * 勾选状态：文件夹可以一次勾好几个「加入目录」，也可以和文件一起「播放所选」
 * （勾中的文件夹会递归扫里面的视频/图片），文件还能「加入随机池」，不再靠长按，全部是显式按钮。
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

    private val dialog = Dialog(activity)
    private val density = activity.resources.displayMetrics.density

    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var listView: ListView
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
    private lateinit var adapter: BaseAdapter

    fun show() {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFF1C1C20.toInt())
            }
            setPadding(dp(10), dp(12), dp(10), dp(8))
        }

        titleView = TextView(activity).apply {
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFF2FFFFFF.toInt())
            setPadding(dp(10), 0, dp(10), dp(2))
            maxLines = 2
        }
        subtitleView = TextView(activity).apply {
            textSize = 12f
            setTextColor(0xFF8E8E96.toInt())
            setPadding(dp(10), 0, dp(10), dp(8))
        }

        listView = ListView(activity).apply {
            divider = ColorDrawable(0x1AFFFFFF)
            dividerHeight = dp(1)
            setPadding(0, 0, 0, 0)
            clipToPadding = false
        }
        val listHeight = minOf(
            dp(380),
            (activity.resources.displayMetrics.heightPixels * 0.52f).toInt()
        )
        val listWrap = FrameLayout(activity).apply {
            addView(
                listView,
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

        root.addView(titleView)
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

        adapter = object : BaseAdapter() {
            override fun getCount(): Int = rows.size
            override fun getItem(position: Int): Row = rows[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View =
                buildRow(rows[position])
        }
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, position, _ ->
            when (val row = rows.getOrNull(position)) {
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
        dialog.show()
        load()
    }

    private fun load() {
        subtitleView.text = "正在读 ${Smb.display(dir)} …"
        (activity as? LifecycleOwner)?.lifecycleScope?.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { Smb.list(activity, dir) }
            }
            if (!dialog.isShowing) return@launch
            result.onSuccess {
                entries = it
                rebuildRows()
                adapter.notifyDataSetChanged()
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

    private fun buildRow(row: Row): View {
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(9), dp(8), dp(9))
        }
        when (row) {
            is Row.Hint -> {
                wrap.addView(
                    TextView(activity).apply {
                        text = row.text
                        textSize = 13f
                        setTextColor(0xFF8E8E96.toInt())
                        setPadding(dp(6), dp(10), dp(6), dp(10))
                    },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }

            is Row.Up -> {
                wrap.addView(mark("⬆"))
                wrap.addView(nameText("上一层"))
                wrap.addView(hintText(Smb.display(row.parent)))
            }

            is Row.Dir -> {
                val check = checkBox(row.entry.uri)
                wrap.addView(check)
                wrap.addView(mark("📁"))
                wrap.addView(nameText(row.entry.name))
            }

            is Row.File -> {
                val check = checkBox(row.entry.uri)
                wrap.addView(check)
                wrap.addView(mark(if (Smb.isImage(row.entry.name)) "🖼" else "🎬"))
                wrap.addView(nameText(row.entry.name))
                wrap.addView(hintText(Vault.sizeText(row.entry.size)))
            }
        }
        return wrap
    }

    private fun checkBox(entryUri: Uri): CheckBox = CheckBox(activity).apply {
        isClickable = false
        isFocusable = false
        visibility = if (multi) View.VISIBLE else View.GONE
        isChecked = selected.contains(entryUri.toString())
        layoutParams = LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun mark(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 16f
        setPadding(0, 0, dp(8), 0)
    }

    private fun nameText(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 14f
        setTextColor(0xFFF2FFFFFF.toInt())
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    private fun hintText(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 11f
        setTextColor(0xFF8E8E96.toInt())
        setPadding(dp(8), 0, 0, 0)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = dp(170)
    }

    private fun toggle(entry: Smb.Entry) {
        val key = entry.uri.toString()
        if (selected.contains(key)) selected.remove(key) else selected.add(key)
        refreshSelection()
    }

    private fun refreshSelection() {
        adapter.notifyDataSetChanged()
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
        subtitleView.text = when {
            multi && tempMode ->
                "勾文件夹 = 整个文件夹的视频/图片按顺序加入，勾文件 = 单条加入；已选 ${dirCount + fileCount} 项"
            multi ->
                "勾文件夹可递归播放或加入目录，勾视频/图片可单播或进池；已选 ${dirCount + fileCount} 项"
            tempMode ->
                "点文件夹进入，点视频/图片直接加进这一格的临时队列"
            else ->
                "点文件夹进入，点视频/图片从这条开始播"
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
        titleView.text = "SMB · ${Smb.display(dir)}"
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
}
