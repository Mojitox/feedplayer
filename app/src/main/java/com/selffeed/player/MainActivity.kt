package com.selffeed.player

import android.Manifest
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.InputType
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

class MainActivity : ComponentActivity() {

    private enum class Source { FOLDER, LIBRARY, LINKS, FAVORITES, RECENT }

    private lateinit var pager: ViewPager2
    private lateinit var adapter: FeedAdapter
    private lateinit var pool: PlayerPool
    private lateinit var hintView: TextView
    private lateinit var btnFav: ImageButton
    private lateinit var favCountView: TextView
    private lateinit var btnAutoNext: TextView
    private lateinit var btnLock: TextView
    private lateinit var btnPip: TextView
    private lateinit var btnSearch: ImageButton
    private lateinit var btnList: TextView
    private lateinit var playlist: PlaylistOverlay
    private lateinit var imagePicker: ImagePickerOverlay
    private lateinit var tabFolder: TextView
    private lateinit var tabLibrary: TextView
    private lateinit var tabRecent: TextView
    private lateinit var tabFav: TextView
    private lateinit var tabGrid: TextView
    private lateinit var tabLink: TextView

    private var currentPage = 0
    private var gridMode = false
    private var isLandscape = false
    private var source = Source.FOLDER
    private var allItems: List<FeedItem> = emptyList()
    private var baseItems: List<FeedItem> = emptyList()
    private var filterText = ""
    private var folderRoot: Uri? = null
    private var autoNext = false
    private var rotationLocked = false
    private var pipEnabled = false

    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var inForeground = false
    /** 打开系统选择器 / 跳到别的 App 时不要把播放器缩成小窗 */
    private var suppressPip = false
    /** 已经请求进小窗但系统回调还没来，这期间不能当成「切后台」去暂停 */
    private var pipRequested = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            // 永久丢失：别的音乐 App 开始播了，停下来并且不要自己恢复
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                pool.pauseAll()
                pool.forgetResume()
            }
            // 来电、导航语音、微信语音消息这类短暂打断：停住，结束后接着播
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                pool.pauseAll()
            }

            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (inForeground) pool.resumeAfterForeground()
            }
        }
    }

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
            source = Source.FOLDER
            setTabHighlight()
            loadFolder(uri)
        }

    private val askVideoPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) loadMediaLibrary() else toast("没有权限，读不到相册")
        }

    /** 选几张图，拼成一组直接置顶进流里 */
    private val pickImages =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isEmpty()) return@registerForActivityResult
            val picked = ArrayList<Uri>()
            uris.forEach { uri ->
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                picked.add(uri)
            }
            val album = FeedItem.Album(picked, Settings.imageIntervalMs)
            Pinned.add(this, album)
            toast("已置顶 ${picked.size} 张图片，每张 ${Settings.imageIntervalMs / 1000} 秒")
            playlist.hide()
            applyList(baseItems, "列表是空的", 0)
        }

    /** 相册图片的读取权限（33 起是 READ_MEDIA_IMAGES） */
    private val askImagePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) loadImagesForPicker() else toast("没有权限，读不到相册图片")
        }

    /** 选一个文件夹，把这个目录（含子目录）里的图片全部导进来 */
    private val pickImageFolder =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val uri = result.data?.data ?: return@registerForActivityResult
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            toast("正在扫描这个目录里的图片…")
            lifecycleScope.launch {
                val list = withContext(Dispatchers.IO) {
                    VideoRepo.listImagesFromTree(this@MainActivity, uri)
                }
                if (list.isEmpty()) {
                    toast("这个目录里没有图片")
                    return@launch
                }
                importPickedImages(list)
            }
        }

    /** 选一个文件夹，把里面（含子目录）的视频做成一个范围格 */
    private val pickRangeFolder =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val uri = result.data?.data ?: return@registerForActivityResult
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            toast("正在扫描这个目录里的视频…")
            lifecycleScope.launch {
                val list = withContext(Dispatchers.IO) {
                    VideoRepo.listFromTree(this@MainActivity, uri)
                }
                if (list.isEmpty()) {
                    toast("这个目录里没有视频")
                    return@launch
                }
                val name = runCatching {
                    Uri.decode(uri.lastPathSegment ?: "").substringAfterLast('/').substringAfterLast(':')
                }.getOrDefault("").ifBlank { "范围" }
                askRangeMode(name, list)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        isLandscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        pager = findViewById(R.id.pager)
        hintView = findViewById(R.id.tvHint)
        btnFav = findViewById(R.id.btnFav)
        favCountView = findViewById(R.id.tvFavCount)
        btnAutoNext = findViewById(R.id.btnAutoNext)
        btnLock = findViewById(R.id.btnLock)
        btnPip = findViewById(R.id.btnPip)
        btnSearch = findViewById(R.id.btnSearch)
        btnList = findViewById(R.id.btnList)
        tabFolder = findViewById(R.id.tabFolder)
        tabLibrary = findViewById(R.id.tabLibrary)
        tabRecent = findViewById(R.id.tabRecent)
        tabFav = findViewById(R.id.tabFav)
        tabGrid = findViewById(R.id.tabGrid)
        tabLink = findViewById(R.id.tabLink)
        pool = PlayerPool(this)

        // 缩略图墙挂在整棵树最上层，盖住底栏和右侧按钮
        playlist = PlaylistOverlay(this)
        playlist.onPick = { index ->
            playlist.hide()
            jumpToVideo(index)
        }
        playlist.onDismiss = { pool.resumeAfterForeground() }
        playlist.onAddImages = { showAddImageDialog() }
        playlist.onAddRange = { pickRangeFolder.launch(folderIntent()) }
        (findViewById<ViewGroup>(android.R.id.content)).addView(
            playlist,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        // 相册批量选图那一层，和列表层一样盖在最上面
        imagePicker = ImagePickerOverlay(this)
        imagePicker.onConfirm = { picked -> importPickedImages(picked) }
        imagePicker.onCancel = { }
        (findViewById<ViewGroup>(android.R.id.content)).addView(
            imagePicker,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        // 列表 / 选图盖着的时候，返回键先关这两层，不要直接退出 App
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    imagePicker.isShowing() -> imagePicker.hide()
                    playlist.isShowing() -> {
                        playlist.hide()
                        pool.resumeAfterForeground()
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        buildFocusRequest()

        Settings.load(this)
        autoNext = Settings.autoNext
        rotationLocked = Settings.rotationLocked
        pipEnabled = Settings.pip

        adapter = FeedAdapter(this) { position, page, items ->
            if (position == currentPage) {
                page.onCellTap = { index ->
                    requestAudioFocus()
                    pool.onCellTap(index)
                    refreshFavButton()
                    // 双列时这颗按钮显示的是「当前这一列」的播法
                    updateSideButtons()
                }
                page.onCellDoubleTap = { index -> toggleFavoriteAt(index) }
                page.onCellMenu = { index -> showCellMenu(index) }
                applyPlayModes()
                pool.attach(page, items)
            } else {
                page.onCellTap = null
                page.onCellDoubleTap = null
                page.onCellMenu = null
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

        tabFolder.setOnClickListener {
            source = Source.FOLDER
            setTabHighlight()
            suppressPip = true
            pickFolder.launch(folderIntent())
        }
        // 长按「目录」：重新挑扫描范围（换子目录 / 回到全部）
        tabFolder.setOnLongClickListener {
            val root = folderRoot
            if (root == null) {
                toast("还没选过目录")
                return@setOnLongClickListener true
            }
            lifecycleScope.launch {
                val dirs = withContext(Dispatchers.IO) {
                    VideoRepo.subDirectories(this@MainActivity, root)
                }
                if (dirs.isEmpty()) toast("这个目录没有子目录") else showScopePicker(root, dirs)
            }
            true
        }
        tabLibrary.setOnClickListener {
            source = Source.LIBRARY
            setTabHighlight()
            requestLibrary()
        }
        tabRecent.setOnClickListener { showRecent() }
        tabFav.setOnClickListener { showFavorites() }
        tabGrid.setOnClickListener { toggleGrid() }
        tabLink.setOnClickListener { showLinkDialog() }
        btnFav.setOnClickListener { toggleFavorite() }
        btnAutoNext.setOnClickListener { toggleAutoNext() }
        btnAutoNext.setOnLongClickListener {
            onAutoNextLongPress()
            true
        }
        btnLock.setOnClickListener { toggleRotationLock() }
        btnPip.setOnClickListener { togglePip() }
        btnSearch.setOnClickListener { showSearchDialog() }
        btnList.setOnClickListener { openPlaylist() }

        pool.onEnded = { index -> onCellEnded(index) }

        applyRotationLock()
        applyPlayModes()
        updateSideButtons()
        setTabHighlight()
        refreshFavButton()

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
        // 小窗里只是「界面上看不见」，一停就成了一张静态图
        if (isInPip() || pipRequested) return
        inForeground = false
        pool.pauseAll()
        abandonAudioFocus()
    }

    override fun onResume() {
        super.onResume()
        inForeground = true
        suppressPip = false
        requestAudioFocus()
        pool.resumeAfterForeground()
    }

    override fun onDestroy() {
        abandonAudioFocus()
        pool.release()
        super.onDestroy()
    }

    // ---------- 画中画 ----------

    /** 用户按 Home 或切到别的 App 时自动缩成小窗（只有开关打开才生效） */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (suppressPip) {
            suppressPip = false
            return
        }
        enterPipIfPossible()
    }

    private fun enterPipIfPossible() {
        if (!pipEnabled) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (isInPip()) return
        val player = pool.playerAt(pool.focusedIndex()) ?: return
        if (!player.isPlaying) return

        // 小窗比例跟视频走；系统要求落在 1:2.39 ~ 2.39:1 之间，超了会崩
        val size = player.videoSize
        val w = if (size.width > 0) size.width else 9
        val h = if (size.height > 0) size.height else 16
        val ratio = (w.toFloat() / h).coerceIn(1f / 2.39f, 2.39f)

        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational((ratio * 1000).toInt(), 1000))
            .build()
        pipRequested = true
        val ok = runCatching { enterPictureInPictureMode(params) }.getOrDefault(false)
        if (!ok) pipRequested = false
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pipRequested = isInPictureInPictureMode
        applyPipUi(isInPictureInPictureMode)
    }

    /** 小窗里只留画面，按钮全部收起来，底部那条黑边也去掉 */
    private fun applyPipUi(pip: Boolean) {
        val visibility = if (pip) View.GONE else View.VISIBLE
        findViewById<View>(R.id.bottomBar).visibility = visibility
        findViewById<View>(R.id.sideBar).visibility = visibility

        val lp = pager.layoutParams as FrameLayout.LayoutParams
        lp.bottomMargin = if (pip) 0 else dp(66)
        pager.layoutParams = lp

        if (pip) {
            hintView.visibility = View.GONE
        } else if (allItems.isEmpty()) {
            hintView.visibility = View.VISIBLE
        }
    }

    private fun isInPip(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode

    // ---------- 音频焦点 ----------

    private fun buildFocusRequest() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
    }

    private fun requestAudioFocus() {
        if (hasAudioFocus) return
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.requestAudioFocus(it) }
                ?: return
        } else {
            requestFocusLegacy()
        }
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun requestFocusLegacy(): Int = audioManager.requestAudioFocus(
        focusListener,
        AudioManager.STREAM_MUSIC,
        AudioManager.AUDIOFOCUS_GAIN
    )

    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            abandonFocusLegacy()
        }
        hasAudioFocus = false
    }

    @Suppress("DEPRECATION")
    private fun abandonFocusLegacy() {
        audioManager.abandonAudioFocus(focusListener)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---------- 收藏 ----------

    private fun toggleFavorite() {
        toggleFavoriteAt(pool.focusedIndex())
    }

    /** 收藏某一格（右侧心形按钮、双击画面都走这里） */
    private fun toggleFavoriteAt(index: Int) {
        val item = pool.itemAt(index)
        if (item is FeedItem.Album) {
            // 收藏夹是给视频用的队列，图片组走置顶，别混进去
            toast("图片组用「置顶」，不进收藏夹")
            return
        }
        val uri = pool.uriAt(index)
        if (uri == null) {
            toast("还没有正在播放的视频")
            return
        }
        val added = Favorites.toggle(this, uri)
        toast(if (added) "已加入收藏夹" else "已移出收藏夹")
        refreshFavButton()

        // 正在看收藏夹时取消收藏，队列要跟着变
        if (source == Source.FAVORITES) {
            loadFavorites(anchorIndex = currentPage * adapter.perPage)
        }
    }

    // ---------- 全局开关 ----------

    /**
     * 某一路播完了。单循环模式下播放器自己绕回去，这里根本不会被叫到。
     * 单列 / 宫格：由主格驱动整页翻。
     * 双列：看这一列自己设的是顺序还是随机，只给这一列换片，另一列不受影响。
     */
    private fun onCellEnded(cell: Int) {
        // 范围格：双列 / 宫格里它只在自己那盘片子里换，绝不带动主列表翻页
        if (pool.itemAt(cell) is FeedItem.Range && adapter.perPage > 1) {
            pool.advanceRangeAt(cell)
            return
        }
        val mode = pool.modeAt(cell)
        if (mode == PlayerPool.MODE_LOOP) return
        val random = mode == PlayerPool.MODE_RANDOM

        if (adapter.perPage != 2) {
            if (cell == pool.focusedIndex()) advanceToNext(random)
            return
        }

        val current = pool.itemAt(cell) ?: return
        val total = allItems.size
        if (total <= 1) return
        val step = adapter.perPage

        if (random) {
            // 随机也留在这条道上：随机挑一页，取同一列的那一段
            val pages = adapter.itemCount
            if (pages <= 1) return
            var page = currentPage
            while (page == currentPage) page = Random.nextInt(pages)
            val target = page * step + cell
            if (target >= total) return
            pool.showItem(cell, allItems[target])
            return
        }

        val here = allItems.indexOf(current)
        if (here < 0) return
        var next = here + step
        while (next >= total) next -= step
        if (next == here) next = (here + 1) % total
        if (next == here) return
        pool.showItem(cell, allItems[next])
    }

    /** 播完自动跳下一条：顺序就平滑滑一屏，随机就直跳（跨几十页平滑滚会划很久） */
    private fun advanceToNext(random: Boolean) {
        val count = adapter.itemCount
        if (count <= 1) return
        if (random) {
            var target = currentPage
            while (target == currentPage) target = Random.nextInt(count)
            pager.setCurrentItem(target, false)
        } else {
            val next = currentPage + 1
            if (next < count) pager.setCurrentItem(next, true) else pager.setCurrentItem(0, false)
        }
    }

    /** 单列 / 宫格用一套全局播法，双列用每一列自己记的那套 */
    private fun applyPlayModes() {
        val split = adapter.perPage == 2
        for (index in 0 until PlayerPool.MAX_PLAYERS) {
            val mode = if (split) Settings.splitMode(this, index) else globalMode()
            pool.setMode(index, mode)
        }
    }

    private fun globalMode(): Int = when {
        !autoNext -> PlayerPool.MODE_LOOP
        Settings.shuffle -> PlayerPool.MODE_RANDOM
        else -> PlayerPool.MODE_ORDER
    }

    private fun modeLabel(mode: Int): String = when (mode) {
        PlayerPool.MODE_RANDOM -> "随机"
        PlayerPool.MODE_ORDER -> "连播"
        else -> "单循"
    }

    private fun toggleAutoNext() {
        if (adapter.perPage == 2) {
            // 双列：点一下切当前这一列「单循环 ⇄ 随机下一条」
            val cell = pool.focusedIndex().coerceIn(0, 1)
            val next = if (Settings.splitMode(this, cell) == PlayerPool.MODE_LOOP) {
                PlayerPool.MODE_RANDOM
            } else {
                PlayerPool.MODE_LOOP
            }
            setSplitMode(cell, next)
            toast(
                if (next == PlayerPool.MODE_LOOP) "第 ${cell + 1} 列：单条循环播放"
                else "第 ${cell + 1} 列：播完随机下一条"
            )
            return
        }
        autoNext = !autoNext
        Settings.setAutoNext(this, autoNext)
        applyPlayModes()
        updateSideButtons()
        toast(
            when {
                !autoNext -> "单条循环播放"
                Settings.shuffle -> "播完随机跳一条"
                else -> "播完顺序下一条，最后一条绕回开头"
            }
        )
    }

    /** 长按「连播」：双列时给当前这一列挑播法，其它布局切顺序 ⇄ 随机 */
    private fun onAutoNextLongPress() {
        if (adapter.perPage != 2) {
            Settings.setShuffle(this, !Settings.shuffle)
            updateSideButtons()
            toast(if (Settings.shuffle) "连播顺序：随机" else "连播顺序：顺序")
            return
        }
        showModeDialog(pool.focusedIndex().coerceIn(0, 1))
    }

    /** cell 为 null 表示改全局那套（单列 / 宫格） */
    private fun showModeDialog(cell: Int?) {
        val modes = intArrayOf(
            PlayerPool.MODE_LOOP,
            PlayerPool.MODE_ORDER,
            PlayerPool.MODE_RANDOM
        )
        val labels = arrayOf("单条循环（一直重复这一条）", "播完顺序下一条", "播完随机下一条")
        val current = if (cell != null) Settings.splitMode(this, cell) else globalMode()
        val checked = modes.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(if (cell != null) "第 ${cell + 1} 列怎么播" else "播完怎么走")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val mode = modes[which]
                if (cell != null) {
                    setSplitMode(cell, mode)
                } else {
                    autoNext = mode != PlayerPool.MODE_LOOP
                    Settings.setAutoNext(this, autoNext)
                    Settings.setShuffle(this, mode == PlayerPool.MODE_RANDOM)
                    applyPlayModes()
                    updateSideButtons()
                }
                dialog.dismiss()
            }
            .show()
    }

    private fun setSplitMode(cell: Int, mode: Int) {
        Settings.setSplitMode(this, cell, mode)
        pool.setMode(cell, mode)
        updateSideButtons()
    }

    private fun toggleRotationLock() {
        rotationLocked = !rotationLocked
        Settings.setRotationLocked(this, rotationLocked)
        applyRotationLock()
        updateSideButtons()
        toast(if (rotationLocked) "方向已锁定" else "跟随手机旋转")
    }

    /** 画中画开关，默认关闭 */
    private fun togglePip() {
        pipEnabled = !pipEnabled
        Settings.setPip(this, pipEnabled)
        updateSideButtons()
        toast(if (pipEnabled) "画中画已开：切出去会缩成小窗" else "画中画已关：切出去就暂停")
    }

    /** 画面填充方式：自动 / 一直铺满 / 一直完整 */
    private fun showFrameMenu() {
        val modes = intArrayOf(Settings.FRAME_AUTO, Settings.FRAME_FILL, Settings.FRAME_FIT)
        val labels = arrayOf(
            "自动：单格完整、多格铺满",
            "一直铺满（裁掉边缘）",
            "一直完整（四周留黑）"
        )
        val checked = modes.indexOf(Settings.frameMode).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("画面")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                Settings.setFrameMode(this, modes[which])
                currentPageView()?.applyFillMode()
                toast("画面：${frameModeLabel()}")
                dialog.dismiss()
            }
            .show()
    }

    private fun frameModeLabel(): String = when (Settings.frameMode) {
        Settings.FRAME_FILL -> "铺满"
        Settings.FRAME_FIT -> "完整"
        else -> "自动"
    }

    /** GL 锐化开关，四格模式下自动不生效 */
    private fun toggleSharpen() {
        Settings.setSharpen(this, !Settings.sharpen)
        currentPageView()?.applySharpenMode()
        val on = Settings.sharpen
        val single = adapter.perPage == 1
        toast(
            when {
                !on -> "锐化已关"
                single -> "锐化已开"
                else -> "锐化已开，切回单列才生效"
            }
        )
    }

    private fun currentPageView(): PageView? {
        val recycler = pager.getChildAt(0) as? RecyclerView
        val holder = recycler?.findViewHolderForAdapterPosition(currentPage) as? FeedAdapter.PageHolder
        return holder?.page
    }

    private fun applyRotationLock() {
        requestedOrientation = if (rotationLocked) {
            ActivityInfo.SCREEN_ORIENTATION_LOCKED
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun updateSideButtons() {
        val on = 0xFFFFFFFF.toInt()
        val off = 0x80FFFFFF.toInt()
        // 双列时这颗按钮跟当前选中的那一列走
        val mode = if (adapter.perPage == 2) {
            pool.modeAt(pool.focusedIndex().coerceIn(0, 1))
        } else {
            globalMode()
        }
        btnAutoNext.text = modeLabel(mode)
        btnAutoNext.setTextColor(if (mode == PlayerPool.MODE_LOOP) off else on)
        btnLock.text = if (rotationLocked) "锁定" else "自由"
        btnLock.setTextColor(if (rotationLocked) on else off)
        btnPip.text = if (pipEnabled) "小窗" else "全屏"
        btnPip.setTextColor(if (pipEnabled) on else off)
    }

    private fun showRecent() {
        source = Source.RECENT
        setTabHighlight()
        val list = ProgressStore.recent(this)
        if (list.isEmpty()) {
            allItems = emptyList()
            adapter.submit(emptyList())
            showHint("还没有播放记录\n刷过的视频会自动排在这里")
            refreshFavButton()
            return
        }
        applyList(FeedItem.videos(list), "还没有播放记录")
    }

    private fun showFavorites() {
        if (Favorites.size(this) == 0) {
            source = Source.FAVORITES
            setTabHighlight()
            allItems = emptyList()
            adapter.submit(emptyList())
            showHint("收藏夹还是空的\n在视频上点右侧 ♥ 就能收进来")
            refreshFavButton()
            return
        }
        source = Source.FAVORITES
        setTabHighlight()
        loadFavorites(anchorIndex = 0)
    }

    private fun loadFavorites(anchorIndex: Int) {
        val list = Favorites.all(this)
        if (list.isEmpty()) {
            allItems = emptyList()
            adapter.submit(emptyList())
            showHint("收藏夹是空的")
            refreshFavButton()
            return
        }
        applyList(FeedItem.videos(list), "收藏夹是空的", anchorIndex)
    }

    private fun refreshFavButton() {
        val uri = pool.currentUri()
        val fav = uri != null && Favorites.contains(this, uri)
        btnFav.setImageResource(if (fav) R.drawable.ic_heart_on else R.drawable.ic_heart)
        favCountView.text = Favorites.size(this).toString()
    }

    // ---------- 长按菜单 ----------

    private fun showCellMenu(index: Int) {
        val item = pool.itemAt(index) ?: return
        if (item is FeedItem.Album) {
            showAlbumMenu(item)
            return
        }
        if (item is FeedItem.Range) {
            showRangeMenu(item, index)
            return
        }
        val video = item as? FeedItem.Video ?: return
        val uri = video.uri
        val player = pool.playerAt(index) ?: return

        val items = arrayOf(
            if (Favorites.contains(this, uri)) "取消收藏" else "收藏到收藏夹",
            if (pool.isMuted(index)) "打开这一格的声音" else "静音这一格",
            "播放速度（${speedLabel(player.playbackParameters.speed)}）",
            "从头播放",
            "画面：${frameModeLabel()}（点这里切换）",
            if (Settings.sharpen) "锐化：关" else "锐化：开（仅单列生效）",
            "视频信息",
            "用其他应用打开",
            "从当前列表移除",
            if (adapter.perPage == 2) {
                "这一列的播法：${modeLabel(pool.modeAt(index))}"
            } else {
                "播完怎么走：${modeLabel(globalMode())}"
            },
            if (Pinned.contains(this, item.key)) "取消置顶" else "置顶到最前面",
            "加成范围格（选一个目录，这一格自己循环）"
        )

        AlertDialog.Builder(this)
            .setTitle(displayName(uri))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val added = Favorites.toggle(this, uri)
                        toast(if (added) "已加入收藏夹" else "已移出收藏夹")
                        refreshFavButton()
                        if (source == Source.FAVORITES) {
                            loadFavorites(currentPage * adapter.perPage)
                        }
                    }
                    1 -> {
                        val nowMuted = pool.toggleMute(index)
                        toast(if (nowMuted) "这一格已静音" else "这一格已出声")
                    }
                    2 -> showSpeedMenu(index)
                    3 -> {
                        // 从头播 = 把进度记忆也清掉，否则下次进来还会跳回原处
                        ProgressStore.clear(this, uri)
                        player.seekTo(0)
                        player.play()
                    }
                    4 -> showFrameMenu()
                    5 -> toggleSharpen()
                    6 -> showVideoInfo(index, uri)
                    7 -> openWithOtherApp(uri)
                    8 -> removeFromList(item)
                    9 -> if (adapter.perPage == 2) showModeDialog(index) else showModeDialog(null)
                    10 -> {
                        val pinned = Pinned.toggle(this, item)
                        toast(if (pinned) "已置顶，会排在列表最前面" else "已取消置顶")
                        refreshList(keepPage = true)
                    }
                    11 -> pickRangeFolder.launch(folderIntent())
                }
            }
            .show()
    }

    /** 范围格：这一格自带一盘片子，只调这一格自己的事 */
    private fun showRangeMenu(item: FeedItem.Range, index: Int) {
        val items = arrayOf(
            if (item.shuffle) "改成顺序播这一格" else "改成随机播这一格",
            if (pool.isMuted(index)) "打开这一格的声音" else "静音这一格",
            "查看这一格的播放列表（${item.uris.size} 条）",
            "取消置顶（范围还在，重新选目录才能建回来）"
        )
        AlertDialog.Builder(this)
            .setTitle("范围格 · ${item.name}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val updated = FeedItem.Range(item.name, item.uris, !item.shuffle)
                        Pinned.replace(this, item.key, updated)
                        toast(if (updated.shuffle) "这一格改成随机" else "这一格改成顺序")
                        refreshList(keepPage = true)
                    }
                    1 -> {
                        val nowMuted = pool.toggleMute(index)
                        toast(if (nowMuted) "这一格已静音" else "这一格已出声")
                    }
                    2 -> showRangeList(item)
                    3 -> {
                        Pinned.remove(this, item.key)
                        toast("已取消这个范围格")
                        refreshList(keepPage = true)
                    }
                }
            }
            .show()
    }

    private fun showRangeList(item: FeedItem.Range) {
        val names = item.uris.map { FeedItem.nameOf(it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("${item.name}（${if (item.shuffle) "随机" else "顺序"}）")
            .setItems(names) { _, which ->
                pool.jumpRangeTo(pool.focusedIndex(), which)
                toast("这一格从第 ${which + 1} 条开始")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showAlbumMenu(item: FeedItem.Album) {
        val pinned = Pinned.contains(this, item.key)
        val seconds = (item.intervalMs / 1000L).coerceAtLeast(1L)
        val items = arrayOf(
            if (pinned) "取消置顶" else "置顶到最前面",
            "每张停留 ${seconds} 秒（点这里改）",
            "移出列表（图片文件不动）"
        )
        AlertDialog.Builder(this)
            .setTitle(item.displayName)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val nowPinned = Pinned.toggle(this, item)
                        toast(if (nowPinned) "已置顶" else "已取消置顶")
                        refreshList(keepPage = true)
                    }
                    1 -> showIntervalDialog(item)
                    2 -> {
                        Pinned.remove(this, item.key)
                        toast("已从置顶里移除，图片文件没删")
                        refreshList(keepPage = true)
                    }
                }
            }
            .show()
    }

    private fun showIntervalDialog(item: FeedItem.Album) {
        val options = longArrayOf(2000L, 3000L, 4000L, 5000L, 8000L, 10000L)
        val labels = options.map { "${it / 1000} 秒" }.toTypedArray()
        val checked = options.indexOf(item.intervalMs).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("每张图片停留多久")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val updated = FeedItem.Album(item.uris, options[which])
                Pinned.replace(this, item.key, updated)
                Settings.setImageInterval(this, options[which])
                toast("已改成 ${labels[which]}")
                refreshList(keepPage = true)
                dialog.dismiss()
            }
            .show()
    }

    /** 列表本身没变，只是置顶/间隔变了：按当前页重铺一遍 */
    private fun refreshList(keepPage: Boolean) {
        val anchor = if (keepPage) currentPage * adapter.perPage else 0
        applyList(baseItems, "列表是空的", anchor)
    }

    private fun showSpeedMenu(index: Int) {
        val player = pool.playerAt(index) ?: return
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val labels = speeds.map { speedLabel(it) }.toMutableList()
        labels.add("设为所有视频的默认速度")

        AlertDialog.Builder(this)
            .setTitle("播放速度")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < speeds.size) {
                    player.setPlaybackParameters(PlaybackParameters(speeds[which]))
                    toast("已切到 ${labels[which]}")
                } else {
                    val speed = player.playbackParameters.speed
                    Settings.setDefaultSpeed(this, speed)
                    pool.applyDefaultSpeed()
                    toast("以后打开的视频都用 ${speedLabel(speed)}")
                }
            }
            .show()
    }

    private fun showVideoInfo(index: Int, uri: Uri) {
        val player = pool.playerAt(index)
        val size = player?.videoSize
        val resolution = if (size == null || size.width == 0) {
            "未知（还没解码出画面）"
        } else {
            "${size.width} × ${size.height}"
        }
        val info = buildString {
            append("名称  ").append(displayName(uri)).append("\n\n")
            append("分辨率  ").append(resolution).append("\n\n")
            append("时长  ").append(formatDuration(player?.duration ?: 0L)).append("\n\n")
            append("状态  ").append(if (player?.isPlaying == true) "播放中" else "已暂停").append("\n\n")
            append("来源  ").append(uri.scheme ?: "未知").append("\n\n")
            append(uri.toString())
        }
        AlertDialog.Builder(this)
            .setTitle("视频信息")
            .setMessage(info)
            .setPositiveButton("好", null)
            .show()
    }

    private fun openWithOtherApp(uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        suppressPip = true
        runCatching { startActivity(intent) }
            .onFailure {
                suppressPip = false
                toast("手机上没找到能打开它的应用")
            }
    }

    private fun removeFromList(target: FeedItem) {
        val anchor = currentPage * adapter.perPage
        // 置顶里的东西也从置顶清单里拿掉，不然刷新一下又回来了
        if (Pinned.contains(this, target.key)) Pinned.remove(this, target.key)
        val left = baseItems.filter { it.key != target.key }
        toast("已从当前列表移除，文件没删")
        applyList(left, "列表已经空了", anchor)
    }

    private fun speedLabel(speed: Float): String {
        val text = if (speed % 1f == 0f) "${speed.toInt()}.0" else speed.toString()
        return "$text×"
    }

    private fun displayName(uri: Uri): String {
        if (uri.scheme == "content") {
            val name = runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
                    }
            }.getOrNull()
            if (!name.isNullOrBlank()) return name
        }
        val segment = uri.lastPathSegment ?: return uri.toString()
        val decoded = runCatching { Uri.decode(segment) }.getOrDefault(segment)
        return decoded.substringAfterLast('/')
    }

    private fun formatDuration(millis: Long): String {
        if (millis <= 0L) return "未知"
        val totalSeconds = millis / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format("%02d:%02d", minutes, seconds)
        }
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
        setTabHighlight()
        applyPlayModes()
        updateSideButtons()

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

    private fun setTabHighlight() {
        val on = 0xFFFFFFFF.toInt()
        val off = 0xB3FFFFFF.toInt()
        tabFolder.setTextColor(if (source == Source.FOLDER) on else off)
        tabLibrary.setTextColor(if (source == Source.LIBRARY) on else off)
        tabRecent.setTextColor(if (source == Source.RECENT) on else off)
        tabFav.setTextColor(if (source == Source.FAVORITES) on else off)
        tabLink.setTextColor(if (source == Source.LINKS) on else off)
        tabGrid.setTextColor(if (gridMode) on else off)
        tabGrid.text = when {
            gridMode -> "单列"
            isLandscape -> "双屏"
            else -> "宫格"
        }
    }

    private fun attachPage(position: Int, allowRetry: Boolean = true) {
        val recycler = pager.getChildAt(0) as? RecyclerView
        val holder = recycler?.findViewHolderForAdapterPosition(position) as? FeedAdapter.PageHolder
        if (holder != null) {
            requestAudioFocus()
            applyPlayModes()
            pool.attach(holder.page, adapter.itemsFor(position))
            refreshFavButton()
            updateSideButtons()
        } else if (allowRetry) {
            pager.post { attachPage(position, false) }
        }
    }

    /** 打开缩略图列表：先暂停，选一条就跳过去接着播 */
    private fun openPlaylist() {
        if (allItems.isEmpty()) {
            toast("列表还空着，先选个目录或相册")
            return
        }
        pool.pauseAll()
        playlist.show(allItems, currentPage * adapter.perPage)
    }

    /** 按全局序号跳到某一条：换算成第几页，直接用 setCurrentItem */
    private fun jumpToVideo(index: Int) {
        if (allItems.isEmpty()) return
        val per = adapter.perPage.coerceAtLeast(1)
        val page = (index / per).coerceIn(0, maxOf(adapter.itemCount - 1, 0))
        currentPage = page
        pager.setCurrentItem(page, false)
        pager.post { attachPage(page) }
    }

    /** 「＋图片」：相册多选 / 整目录导入 / 系统文件选择器 */
    private fun showAddImageDialog() {
        val options = arrayOf(
            "从相册批量选（缩略图多选）",
            "从文件夹导入（整个目录的图片）",
            "从文件里选（系统选择器）"
        )
        AlertDialog.Builder(this)
            .setTitle("加图片")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> importFromGallery()
                    1 -> pickImageFolder.launch(folderIntent())
                    else -> pickImages.launch(arrayOf("image/*"))
                }
            }
            .show()
    }

    /** 建范围格前问一句：这一格在目录里顺序走还是随机走 */
    private fun askRangeMode(name: String, uris: List<Uri>) {
        val choices = arrayOf(
            "顺序播（${uris.size} 条，按文件名走）",
            "随机播（${uris.size} 条）"
        )
        AlertDialog.Builder(this)
            .setTitle("「$name」这一格怎么走")
            .setItems(choices) { _, which ->
                val item = FeedItem.Range(name, uris, shuffle = which == 1)
                Pinned.addLast(this, item)
                toast("已加成范围格，排在列表最前面")
                playlist.hide()
                refreshList(keepPage = false)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun importFromGallery() {        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            loadImagesForPicker()
        } else {
            askImagePermission.launch(permission)
        }
    }

    private fun loadImagesForPicker() {
        toast("正在读相册图片…")
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                VideoRepo.listImagesFromMediaStore(this@MainActivity)
            }
            if (list.isEmpty()) {
                toast("相册里没有图片")
                return@launch
            }
            imagePicker.show(list)
        }
    }

    /** 选完问一句：合成一组循环，还是每张单独一条 */
    private fun importPickedImages(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val choices = arrayOf(
            "合成一组循环（${uris.size} 张，推荐）",
            "每张单独一条（会多出 ${uris.size} 条）"
        )
        AlertDialog.Builder(this)
            .setTitle("怎么放")
            .setItems(choices) { _, which ->
                if (which == 0) {
                    Pinned.add(this, FeedItem.Album(uris, Settings.imageIntervalMs))
                } else {
                    // 倒着加：Pinned 是往最前面插的，倒着塞顺序才和选的一样
                    uris.asReversed().forEach {
                        Pinned.add(this, FeedItem.Album(listOf(it), Settings.imageIntervalMs))
                    }
                }
                toast("已置顶，每张 ${Settings.imageIntervalMs / 1000} 秒")
                playlist.hide()
                applyList(baseItems, "列表是空的", 0)
            }
            .show()
    }

    // ---------- 数据加载 ----------

    private fun loadFolder(treeUri: Uri) {
        folderRoot = treeUri
        showHint("正在扫描文件夹…")
        lifecycleScope.launch {
            val dirs = withContext(Dispatchers.IO) {
                VideoRepo.subDirectories(this@MainActivity, treeUri)
            }
            val saved = Settings.folderScope
                ?.let { runCatching { Uri.parse(it) }.getOrNull() }
                ?.takeIf { scopeBelongsTo(treeUri, it) }

            when {
                // 子目录够多才值得让用户先挑一层，只有一个就懒得问
                dirs.size >= 2 && saved == null -> showScopePicker(treeUri, dirs)
                else -> scanTree(saved ?: treeUri)
            }
        }
    }

    /** 记住的范围必须还在这次选的根目录底下，换了目录就作废 */
    private fun scopeBelongsTo(root: Uri, scope: Uri): Boolean {
        if (root.authority != scope.authority) return false
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(root) }.getOrNull()
            ?: return false
        val scopeId = runCatching { DocumentsContract.getDocumentId(scope) }.getOrNull()
            ?: return false
        return scopeId.startsWith(rootId)
    }

    private fun showScopePicker(root: Uri, dirs: List<Pair<String, Uri>>) {
        val names = ArrayList<String>(dirs.size + 1)
        names.add("全部（含所有子目录）")
        dirs.forEach { names.add(it.first) }

        AlertDialog.Builder(this)
            .setTitle("先选个范围（${dirs.size} 个子目录）")
            .setItems(names.toTypedArray()) { _, which ->
                val scope = if (which == 0) root else dirs[which - 1].second
                Settings.setFolderScope(this, scope.toString())
                scanTree(scope)
            }
            .setNegativeButton("全部") { _, _ -> scanTree(root) }
            .setCancelable(false)
            .show()
    }

    private fun scanTree(scope: Uri) {
        showHint("正在扫描…")
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                VideoRepo.listFromTree(this@MainActivity, scope)
            }
            applyList(FeedItem.videos(list), "这个目录里没找到视频")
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
        showHint("正在读取相册…")
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                VideoRepo.listFromMediaStore(this@MainActivity)
            }
            applyList(FeedItem.videos(list), "相册里没有视频")
        }
    }

    /** 置顶的东西永远排在最前面，列表里重复的那条就去掉，避免刷到两遍 */
    private fun withPinned(list: List<FeedItem>): List<FeedItem> {
        val pinned = Pinned.all(this)
        if (pinned.isEmpty()) return list
        val pinnedKeys = pinned.map { it.key }.toHashSet()
        return pinned + list.filter { it.key !in pinnedKeys }
    }

    private fun applyList(list: List<FeedItem>, emptyMessage: String, anchorIndex: Int = 0) {
        baseItems = list
        filterText = ""
        val display = withPinned(list)
        if (display.isEmpty()) {
            allItems = emptyList()
            adapter.perPage = perPage()
            adapter.submit(emptyList())
            showHint(emptyMessage)
            refreshFavButton()
            return
        }
        allItems = display
        hintView.visibility = View.GONE
        adapter.perPage = perPage()
        adapter.submit(display)

        val pos = (anchorIndex / adapter.perPage)
            .coerceIn(0, maxOf(0, adapter.itemCount - 1))
        currentPage = pos
        pager.setCurrentItem(pos, false)
        pager.post { attachPage(pos) }
    }

    private fun showHint(text: String) {
        hintView.text = text
        hintView.visibility = View.VISIBLE
    }

    // ---------- 按文件名筛选 ----------

    private fun showSearchDialog() {
        if (baseItems.isEmpty()) {
            toast("当前列表是空的")
            return
        }
        val input = EditText(this).apply {
            hint = "输入文件名里的关键字"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(filterText)
            setSelection(text.length)
            setPadding(40, 30, 40, 30)
        }
        AlertDialog.Builder(this)
            .setTitle("筛选（共 ${baseItems.size} 条）")
            .setView(input)
            .setPositiveButton("筛选") { _, _ -> runFilter(input.text.toString()) }
            .setNeutralButton("看全部") { _, _ -> runFilter("") }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun runFilter(query: String) {
        val keyword = query.trim()
        filterText = keyword
        if (keyword.isEmpty()) {
            showFiltered(baseItems)
            return
        }
        showHint("正在筛选…")
        lifecycleScope.launch {
            val hits = withContext(Dispatchers.IO) {
                baseItems.filter { it.displayName.contains(keyword, ignoreCase = true) }
            }
            showFiltered(hits)
            toast("匹配 ${hits.size} 条")
        }
    }

    private fun showFiltered(list: List<FeedItem>) {
        val display = withPinned(list)
        if (display.isEmpty()) {
            allItems = emptyList()
            adapter.submit(emptyList())
            showHint(
                if (filterText.isEmpty()) "没有内容" else "没有名字含「$filterText」的内容"
            )
            refreshFavButton()
            return
        }
        allItems = display
        hintView.visibility = View.GONE
        adapter.perPage = perPage()
        adapter.submit(display)
        currentPage = 0
        pager.setCurrentItem(0, false)
        pager.post { attachPage(0) }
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
                if (uris.isEmpty()) {
                    toast("没有有效地址")
                } else {
                    source = Source.LINKS
                    setTabHighlight()
                    applyList(FeedItem.videos(uris), "没有有效地址")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
