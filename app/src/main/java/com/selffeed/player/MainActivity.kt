package com.selffeed.player

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var pager: ViewPager2
    private lateinit var adapter: FeedAdapter
    private lateinit var pool: PlayerPool
    private lateinit var hintView: TextView
    private lateinit var modeButton: Button

    private var currentPage = 0
    private var gridMode = false
    private var isLandscape = false

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uri = result.data?.data ?: return@registerForActivityResult
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            VideoRepo.saveTreeUri(this, uri)
            loadFolder(uri)
        }

    private val askVideoPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) loadMediaLibrary() else toast("没有权限，读不到媒体库")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        isLandscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        pager = findViewById(R.id.pager)
        hintView = findViewById(R.id.tvHint)
        modeButton = findViewById(R.id.btnMode)
        pool = PlayerPool(this)

        adapter = FeedAdapter(this) { position, page, uris ->
            if (position == currentPage) {
                page.onCellClick = { index -> pool.onCellTap(index) }
                pool.attach(page, uris)
            } else {
                page.onCellClick = null
            }
        }
        adapter.perPage = perPage()
        pager.adapter = adapter
        pager.orientation = ViewPager2.ORIENTATION_VERTICAL
        pager.offscreenPageLimit = 1

        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                currentPage = position
                attachPage(position)
            }
        })

        findViewById<Button>(R.id.btnFolder).setOnClickListener {
            pickFolder.launch(folderIntent())
        }
        findViewById<Button>(R.id.btnLibrary).setOnClickListener { requestLibrary() }
        findViewById<Button>(R.id.btnLink).setOnClickListener { showLinkDialog() }
        modeButton.setOnClickListener { toggleGrid() }
        refreshModeButton()

        VideoRepo.loadTreeUri(this)?.let { loadFolder(it) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape == isLandscape) return
        isLandscape = landscape
        // 记住当前正在看的那个视频，转屏后仍然停在它上面
        val firstVideoIndex = currentPage * adapter.perPage
        relayout(firstVideoIndex)
    }

    override fun onPause() {
        super.onPause()
        pool.pauseAll()
    }

    override fun onResume() {
        super.onResume()
        pool.resumeAfterForeground()
    }

    override fun onDestroy() {
        pool.release()
        super.onDestroy()
    }

    // ---------- 布局与分页 ----------

    /** 竖屏单列 1 / 竖屏宫格 4 / 横屏单列 1 / 横屏双屏 2 */
    private fun perPage(): Int = when {
        !gridMode -> 1
        isLandscape -> 2
        else -> 4
    }

    private fun relayout(firstVideoIndex: Int) {
        val newPer = perPage()
        adapter.perPage = newPer
        adapter.notifyDataSetChanged()
        refreshModeButton()

        if (adapter.itemCount == 0) {
            hintView.visibility = View.VISIBLE
            return
        }
        val newPos = (firstVideoIndex / newPer).coerceIn(0, adapter.itemCount - 1)
        currentPage = newPos
        pager.setCurrentItem(newPos, false)
        pager.post { attachPage(newPos) }
    }

    private fun toggleGrid() {
        val firstVideoIndex = currentPage * adapter.perPage
        gridMode = !gridMode
        relayout(firstVideoIndex)
    }

    private fun refreshModeButton() {
        modeButton.text = when {
            gridMode -> "单列"
            isLandscape -> "双屏"
            else -> "宫格"
        }
    }

    private fun attachPage(position: Int, allowRetry: Boolean = true) {
        val recycler = pager.getChildAt(0) as? RecyclerView
        val holder = recycler?.findViewHolderForAdapterPosition(position) as? FeedAdapter.PageHolder
        if (holder != null) {
            pool.attach(holder.page, adapter.urisFor(position))
        } else if (allowRetry) {
            pager.post { attachPage(position, false) }
        }
    }

    // ---------- 数据加载 ----------

    private fun loadFolder(treeUri: Uri) {
        showHint("正在扫描文件夹…")
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                VideoRepo.listFromTree(this@MainActivity, treeUri)
            }
            applyList(list, "这个文件夹里没找到视频")
        }
    }

    private fun requestLibrary() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            loadMediaLibrary()
        } else {
            askVideoPermission.launch(permission)
        }
    }

    private fun loadMediaLibrary() {
        showHint("正在读取媒体库…")
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                VideoRepo.listFromMediaStore(this@MainActivity)
            }
            applyList(list, "媒体库里没有视频")
        }
    }

    private fun applyList(list: List<Uri>, emptyMessage: String) {
        if (list.isEmpty()) {
            showHint(emptyMessage)
            adapter.submit(emptyList())
            return
        }
        hintView.visibility = View.GONE
        adapter.perPage = perPage()
        adapter.submit(list)
        currentPage = 0
        pager.setCurrentItem(0, false)
        pager.post { attachPage(0) }
    }

    private fun showHint(text: String) {
        hintView.text = text
        hintView.visibility = View.VISIBLE
    }

    // ---------- 入口 ----------

    private fun folderIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }

    private fun showLinkDialog() {
        val input = EditText(this).apply {
            hint = "每行一个视频地址（mp4 / m3u8）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            setPadding(40, 30, 40, 30)
        }
        AlertDialog.Builder(this)
            .setTitle("播放网络地址")
            .setView(input)
            .setPositiveButton("播放") { _, _ ->
                val uris = input.text.toString()
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
                    .toList()
                if (uris.isEmpty()) toast("没有有效地址") else applyList(uris, "没有有效地址")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
