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
import android.widget.LinearLayout
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.SeekBar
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
import kotlin.math.roundToInt
import kotlin.random.Random

/** 格内筛选用的临时范围格以这个前缀命名，和真正置顶的范围格区分开 */
private const val FILTER_PREFIX = "筛:"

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
    private lateinit var videoPicker: VideoPickerOverlay

    /** 媒体库全量清单 + 用户勾进来的那批（重新打开选片时会勾上） */
    private var libraryVideos: List<VideoRepo.MediaVideo> = emptyList()
    private var libraryPicked: MutableSet<Uri> = LinkedHashSet()
    private lateinit var tabFolder: TextView
    private lateinit var tabLibrary: TextView
    private lateinit var tabRecent: TextView
    private lateinit var tabFav: TextView
    private lateinit var tabGrid: TextView
    private lateinit var tabLink: TextView

    private var currentPage = 0

    /** 置顶改过、但还没重排（滑到第 1 页或打开列表时才重排，避免打断当前几格） */
    private var pinDirty = false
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
        btnList = findViewById(R.id.tabList)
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

        // 点「相册」先弹选片层，勾选确认后才进播放列表
        videoPicker = VideoPickerOverlay(this)
        videoPicker.onConfirm = { picked ->
            libraryPicked = picked.toCollection(LinkedHashSet())
            val list = libraryVideos.filter { it.uri in libraryPicked }.map { FeedItem.Video(it.uri) }
            applyList(list, "相册里没有勾选视频")
        }
        videoPicker.onCancel = { pool.resumeAfterForeground() }
        (findViewById<ViewGroup>(android.R.id.content)).addView(
            videoPicker,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        // 列表 / 选图 / 选片盖着的时候，返回键先关这几层，不要直接退出 App
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    imagePicker.isShowing() -> imagePicker.hide()
                    videoPicker.isShowing() -> {
                        videoPicker.hide()
                        pool.resumeAfterForeground()
                    }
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
                wirePage(page)
                applyPlayModes()
                pool.attach(page, items)
                reapplyCellFilters()
            } else {
                unwirePage(page)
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
                // 攒着的置顶重排：等滑到最顶上再做，这样不会把正在看的那几格打断
                if (position == 0 && pinDirty) {
                    pinDirty = false
                    // 放到下一帧再重铺，避免滚动动画没走完就 notifyDataSetChanged
                    pager.post { applyList(baseItems, "列表是空的", 0) }
                }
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
        pool.refreshCellActions()
        updateSideButtons()
    }

    /** 每格右上角的播法按钮：单循 → 连播 → 随机 循环切换，按格记住 */
    private fun cycleCellMode(index: Int) {
        // 置顶格 / 范围格自带清单，这里切的是它自己的走法：单条循环 → 列表顺序 → 列表随机
        val item = pool.itemAt(index)
        if (item is FeedItem.Range) {
            applyRangeMode(index, item, FeedItem.Range.nextMode(item.mode))
            return
        }
        val next = when (pool.modeAt(index)) {
            PlayerPool.MODE_LOOP -> PlayerPool.MODE_ORDER
            PlayerPool.MODE_ORDER -> PlayerPool.MODE_RANDOM
            else -> PlayerPool.MODE_LOOP
        }
        Settings.setSplitMode(this, index, next)
        pool.setMode(index, next)
        pool.refreshCellActions()
        updateSideButtons()
        toast("这一格：${modeLabel(next)}")
    }

    /** 多格时右侧栏只留「方向锁」「小窗」：♥ 和连播已经交给每格自己 */
    private fun syncCellChrome() {
        val visible = if (adapter.perPage == 1) View.VISIBLE else View.GONE
        btnFav.visibility = visible
        favCountView.visibility = visible
        btnAutoNext.visibility = visible
        // 多格时右侧只剩方向锁/小窗，它们会压在右列画面中间：
        // 缩小一号、半透明、贴得更靠边，少挡一点画面也少吃掉手指
        val side = dp(if (adapter.perPage == 1) 46 else 34)
        val sideAlpha = if (adapter.perPage == 1) 1f else 0.55f
        arrayOf(btnFav, btnAutoNext, btnLock, btnPip).forEach { button ->
            val lp = button.layoutParams
            if (lp.width != side || lp.height != side) {
                lp.width = side
                lp.height = side
                button.layoutParams = lp
            }
            button.alpha = sideAlpha
        }
        val sideBarView = findViewById<LinearLayout>(R.id.sideBar)
        val barLp = sideBarView.layoutParams as? android.view.ViewGroup.MarginLayoutParams
        if (barLp != null) {
            val end = dp(if (adapter.perPage == 1) 12 else 6)
            if (barLp.marginEnd != end) {
                barLp.marginEnd = end
                sideBarView.layoutParams = barLp
            }
        }
        // 多格时右上那一格自己有一排按钮（☰ ♥ 播法），🔍 就得往下让开，
        // 不然 40dp 的圆形正好压住那一排最右边的播法按钮，点不动
        val searchLp = btnSearch.layoutParams as? android.view.ViewGroup.MarginLayoutParams
        if (searchLp != null) {
            searchLp.topMargin = dp(if (adapter.perPage > 1) 46 else 12)
            btnSearch.layoutParams = searchLp
        }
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
            showAlbumMenu(item, index)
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
            if (Pinned.containsUri(this, uri)) "取消置顶（从置顶格里删掉这条）" else "置顶（单开一格，循环这一条）",
            "加成范围格（选一个目录，这一格自己循环）",
            "音量与亮度（多格也能调）"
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
                        val pinned = Pinned.toggleVideo(this, uri)
                        pinRefresh()
                        toast(
                            if (pinned) "已置顶 · 这一格只有这一条，一直循环"
                            else "已取消置顶 · 这条从置顶格里拿掉了"
                        )
                    }
                    11 -> pickRangeFolder.launch(folderIntent())
                    12 -> showVolumeBrightnessDialog()
                }
            }
            .show()
    }

    /** 范围格：这一格自带一盘片子，只调这一格自己的事 */
    private fun showRangeMenu(item: FeedItem.Range, index: Int) {
        if (item.name.startsWith(FILTER_PREFIX)) {
            showFilterCellMenu(item, index)
            return
        }
        val items = arrayOf(
            "这一格的列表（${item.uris.size} 条，点这里加删）",
            "走法：${FeedItem.Range.modeLabel(item.mode)}（点这里切）",
            if (pool.isMuted(index)) "打开这一格的声音" else "静音这一格",
            "音量与亮度（多格也能调）",
            if (item.uris.size > 1) "取消置顶（整个列表一起拆）" else "取消置顶（拆掉这一格）"
        )
        AlertDialog.Builder(this)
            .setTitle("置顶格 · ${item.name}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showRangeEditor(index, item)
                    1 -> applyRangeMode(index, item, FeedItem.Range.nextMode(item.mode))
                    2 -> {
                        val nowMuted = pool.toggleMute(index)
                        toast(if (nowMuted) "这一格已静音" else "这一格已出声")
                    }
                    3 -> showVolumeBrightnessDialog()
                    4 -> {
                        Pinned.remove(this, item.key)
                        toast("这个置顶格已拆掉")
                        pinRefresh()
                    }
                }
            }
            .show()
    }

    /** 改这一格自己的走法：单条循环 / 列表顺序 / 列表随机 */
    private fun applyRangeMode(index: Int, item: FeedItem.Range, mode: Int) {
        val updated = FeedItem.Range(item.name, item.uris, mode)
        if (item.name.startsWith(FILTER_PREFIX)) {
            cellFilters[index] = updated
        } else {
            Pinned.replace(this, item.key, updated)
            // 位置不变，只在原地换掉这条，不整页重载
            adapter.replaceQuietly(item.key, updated)
        }
        allItems = allItems.map { if (it.key == item.key) updated else it }
        pool.showItem(index, updated)
        pool.refreshCellActions()
        val label = FeedItem.Range.modeLabel(mode)
        toast(
            if (item.uris.size == 1) "这一格只有 1 条，加了内容才看得出「$label」的区别"
            else "这一格：$label"
        )
    }

    // ---------- 每一格自己的列表 ----------

    /**
     * 统一的多选弹窗：上面一排「全选 / 全不选」，下面是可勾列表。
     * 勾选状态直接写进外面传进来的 checked 数组，点确定时回调。
     */
    private fun showMultiPick(
        title: String,
        labels: Array<String>,
        checked: BooleanArray,
        hint: String = "",
        onOk: () -> Unit
    ) {
        val listView = ListView(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_list_item_multiple_choice,
                labels
            )
            choiceMode = ListView.CHOICE_MODE_MULTIPLE
            for (i in labels.indices) setItemChecked(i, checked[i])
            setOnItemClickListener { _, _, position, _ ->
                checked[position] = isItemChecked(position)
            }
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(12), dp(2))
        }
        fun actionBtn(label: String, onClick: () -> Unit) {
            val btn = TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(0xFF3D7EFF.toInt())
                setPadding(dp(6), dp(10), dp(18), dp(10))
                isClickable = true
                setOnClickListener { onClick() }
            }
            bar.addView(btn)
        }
        actionBtn("全选") {
            for (i in labels.indices) {
                checked[i] = true
                listView.setItemChecked(i, true)
            }
        }
        actionBtn("全不选") {
            for (i in labels.indices) {
                checked[i] = false
                listView.setItemChecked(i, false)
            }
        }
        if (hint.isNotBlank()) {
            val tip = TextView(this).apply {
                text = hint
                textSize = 11f
                setTextColor(0xFF999999.toInt())
            }
            bar.addView(
                tip,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                bar,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            addView(
                listView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300))
            )
        }

        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("确定") { _, _ -> onOk() }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 多格时每格右上角的 ☰：只有置顶格 / 范围格 / 图片组才有 */
    private fun showCellListEditor(index: Int) {
        when (val item = pool.itemAt(index)) {
            is FeedItem.Range ->
                // 筛出来的临时格不进置顶，加删会写坏存储，这里只给看
                if (item.name.startsWith(FILTER_PREFIX)) showRangeList(item)
                else showRangeEditor(index, item)

            is FeedItem.Album -> showAlbumEditor(index, item)
            is FeedItem.Video -> toast("这条还没建置顶格：⋯ 里先「置顶」")
            null -> Unit
        }
    }

    /** 置顶格 / 范围格的清单：点某条从那条播，添加、删除都在这 */
    private fun showRangeEditor(index: Int, item: FeedItem.Range) {
        // 第一行是走法入口，下面才是清单（点一条从那条开始播）
        val names = (listOf("走法：${FeedItem.Range.modeLabel(item.mode)}（点这里切）") +
            item.uris.map { "▶ ${FeedItem.nameOf(it)}" }).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("这一格 · ${item.uris.size} 条")
            .setItems(names) { _, which ->
                if (which == 0) {
                    pickRangeMode(index, item)
                } else {
                    pool.jumpRangeTo(index, which - 1)
                    toast("从第 $which 条开始")
                }
            }
            .setPositiveButton("添加") { _, _ -> addToRange(index, item) }
            .setNeutralButton("删除") { _, _ -> removeFromRange(index, item) }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 三种走法选一个 */
    private fun pickRangeMode(index: Int, item: FeedItem.Range) {
        val modes = intArrayOf(
            FeedItem.Range.MODE_SINGLE,
            FeedItem.Range.MODE_ORDER,
            FeedItem.Range.MODE_RANDOM
        )
        val labels = modes.map { FeedItem.Range.modeLabel(it) }.toTypedArray()
        val checked = modes.indexOf(item.mode).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("这一格怎么走")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                applyRangeMode(index, item, modes[which])
                dialog.dismiss()
            }
            .show()
    }

    /** 往这一格里加视频：从当前列表里挑，勾几条加几条 */
    private fun addToRange(index: Int, item: FeedItem.Range) {
        val candidates = allItems
            .filterIsInstance<FeedItem.Video>()
            .filter { it.uri !in item.uris }
        if (candidates.isEmpty()) {
            toast("当前列表里没有能加的视频了（可以换来源或加范围格）")
            return
        }
        val labels = candidates.map { FeedItem.nameOf(it.uri) }.toTypedArray()
        val checked = BooleanArray(candidates.size)
        showMultiPick("往这一格加视频（${candidates.size} 条可选）", labels, checked, "勾几条加几条") {
            val add = ArrayList<android.net.Uri>()
            candidates.forEachIndexed { i, video -> if (checked[i]) add.add(video.uri) }
            if (add.isEmpty()) {
                toast("一条都没勾")
            } else {
                val updated = FeedItem.Range(item.name, item.uris + add, item.mode)
                Pinned.replace(this, item.key, updated)
                toast("这一格现在 ${updated.uris.size} 条")
                pinRefresh()
            }
        }
    }

    /** 从这一格里删视频；删空了这一格就拆掉 */
    private fun removeFromRange(index: Int, item: FeedItem.Range) {
        val labels = item.uris.map { FeedItem.nameOf(it) }.toTypedArray()
        val checked = BooleanArray(item.uris.size)
        showMultiPick("从这一格删掉（${item.uris.size} 条）", labels, checked, "勾中的会被删掉") {
            val left = ArrayList<android.net.Uri>()
            item.uris.forEachIndexed { i, uri -> if (!checked[i]) left.add(uri) }
            if (left.size == item.uris.size) {
                toast("一条都没勾")
            } else {
                if (left.isEmpty()) {
                    Pinned.remove(this, item.key)
                    toast("这一格的列表空了，置顶格已拆掉")
                } else {
                    Pinned.replace(this, item.key, FeedItem.Range(item.name, left, item.mode))
                    toast("这一格剩 ${left.size} 条")
                }
                pinRefresh()
            }
        }
    }

    /** 图片组的清单：加图、删图、停留时长 */
    private fun showAlbumEditor(index: Int, item: FeedItem.Album) {
        val names = item.uris.mapIndexed { i, uri -> "${i + 1}. ${FeedItem.nameOf(uri)}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("这一格 · ${item.uris.size} 张（每张 ${item.intervalMs / 1000} 秒）")
            .setItems(names) { _, _ ->
                toast("图片格按顺序轮播，改内容用下面的添加/删除")
            }
            .setPositiveButton("添加") { _, _ -> addToAlbum(index, item) }
            .setNeutralButton("删除") { _, _ -> removeFromAlbum(index, item) }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 往图片格里加图：从当前列表里的图片组挑 */
    private fun addToAlbum(index: Int, item: FeedItem.Album) {
        val candidates = ArrayList<android.net.Uri>()
        allItems.filterIsInstance<FeedItem.Album>().forEach { album ->
            album.uris.forEach { if (it !in item.uris && it !in candidates) candidates.add(it) }
        }
        if (candidates.isEmpty()) {
            toast("当前列表里没有能加的图片（用「＋图片」再导一批）")
            return
        }
        val labels = candidates.map { FeedItem.nameOf(it) }.toTypedArray()
        val checked = BooleanArray(candidates.size)
        showMultiPick("往这一格加图片（${candidates.size} 张可选）", labels, checked, "勾几张加几张") {
            val add = ArrayList<android.net.Uri>()
            candidates.forEachIndexed { i, uri -> if (checked[i]) add.add(uri) }
            if (add.isEmpty()) {
                toast("一张都没勾")
            } else {
                val updated = FeedItem.Album(item.uris + add, item.intervalMs)
                Pinned.replace(this, item.key, updated)
                toast("这一格现在 ${updated.uris.size} 张")
                pinRefresh()
            }
        }
    }

    private fun removeFromAlbum(index: Int, item: FeedItem.Album) {
        val labels = item.uris.map { FeedItem.nameOf(it) }.toTypedArray()
        val checked = BooleanArray(item.uris.size)
        showMultiPick("从这一格删掉（${item.uris.size} 张）", labels, checked, "勾中的会被删掉") {
            val left = ArrayList<android.net.Uri>()
            item.uris.forEachIndexed { i, uri -> if (!checked[i]) left.add(uri) }
            if (left.size == item.uris.size) {
                toast("一张都没勾")
            } else {
                if (left.isEmpty()) {
                    Pinned.remove(this, item.key)
                    toast("这一格空了，已拆掉")
                } else {
                    Pinned.replace(this, item.key, FeedItem.Album(left, item.intervalMs))
                    toast("这一格剩 ${left.size} 张")
                }
                pinRefresh()
            }
        }
    }

    // ---------- 音量 / 亮度 ----------

    /**
     * 音量 + 亮度，两条滑条放一个弹窗里。
     * 多格（双列/宫格）里贴边竖滑已经关掉，这两个只能从菜单进。
     * 音量走系统媒体音量流，和实体键完全同步；亮度只改本 App 窗口。
     */
    private fun showVolumeBrightnessDialog() {
        val am = audioManager
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val windowAttr = window.attributes.screenBrightness
        val curBright = if (windowAttr >= 0f) windowAttr else systemBrightnessFraction()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        val volLabel = TextView(this).apply {
            text = "音量  $curVol / $maxVol（和实体键同步）"
            textSize = 13f
            setTextColor(0xFF333333.toInt())
        }
        box.addView(volLabel)

        val volBar = SeekBar(this).apply {
            max = maxVol
            progress = curVol
        }
        volBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                volLabel.text = "音量  $value / $maxVol（和实体键同步）"
                if (fromUser) {
                    runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0) }
                }
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}

            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        box.addView(
            volBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val brightLabel = TextView(this).apply {
            text = "亮度  ${(curBright * 100).roundToInt()}%（只影响本 App）"
            textSize = 13f
            setTextColor(0xFF333333.toInt())
        }
        box.addView(brightLabel)

        val brightBar = SeekBar(this).apply {
            max = 100
            progress = (curBright * 100).roundToInt().coerceIn(0, 100)
        }
        brightBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                brightLabel.text = "亮度  $value%（只影响本 App）"
                if (fromUser) applyWindowBrightness(value / 100f)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}

            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        box.addView(
            brightBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        AlertDialog.Builder(this)
            .setTitle("音量与亮度")
            .setView(box)
            .setPositiveButton("完成", null)
            .setNeutralButton("亮度跟随系统") { _, _ -> applyWindowBrightness(-1f) }
            .show()
    }

    /** value < 0 表示交还给系统亮度 */
    private fun applyWindowBrightness(value: Float) {
        val lp = window.attributes
        lp.screenBrightness = if (value < 0f) {
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        } else {
            value.coerceIn(0.02f, 1f)
        }
        window.attributes = lp
    }

    /** 系统亮度（0–255）换算成 0–1，取不到就给个中间值 */
    private fun systemBrightnessFraction(): Float {
        val value = runCatching {
            // 全限定名，避免和本工程里的 Settings 撞名
            android.provider.Settings.System.getInt(
                contentResolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS
            )
        }.getOrDefault(128)
        return (value / 255f).coerceIn(0.05f, 1f)
    }

    /** 格内筛选（临时范围格）的菜单：没有置顶那些事，只有清除 */
    private fun showFilterCellMenu(item: FeedItem.Range, index: Int) {
        val keyword = item.name.removePrefix(FILTER_PREFIX)
        val items = arrayOf(
            "走法：${FeedItem.Range.modeLabel(item.mode)}（点这里切）",
            if (pool.isMuted(index)) "打开这一格的声音" else "静音这一格",
            "查看这一格的筛选结果（${item.uris.size} 条）",
            "清掉这一格的筛选（回到整页原片）"
        )
        AlertDialog.Builder(this)
            .setTitle("格内筛选 · $keyword")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> applyRangeMode(index, item, FeedItem.Range.nextMode(item.mode))
                    1 -> {
                        val nowMuted = pool.toggleMute(index)
                        toast(if (nowMuted) "这一格已静音" else "这一格已出声")
                    }
                    2 -> showRangeList(item)
                    3 -> {
                        cellFilters[index] = null
                        toast("第 ${index + 1} 格恢复跟着整页走")
                        refreshList(keepPage = true)
                    }
                }
            }
            .show()
    }

    private fun showRangeList(item: FeedItem.Range) {
        val names = item.uris.map { FeedItem.nameOf(it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("${item.name}（${FeedItem.Range.modeLabel(item.mode)}）")
            .setItems(names) { _, which ->
                pool.jumpRangeTo(pool.focusedIndex(), which)
                toast("这一格从第 ${which + 1} 条开始")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showAlbumMenu(item: FeedItem.Album, index: Int) {
        val pinned = Pinned.contains(this, item.key)
        val seconds = (item.intervalMs / 1000L).coerceAtLeast(1L)
        val items = arrayOf(
            "这一格的列表（${item.uris.size} 张，点这里加删）",
            if (pinned) "取消置顶（拆掉这一格）" else "置顶（单开一格，循环这一张/这一组）",
            "每张停留 ${seconds} 秒（点这里改）",
            "移出列表（图片文件不动）"
        )
        AlertDialog.Builder(this)
            .setTitle(item.displayName)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showAlbumEditor(index, item)
                    1 -> {
                        val nowPinned = Pinned.toggle(this, item)
                        pinRefresh()
                        toast(
                            if (nowPinned) "已置顶 · 这一格只有这一组图，一直轮播"
                            else "已取消置顶"
                        )
                    }
                    2 -> showIntervalDialog(item)
                    3 -> {
                        Pinned.remove(this, item.key)
                        pinRefresh()
                        toast("已从置顶里移除，图片文件没删")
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

    /**
     * 置顶 / 取消置顶只改清单，不立刻重排。
     * 一插入一条，整个列表的格位就全往后挪一位，双列/宫格会出现
     * 「当前这四格全部重载、播放从头开始，而置顶那条被挤到第 1 页去了」。
     * 所以：不在第 1 页就先记着，等滑到最顶上再重排，等一下就能看到置顶那条在最前面。
     */
    private fun pinRefresh() {
        if (currentPage == 0) {
            pinDirty = false
            applyList(baseItems, "列表是空的", 0)
        } else {
            pinDirty = true
        }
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
        if (Pinned.contains(this, target.key)) {
            Pinned.remove(this, target.key)
        } else if (target is FeedItem.Video) {
            Pinned.stackOf(this, target.uri)?.let { Pinned.removeUri(this, it, target.uri) }
        }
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
        // 换布局后「第几格」的含义变了，格内筛选作废
        cellFilters.fill(null)
        adapter.perPage = newPer
        adapter.notifyDataSetChanged()
        setTabHighlight()
        applyPlayModes()
        updateSideButtons()
        syncCellChrome()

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

    /**
     * 一格一组的点击回调，只有「当前这一页」才接上。
     * ViewPager2 会提前 bind 下一页（那时它不是 currentPage，回调被清空），
     * 那一页翻上来之后必须重新接一次，不然四格的 ⋯ / ♥ / ☰ 全是死的。
     */
    private fun wirePage(page: PageView) {
        page.onCellTap = { index ->
            requestAudioFocus()
            pool.onCellTap(index)
            refreshFavButton()
            // 多格时这颗按钮显示的是「当前这一格」的播法
            updateSideButtons()
        }
        page.onCellDoubleTap = { index ->
            toggleFavoriteAt(index)
            pool.refreshCellActions()
        }
        page.onCellMenu = { index -> showCellMenu(index) }
        page.onCellFav = { index ->
            toggleFavoriteAt(index)
            pool.refreshCellActions()
        }
        page.onCellMode = { index -> cycleCellMode(index) }
        page.onCellList = { index -> showCellListEditor(index) }
    }

    private fun unwirePage(page: PageView) {
        page.onCellTap = null
        page.onCellDoubleTap = null
        page.onCellMenu = null
        page.onCellFav = null
        page.onCellMode = null
        page.onCellList = null
    }

    private fun attachPage(position: Int, allowRetry: Boolean = true) {
        val recycler = pager.getChildAt(0) as? RecyclerView
        val holder = recycler?.findViewHolderForAdapterPosition(position) as? FeedAdapter.PageHolder
        if (holder != null) {
            requestAudioFocus()
            applyPlayModes()
            // 这一页现在是当前页了：回调必须重新接上（它可能是在后台被 bind 的）
            wirePage(holder.page)
            pool.attach(holder.page, adapter.itemsFor(position))
            // 每一格自己的筛选要重新套回去，否则一翻页就丢
            reapplyCellFilters()
            refreshFavButton()
            updateSideButtons()
        } else if (allowRetry) {
            pager.post { attachPage(position, false) }
        }
    }

    /** 打开缩略图列表：先暂停，按文件夹分组显示，选一条就跳过去接着播 */
    private fun openPlaylist() {
        if (allItems.isEmpty()) {
            toast("列表还空着，先选个目录或相册")
            return
        }
        pool.pauseAll()
        val list = allItems
        val start = currentPage * adapter.perPage
        // 分组要给媒体库查一次相册名，放后台算，算完再弹
        lifecycleScope.launch {
            val sections = withContext(Dispatchers.IO) {
                FolderIndex.sections(this@MainActivity, list)
            }
            if (sections.isEmpty()) return@launch
            playlist.showSections(sections, start)
        }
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
                val item = FeedItem.Range(
                    name,
                    uris,
                    if (which == 1) FeedItem.Range.MODE_RANDOM else FeedItem.Range.MODE_ORDER
                )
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

    /** 点「相册」：先读全量清单，再让用户勾——不勾就不往播放列表里塞东西 */
    private fun loadMediaLibrary() {
        toast("正在读取相册…")
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                VideoRepo.listVideosFromMediaStore(this@MainActivity)
            }
            if (list.isEmpty()) {
                toast("相册里没有视频")
                return@launch
            }
            libraryVideos = list
            pool.pauseAll()
            videoPicker.show(list, libraryPicked)
        }
    }

    /** 置顶格永远排在最前面；已经在置顶格里的视频，主列表里那条就去掉，避免刷到两遍 */
    private fun withPinned(list: List<FeedItem>): List<FeedItem> {
        val pinned = Pinned.all(this)
        if (pinned.isEmpty()) return list
        val pinnedKeys = pinned.map { it.key }.toHashSet()
        val pinnedUris = HashSet<android.net.Uri>()
        pinned.forEach { item ->
            when (item) {
                is FeedItem.Range -> pinnedUris.addAll(item.uris)
                is FeedItem.Album -> pinnedUris.addAll(item.uris)
                is FeedItem.Video -> pinnedUris.add(item.uri)
            }
        }
        return pinned + list.filter { item ->
            item.key !in pinnedKeys && !(item is FeedItem.Video && item.uri in pinnedUris)
        }
    }

    private fun applyList(list: List<FeedItem>, emptyMessage: String, anchorIndex: Int = 0) {
        baseItems = list
        filterText = ""
        // 整份列表重铺了一次，攒着的置顶也一起生效了
        pinDirty = false
        // 整份列表换了，格内筛选跟着作废
        cellFilters.fill(null)
        val display = withPinned(list)
        adapter.perPage = perPage()
        syncCellChrome()
        if (display.isEmpty()) {
            allItems = emptyList()
            adapter.submit(emptyList())
            showHint(emptyMessage)
            refreshFavButton()
            return
        }
        allItems = display
        hintView.visibility = View.GONE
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

    /** 双列 / 宫格里每一格自己的筛选（null = 这一格不筛，跟着整页走） */
    private val cellFilters = arrayOfNulls<FeedItem.Range>(PlayerPool.MAX_PLAYERS)

    private fun showSearchDialog() {
        if (baseItems.isEmpty()) {
            toast("当前列表是空的")
            return
        }
        // 多格：先问筛哪一格，单独筛只影响那一格，另一格照原列表走
        if (adapter.perPage > 1) {
            val labels = ArrayList<String>()
            for (i in 0 until adapter.perPage) labels.add("只筛第 ${i + 1} 格")
            labels.add("整页一起筛（两列都变）")
            AlertDialog.Builder(this)
                .setTitle("放大镜筛哪一格")
                .setItems(labels.toTypedArray()) { _, which ->
                    if (which >= adapter.perPage) showGlobalSearchDialog() else showCellSearchDialog(which)
                }
                .show()
            return
        }
        showGlobalSearchDialog()
    }

    /** 只筛某一格：在这一格自己的轨道（第 1/3/5… 条 或 第 2/4/6… 条）里挑名字匹配的 */
    private fun showCellSearchDialog(cell: Int) {
        val input = EditText(this).apply {
            hint = "输入文件名里的关键字"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(cellFilters.getOrNull(cell)?.name?.removePrefix(FILTER_PREFIX).orEmpty())
            setSelection(text.length)
            setPadding(40, 30, 40, 30)
        }
        AlertDialog.Builder(this)
            .setTitle("只筛第 ${cell + 1} 格")
            .setView(input)
            .setPositiveButton("筛这一格") { _, _ ->
                applyCellFilter(cell, input.text.toString())
            }
            .setNeutralButton("清掉这一格的筛选") { _, _ ->
                cellFilters[cell] = null
                toast("第 ${cell + 1} 格恢复跟着整页走")
                refreshList(keepPage = true)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyCellFilter(cell: Int, query: String) {
        val keyword = query.trim()
        if (keyword.isEmpty()) {
            cellFilters[cell] = null
            refreshList(keepPage = true)
            return
        }
        val step = adapter.perPage.coerceAtLeast(1)
        val track = allItems.filterIndexed { index, _ -> index % step == cell }
        val hits = track.filter { it.displayName.contains(keyword, ignoreCase = true) }
        val uris = hits.mapNotNull { item ->
            when (item) {
                is FeedItem.Video -> item.uri
                is FeedItem.Range -> item.uris.firstOrNull()
                is FeedItem.Album -> item.uris.firstOrNull()
            }
        }
        if (uris.isEmpty()) {
            toast("这一格里没有名字含「$keyword」的")
            return
        }
        val range = FeedItem.Range(
            "$FILTER_PREFIX$keyword",
            uris,
            FeedItem.Range.MODE_ORDER
        )
        cellFilters[cell] = range
        pool.showItem(cell, range)
        toast("第 ${cell + 1} 格只放匹配的 ${uris.size} 条")
    }

    /** 换页 / 换布局后，把每一格自己的筛选重新套回去 */
    private fun reapplyCellFilters() {
        val pane = adapter.perPage
        for (index in 0 until pane) {
            val filter = cellFilters.getOrNull(index) ?: continue
            if (index >= allItems.size || index >= (PlayerPool.MAX_PLAYERS)) continue
            pool.showItem(index, filter)
        }
    }

    private fun showGlobalSearchDialog() {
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
        // 整页一起筛了，格内筛选作废，避免两套筛选打架
        cellFilters.fill(null)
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
