package com.selffeed.player

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.widget.BaseAdapter
import android.widget.ImageView
import java.io.File
import java.util.concurrent.Executors
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.util.Rational
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.PopupMenu
import android.widget.ArrayAdapter
import android.view.animation.DecelerateInterpolator
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.random.Random


/** SAF 有时候给不出 MIME，靠后缀认图片，别把图当视频塞给播放器 */
private val IMAGE_SUFFIX = arrayOf(
    ".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".heic", ".heif", ".avif"
)

class MainActivity : ComponentActivity() {

    private enum class Source { FOLDER, FAVORITES, VAULT }

    private lateinit var pager: ViewPager2
    private lateinit var adapter: FeedAdapter
    private lateinit var pool: PlayerPool
    private lateinit var hintView: TextView
    private lateinit var btnFav: ImageButton
    private lateinit var btnRotate: TextView
    private lateinit var favCountView: TextView
    private lateinit var btnAutoNext: TextView
    private lateinit var btnLock: TextView
    private lateinit var btnPip: TextView
    private lateinit var btnList: TextView
    private lateinit var playlist: PlaylistOverlay

    private lateinit var tabFolder: TextView
    private lateinit var tabFav: TextView
    private lateinit var tabVault: TextView
    private lateinit var tabPool: TextView
    private lateinit var bottomBar: android.view.ViewGroup
    private lateinit var btnDrawer: TextView
    private lateinit var tabGrid: TextView

    /** 底栏现在是不是展开着（默认收起，进小窗再回来要恢复原样） */
    private var drawerOpen = false

    private var currentPage = 0

    /** 用户翻页代数：每次真的换页 +1。自动跳页排了队等 pager 停稳，靠它判断「人已经走了」 */
    private var pageGen = 0

    /** 手指按下时的 y：宫格滑到底还继续上滑要认这个方向 */
    private var swipeDownY = 0f

    /** 手指按下时停在哪一页：只有整段手势没翻动页码，才算「滑到边界要绕回」 */
    private var swipeStartPage = 0

    private var isLandscape = false
    /** 宫格开关：true = 竖屏四宫格（点底栏「宫格」切换），false = 单列/双列 */
    private var gridMode = false
    private var source = Source.FOLDER
    private var allItems: List<FeedItem> = emptyList()
    private var baseItems: List<FeedItem> = emptyList()

    /** 未打乱的显示列表；随机模式会给 allItems 换一份打乱的，关掉随机再换回来 */
    private var displayItems: List<FeedItem> = emptyList()
    private var shuffledItems: List<FeedItem>? = null

    /** 随机池模式：开着的时候三种布局都按池子那份顺序播 */
    private var poolMode = false
    /** 池子这一轮洗好的顺序 */
    private var poolOrder: List<FeedItem> = emptyList()
    /** 真实来源（目录 / 收藏 / 链接）的列表，退出随机池时靠它还原 */
    private var rawItems: List<FeedItem> = emptyList()
    /** 进四宫格时重洗一次池子 */
    private var poolReshufflePending = false
    /** 这次扫描的结果直接当新的一组随机内容（点「目录」时置上） */
    private var scanIntoPool = false

    /**
     * 四宫格专用：「屏快照」。上滑就是在末尾追加一屏，四格各按自己的播法出内容。
     * null = 走普通「列表切片」（单列 / 双列）。
     */
    private var screenItems: MutableList<FeedItem>? = null
    /** 顺序 / 随机队列用：普通条目 */
    private var baseQueue: List<FeedItem> = emptyList()
    private var cellShown = arrayOfNulls<FeedItem>(4)
    private var cellPos = IntArray(4)
    private var randomPool: MutableList<FeedItem> = ArrayList()
    /** 已经给哪一页追加过「下一屏」，防止重复追加 */
    private var screenAppendedFor = -1
    /** 每一屏在 screenItems 里的起始下标（列表不足 4 条时第一屏会更短，不能直接 page*4） */
    private val screenOffsets = ArrayList<Int>()
    /** 每一格走过的内容（最多 30 条），格里的 ↩ 靠它退回去 */
    private val cellHistory = Array(4) { ArrayDeque<FeedItem>() }
    /** ↩ 退掉的那些，↪ 能再往前捡回来（最多 30 条） */
    private val cellForward = Array(4) { ArrayDeque<FeedItem>() }
    /** 「目录」可以选好几个文件夹，扫的时候全部扫、合并去重 */
    private val folderScopes = ArrayList<Uri>()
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
            val uri = result.data?.data
            if (result.resultCode != RESULT_OK || uri == null) {
                // 这一下没选（按了返回）：已选的别丢，提醒一句从菜单里接着扫
                if (folderScopes.isNotEmpty()) {
                    toast("已保存 ${folderScopes.size} 个文件夹，从「目录 → 重新扫描」开始")
                }
                return@registerForActivityResult
            }
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            if (folderScopes.none { it.toString() == uri.toString() }) {
                folderScopes.add(uri)
            }
            persistScopes()
            source = Source.FOLDER
            setTabHighlight()
            askAddMoreOrScan()
        }

    /** 哪一格正在等用户挑文件（换内容用），选完即清 */
    private var replaceCellIndex = -1

    /** 哪一格在等用户多选（换临时队列用） */
    private var replaceQueueCell = -1

    /** true = 这次多选是往现有临时队列里追加，不是新建 */
    private var queueAppend = false


    /** 每一格自己的「画面转 90°」状态；换页/换布局时按格号带过去 */
    private val cellRotated = BooleanArray(PlayerPool.MAX_PLAYERS)

    /** 每一格的「临时队列」：多选出来的视频/图片拼成一圈循环；null = 这一格没在用 */
    private val cellTemp = arrayOfNulls<List<Uri>>(PlayerPool.MAX_PLAYERS)
    private val cellTempPos = IntArray(PlayerPool.MAX_PLAYERS)
    /** 换临时内容之前这一格是什么、什么播法，退出时原样还回去 */
    private val cellTempBackup = arrayOfNulls<FeedItem>(PlayerPool.MAX_PLAYERS)
    private val cellTempMode = IntArray(PlayerPool.MAX_PLAYERS) { PlayerPool.MODE_LOOP }
    /** 临时队列自己怎么播：单条循环 / 顺序 / 随机，默认顺序 */
    private val cellTempPlayMode = IntArray(PlayerPool.MAX_PLAYERS) { PlayerPool.MODE_ORDER }
    /** 临时队列内部的 ↩ ↪（只存队列里的下标，绝不跨回原内容） */
    private val cellTempBack = Array(PlayerPool.MAX_PLAYERS) { ArrayDeque<Int>() }
    private val cellTempForward = Array(PlayerPool.MAX_PLAYERS) { ArrayDeque<Int>() }

    /**
     * 「换这一格的内容」：只挑一个视频或一张图，替换这一格现在播的东西。
     * 不动主列表；想还原点这一格的 ↩。
     */
    private val pickCellMedia =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val cell = replaceCellIndex
            replaceCellIndex = -1
            if (uri == null) return@registerForActivityResult
            if (cell !in 0 until PlayerPool.MAX_PLAYERS) return@registerForActivityResult
            replaceCellContent(cell, uri)
        }

    /** 「这一格换成临时队列」：多选视频/图片，拼成一圈循环播，不动主列表 */
    private val pickCellQueue =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            val cell = replaceQueueCell
            val append = queueAppend
            replaceQueueCell = -1
            queueAppend = false
            if (uris.isEmpty()) return@registerForActivityResult
            if (cell !in 0 until PlayerPool.MAX_PLAYERS) return@registerForActivityResult
            if (append) appendTempQueue(cell, uris) else startTempQueue(cell, uris)
        }

    /** 随机池：多选视频/图片加进池子（池子是持久的，顺序每次重洗，不存） */
    private val pickPoolFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isEmpty()) {
                // 空池时取消了选择：留一句提示，别回到纯黑屏
                if (loadPool().isEmpty() && folderScopes.isEmpty()) {
                    showHint("还没有内容：点「目录」选本地或 SMB")
                }
                return@registerForActivityResult
            }
            val list = loadPool().toMutableList()
            var added = 0
            uris.forEach { uri ->
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                if (list.none { it == uri.toString() }) {
                    list.add(uri.toString())
                    added++
                }
            }
            savePool(list)
            toast("随机池加了 $added 条，现在 ${list.size} 条")
            // 加完直接按池子开播（三种布局都用这份顺序）
            applyPoolNow()
        }

    /** 保险箱导入：多选视频/图片，拷一份进私有目录（原文件不动） */
    private val pickVaultFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) importVault(uris)
        }

    /** 保险箱导出：挑一个文件夹，把里面的视频 / 图片拷出去 */
    private val pickVaultExportDir =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) exportVaultTo(uri)
        }

    /** 导出配置：池子 + 收藏 + 设置，写成一个 JSON（重装后还能读回来） */
    private val exportBackup =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri == null) return@registerForActivityResult
            val text = runCatching { Backup.build(this) }.getOrNull()
            if (text == null) {
                toast("配置读取失败，没导出")
                return@registerForActivityResult
            }
            val ok = runCatching {
                val out = contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("这个位置打不开")
                out.use {
                    it.write(text.toByteArray(Charsets.UTF_8))
                    it.flush()
                }
            }.isSuccess
            toast(if (ok) "配置已导出，重装后再点「导入配置」" else "导出失败，换个位置再试")
        }

    /** 导入配置：读回备份文件，覆盖池子/收藏/设置，然后直接按池子开播 */
    private val importBackup =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val text = runCatching {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
            if (text.isNullOrBlank()) {
                toast("这个文件读不出来")
                return@registerForActivityResult
            }
            val summary = runCatching { Backup.describe(text) }.getOrNull()
            if (summary == null) {
                toast("这不是 FeedPlayer 的备份文件")
                return@registerForActivityResult
            }
            AlertDialog.Builder(this)
                .setTitle("导入配置")
                .setMessage("文件里有 $summary。\n会用文件里的内容覆盖现在的随机池和收藏，设置也跟着改。\n\n目录授权还在原来的手机上，换手机的话导完要重新选一次目录。")
                .setPositiveButton("导入") { _, _ -> doRestore(text) }
                .setNegativeButton("取消", null)
                .show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        runSplash()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        isLandscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        pager = findViewById(R.id.pager)
        hintView = findViewById(R.id.tvHint)
        btnFav = findViewById(R.id.btnFav)
        btnRotate = findViewById(R.id.btnRotate)
        favCountView = findViewById(R.id.tvFavCount)
        btnAutoNext = findViewById(R.id.btnAutoNext)
        btnLock = findViewById(R.id.btnLock)
        btnPip = findViewById(R.id.btnPip)
        btnList = findViewById(R.id.tabList)
        tabFolder = findViewById(R.id.tabFolder)
        tabFav = findViewById(R.id.tabFav)
        tabVault = findViewById(R.id.tabVault)
        tabGrid = findViewById(R.id.tabGrid)
        tabPool = findViewById(R.id.tabPool)
        bottomBar = findViewById(R.id.bottomBar)
        btnDrawer = findViewById(R.id.btnDrawer)
        pool = PlayerPool(this)

        // 缩略图墙挂在整棵树最上层，盖住底栏和右侧按钮
        playlist = PlaylistOverlay(this)
        playlist.onPick = { index ->
            playlist.hide()
            jumpToVideo(index)
        }
        playlist.onDismiss = { pool.resumeAfterForeground() }
        (findViewById<ViewGroup>(android.R.id.content)).addView(
            playlist,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        // 列表盖着的时候，返回键先关它，不要直接退出 App
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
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
            } else {
                unwirePage(page)
            }
        }
        adapter.perPage = perPage()
        pager.adapter = adapter
        pager.orientation = ViewPager2.ORIENTATION_VERTICAL
        pager.offscreenPageLimit = 1

        // 滑到边界再继续滑：单列/双列绕回另一端；四宫格（无屏快照时）重洗一副牌从第一屏开始
        pager.post {
            (pager.getChildAt(0) as? RecyclerView)?.addOnItemTouchListener(
                object : RecyclerView.OnItemTouchListener {
                    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                        when (e.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                swipeDownY = e.y
                                swipeStartPage = currentPage
                            }
                            MotionEvent.ACTION_UP -> {
                                val dy = swipeDownY - e.y
                                // 单列/双列：到底再上滑 = 绕回第一条；顶上再下滑 = 跳到最后一页
                                val stayed = currentPage == swipeStartPage
                                if (stayed && adapter.perPage <= 2 && adapter.itemCount > 1) {
                                    if (dy > dp(48).toFloat() && currentPage == adapter.itemCount - 1) {
                                        jumpToPage(0, false)
                                    } else if (-dy > dp(48).toFloat() && currentPage == 0) {
                                        jumpToPage(adapter.itemCount - 1, false)
                                    }
                                }
                                val forward = dy > dp(48).toFloat()
                                // 屏快照模式下四宫格没有「最后一屏」，一直往下接，不用再洗牌
                                if (forward && stayed && adapter.perPage == 4 && screenItems == null &&
                                    adapter.itemCount > 1 &&
                                    currentPage == adapter.itemCount - 1
                                ) {
                                    reshuffleToStart()
                                }
                            }
                        }
                        return false
                    }

                    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {}

                    override fun onRequestDisallowInterceptTouchEvent(disallow: Boolean) {}
                }
            )
        }

        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                currentPage = position
                // 换了一页就算一代：排着队的自动跳页（随机/顺序）全部作废，不许事后把人拽走
                pageGen++
                attachPage(position)
                // 四宫格：走到最后一屏就提前算好下一屏，下一次上滑才有东西翻
                pager.post { appendScreenIfNeeded(currentPage) }
            }
        })

        // 点「目录」：换根目录 / 在当前目录里换一层，两个入口并成一个
        tabFolder.setOnClickListener { showFolderMenu() }
        // 「保险箱」：私有目录，相册和文件管理器看不到，播放器直接按 File 读
        tabVault.setOnClickListener { showVaultMenu() }
        tabFav.setOnClickListener {
            poolMode = false
            showFavorites()
        }
        tabGrid.setOnClickListener { toggleGrid() }
        // 「池」：直接开随机池面板
        tabPool.setOnClickListener { showPoolDialog() }
        // 抽屉把手：点一下展开底栏，再点收起
        btnDrawer.setOnClickListener { toggleBottomBar() }
        btnFav.setOnClickListener { toggleFavorite() }
        btnRotate.setOnClickListener { toggleCellRotation(0) }
        btnAutoNext.setOnClickListener { toggleAutoNext() }
        btnAutoNext.setOnLongClickListener {
            onAutoNextLongPress()
            true
        }
        btnLock.setOnClickListener { toggleRotationLock() }
        btnPip.setOnClickListener { togglePip() }
        btnList.setOnClickListener { openPlaylist() }

        pool.onEnded = { index -> onCellEnded(index) }
        pool.onBroken = { index, uri -> onCellBroken(index, uri) }

        applyRotationLock()
        applyPlayModes()
        updateSideButtons()
        setTabHighlight()
        refreshFavButton()

        poolMode = loadPool().isNotEmpty()
        val scopes = loadScopes()
        if (scopes.isNotEmpty()) {
            folderScopes.clear()
            folderScopes.addAll(scopes)
            if (poolMode) {
                // 池子优先：先把现成的内容铺出来播，SMB 放到后台自动同步；
                // 同步只改池子清单，不碰当前画面，新内容下次重洗/重启生效
                applyPoolNow()
                // 先让首帧出画，5 秒后再递归扫目录，别和 4 路开流抢 NAS
                pager.postDelayed({
                    if (!isFinishing && !isDestroyed) syncSmbPoolInBackground(scopes)
                }, 5000L)
            } else {
                scanScopes(rewash = false)
            }
        } else if (poolMode) {
            // 还没选过目录：直接把池子铺出来
            applyPoolNow()
        }
        if (!poolMode && folderScopes.isEmpty()) {
            // 空池首屏：先让用户挑内容从哪来（本地还是 SMB），别直接甩系统选择器
            pager.postDelayed({
                if (!poolMode && folderScopes.isEmpty() && !isFinishing) showEmptyPicker()
            }, 450L)
        }
    }

    /** 空池引导：本地文件 / 本地文件夹 / SMB，三选一 */
    private fun showEmptyPicker() {
        showHint("还没有内容：先选本地资源，或连接 SMB")
        val actions = arrayOf(
            "本地视频 / 图片（多选）",
            "本地文件夹（整个目录参与随机）",
            "SMB 网络（NAS / Windows 共享）"
        )
        AlertDialog.Builder(this)
            .setTitle("还没有内容")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> runCatching { pickPoolFiles.launch(arrayOf("video/*", "image/*")) }
                        .onFailure { toast("这个手机上找不到能选文件的应用") }
                    1 -> startPickFolder()
                    2 -> {
                        // 没存过位置就直接进登录表单；存过就先列出来，顶部还有「新增」
                        if (Smb.servers(this).isEmpty()) {
                            editSmbServer(null) { server -> browseSmb(server.root) }
                        } else {
                            showSmbServers()
                        }
                    }
                }
            }
            .setNegativeButton("稍后", null)
            .show()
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
        poolThumbPool.shutdownNow()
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

    /** 小窗里只留画面，按钮全部收起来；回到全屏时底栏按原来的开合状态恢复，别自己弹出来挡画面 */
    private fun applyPipUi(pip: Boolean) {
        val visibility = if (pip) View.GONE else View.VISIBLE
        findViewById<View>(R.id.sideBar).visibility = visibility
        bottomBar.visibility = if (pip || !drawerOpen) View.GONE else View.VISIBLE
        btnDrawer.visibility = visibility

        val lp = pager.layoutParams as FrameLayout.LayoutParams
        lp.bottomMargin = if (pip) 0 else dp(22)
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
        if (item is FeedItem.Photo) {
            // 收藏夹只收视频，图片本来就在播放池里
            toast("图片不进收藏夹（收藏只收视频）")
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
     * 单列：由主格驱动整页翻。
     * 双列 / 四宫格：每一格自己换自己的（顺序 +perPage、随机挑一页取同一格位），
     * 谁先播完谁先换，绝不因为某一格片子长就把别的格冻在那儿等。
     */
    /**
     * 兜底：这一格没有任何下一条可换的时候，把当前这条从头再放一遍。
     * 目标是任何一种布局都不会停在最后一帧不动。
     */
    private fun restartCell(cell: Int) {
        val item = pool.itemAt(cell) ?: return
        // 图片格没有素材也没在「播」：只把计时器推回起点。
        // 这里必须 return —— 否则下面会去 play() 那路播放器，把它上一支视频的
        // 声音在没画面的情况下重新放出来。
        if (item is FeedItem.Photo) {
            cellAt(cell)?.restartPhotoFrame()
            return
        }
        val player = pool.playerAt(cell) ?: return
        runCatching {
            player.seekTo(0)
            player.play()
        }
    }

    /** 上一次「打不开就剔掉」是什么时候，防止一堆坏文件连着把界面刷几十遍 */
    private var lastBrokenFixMs = 0L

    /** 网络临时列表的连败计数：连续 3 条打不开就认为网络断了 */
    private var smbFailStreak = 0
    private var smbFailReset: Runnable? = null

    /**
     * 池子里的某一条打不开了（文件删了、换手机、SD 卡换路径、授权失效）：
     * 直接从池子里剔掉，然后接着放别的——不然随机到它就是一格黑住。
     */
    private fun onCellBroken(cell: Int, uri: Uri?) {
        if (uri == null) return
        // 临时铺出来的网络列表（不是随机池）：坏一条就跳下一条，
        // 但连续坏 3 条就认为网络断了，停下来别空转
        if (!poolMode && uri.scheme == "smb") {
            handleSmbBroken(cell, uri)
            return
        }
        if (!poolMode) return
        val key = uri.toString()
        if (!key.startsWith("content://") && !key.startsWith("file://")) return
        if (!loadPool().contains(key)) return
        val now = System.currentTimeMillis()
        if (now - lastBrokenFixMs < 1500L) return
        lastBrokenFixMs = now
        val left = loadPool().filterNot { it == key }
        savePool(left)
        toast("「${displayName(uri)}」打不开了，已从随机池剔掉")
        // 回调是在播放器的监听里进来的，换片子这件事挪到下一帧做，别在监听里重挂 Surface
        pager.post {
            if (left.isEmpty()) {
                poolMode = false
                applyList(rawItems, "随机池空了，重新选一组内容", 0)
            } else {
                val anchor = (currentPage * adapter.perPage).coerceAtLeast(0)
                applyPoolNow(anchor)
            }
        }
    }

    /**
     * 网络临时列表里的 SMB 坏条目：先留 1.5 秒提示，再自动跳下一条。
     * 连续 3 条都打不开 = NAS / 网络大概率断了，停下提示，避免一路空转。
     */
    private fun handleSmbBroken(cell: Int, uri: Uri) {
        smbFailStreak++
        if (smbFailStreak >= 3) {
            smbFailStreak = 0
            showHint("网络连不上：连续 3 条都打不开，检查 NAS / Wi-Fi 后再试")
            toast("连续 3 条 SMB 打不开，先停下")
            return
        }
        // 下一条能正常播一阵，就把连败清掉；一直坏就会在 1.5 秒后继续累加。
        // 窗口盖过 SMB 连接超时（8 秒），连续坏三条来得及累加，正常看一会儿又会清零。
        smbFailReset?.let { pager.removeCallbacks(it) }
        val reset = Runnable { smbFailStreak = 0 }
        smbFailReset = reset
        pager.postDelayed(reset, 15000L)

        val gen = pageGen
        val key = uri.toString()
        cellAt(cell)?.showLabel("这条打不开，1.5 秒后跳下一条")
        pager.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            // 用户自己滑走了 / 这一格已经换了：别把人拽回去
            if (gen != pageGen) return@postDelayed
            val now = pool.itemAt(cell)?.key
            if (now != key && now != "photo:$key") return@postDelayed
            skipBrokenNetwork(cell)
        }, 1500L)
    }

    /** 坏掉的 SMB 条目：按当前布局强行走下一条（忽略「单条循环」，不然会原地重试） */
    private fun skipBrokenNetwork(cell: Int) {
        if (cellTemp.getOrNull(cell) != null) {
            if ((cellTemp[cell]?.size ?: 0) <= 1) {
                showHint("这一格的网络队列只有一条，打不开；检查 NAS / 网络")
                return
            }
            advanceTemp(cell)
            return
        }
        if (screenItems != null) {
            // 四宫格：只换这一格，同格位 +4 绕圈，绝不跨到别人那一列
            val queue = baseQueue
            if (queue.size <= 1) {
                showHint("网络列表里只有这一条，打不开；检查 NAS / 网络")
                return
            }
            val current = pool.itemAt(cell)
            val idx = if (current == null) -1 else queue.indexOfFirst { it.key == current.key }
            var next = if (idx >= 0) idx + 4 else cell
            if (next >= queue.size) next %= 4
            if (next >= queue.size) next = 0
            val item = queue[next]
            if (current != null && item.key == current.key) return
            cellShown[cell] = item
            cellPos[cell] = next
            pool.showItem(cell, item)
            return
        }
        val total = allItems.size
        if (total <= 1) {
            showHint("网络列表里只有这一条，打不开；检查 NAS / 网络")
            return
        }
        if (adapter.perPage <= 1) {
            // 坏条目直接跳，不做平滑滚动（从最后一页绕回第一页会滚很久）
            val count = adapter.itemCount
            if (count > 1) jumpToPage((currentPage + 1) % count, false)
            return
        }
        // 双列：这一格换自己那一列的下一行，不动别的格
        val current = pool.itemAt(cell) ?: return
        val here = allItems.indexOf(current)
        if (here < 0) return
        var next = here + adapter.perPage
        if (next >= total) next = here % adapter.perPage
        if (next >= total) next = 0
        if (next == here) return
        pool.showItem(cell, allItems[next])
    }

    private fun onCellEnded(cell: Int) {
        // 临时队列：这一格播完就绕到队列里下一条，走到末尾回到第一条继续循环
        if (cellTemp.getOrNull(cell) != null) {
            advanceTemp(cell)
            return
        }
        val mode = pool.modeAt(cell)
        if (mode == PlayerPool.MODE_LOOP) {
            restartCell(cell)
            return
        }
        // 手指正按着屏幕（用户自己在滑）：这时候跳页等于是抢方向盘，直接不做
        if (pager.scrollState == ViewPager2.SCROLL_STATE_DRAGGING) return
        // 四宫格走屏快照：格内播完就按这一格自己的队列换，不碰主列表
        if (screenItems != null) {
            advanceScreenCell(cell)
            return
        }
        val random = mode == PlayerPool.MODE_RANDOM

        // 只有单列靠「整页翻」走；双列 / 四宫格都是每一格自己换自己的，
        // 谁先播完谁换，不再等那一格里最长的那条（以前四格只能聚焦格翻页，其余就干等着）
        if (adapter.perPage <= 1) {
            if (cell == pool.focusedIndex()) advanceToNext(random) else restartCell(cell)
            return
        }

        val current = pool.itemAt(cell) ?: return
        val total = allItems.size
        if (total <= 1) {
            restartCell(cell)
            return
        }
        val step = adapter.perPage

        if (random) {
            // 随机：随机挑一页，取同一格位那一条
            val pages = adapter.itemCount
            if (pages <= 1) {
                restartCell(cell)
                return
            }
            var page = currentPage
            var guard = 0
            while ((page == currentPage || page * step + cell >= total) && guard++ < 24) {
                page = Random.nextInt(pages)
            }
            val target = page * step + cell
            if (target >= total || target == allItems.indexOf(current)) {
                restartCell(cell)
                return
            }
            pushCellHistory(cell, current)
            rememberCellShown(cell, allItems[target])
            pool.showItem(cell, allItems[target])
            return
        }

        val here = allItems.indexOf(current)
        if (here < 0) {
            restartCell(cell)
            return
        }
        var next = here + step
        if (next >= total) {
            // 到底了只回「本格位这一列」的第一条（cell、cell+step…），
            // 绝不跨到别人格位上——否则四格会串成同一条视频
            next = here % step
        }
        if (next >= total) next = 0
        if (next == here) {
            restartCell(cell)
            return
        }
        pushCellHistory(cell, current)
        rememberCellShown(cell, allItems[next])
        pool.showItem(cell, allItems[next])
    }

    /** 四宫格：这一格播完了，按它自己的播法换下一条（单循的格根本不会走到这里） */
    private fun advanceScreenCell(cell: Int) {
        if (cell !in 0 until 4) return
        if (baseQueue.isEmpty()) {
            restartCell(cell)
            return
        }
        // 临时队列的格按队列自己的播法走，不走主队列
        if (cellTemp[cell] != null) {
            if (cellTempPlayMode[cell] != PlayerPool.MODE_LOOP) advanceTemp(cell)
            return
        }
        val item: FeedItem = nextInQueue(cell) ?: run {
            // 队列里没有下一条：当前这条从头再来，绝不停死
            restartCell(cell)
            return
        }
        pushCellHistory(cell, pool.itemAt(cell) ?: cellShown[cell])
        cellShown[cell] = item
        pool.showItem(cell, item)
    }

    /** 按这一格的播法算队列里的下一条：顺序 = 同格位 +4，随机 = 从随机队列抽；单循返回 null */
    private fun nextInQueue(cell: Int): FeedItem? {
        if (baseQueue.isEmpty() || cell !in 0 until 4) return null
        return when (Settings.splitMode(this, cell)) {
            PlayerPool.MODE_RANDOM -> nextRandomItem(cellShown[cell])

            PlayerPool.MODE_ORDER -> {
                var p = cellPos[cell] + 4
                if (p >= baseQueue.size) p %= 4
                if (p >= baseQueue.size) p = 0
                cellPos[cell] = p
                baseQueue[p]
            }

            else -> null
        }
    }

    /** 双列（没有屏快照）时按主列表的格位序列算下一条 */
    private fun nextInList(cell: Int): FeedItem? {
        if (allItems.size <= 1) return null
        val step = adapter.perPage.coerceAtLeast(1)
        val current = pool.itemAt(cell) ?: return null
        if (Settings.splitMode(this, cell) == PlayerPool.MODE_RANDOM) {
            var guard = 0
            var pick: FeedItem = current
            do {
                pick = allItems[Random.nextInt(allItems.size)]
            } while (pick.key == current.key && guard++ < 24)
            return pick
        }
        val here = allItems.indexOf(current)
        if (here < 0) {
            restartCell(cell)
            return null
        }
        var next = here + step
        if (next >= allItems.size) next %= step
        if (next >= allItems.size) next = 0
        return allItems[next]
    }

    /** 换列表 / 换布局时把每格的历史、前进栈、临时队列一起清零 */
    private fun clearCellStates() {
        cellHistory.forEach { it.clear() }
        cellForward.forEach { it.clear() }
        cellTemp.fill(null)
        cellTempBackup.fill(null)
        cellTempPos.fill(0)
        cellTempBack.forEach { it.clear() }
        cellTempForward.forEach { it.clear() }
    }

    /** 四宫格里这一格换过片：记下来，之后上滑出新屏时「单条循环」的格才会带着它走 */
    private fun rememberCellShown(cell: Int, item: FeedItem) {
        if (screenItems == null) return
        if (cell !in 0 until 4) return
        cellShown[cell] = item
        // 手指正滑着的时候 currentPage 已经指向下一页了，这时候回写会写到别人屏上，先不写
        if (pager.scrollState != ViewPager2.SCROLL_STATE_IDLE) return
        writeCellSnapshot(cell, item)
    }

    /** 把这一格现在的内容写回「当前这一屏」的快照，下滑回来看到的就是它 */
    private fun writeCellSnapshot(cell: Int, item: FeedItem) {
        val list = screenItems ?: return
        val base = screenOffsets.getOrNull(currentPage) ?: return
        val at = base + cell
        if (at in list.indices) {
            list[at] = item
            adapter.replaceAt(at, item)
        }
    }

    /** 换位之后，把已经铺出来的每一屏都照同一份映射整体搬一遍，上滑下滑看到的都是新顺序 */
    private fun permuteScreenBlocks(map: IntArray) {
        val list = screenItems ?: return
        val n = map.size
        if (n < 2) return
        for (base in screenOffsets) {
            if (base < 0 || base + n > list.size) continue
            val block = Array(n) { list[base + it] }
            for (to in 0 until n) {
                val item = block[map[to]]
                list[base + to] = item
                adapter.replaceAt(base + to, item)
            }
        }
    }

    /** 临时队列正占着哪些内容 */
    private fun tempOccupiedUris(): HashSet<String> {
        val uris = HashSet<String>()
        for (i in 0 until PlayerPool.MAX_PLAYERS) {
            cellTemp.getOrNull(i)?.forEach { uris.add(it.toString()) }
        }
        return uris
    }

    /**
     * 临时队列独占：被某格临时占着的内容先从主队列里剔掉，
     * 顺序/随机往下走时不会再撞见同一条；退出临时内容时再放回队列。
     */
    private fun rebuildBaseQueue() {
        if (screenItems == null) return
        val taken = tempOccupiedUris()
        val plain = displayItems
        val left = if (taken.isEmpty()) plain else plain.filter { item ->
            when (item) {
                is FeedItem.Video -> item.uri.toString() !in taken
                is FeedItem.Photo -> item.uri.toString() !in taken
                else -> true
            }
        }
        // 全被占光了也不能让队列空着，退回完整列表
        baseQueue = left.ifEmpty { plain.ifEmpty { displayItems } }
        // 队列变了，格位游标按当前内容重新对齐，别指到别人身上；
        // 临时队列的格不动：它显示的是队列内容，但主队列游标得接着原来的往下走，
        // 不能按队列那条去主队列里找（会让后面几屏重复或跳条）
        for (i in 0 until PlayerPool.MAX_PLAYERS) {
            if (cellTemp.getOrNull(i) != null) continue
            if (baseQueue.isEmpty()) {
                cellPos[i] = i
                continue
            }
            val shown = cellShown.getOrNull(i) ?: continue
            val at = baseQueue.indexOfFirst { it.key == shown.key }
            cellPos[i] = if (at >= 0) at else i.coerceIn(0, baseQueue.size - 1)
        }
    }

    /** 临时队列当前这一条（只算，不动任何状态）；队列空了返回 null */
    private fun tempItemAt(cell: Int): FeedItem? {
        val list = cellTemp.getOrNull(cell) ?: return null
        if (list.isEmpty()) return null
        val pos = cellTempPos.getOrNull(cell)?.coerceIn(0, list.size - 1) ?: 0
        val uri = list[pos]
        val mime = if (uri.scheme == "smb") {
            Smb.mimeOf(uri.lastPathSegment.orEmpty())
        } else {
            runCatching { contentResolver.getType(uri) }.getOrNull().orEmpty()
        }
        return if (mime.startsWith("image")) FeedItem.Photo(uri) else FeedItem.Video(uri)
    }

    /** 换片之前先把当前这条压进这一格的历史，↩ 才有得退；同时前进栈作废 */
    private fun pushCellHistory(cell: Int, item: FeedItem?) {
        if (item == null || cell !in 0 until 4) return
        val stack = cellHistory[cell]
        if (stack.lastOrNull()?.key == item.key) return
        while (stack.size >= 30) stack.removeFirst()
        stack.addLast(item)
        cellForward[cell].clear()
        syncCellArrows()
    }

    /** 格里的 ↩：退回这一格上一个内容，被退掉的那条记进前进栈 */
    private fun prevCell(cell: Int) {
        if (cell !in 0 until 4) return
        // 临时队列有自己的栈：只在队列内部退，绝不跨回被顶掉的原内容
        if (cellTemp[cell] != null) {
            prevTemp(cell)
            return
        }
        val stack = cellHistory[cell]
        if (stack.isEmpty()) return
        val current = pool.itemAt(cell) ?: cellShown[cell]
        val item = stack.removeLast()
        if (current != null) {
            val forward = cellForward[cell]
            while (forward.size >= 30) forward.removeFirst()
            forward.addLast(current)
        }
        cellShown[cell] = item
        pool.showItem(cell, item)
        writeCellSnapshot(cell, item)
        syncCellArrows()
    }

    /** 格里的 ↪：先走前进栈（退回来看完再往前），栈空就按这一格的播法往下一条 */
    private fun nextCell(cell: Int) {
        if (cell !in 0 until 4) return
        if (cellTemp[cell] != null) {
            nextTemp(cell)
            return
        }
        val current = pool.itemAt(cell) ?: cellShown[cell]
        val forward = cellForward[cell]
        val item: FeedItem? = if (forward.isNotEmpty()) {
            forward.removeLast()
        } else if (screenItems != null) {
            nextInQueue(cell)
        } else {
            nextInList(cell)
        }
        if (item == null) {
            syncCellArrows()
            return
        }
        if (current != null) {
            val back = cellHistory[cell]
            while (back.size >= 30) back.removeFirst()
            back.addLast(current)
        }
        cellShown[cell] = item
        pool.showItem(cell, item)
        writeCellSnapshot(cell, item)
        syncCellArrows()
    }

    /** 这一格自己的声音开关：多格可以同时开两格，互不抢 */
    private fun toggleCellSound(cell: Int) {
        val nowMuted = pool.toggleMute(cell)
        toast(if (nowMuted) "第 ${cell + 1} 格静音" else "第 ${cell + 1} 格出声")
        pool.refreshCellActions()
        syncCellArrows()
    }

    /** 多格才有 ↩ ↪；↩ 看历史，↪ 看前进栈或这一格的播法 */
    private fun syncCellArrows() {
        val recycler = pager.getChildAt(0) as? RecyclerView ?: return
        val holder = recycler.findViewHolderForAdapterPosition(currentPage) as? FeedAdapter.PageHolder ?: return
        val multi = adapter.perPage > 1
        holder.page.cells.forEachIndexed { i, c ->
            c.onPrevClick = { prevCell(i) }
            c.onNextClick = { nextCell(i) }
            c.onBackClick = { exitTemp(i) }
            c.onSoundClick = { toggleCellSound(i) }
            c.setSoundOn(!pool.isMuted(i))
            // 临时队列用自己的栈：↩ ↪ 只在这一圈内容里走，不跨回被顶掉的原内容
            if (cellTemp[i] != null) {
                c.setPrevVisible(cellTempBack[i].isNotEmpty())
                c.setNextVisible(
                    cellTempForward[i].isNotEmpty() ||
                        ((cellTemp[i]?.size ?: 0) > 1 &&
                            cellTempPlayMode[i] != PlayerPool.MODE_LOOP)
                )
            } else {
                c.setPrevVisible(multi && cellHistory[i].isNotEmpty())
                c.setNextVisible(
                    multi && (cellForward[i].isNotEmpty() ||
                        Settings.splitMode(this, i) != PlayerPool.MODE_LOOP)
                )
            }
            // 「原」：临时队列的格显示；单选替换过的格也显示，点一下还原原来那条
            c.setBackVisible(cellTemp[i] != null || cellTempBackup[i] != null)
        }
    }

    /** 用户挑完文件：把这一格换成它；旧内容留在 ↩ 的栈里，能退回去 */
    private fun replaceCellContent(cell: Int, uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val mime = contentResolver.getType(uri) ?: ""
        val item: FeedItem = if (mime.startsWith("image")) {
            FeedItem.Photo(uri)
        } else {
            FeedItem.Video(uri)
        }
        val current = pool.itemAt(cell) ?: cellShown[cell]
        // 第一次换的时候记住原来那条，之后菜单里的「退出临时内容」靠它还原
        if (cellTemp[cell] == null && cellTempBackup[cell] == null) {
            cellTempBackup[cell] = current
        }
        pushCellHistory(cell, current)
        cellShown[cell] = item
        pool.showItem(cell, item)
        writeCellSnapshot(cell, item)
        // 双列 / 单列没有屏快照：直接改这一页在列表里的那一条，翻页回来也还是新内容
        if (screenItems == null) {
            val at = currentPage * adapter.perPage.coerceAtLeast(1) + cell
            if (at in allItems.indices) {
                val copy = allItems.toMutableList()
                copy[at] = item
                allItems = copy
                adapter.replaceAt(at, item)
            }
        }
        syncCellArrows()
        toast("这一格已换成 ${displayName(uri)}")
    }

    /** 打开系统选择器，视频图片都能选（单选，直接替换这一格） */
    private fun askReplaceCell(cell: Int) {
        if (cell !in 0 until PlayerPool.MAX_PLAYERS) return
        replaceCellIndex = cell
        runCatching {
            pickCellMedia.launch(arrayOf("video/*", "image/*"))
        }.onFailure {
            replaceCellIndex = -1
            toast("这个手机上找不到能选文件的应用")
        }
    }

    /** 多选：拼成这一格的临时循环队列 */
    private fun askReplaceQueue(cell: Int) {
        if (cell !in 0 until PlayerPool.MAX_PLAYERS) return
        chooseQueueSource(cell, append = false)
    }

    /** 临时队列从哪来：本机文件选择器、SMB 网络目录，或者现在这个随机池 */
    private fun chooseQueueSource(cell: Int, append: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(if (append) "往临时队列加内容" else "换成临时队列")
            .setItems(
                arrayOf("从本机选（可多选）", "从网络（SMB）选…", "从随机池选（多选）")
            ) { _, which ->
                when (which) {
                    0 -> launchLocalQueuePicker(cell, append)
                    1 -> showSmbServersForTemp(cell, append)
                    else -> pickQueueFromPool(cell, append)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 直接从现有随机池里勾几条当临时队列，不重新选文件 */
    private fun pickQueueFromPool(cell: Int, append: Boolean) {
        val uris = loadPool()
        if (uris.isEmpty()) {
            toast("随机池还是空的，先加内容")
            return
        }
        val labels = uris.mapIndexed { index, text ->
            val uri = Uri.parse(text)
            val name = displayName(uri)
            val image = IMAGE_SUFFIX.any { name.lowercase().endsWith(it) } ||
                (uri.scheme == "smb" && Smb.isImage(name))
            "${index + 1}. " + (if (image) "🖼 " else "🎬 ") + name
        }.toTypedArray()
        val checked = BooleanArray(uris.size)
        var titleDialog: AlertDialog? = null

        val dialog = AlertDialog.Builder(this)
            .setTitle("从随机池选 · 已选 0")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
                titleDialog?.setTitle("从随机池选 · 已选 ${checked.count { it }}")
            }
            .setPositiveButton("加入队列", null)
            .setNeutralButton("全选", null)
            .setNegativeButton("取消", null)
            .create()
        titleDialog = dialog

        fun refreshTitle() {
            dialog.setTitle("从随机池选 · 已选 ${checked.count { it }}")
        }

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val picked = uris.filterIndexed { index, _ -> checked[index] }
                    .map { Uri.parse(it) }
                if (picked.isEmpty()) {
                    toast("一条都没选")
                    return@setOnClickListener
                }
                dialog.dismiss()
                applyTempPicked(cell, append, picked)
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val selectAll = checked.any { !it }
                for (i in checked.indices) checked[i] = selectAll
                val list = dialog.listView
                for (i in 0 until list.count) list.setItemChecked(i, selectAll)
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).text = if (selectAll) "清空" else "全选"
                refreshTitle()
            }
        }
        dialog.show()
    }

    private fun launchLocalQueuePicker(cell: Int, append: Boolean) {
        replaceQueueCell = cell
        queueAppend = append
        runCatching {
            pickCellQueue.launch(arrayOf("video/*", "image/*"))
        }.onFailure {
            replaceQueueCell = -1
            queueAppend = false
            toast("这个手机上找不到能选文件的应用")
        }
    }

    /**
     * 开一条临时队列：多选出来的视频/图片按选择顺序排一圈，播完绕回第一条。
     * 不写进列表，只在这台设备本次运行里有效；原来的内容记在
     * cellTempBackup 里，随时能从 ⋯ 菜单退出还原。
     */
    private fun startTempQueue(cell: Int, uris: List<Uri>) {
        val list = ArrayList<Uri>()
        uris.forEach { uri ->
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            if (list.none { it.toString() == uri.toString() }) list.add(uri)
        }
        if (list.isEmpty()) return
        val current = pool.itemAt(cell) ?: cellShown[cell]
        if (cellTemp[cell] == null && cellTempBackup[cell] == null) {
            cellTempBackup[cell] = current
        }
        if (cellTemp[cell] == null) {
            cellTempMode[cell] = pool.modeAt(cell)
            cellTempPlayMode[cell] = PlayerPool.MODE_ORDER
        }
        cellTemp[cell] = list
        cellTempPos[cell] = 0
        cellTempBack[cell].clear()
        cellTempForward[cell].clear()
        // 队列自己的播法：单条循环就原地转，顺序/随机播完往下走；退出时把原播法还回去
        pool.setMode(cell, cellTempPlayMode[cell])
        if (current != null) pushCellHistory(cell, current)
        // 这几条归这一格独占：主队列让开，别再刷到同一条
        rebuildBaseQueue()
        showTempFrame(cell)
        toast("这一格换成临时队列 · ${list.size} 条 · ${tempModeLabel(cellTempPlayMode[cell])}")
    }

    /** 把临时队列里当前这一条挂上去 */
    private fun showTempFrame(cell: Int) {
        val list = cellTemp[cell] ?: return
        if (list.isEmpty()) return
        val pos = cellTempPos[cell].coerceIn(0, list.size - 1)
        cellTempPos[cell] = pos
        val uri = list[pos]
        val mime = if (uri.scheme == "smb") {
            Smb.mimeOf(uri.lastPathSegment.orEmpty())
        } else {
            contentResolver.getType(uri) ?: ""
        }
        val item: FeedItem = if (mime.startsWith("image")) {
            FeedItem.Photo(uri)
        } else {
            FeedItem.Video(uri)
        }
        cellShown[cell] = item
        pool.showItem(cell, item)
        // 不写屏快照：快照里这一格要一直留着「主队列里本来该播的」那条，
        // 临时队列播到第几条只由 cellTempPos 决定，退出时各屏才好各还原各的
        cellAt(cell)?.showLabel("临时 ${pos + 1}/${list.size}")
        syncCellArrows()
    }

    /** 临时队列播完一条：顺序绕到下一圈、随机抽一条；单条循环的格压根不会走到这里 */
    private fun advanceTemp(cell: Int) {
        val list = cellTemp[cell] ?: return
        if (list.isEmpty()) return
        // 只在队列自己的栈里记，主列表的 ↩ 栈一概不碰
        val back = cellTempBack[cell]
        while (back.size >= 30) back.removeFirst()
        back.addLast(cellTempPos[cell])
        cellTempForward[cell].clear()
        val pos = if (cellTempPlayMode[cell] == PlayerPool.MODE_RANDOM) {
            if (list.size <= 1) 0 else {
                var pick = cellTempPos[cell]
                var guard = 0
                while (pick == cellTempPos[cell] && guard++ < 24) {
                    pick = Random.nextInt(list.size)
                }
                pick
            }
        } else {
            (cellTempPos[cell] + 1) % list.size
        }
        cellTempPos[cell] = pos
        showTempFrame(cell)
    }

    /** 临时队列的播法循环：单条循环 → 顺序 → 随机 */
    private fun cycleTempMode(cell: Int) {
        if (cellTemp[cell] == null) {
            toast("这一格没有临时队列，先从 ⋯ 里换成临时队列")
            return
        }
        cellTempPlayMode[cell] = when (cellTempPlayMode[cell]) {
            PlayerPool.MODE_LOOP -> PlayerPool.MODE_ORDER
            PlayerPool.MODE_ORDER -> PlayerPool.MODE_RANDOM
            else -> PlayerPool.MODE_LOOP
        }
        pool.setMode(cell, cellTempPlayMode[cell])
        // 播法变了，播放器状态跟着重挂一次，免得停在上一套规则里
        pool.showItem(cell, pool.itemAt(cell) ?: cellShown[cell] ?: return)
        pool.refreshCellActions()
        syncCellArrows()
        toast("临时队列：${tempModeLabel(cellTempPlayMode[cell])}")
    }

    private fun tempModeLabel(mode: Int): String = when (mode) {
        PlayerPool.MODE_LOOP -> "单条循环"
        PlayerPool.MODE_RANDOM -> "随机"
        else -> "顺序"
    }

    /** 队列内 ↩：只在临时队列的条目里退，退到头就停住，不会跳出队列 */
    private fun prevTemp(cell: Int) {
        val back = cellTempBack[cell]
        if (back.isEmpty()) {
            toast("已经到临时队列第一条了")
            return
        }
        val forward = cellTempForward[cell]
        while (forward.size >= 30) forward.removeFirst()
        forward.addLast(cellTempPos[cell])
        jumpTempTo(cell, back.removeLast())
        syncCellArrows()
    }

    /** 队列内 ↪：先捡回退掉的那条，栈空就按队列播法往下一条 */
    private fun nextTemp(cell: Int) {
        val list = cellTemp[cell] ?: return
        if (list.size <= 1) {
            toast("临时队列只有这一条")
            return
        }
        val forward = cellTempForward[cell]
        if (forward.isNotEmpty()) {
            val back = cellTempBack[cell]
            while (back.size >= 30) back.removeFirst()
            back.addLast(cellTempPos[cell])
            jumpTempTo(cell, forward.removeLast())
        } else if (cellTempPlayMode[cell] == PlayerPool.MODE_LOOP) {
            toast("临时队列现在是单条循环，想往下走先在 ⋯ 里切成顺序或随机")
            return
        } else {
            advanceTemp(cell)
        }
        syncCellArrows()
    }

    /** 队列内直接切到某一格（不动栈） */
    private fun jumpTempTo(cell: Int, pos: Int) {
        val list = cellTemp[cell] ?: return
        if (list.isEmpty()) return
        cellTempPos[cell] = pos.coerceIn(0, list.size - 1)
        showTempFrame(cell)
    }

    /** 退出临时内容：队列和单张替换都还原；队列按「各屏各还原」，单张替换回到换之前那一条 */
    private fun exitTemp(cell: Int) {
        val backup = cellTempBackup[cell]
        val queue = cellTemp[cell]
        if (queue == null && backup == null) {
            toast("这一格没有临时内容")
            return
        }
        cellTemp[cell] = null
        cellTempPos[cell] = 0
        cellTempBackup[cell] = null
        cellTempBack[cell].clear()
        cellTempForward[cell].clear()
        if (queue != null) pool.setMode(cell, cellTempMode[cell])
        // 队列退出：当前这一屏用它自己快照里的那条，别的屏也一样，各还原各的；
        // 单张替换没有队列，直接回换之前那一条
        val own = if (queue != null) adapter.itemsFor(currentPage).getOrNull(cell) else null
        val target = own ?: backup
        if (target != null) {
            cellShown[cell] = target
            pool.showItem(cell, target)
            if (queue == null) {
                writeCellSnapshot(cell, target)
            }
            if (screenItems == null) {
                val at = currentPage * adapter.perPage.coerceAtLeast(1) + cell
                if (at in allItems.indices) {
                    val copy = allItems.toMutableList()
                    copy[at] = target
                    allItems = copy
                    adapter.replaceAt(at, target)
                }
            }
        }
        // 临时内容退掉了，这几条重新放回主队列
        val cursor = cellPos[cell]
        rebuildBaseQueue()
        // 这一格的主队列游标接着原来的往下走，别因为退出队列跳回去、让后面几屏重复
        cellPos[cell] = cursor.coerceIn(0, (baseQueue.size - 1).coerceAtLeast(0))
        pool.refreshCellActions()
        syncCellArrows()
        toast("已回到原来的内容")
    }

    /** 问挪到第几格；四宫格是 1-4，双列是 1-2 */
    private fun askMoveCell(cell: Int) {
        val n = adapter.perPage.coerceIn(1, PlayerPool.MAX_PLAYERS)
        if (n < 2) {
            toast("单列只有一格，没得挪")
            return
        }
        val labels = (0 until n).map { i ->
            if (i == cell) "第 ${i + 1} 格（现在就在这）" else "挪到第 ${i + 1} 格，其余顺延"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("把第 ${cell + 1} 格换到哪")
            .setItems(labels) { _, which -> moveCellTo(cell, which) }
            .show()
    }

    /**
     * 把第 cell 格整体挪到 dest 位，中间几格顺延：
     * 3→0 就是 0→1、1→2、2→3。内容、播法、↩↪ 历史、临时队列都跟着走。
     */
    private fun moveCellTo(cell: Int, dest: Int) {
        val n = adapter.perPage.coerceIn(1, PlayerPool.MAX_PLAYERS)
        if (cell !in 0 until n || dest !in 0 until n || cell == dest) return
        // map[新位置] = 旧位置
        val map = IntArray(n) { it }
        if (dest < cell) {
            for (i in dest until cell) map[i + 1] = i
            map[dest] = cell
        } else {
            for (i in cell + 1..dest) map[i - 1] = i
            map[dest] = cell
        }
        // 先把旧状态整份拍下来，再按 map 写回去，否则搬一半就被覆盖了
        val shown = Array(n) { pool.itemAt(it) ?: cellShown[it] }
        val hist = Array(n) { cellHistory[it].toList() }
        val fwd = Array(n) { cellForward[it].toList() }
        val temp = Array(n) { cellTemp[it] }
        val tempPos = IntArray(n) { cellTempPos[it] }
        val tempBackup = Array(n) { cellTempBackup[it] }
        val tempMode = IntArray(n) { cellTempMode[it] }
        val tempPlay = IntArray(n) { cellTempPlayMode[it] }
        val tBack = Array(n) { cellTempBack[it].toList() }
        val tFwd = Array(n) { cellTempForward[it].toList() }
        val splits = IntArray(n) { Settings.splitMode(this, it) }
        // 队列游标也算格子状态，一起搬，否则换位后「连播」会跳到别人那一列
        val poss = IntArray(n) { cellPos[it] }
        // 已经铺好的屏先整体搬一遍，之后上下滑不会跳回旧顺序
        permuteScreenBlocks(map)

        for (to in 0 until n) {
            val from = map[to]
            cellShown[to] = shown[from]
            cellPos[to] = poss[from]
            cellHistory[to].clear()
            cellHistory[to].addAll(hist[from])
            cellForward[to].clear()
            cellForward[to].addAll(fwd[from])
            cellTemp[to] = temp[from]
            cellTempPos[to] = tempPos[from]
            cellTempBackup[to] = tempBackup[from]
            cellTempMode[to] = tempMode[from]
            cellTempPlayMode[to] = tempPlay[from]
            cellTempBack[to].clear()
            cellTempBack[to].addAll(tBack[from])
            cellTempForward[to].clear()
            cellTempForward[to].addAll(tFwd[from])
            Settings.setSplitMode(this, to, splits[from])

            val item = shown[from] ?: continue
            val mode = if (cellTemp[to] != null) cellTempPlayMode[to] else splits[from]
            pool.setMode(to, mode)
            pool.showItem(to, item)
            if (screenItems != null) {
                writeCellSnapshot(to, item)
            } else {
                val at = currentPage * n + to
                if (at in allItems.indices) {
                    val copy = allItems.toMutableList()
                    copy[at] = item
                    allItems = copy
                    adapter.replaceAt(at, item)
                }
            }
        }
        // 临时队列的格按队列里当前那一帧重挂一次（不然会停在旧帧上）
        for (i in 0 until n) if (cellTemp[i] != null) showTempFrame(i)
        pool.refreshCellActions()
        syncCellArrows()
        toast("第 ${cell + 1} 格挪到第 ${dest + 1} 格")
    }

    /** 往现有临时队列里追加：视频、图片可以一起加，顺序接在末尾 */
    private fun appendTempQueue(cell: Int, uris: List<Uri>) {
        val existing = cellTemp[cell]
        if (existing == null) {
            startTempQueue(cell, uris)
            return
        }
        val list = ArrayList(existing)
        uris.forEach { uri ->
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            if (list.none { it.toString() == uri.toString() }) list.add(uri)
        }
        if (list.size == existing.size) {
            toast("这些已经在队列里了")
            return
        }
        cellTemp[cell] = list
        rebuildBaseQueue()
        cellAt(cell)?.showLabel("临时 ${cellTempPos[cell] + 1}/${list.size}")
        toast("临时队列现在 ${list.size} 条")
    }


    /** 往现有临时队列追加几条；没有队列就提示先建 */
    private fun appendTempFromMenu(cell: Int) {
        if (cellTemp[cell] == null) {
            toast("这一格还没有临时队列，先用「换成临时队列」建一个")
            return
        }
        chooseQueueSource(cell, append = true)
    }

    /** 当前页的第 cell 个格子（改标签、挂回调用） */    private fun cellAt(cell: Int): VideoCell? {
        val recycler = pager.getChildAt(0) as? RecyclerView ?: return null
        val holder = recycler.findViewHolderForAdapterPosition(currentPage)
            as? FeedAdapter.PageHolder ?: return null
        return holder.page.cells.getOrNull(cell)
    }

    /** 播完自动跳下一条：顺序就平滑滑一屏，随机就直跳（跨几十页平滑滚会划很久） */
    private fun advanceToNext(random: Boolean) {
        val count = adapter.itemCount
        if (count <= 1) {
            restartCell(0)
            return
        }
        // 页码可能已经越界（列表缩过），先拉回最后一页，否则会跳进空白页
        val here = currentPage.coerceIn(0, count - 1)
        if (here != currentPage) {
            jumpToPage(here, false)
            return
        }
        if (random && shuffledItems == null) {
            var target = Random.nextInt(count)
            if (target == here) target = (here + 1) % count
            jumpToPage(target, false, guardUser = true)
        } else {
            // 顺序，或「随机已打成固定序列」：都往下一页走，到底绕回第一条
            val next = if (here + 1 < count) here + 1 else 0
            jumpToPage(next, true, guardUser = true)
        }
    }

    /**
     * 等 ViewPager2 彻底停稳再跳页。
     * 翻页动画还在走（SCROLL_STATE_SETTLING）时调 setCurrentItem，ViewPager2 会卡在这个状态，
     * 之后手指怎么划都不动——表现就是「只剩这一个视频，上滑划不了」。随机跳页最容易撞上。
     *
     * guardUser = true 时只给「自动跳下一条」用：等的时候用户要是自己滑走了，
     * 这次跳页就作废，绝不在用户手指底下把人拽到别的页去（上滑再下滑发现视频换了，就是被拽的）。
     */
    private fun jumpToPage(
        target: Int,
        smooth: Boolean = false,
        guardUser: Boolean = false,
        gen: Int = pageGen,
        attempt: Int = 0
    ) {
        val safe = target.coerceIn(0, maxOf(adapter.itemCount - 1, 0))
        if (guardUser) {
            // 用户已经自己翻到别处了 / 手指正按着屏：这次的自动跳页取消
            if (gen != pageGen) return
            if (pager.scrollState == ViewPager2.SCROLL_STATE_DRAGGING) return
        }
        if (attempt <= 15 && pager.scrollState != ViewPager2.SCROLL_STATE_IDLE) {
            pager.postDelayed({ jumpToPage(safe, smooth, guardUser, gen, attempt + 1) }, 50L)
            return
        }
        if (safe == pager.currentItem && !smooth) {
            // 已经在这一页了：只补挂一次，别硬滚（硬滚会让 pager 重新 settle）
            currentPage = safe
            pager.post { attachPage(safe) }
            return
        }
        currentPage = safe
        pager.setCurrentItem(safe, smooth)
        pager.post { attachPage(safe) }
    }

    /**
     * 单列用一套全局播法；多格（双列 2 格 / 四宫格 4 格）每格各记一套，
     * 播完各按自己的「单条循环 / 顺序 / 随机」在自己的序列里换，互不干涉。
     */
    private fun applyPlayModes() {
        val perCell = adapter.perPage >= 2
        for (index in 0 until PlayerPool.MAX_PLAYERS) {
            // 临时队列的格按队列自己的播法跑，翻页回来也不能被用户的播法覆盖
            val mode = if (cellTemp.getOrNull(index) != null) {
                cellTempPlayMode[index]
            } else if (perCell) {
                Settings.splitMode(this, index)
            } else {
                globalMode()
            }
            pool.setMode(index, mode)
        }
    }

    /**
     * 「打乱一副牌」，然后按页顺序走：
     *  - 单列：开关随机时才打乱 → 上滑=下一条、下滑=上一条（还是刚才那条），到底绕回第一条
     *  - 四宫格：始终打乱 → 格内默认单条循环，上滑一页就是随机换一屏（不重复、不原地跳回）
     *  - 双列：不打乱，保持列表原顺序
     */
    private fun syncShuffleMode() {
        // 四宫格改走「屏快照」，上滑由每格自己的队列决定内容，不再整体打乱
        if (adapter.perPage == 4) {
            if (shuffledItems != null) restoreOrder()
            return
        }
        val want = adapter.perPage == 1 && autoNext && Settings.shuffle
        if (want == (shuffledItems != null)) return
        if (!want) {
            restoreOrder()
            return
        }
        if (displayItems.size <= 1) return
        val anchorKey = allItems.getOrNull(currentPage)?.key
        val newList = displayItems.shuffled()
        shuffledItems = newList
        allItems = newList
        adapter.submit(newList)
        val index = allItems.indexOfFirst { it.key == anchorKey }.coerceAtLeast(0)
        currentPage = index
        jumpToPage(index, false)
    }

    /**
     * 宫格滑到最后一屏、还继续往上滑：重新洗一副新牌，回到第一屏。
     * 这样「到底」不会变成四个固定视频干看着，也不会重复上一轮的同一副顺序。
     */
    private fun reshuffleToStart() {
        if (adapter.perPage != 4) return
        if (displayItems.size <= adapter.perPage) return
        val deck = displayItems.shuffled()
        shuffledItems = deck
        allItems = deck
        adapter.submit(deck)
        currentPage = 0
        jumpToPage(0, false)
        toast("换一副新牌，从第一屏开始")
    }

    /** 关掉随机：换回原来的顺序，仍停在这条上 */    private fun restoreOrder() {
        if (shuffledItems == null) return
        val anchorKey = allItems.getOrNull(currentPage)?.key
        shuffledItems = null
        allItems = displayItems
        adapter.submit(displayItems)
        val index = allItems.indexOfFirst { it.key == anchorKey }.coerceAtLeast(0)
        currentPage = index
        jumpToPage(index, false)
    }

    // ---------- 四宫格：屏快照 ----------

    /**
     * 进四宫格：用列表前 4 条铺第一屏，之后每格按自己的播法往下走。
     * 单条循环的格上滑后不变，顺序的格换自己那一列的下一条，随机的格换随机队列的下一条。
     */
    private fun startScreens(anchorIndex: Int = 0) {
        if (displayItems.isEmpty()) {
            screenItems = null
            return
        }
        baseQueue = displayItems
        clearCellStates()
        val start = anchorIndex.coerceIn(0, displayItems.size - 1)
        val first = ArrayList<FeedItem>(4)
        for (i in 0 until 4) {
            val from = start + i
            if (from < displayItems.size) first.add(displayItems[from])
        }
        cellShown = arrayOfNulls(4)
        cellPos = IntArray(4)
        first.forEachIndexed { i, item ->
            cellShown[i] = item
            val idx = baseQueue.indexOfFirst { it.key == item.key }
            cellPos[i] = if (idx >= 0 && idx % 4 == i) idx else i.coerceIn(0, baseQueue.size - 1)
        }
        randomPool = baseQueue.shuffled().toMutableList()
        screenItems = first.toMutableList()
        screenOffsets.clear()
        screenOffsets.add(0)
        screenAppendedFor = -1
        adapter.perPage = 4
        // 传副本：适配器内部自己维护 list，和 screenItems 各管各的，追加时才不会错位
        adapter.submit(screenItems!!.toList())
        appendScreenIfNeeded(0)
    }

    /** 退出四宫格：丢掉屏快照，回到普通列表切片 */
    private fun stopScreens() {
        if (screenItems == null) return
        screenItems = null
        baseQueue = emptyList()
        cellShown = arrayOfNulls(4)
        cellPos = IntArray(4)
        randomPool = ArrayList()
        screenOffsets.clear()
        clearCellStates()
        screenAppendedFor = -1
    }

    /** 到了最后一屏就再算一屏出来，让下一次上滑有东西可翻 */
    private fun appendScreenIfNeeded(page: Int) {
        if (screenItems == null || adapter.perPage != 4) return
        if (adapter.itemCount == 0) return
        if (page != adapter.itemCount - 1) return
        if (screenAppendedFor == page) return
        // 上限：20000 屏，基本等于滑不到头，也不会把列表撑爆
        if (adapter.itemCount >= 20000) return
        screenAppendedFor = page
        appendScreen()
    }

    /** 算下一屏的 4 条：每格按自己的播法取内容 */
    private fun appendScreen() {
        val list = screenItems ?: return
        if (baseQueue.isEmpty()) return
        val items = ArrayList<FeedItem>(4)
        for (cell in 0 until 4) {
            // 临时队列的格：显不显示由队列说了算，但快照里存的是它「本来该播」的主队列条目，
            // 这样退出队列时每一屏都能各还原各的，不用统一回到设队列时那一条
            if (cellTemp[cell] != null) {
                val baseMode = cellTempMode.getOrNull(cell) ?: Settings.splitMode(this, cell)
                val item = when (baseMode) {
                    PlayerPool.MODE_ORDER -> {
                        var p = cellPos[cell] + 4
                        if (p >= baseQueue.size) p %= 4
                        if (p >= baseQueue.size) p = 0
                        cellPos[cell] = p
                        baseQueue[p]
                    }

                    PlayerPool.MODE_RANDOM ->
                        nextRandomItem(cellTempBackup[cell]) ?: baseQueue[0]

                    else -> cellTempBackup[cell] ?: cellShown[cell] ?: baseQueue[0]
                }
                items.add(item)
                continue
            }
            when (Settings.splitMode(this, cell)) {
                PlayerPool.MODE_ORDER -> {
                    var p = cellPos[cell] + 4
                    if (p >= baseQueue.size) p %= 4
                    if (p >= baseQueue.size) p = 0
                    cellPos[cell] = p
                    val item = baseQueue[p]
                    cellShown[cell] = item
                    items.add(item)
                }

                PlayerPool.MODE_RANDOM -> {
                    val item = nextRandomItem(cellShown[cell]) ?: baseQueue[0]
                    cellShown[cell] = item
                    items.add(item)
                }

                // 单条循环：上滑也不换，还是这一格的当前内容
                else -> items.add(cellShown[cell] ?: baseQueue[cell % baseQueue.size])
            }
        }
        list.addAll(items)
        screenOffsets.add(list.size - items.size)
        adapter.append(items)
    }

    /** 随机队列：抽过的不重复，抽完再洗一副 */
    private fun nextRandomItem(current: FeedItem?): FeedItem? {
        if (randomPool.isEmpty()) randomPool = baseQueue.shuffled().toMutableList()
        if (randomPool.isEmpty()) return null
        var index = randomPool.indexOfFirst { it.key != current?.key }
        if (index < 0) index = 0
        return randomPool.removeAt(index)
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
        // 临时队列生效时，右侧这颗也切队列自己的播法
        if (cellTemp.getOrNull(pool.focusedIndex().coerceIn(0, 3)) != null) {
            cycleTempMode(pool.focusedIndex().coerceIn(0, 3))
            return
        }
        autoNext = !autoNext
        Settings.setAutoNext(this, autoNext)
        applyPlayModes()
        syncShuffleMode()
        updateSideButtons()
        toast(
            when {
                !autoNext -> "单条循环播放"
                Settings.shuffle -> "随机播：整份列表已打乱，一页一页走"
                else -> "播完顺序下一条，最后一条绕回开头"
            }
        )
    }

    /** 长按「播法」：只切「连播时按顺序还是随机」，单列专用 */
    private fun onAutoNextLongPress() {
        Settings.setShuffle(this, !Settings.shuffle)
        applyPlayModes()
        syncShuffleMode()
        updateSideButtons()
        toast(if (Settings.shuffle) "连播顺序：随机" else "连播顺序：顺序")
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
            .setTitle(
                if (cell != null) {
                    "第 ${cell + 1} ${if (adapter.perPage >= 4) "格" else "列"}怎么播"
                } else {
                    "播完怎么走"
                }
            )
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val mode = modes[which]
                if (cell != null) {
                    setSplitMode(cell, mode)
                } else {
                    autoNext = mode != PlayerPool.MODE_LOOP
                    Settings.setAutoNext(this, autoNext)
                    Settings.setShuffle(this, mode == PlayerPool.MODE_RANDOM)
                    applyPlayModes()
                    syncShuffleMode()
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
        // 临时队列生效时，这颗按钮切的是队列自己的播法，不动你保存的格播法
        if (cellTemp.getOrNull(index) != null) {
            cycleTempMode(index)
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

    /** 只转这一格的画面（视频走 TextureView、图片直接转 ImageView），不动别的格 */
    private fun toggleCellRotation(index: Int) {
        if (index !in 0 until PlayerPool.MAX_PLAYERS) return
        cellRotated[index] = !cellRotated[index]
        cellAt(index)?.setRotated(cellRotated[index])
        updateSideButtons()
    }

    /** 单列才有右侧那排（♥ 收藏 + 连播）；多格时都收进每格自己，方向锁/小窗已挪到底栏 */
    private fun syncCellChrome() {
        val visible = if (adapter.perPage == 1) View.VISIBLE else View.GONE
        btnFav.visibility = visible
        btnRotate.visibility = visible
        favCountView.visibility = visible
        btnAutoNext.visibility = visible
        val sideBarView = findViewById<LinearLayout>(R.id.sideBar)
        val barLp = sideBarView.layoutParams as? android.view.ViewGroup.MarginLayoutParams
        if (barLp != null) {
            val end = dp(if (adapter.perPage == 1) 12 else 6)
            if (barLp.marginEnd != end) {
                barLp.marginEnd = end
                sideBarView.layoutParams = barLp
            }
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
        val modes = intArrayOf(Settings.FRAME_FIT, Settings.FRAME_FILL, Settings.FRAME_AUTO)
        val labels = arrayOf(
            "一直完整（默认，四周留黑）",
            "一直铺满（裁掉边缘）",
            "自动：单格完整、多格铺满"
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
        // 这颗只在单列出现，显示的就是单列的播法
        val mode = globalMode()
        btnAutoNext.text = modeLabel(mode)
        btnAutoNext.setTextColor(if (mode == PlayerPool.MODE_LOOP) off else on)
        // 单列用的是这一格（第 0 格）的旋转状态
        btnRotate.setTextColor(if (cellRotated[0]) 0xFFFFD25E.toInt() else on)
        btnLock.text = if (rotationLocked) "锁定" else "自由"
        btnLock.setTextColor(if (rotationLocked) on else off)
        btnPip.text = if (pipEnabled) "小窗" else "全屏"
        btnPip.setTextColor(if (pipEnabled) on else off)
    }


    private fun showFavorites() {
        if (Favorites.size(this) == 0) {
            source = Source.FAVORITES
            setTabHighlight()
            allItems = emptyList()
            displayItems = emptyList()
            shuffledItems = null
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
            displayItems = emptyList()
            shuffledItems = null
            adapter.submit(emptyList())
            showHint("收藏夹是空的")
            refreshFavButton()
            return
        }
        applyList(FeedItem.videos(list), "收藏夹是空的", anchorIndex, rawSource = true)
    }

    /** 「池」按钮：池子里有内容就亮着，空了变灰 */
    private fun refreshPoolTab() {
        tabPool.setTextColor(if (loadPool().isNotEmpty()) 0xFFFFFFFF.toInt() else 0x66FFFFFF)
    }

    /** 底栏抽屉：点把手展开，再点收起（默认收起，画面不挡）；记住开合状态，进出小窗不乱跳 */
    private fun toggleBottomBar() {
        val show = bottomBar.visibility != View.VISIBLE
        drawerOpen = show
        bottomBar.visibility = if (show) View.VISIBLE else View.GONE
        btnDrawer.text = if (show) "▼" else "▲"
    }

    /**
     * 「目录」：可以选好几个文件夹，选完一个问一句「再选一个 / 开始扫描」。
     * 扫的时候每个都扫一遍，再按 uri 去重、按文件名混排。
     */
    private fun showFolderMenu() {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions.add("＋ 添加文件夹（可连续选多个）" to { startPickFolder() })
        actions.add("＋ 添加网络文件夹（SMB）" to { showSmbServers() })
        actions.add("浏览网络（SMB）" to { showSmbServers() })
        if (folderScopes.isNotEmpty()) {
            actions.add("重新扫描（${folderScopes.size} 个文件夹）" to {
                scanIntoPool = true
                scanScopes()
            })
            actions.add("查看这 ${folderScopes.size} 个文件夹" to { showScopeList() })
            actions.add("清空目录（只清记录，不动文件）" to { confirmClearScopes() })
        }
        AlertDialog.Builder(this)
            .setTitle(if (folderScopes.isEmpty()) "目录" else "目录（${folderScopes.size} 个）")
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startPickFolder() {
        suppressPip = true
        runCatching { pickFolder.launch(folderIntent()) }
            .onFailure { toast("这个手机上找不到能选文件夹的应用") }
    }

    /** 选完一个先别急着扫：再选一个还是开始，多目录就靠这一句 */
    private fun askAddMoreOrScan() {
        val names = folderScopes.joinToString("\n") { "· ${folderName(it)}" }
        AlertDialog.Builder(this)
            .setTitle("已选 ${folderScopes.size} 个文件夹")
            .setMessage(names)
            .setPositiveButton("开始扫描") { _, _ ->
                scanIntoPool = true
                scanScopes()
            }
            .setNeutralButton("再选一个") { _, _ -> startPickFolder() }
            .setNegativeButton("取消", null)
            .setCancelable(false)
            .show()
    }

    private fun folderName(uri: Uri): String {
        if (uri.scheme == "smb") return Smb.display(uri)
        val seg = uri.lastPathSegment ?: return "未命名"
        val decoded = runCatching { Uri.decode(seg) }.getOrDefault(seg)
        val name = decoded.substringAfterLast(':').substringAfterLast('/')
        return name.ifBlank { "未命名" }
    }

    private fun persistScopes() {
        Settings.setFolderScopes(this, folderScopes.map { it.toString() })
    }

    private fun loadScopes(): List<Uri> {
        val saved = Settings.folderScopes.mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
        if (saved.isNotEmpty()) return saved
        // 老版本只存了一个 tree_uri：迁移成一条
        return VideoRepo.loadTreeUri(this)?.let { listOf(it) } ?: emptyList()
    }

    private fun showScopeList() {
        AlertDialog.Builder(this)
            .setTitle("正在扫描的文件夹")
            .setMessage(folderScopes.joinToString("\n") { "· ${folderName(it)}" })
            .setPositiveButton("好", null)
            .show()
    }

    private fun confirmClearScopes() {
        AlertDialog.Builder(this)
            .setTitle("清空目录")
            .setMessage("只清这份目录记录，手机里的文件不动；下次要播得重新选。")
            .setPositiveButton("清空") { _, _ ->
                folderScopes.clear()
                persistScopes()
                toast("目录已清空")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- SMB（Windows 共享 / NAS） ----------

    /** 「目录 → 添加网络文件夹 / 浏览网络」：先列已经存过的网络位置 */
    private fun showSmbServers() {
        val servers = Smb.servers(this)
        val labels = ArrayList<String>()
        labels.add("＋ 新增网络位置（SMB）")
        servers.forEach { labels.add("${it.host} / ${it.share}") }

        AlertDialog.Builder(this)
            .setTitle("网络位置（SMB）")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) {
                    editSmbServer(null) { server -> browseSmb(server.root) }
                } else {
                    val server = servers[which - 1]
                    AlertDialog.Builder(this)
                        .setTitle("${server.host} / ${server.share}")
                        .setItems(arrayOf("浏览里面的文件夹", "把共享根加进目录", "从手机移除这个位置")) { _, pick ->
                            when (pick) {
                                0 -> browseSmb(server.root)
                                1 -> addSmbScope(server.root)
                                2 -> confirmRemoveSmb(server)
                            }
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 填地址 / 共享名 / 账号密码；密码只存这台手机，不上传 */
    private fun editSmbServer(existing: Smb.Server?, onSaved: (Smb.Server) -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(2))
        }
        fun addField(hint: String, value: String, password: Boolean = false): EditText {
            val et = EditText(this).apply {
                this.hint = hint
                setText(value)
                textSize = 14f
                if (password) {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
            }
            box.addView(et)
            return et
        }
        // 新增时把上一次填过的整套内容带出来，只改要改的那一项就行
        val seed = existing ?: Smb.lastUsed(this)
        val hostView = addField(
            "地址：192.168.1.2 或 192.168.1.2:445",
            seed?.let { if (it.port == 445) it.host else "${it.host}:${it.port}" } ?: ""
        )
        val shareView = addField("共享名：如 Media（NAS 上共享文件夹的名字）", seed?.share ?: "")
        val userView = addField("用户名（可空，访客留空）", seed?.user ?: "")
        val passView = addField("密码（只存本机）", seed?.password ?: "", password = true)
        box.addView(
            TextView(this).apply {
                text = "只读访问：只读取共享里的文件，不会删除、改名或上传；想彻底限制，建议在 NAS 上给这个账号只读权限。"
                textSize = 11f
                setTextColor(0xFF8E8E96.toInt())
                setPadding(0, dp(8), 0, 0)
            }
        )

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "新增网络位置" else "修改网络位置")
            .setView(box)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawHost = hostView.text.toString().trim()
                if (rawHost.isBlank()) {
                    toast("地址不能空")
                    return@setOnClickListener
                }
                var host = rawHost
                var port = 445
                if (rawHost.count { it == ':' } == 1) {
                    host = rawHost.substringBefore(':').trim()
                    port = rawHost.substringAfter(':').toIntOrNull() ?: 445
                }
                val share = shareView.text.toString().trim().trim('/')
                if (share.isBlank()) {
                    toast("共享名不能空")
                    return@setOnClickListener
                }
                val server = Smb.Server(
                    host = host,
                    port = port,
                    share = share,
                    user = userView.text.toString().trim(),
                    password = passView.text.toString()
                )
                Smb.upsertServer(this, server)
                dialog.dismiss()
                onSaved(server)
            }
        }
        dialog.show()
    }

    private fun confirmRemoveSmb(server: Smb.Server) {
        AlertDialog.Builder(this)
            .setTitle("从手机移除这个网络位置？")
            .setMessage("只删手机里记的地址和密码，NAS 上的文件不动。")
            .setPositiveButton("移除") { _, _ ->
                Smb.removeServer(this, server)
                toast("已从手机移除")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 浏览一层 SMB 目录：普通点选，加「多选」按钮批量处理文件夹 / 文件 */
    private fun browseSmb(dir: Uri) {
        SmbBrowserDialog(
            this,
            dir,
            onSetDir = { addSmbScope(it) },
            onPlayFolder = { d, anchor -> playSmbFolder(d, anchor) },
            onPlayPicked = { dirs, files -> playSmbPicked(dirs, files) },
            onAddFolders = { dirs -> addSmbScopes(dirs) },
            onAddToPool = { uris -> addSmbToPool(uris) }
        ).show()
    }

    /** 临时队列：从已存的 SMB 位置里挑，或者先新增一个 */
    private fun showSmbServersForTemp(cell: Int, append: Boolean) {
        if (cell !in 0 until PlayerPool.MAX_PLAYERS) return
        val servers = Smb.servers(this)
        val labels = ArrayList<String>()
        labels.add("＋ 新增网络位置（SMB）")
        servers.forEach { labels.add("${it.host} / ${it.share}") }

        AlertDialog.Builder(this)
            .setTitle(if (append) "追加进临时队列 · 选网络位置" else "临时队列 · 选网络位置")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) {
                    editSmbServer(null) { server -> browseSmbForTemp(server.root, cell, append) }
                } else {
                    browseSmbForTemp(servers[which - 1].root, cell, append)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 网络目录 · 临时队列模式：点单条直接进队列，勾文件夹整夹进队列 */
    private fun browseSmbForTemp(dir: Uri, cell: Int, append: Boolean) {
        SmbBrowserDialog(
            this,
            dir,
            onSetDir = {},
            onPlayFolder = { d, anchor -> playSmbFolder(d, anchor) },
            onPlayPicked = { _, _ -> },
            onAddFolders = {},
            onAddToPool = {},
            tempMode = true,
            onAddTemp = { dirs, files -> addSmbToTempQueue(cell, append, dirs, files) }
        ).show()
    }

    /** 勾了文件夹就递归扫里面的视频/图片，和勾中的单条一起按顺序进临时队列 */
    private fun addSmbToTempQueue(cell: Int, append: Boolean, dirs: List<Uri>, files: List<Uri>) {
        if (cell !in 0 until PlayerPool.MAX_PLAYERS) return
        if (dirs.isEmpty()) {
            applyTempPicked(cell, append, files)
            return
        }
        showHint("正在扫网络文件夹…")
        lifecycleScope.launch {
            val collected = withContext(Dispatchers.IO) {
                val out = LinkedHashSet<Uri>()
                dirs.forEach { dir ->
                    if (out.size >= 400) return@forEach
                    SmbRepo.listMixed(this@MainActivity, dir, 300).forEach { entry ->
                        if (out.size < 400) out.add(entry.uri)
                    }
                }
                files.forEach { out.add(it) }
                out.toList()
            }
            hintView.visibility = View.GONE
            if (isFinishing) return@launch
            if (collected.isEmpty()) {
                toast("这些文件夹里没有视频或图片")
                return@launch
            }
            applyTempPicked(cell, append, collected)
        }
    }

    private fun applyTempPicked(cell: Int, append: Boolean, uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (append) appendTempQueue(cell, uris) else startTempQueue(cell, uris)
    }

    /** 批量把网络文件夹加进「目录」，一次扫描 */
    private fun addSmbScopes(dirs: List<Uri>) {
        var added = 0
        dirs.forEach { dir ->
            if (folderScopes.none { it.toString() == dir.toString() }) {
                folderScopes.add(dir)
                added++
            }
        }
        if (added > 0) persistScopes()
        source = Source.FOLDER
        setTabHighlight()
        if (added == 0) {
            toast("这几个文件夹已经在目录里了")
            return
        }
        toast("已加入 $added 个网络文件夹，开始扫描…")
        scanIntoPool = true
        scanScopes()
    }

    /** 多选后只播勾中的这几条（按当前列表顺序） */
    private fun playSmbUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val items = uris.map { uri ->
            val name = uri.lastPathSegment.orEmpty()
            if (Smb.isImage(name)) FeedItem.Photo(uri) else FeedItem.Video(uri)
        }
        source = Source.FOLDER
        setTabHighlight()
        poolMode = false
        applyList(items, "没有可播的内容", 0, rawSource = true)
    }

    /**
     * 多选里文件夹和文件混着勾：文件夹递归扫（视频+图片），文件直接收，
     * 铺成一份临时列表播。不写「目录」、不动随机池，纯看不留痕。
     */
    private fun playSmbPicked(dirs: List<Uri>, files: List<Uri>) {
        if (dirs.isEmpty()) {
            playSmbUris(files)
            return
        }
        showHint(if (dirs.size == 1) "正在扫所选文件夹…" else "正在扫 ${dirs.size} 个文件夹…")
        lifecycleScope.launch {
            val issues = ArrayList<VideoRepo.TreeIssue>()
            val collected = withContext(Dispatchers.IO) {
                val out = LinkedHashSet<Uri>()
                dirs.forEach { dir ->
                    val scan = VideoRepo.scanTree(this@MainActivity, dir, 800)
                    issues.addAll(scan.issues)
                    scan.entries.forEach { out.add(it.uri) }
                }
                files.forEach { out.add(it) }
                out.toList()
            }
            hintView.visibility = View.GONE
            if (isFinishing) return@launch
            if (collected.isEmpty()) {
                val reason = issues.firstOrNull()?.message
                toast(if (reason != null) "连不上：$reason" else "所选内容里没有视频或图片")
                return@launch
            }
            val items = collected.map { uri ->
                val name = uri.lastPathSegment.orEmpty()
                if (Smb.isImage(name)) FeedItem.Photo(uri) else FeedItem.Video(uri)
            }.sortedWith { a, b -> VideoRepo.nameCompare(a.displayName, b.displayName) }
            source = Source.FOLDER
            setTabHighlight()
            // 只是看这一次：不写目录、不替换随机池
            poolMode = false
            applyList(items, "所选内容里没有视频或图片", 0, rawSource = true)
            toast("已铺 ${items.size} 条（文件夹 ${dirs.size} 个 + 文件 ${files.size} 个）")
        }
    }

    /** 多选后把勾中的文件追加进随机池，不打断当前浏览 */
    private fun addSmbToPool(uris: List<Uri>) {
        if (uris.isEmpty()) return
        adoptPoolFromUris(uris.map { it.toString() }, replace = false)
        poolMode = false
        val total = loadPool().size
        toast("已加入随机池 ${uris.size} 条，池里现在共 $total 条")
    }

    /** 把网络文件夹加进「目录」，跟本地目录一起参与扫描和随机池 */
    private fun addSmbScope(dir: Uri) {
        if (folderScopes.none { it.toString() == dir.toString() }) {
            folderScopes.add(dir)
            persistScopes()
        }
        source = Source.FOLDER
        setTabHighlight()
        toast("已加入目录：${Smb.display(dir)}")
        scanIntoPool = true
        scanScopes()
    }

    /** 只铺这一个文件夹（不进递归），点了哪条就从哪条开始 */
    private fun playSmbFolder(dir: Uri, anchorName: String?) {
        showHint("正在读文件夹…")
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) {
                runCatching { Smb.list(this@MainActivity, dir) }.getOrNull()
            }
            hintView.visibility = View.GONE
            if (isFinishing) return@launch
            if (entries == null) {
                toast("读不到这个文件夹，检查网络")
                return@launch
            }
            val files = entries.filter { !it.isDir && Smb.isMedia(it.name) }
            if (files.isEmpty()) {
                toast("这个文件夹里没有视频或图片")
                return@launch
            }
            val items = files
                .map { entry ->
                    if (Smb.isImage(entry.name)) FeedItem.Photo(entry.uri) else FeedItem.Video(entry.uri)
                }
                .sortedWith { a, b -> VideoRepo.nameCompare(a.displayName, b.displayName) }
            val anchor = if (anchorName == null) 0 else {
                items.indexOfFirst { it.displayName == anchorName }.coerceAtLeast(0)
            }
            source = Source.FOLDER
            setTabHighlight()
            // 浏览网络文件夹就是「看这一个文件夹」，先把随机池让开
            poolMode = false
            applyList(items, "这个文件夹里没有视频或图片", anchor, rawSource = true)
        }
    }

    private fun refreshFavButton() {
        val uri = pool.currentUri()
        val fav = uri != null && Favorites.contains(this, uri)
        btnFav.setImageResource(if (fav) R.drawable.ic_heart_on else R.drawable.ic_heart)
        favCountView.text = Favorites.size(this).toString()
    }

    // ---------- 长按菜单 ----------

    /**
     * 格子右上角 ⋯ 的菜单：以前是一个十几项的 AlertDialog，整屏宽、整屏长；
     * 现在改成贴着这个 ⋯ 弹出的窄菜单，常用项放外面，其余收进「更多 / 播放速度」子菜单。
     */
    private fun showCellMenu(index: Int) {
        val item = pool.itemAt(index) ?: return
        if (item is FeedItem.Photo) {
            showPhotoMenu(item, index)
            return
        }
        val video = item as? FeedItem.Video ?: return
        val uri = video.uri
        val player = pool.playerAt(index) ?: return
        val anchor = cellAt(index)?.menuAnchor ?: return
        val hasTemp = cellTemp.getOrNull(index) != null

        // 每一项固定一个 id，点回来按 id 分发，隐藏/增删都不会串
        val idFav = 1
        val idSound = 2
        val idMode = 3
        val idReplace = 4
        val idTempNew = 5
        val idTempAppend = 6
        val idTempMode = 7
        val idTempExit = 8
        val idFrame = 9
        val idSpeedBase = 100
        val idSpeedDefault = 90
        val idRestart = 10
        val idSharpen = 11
        val idInfo = 12
        val idOpen = 13
        val idVolBright = 14
        val idMove = 15
        val idRemove = 16
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

        val popup = PopupMenu(this, anchor)
        popup.menu.apply {
            add(
                0, idFav, 0,
                if (Favorites.contains(this@MainActivity, uri)) "取消收藏" else "收藏"
            )
            add(0, idSound, 1, "声音：${if (pool.isMuted(index)) "静音" else "开"}")
            add(
                0, idMode, 2,
                if (adapter.perPage >= 2) "播法：${modeLabel(pool.modeAt(index))}"
                else "播完：${modeLabel(globalMode())}"
            )
            val temp = addSubMenu(0, 20, 3, "临时队列")
            temp.add(0, idTempNew, 0, "换成临时队列…")
            if (hasTemp) {
                temp.add(0, idTempAppend, 1, "队列里加几条…")
                temp.add(0, idTempMode, 2, "队列播法：${tempModeLabel(cellTempPlayMode[index])}")
                temp.add(0, idTempExit, 3, "退出临时内容")
            }
            val speed = addSubMenu(
                0, 21, 4, "播放速度（${speedLabel(player.playbackParameters.speed)}）"
            )
            speeds.forEachIndexed { i, s -> speed.add(0, idSpeedBase + i, i, speedLabel(s)) }
            speed.add(0, idSpeedDefault, speeds.size, "设为所有视频默认")
            // 顶层只留常用 6 项；换内容 / 画面这类低频操作收进「更多」，避免小屏整屏被菜单盖住
            val more = addSubMenu(0, 22, 5, "更多")
            more.add(0, idRestart, 0, "从头播放")
            more.add(0, idReplace, 1, "换这一格的内容…")
            more.add(0, idFrame, 2, "画面：${frameModeLabel()}")
            more.add(0, idSharpen, 3, if (Settings.sharpen) "锐化：关" else "锐化：开")
            more.add(0, idInfo, 4, "视频信息")
            more.add(0, idOpen, 5, "用其他应用打开")
            if (adapter.perPage < 4) more.add(0, idVolBright, 6, "音量与亮度")
            if (adapter.perPage >= 2) more.add(0, idMove, 7, "换位置…")
            more.add(0, idRemove, 8, "从列表移除")
        }
        popup.setOnMenuItemClickListener { mi ->
            val id = mi.itemId
            when {
                id == idFav -> {
                    val added = Favorites.toggle(this, uri)
                    toast(if (added) "已加入收藏夹" else "已移出收藏夹")
                    refreshFavButton()
                    if (source == Source.FAVORITES) {
                        loadFavorites(currentPage * adapter.perPage)
                    }
                }

                id == idSound -> {
                    toggleCellSound(index)
                    pool.refreshCellActions()
                    syncCellArrows()
                }

                id == idMode ->
                    if (adapter.perPage >= 2) showModeDialog(index) else showModeDialog(null)

                id == idReplace -> askReplaceCell(index)
                id == idTempNew -> askReplaceQueue(index)
                id == idTempAppend -> appendTempFromMenu(index)
                id == idTempMode -> cycleTempMode(index)
                id == idTempExit -> exitTemp(index)
                id == idFrame -> showFrameMenu()
                id == idSpeedDefault -> {
                    Settings.setDefaultSpeed(this, player.playbackParameters.speed)
                    pool.applyDefaultSpeed()
                    toast("默认速度已设为 ${speedLabel(player.playbackParameters.speed)}")
                }

                id in idSpeedBase until idSpeedBase + speeds.size -> {
                    val speed = speeds[id - idSpeedBase]
                    player.setPlaybackParameters(PlaybackParameters(speed))
                    toast("已切到 ${speedLabel(speed)}")
                }

                id == idRestart -> {
                    // 从头播 = 把进度记忆也清掉，否则下次进来还会跳回原处
                    ProgressStore.clear(this, uri)
                    player.seekTo(0)
                    player.play()
                }

                id == idSharpen -> toggleSharpen()
                id == idInfo -> showVideoInfo(index, uri)
                id == idOpen -> openWithOtherApp(uri)
                id == idVolBright -> showVolumeBrightnessDialog()
                id == idMove -> askMoveCell(index)
                id == idRemove -> removeFromList(item)
            }
            true
        }
        popup.show()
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

    /** 多格时每格右上角的 ☰：图片格直接改「图片停留时长」 */
    private fun showCellListEditor(index: Int) {
        when (val item = pool.itemAt(index)) {
            is FeedItem.Photo -> showPhotoIntervalDialog()
            is FeedItem.Video -> toast("这一格没有自己的列表：用「换这一格的内容」或临时队列来放")
            null -> Unit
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

    /** 图片格 ⋯：图片没有自带清单，只留停留时长 + 通用格操作 */
    private fun showPhotoMenu(item: FeedItem.Photo, index: Int) {
        val anchor = cellAt(index)?.menuAnchor ?: return
        val hasTemp = cellTemp.getOrNull(index) != null
        val seconds = (Settings.imageIntervalMs / 1000L).coerceAtLeast(1L)
        val idInterval = 1
        val idReplace = 2
        val idTempNew = 3
        val idTempAppend = 4
        val idTempMode = 5
        val idTempExit = 6
        val idMove = 7
        val idRemove = 8

        // 图片格也是同一个窄菜单，不再整屏铺
        val popup = PopupMenu(this, anchor)
        popup.menu.apply {
            add(0, idInterval, 0, "停留：${seconds} 秒…")
            add(0, idReplace, 1, "换这一格的内容…")
            val temp = addSubMenu(0, 30, 2, "临时队列")
            temp.add(0, idTempNew, 0, "换成临时队列…")
            if (hasTemp) {
                temp.add(0, idTempAppend, 1, "队列里加几条…")
                temp.add(0, idTempMode, 2, "队列播法：${tempModeLabel(cellTempPlayMode[index])}")
                temp.add(0, idTempExit, 3, "退出临时内容")
            }
            if (adapter.perPage >= 2) add(0, idMove, 3, "换位置…")
            add(0, idRemove, 4, "移出列表")
        }
        popup.setOnMenuItemClickListener { mi ->
            when (mi.itemId) {
                idInterval -> showPhotoIntervalDialog()
                idReplace -> askReplaceCell(index)
                idTempNew -> askReplaceQueue(index)
                idTempAppend -> appendTempFromMenu(index)
                idTempMode -> cycleTempMode(index)
                idTempExit -> exitTemp(index)
                idMove -> askMoveCell(index)
                idRemove -> removeFromList(item)
            }
            true
        }
        popup.show()
    }

    /** 图片停留时长：全局一个值，所有图片格一起变 */
    private fun showPhotoIntervalDialog() {
        val options = longArrayOf(2000L, 3000L, 4000L, 5000L, 8000L, 10000L)
        val labels = options.map { "${it / 1000} 秒" }.toTypedArray()
        val checked = options.indexOf(Settings.imageIntervalMs).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("图片停留时长")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                Settings.setImageInterval(this, options[which])
                toast("图片每张停留 ${labels[which]}")
                refreshList(keepPage = true)
                dialog.dismiss()
            }
            .show()
    }

    /** 列表本身没变，只是图片间隔变了：按当前页重铺一遍 */
    private fun refreshList(keepPage: Boolean) {
        val anchor = if (keepPage) currentPage * adapter.perPage else 0
        applyList(baseItems, "列表是空的", anchor)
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
        // 随机池里也顺手去掉，不然下次重洗又回来了
        if (poolMode) {
            val gone = when (target) {
                is FeedItem.Video -> setOf(target.uri.toString())
                is FeedItem.Photo -> setOf(target.uri.toString())
            }
            if (gone.isNotEmpty()) savePool(loadPool().filterNot { it in gone })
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
        // 打乱只给单列用：换布局先还原原始顺序，否则宫格/双列会拿到乱序列表
        if (shuffledItems != null) {
            shuffledItems = null
            allItems = displayItems
        }
        adapter.perPage = newPer
        setTabHighlight()
        applyPlayModes()
        updateSideButtons()
        syncCellChrome()

        if (displayItems.isEmpty()) {
            stopScreens()
            adapter.submit(emptyList())
            hintView.visibility = View.VISIBLE
            return
        }
        if (newPer == 4) {
            // 进四宫格：随机池开着就先洗一副新的，再按屏快照铺
            if (poolMode && poolReshufflePending) {
                poolReshufflePending = false
                reshufflePoolOrder()
                displayItems = poolOrder
                baseItems = displayItems
            }
            allItems = displayItems
            startScreens(firstVideoIndex)
            currentPage = 0
            jumpToPage(0, false)
            return
        }
        stopScreens()
        adapter.submit(displayItems)
        val newPos = (firstVideoIndex / newPer).coerceIn(0, adapter.itemCount - 1)
        jumpToPage(newPos, false)
        syncShuffleMode()
    }

    private fun toggleGrid() {
        val firstVideoIndex = currentPage * adapter.perPage
        gridMode = !gridMode
        // 换进四宫格：随机池要洗一副新的（每次进来都不一样）
        if (gridMode && poolMode && loadPool().isNotEmpty()) poolReshufflePending = true
        relayout(firstVideoIndex)
    }

    private fun setTabHighlight() {
        val on = 0xFFFFFFFF.toInt()
        val off = 0xB3FFFFFF.toInt()
        tabFolder.setTextColor(if (source == Source.FOLDER) on else off)
        tabFav.setTextColor(if (source == Source.FAVORITES) on else off)
        tabVault.setTextColor(if (source == Source.VAULT) on else off)
        tabGrid.setTextColor(if (gridMode) on else off)
        // 「池」亮着 = 池子里有内容，点进去就能管
        tabPool.setTextColor(if (loadPool().isNotEmpty()) on else 0x66FFFFFF)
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
        page.onCellRotate = { index -> toggleCellRotation(index) }
        // 换页回来时，每格的旋转状态按格号带回去
        page.cells.forEachIndexed { index, cell -> cell.setRotated(cellRotated[index]) }
    }

    private fun unwirePage(page: PageView) {
        page.onCellTap = null
        page.onCellDoubleTap = null
        page.onCellMenu = null
        page.onCellFav = null
        page.onCellMode = null
        page.onCellList = null
        page.onCellRotate = null
    }

    private fun attachPage(position: Int, attempt: Int = 0) {
        if (position != currentPage) return
        // 越界 / 空页：列表缩了（取消收藏、切布局）之后页码可能落在内容外面，
        // 这种页 items 是空的，挂上去就是一整页黑，直接退回最后一页有内容的
        if (adapter.itemCount > 0 && position >= adapter.itemCount) {
            val fixed = adapter.itemCount - 1
            currentPage = fixed
            pager.setCurrentItem(fixed, false)
            pager.post { attachPage(fixed) }
            return
        }
        val recycler = pager.getChildAt(0) as? RecyclerView
        val holder = recycler?.findViewHolderForAdapterPosition(position) as? FeedAdapter.PageHolder
        if (holder != null) {
            requestAudioFocus()
            applyPlayModes()
            // 这一页现在是当前页了：回调必须重新接上（它可能是在后台被 bind 的）
            wirePage(holder.page)
            // 临时队列的格不看屏快照里存的旧条目：每屏都以队列「现在这一条」为准，
            // 不然上滑/下滑会把这一格带回它几屏之前播过的内容
            val items = adapter.itemsFor(position).toMutableList()
            if (adapter.perPage >= 4 && cellTemp.any { it != null }) {
                for (i in items.indices) {
                    if (cellTemp.getOrNull(i) != null) {
                        tempItemAt(i)?.let {
                            cellShown[i] = it
                            items[i] = it
                        }
                    }
                }
            }
            pool.attach(holder.page, items)
            // 挂完把「临时 n/m」的角标也补回去，上滑换屏后不会丢
            if (adapter.perPage >= 4) {
                for (i in items.indices) {
                    val queue = cellTemp.getOrNull(i) ?: continue
                    if (queue.isEmpty()) continue
                    cellAt(i)?.showLabel("临时 ${cellTempPos[i] + 1}/${queue.size}")
                }
            }
            syncCellArrows()
            refreshFavButton()
            updateSideButtons()
        } else if (attempt < 6) {
            // 跳页（随机 / 列表点选 / 转屏）时目标页往往还没排版完；
            // 以前只追一次就放弃，追不上这一页就一直黑着——「到底了没有视频」就是这个
            pager.postDelayed({ attachPage(position, attempt + 1) }, 40L)
        }
    }

    /** 打开缩略图列表：先暂停，按文件夹分组显示，选一条就跳过去接着播 */
    private fun openPlaylist() {
        if (allItems.isEmpty()) {
            toast("列表还空着，先点「目录」或「池 → 加内容」")
            return
        }
        pool.pauseAll()
        val list = allItems
        val start = currentPage * adapter.perPage
        // 图片按所在目录分组（图片），放后台算，算完再弹
        lifecycleScope.launch {
            val sections = withContext(Dispatchers.IO) {
                FolderIndex.sections(list)
            }
            if (sections.isEmpty()) return@launch
            playlist.showSections(sections, start)
        }
    }

    /** 按全局序号跳到某一条：换算成第几页，直接用 setCurrentItem */
    private fun jumpToVideo(index: Int) {
        if (allItems.isEmpty()) return
        if (screenItems != null) {
            // 四宫格是屏快照，页码和列表序号对不上：以这条为起点重新起一屏
            startScreens(index)
            currentPage = 0
            jumpToPage(0, false)
            return
        }
        val per = adapter.perPage.coerceAtLeast(1)
        val page = (index / per).coerceIn(0, maxOf(adapter.itemCount - 1, 0))
        jumpToPage(page, false)
    }

    // ---------- 数据加载 ----------

    /**
     * 把选中的每个文件夹都扫一遍，按 uri 去重后合并成一份。
     * 从「目录」进来（rewash）就是新的一组随机内容，铺完直接重洗。
     */
    private fun scanScopes(rewash: Boolean = true) {
        val scopes = folderScopes.toList()
        if (scopes.isEmpty()) {
            toast("还没选目录：先点「目录」加一个")
            return
        }
        showHint(if (scopes.size == 1) "正在扫描文件夹…" else "正在扫描 ${scopes.size} 个文件夹…")
        lifecycleScope.launch {
            val issues = ArrayList<VideoRepo.TreeIssue>()
            val files = withContext(Dispatchers.IO) {
                val seen = HashSet<String>()
                val merged = ArrayList<VideoRepo.TreeEntry>()
                scopes.forEach { scope ->
                    val result = VideoRepo.scanTree(this@MainActivity, scope)
                    issues.addAll(result.issues)
                    result.entries.forEach { entry ->
                        if (seen.add(entry.uri.toString())) merged.add(entry)
                    }
                }
                merged
            }
            // 视频、图片各一条，最后按文件名混排——图片就是一张一个个体
            val videos = files.filter { it.mime.startsWith("video/") }
                .sortedWith { a, b -> VideoRepo.nameCompare(a.name, b.name) }
                .map { FeedItem.Video(it.uri) }
            val photos = files.filter { it.mime.startsWith("image/") }
                .sortedWith { a, b -> VideoRepo.nameCompare(a.name, b.name) }
                .map { FeedItem.Photo(it.uri) }
            val items = (videos + photos)
                .sortedWith { a, b -> VideoRepo.nameCompare(a.displayName, b.displayName) }

            // 主动扫目录、或者池子本来就是空的：用这次的扫描结果把池子建起来，
            // 保证「全部走 SMB」的用户下次开机也有东西可铺
            if (files.isNotEmpty() && ((rewash && scanIntoPool) || loadPool().isEmpty())) {
                scanIntoPool = false
                adoptPoolFromUris(files.map { it.uri.toString() }, replace = true)
            }
            source = Source.FOLDER
            setTabHighlight()
            hintView.visibility = View.GONE

            if (items.isEmpty()) {
                if (poolMode) {
                    // 池子里还有内容：网络目录连不上也不要把画面清空
                    applyPoolNow()
                    if (issues.isNotEmpty()) {
                        toast("目录没连上：${issues.first().message}")
                    }
                    return@launch
                }
                if (issues.isNotEmpty()) {
                    val reason = issues.first().message
                    applyList(emptyList(), "目录没连上：$reason（点「目录 → 重新扫描」再试）", 0, rawSource = true)
                    showScanIssueDialog(issues)
                    return@launch
                }
                applyList(items, "这些文件夹里没找到视频或图片", 0, rawSource = true)
                return@launch
            }
            applyList(items, "这些文件夹里没找到视频或图片", 0, rawSource = true)
        }
    }

    /** 空池 + 目录连不上：把原因摆出来，并给一个「重试」 */
    private fun showScanIssueDialog(issues: List<VideoRepo.TreeIssue>) {
        val lines = issues.take(5).joinToString("\n\n") { issue ->
            val where = if (issue.uri.scheme == "smb") {
                "SMB · " + Smb.display(issue.uri)
            } else {
                folderName(issue.uri)
            }
            "• $where\n  ${issue.message}"
        }
        AlertDialog.Builder(this)
            .setTitle("目录没连上")
            .setMessage(
                "池子现在是空的，这些目录也没扫到内容：\n\n$lines\n\n" +
                    "确认 NAS / 电脑开着、手机和它在同一个网络（走 ZeroTier 的话先连上），再试一次。"
            )
            .setPositiveButton("重试") { _, _ -> scanScopes(rewash = false) }
            .setNeutralButton("去目录") { _, _ -> showFolderMenu() }
            .setNegativeButton("关闭", null)
            .show()
    }

    /**
     * 池子优先启动后的后台自动同步：只扫 SMB 目录，本地目录不每次开机递归。
     * 扫成功的目录才参与「删除」判断；只增删这些目录下的条目，池子里手动加的其他内容不动。
     * 全程不调用 applyList，不打断当前播放；新内容下次重洗 / 重启生效。
     */
    private fun syncSmbPoolInBackground(scopes: List<Uri>) {
        val smbScopes = scopes.filter { it.scheme == "smb" }
        if (smbScopes.isEmpty()) return
        lifecycleScope.launch {
            val found = LinkedHashSet<String>()
            val okScopes = ArrayList<Uri>()
            withContext(Dispatchers.IO) {
                smbScopes.forEach { scope ->
                    val result = VideoRepo.scanTree(this@MainActivity, scope)
                    result.entries.forEach { found.add(it.uri.toString()) }
                    // 这个根扫得动（哪怕里面是空的）才允许按结果删池子里的旧条目
                    if (result.issues.isEmpty()) okScopes.add(scope)
                }
            }
            if (okScopes.isEmpty()) return@launch // 全都连不上：池子原样保留
            val current = loadPool()
            val kept = current.filter { uri ->
                if (!uri.startsWith("smb://")) return@filter true
                val u = runCatching { Uri.parse(uri) }.getOrNull() ?: return@filter true
                val managed = okScopes.any { scope -> underScope(u, scope) }
                !managed || uri in found
            }
            val additions = found.filter { it !in current }
            val merged = (kept + additions).distinct()
            if (merged == current) return@launch
            savePool(merged)
            // 不动 poolOrder、不 applyList：当前这一屏继续播
            if (additions.isNotEmpty()) {
                toast("SMB 目录已同步：新增 ${additions.size} 条，下次重洗生效")
            }
            refreshPoolTab()
        }
    }

    /** uri 是否就在这个 SMB 目录下面（按解码后的路径段比，避开空格/中文编码差异） */
    private fun underScope(uri: Uri, scope: Uri): Boolean {
        if (!Smb.hostOf(uri).equals(Smb.hostOf(scope), ignoreCase = true)) return false
        if (Smb.portOf(uri) != Smb.portOf(scope)) return false
        val a = uri.pathSegments
        val b = scope.pathSegments
        if (a.size < b.size) return false
        return b.indices.all { a[it] == b[it] }
    }

    private fun applyList(
        list: List<FeedItem>,
        emptyMessage: String,
        anchorIndex: Int = 0,
        /** true = 这是真实来源（目录/收藏/链接）的列表，退出随机池时靠它还原 */
        rawSource: Boolean = false
    ) {
        if (rawSource) rawItems = list
        // 随机池开着：三种布局都用池子这一份洗好的顺序
        val used = if (poolMode) poolPlaylist().ifEmpty { list } else list
        baseItems = used
        clearCellStates()
        val display = used
        adapter.perPage = perPage()
        syncCellChrome()
        displayItems = display
        shuffledItems = null
        if (display.isEmpty()) {
            allItems = emptyList()
            displayItems = emptyList()
            shuffledItems = null
            stopScreens()
            adapter.submit(emptyList())
            showHint(emptyMessage)
            refreshFavButton()
            return
        }
        allItems = display
        hintView.visibility = View.GONE
        if (adapter.perPage == 4) {
            // 四宫格：铺屏快照，第一屏从 anchor 处开始
            startScreens(anchorIndex)
            currentPage = 0
            jumpToPage(0, false)
            return
        }
        stopScreens()
        adapter.submit(display)

        val pos = (anchorIndex / adapter.perPage)
            .coerceIn(0, maxOf(0, adapter.itemCount - 1))
        jumpToPage(pos, false)
        // 随机模式开着就按打乱顺序铺一遍
        syncShuffleMode()
    }

    private fun showHint(text: String) {
        hintView.text = text
        hintView.visibility = View.VISIBLE
    }

    // ---------- 随机池：这组内容记住，每次进四宫格重新洗一遍 ----------

    private fun poolPrefs() = getSharedPreferences("feed_player_pool", MODE_PRIVATE)

    /** 池子里只存 uri 清单，顺序不存：每次进来重新洗 */
    private fun loadPool(): List<String> =
        poolPrefs().getString("uris", "").orEmpty().split('\n').filter { it.isNotBlank() }

    private fun savePool(list: List<String>) {
        poolPrefs().edit().putString("uris", list.joinToString("\n")).apply()
        // 池子里已经没有的，别再留在「暂时不播」名单里
        val left = loadExcluded().filter { it in list }.toHashSet()
        if (left.size != loadExcluded().size) saveExcluded(left)
    }

    /** 「暂时不播」的那几条：留在池子里，只是不参与洗牌 */
    private fun loadExcluded(): Set<String> =
        poolPrefs().getString("excluded", "").orEmpty()
            .split('\n').filter { it.isNotBlank() }.toHashSet()

    private fun saveExcluded(set: Set<String>) {
        poolPrefs().edit().putString("excluded", set.joinToString("\n")).apply()
    }

    /** 每条现在能不能打开，面板上打勾还是划掉用；结果缓存，别每次点都重新探 */
    private val poolAlive = HashMap<String, Boolean>()

    /** 池面板缩略图：两个线程够用，LruCache 按 uri 存，来回滚不重复解码 */
    private val poolThumbPool = Executors.newFixedThreadPool(2)
    private val poolThumbs = LruCache<String, Bitmap>(64)

    private fun probePool(uris: List<String>) {
        uris.forEach { u ->
            if (poolAlive.containsKey(u)) return@forEach
            val ok = runCatching {
                contentResolver.openAssetFileDescriptor(Uri.parse(u), "r")?.use { true } ?: false
            }.getOrDefault(false)
            poolAlive[u] = ok
        }
    }

    private fun poolItemOf(uriStr: String): FeedItem {
        val uri = Uri.parse(uriStr)
        var mime = runCatching { contentResolver.getType(uri) }.getOrNull().orEmpty()
        if (mime.isEmpty()) {
            // 有些目录（SAF）给不出 type，按后缀补一下，不然图会被当成视频播
            val name = displayName(uri).lowercase()
            if (IMAGE_SUFFIX.any { name.endsWith(it) }) mime = "image/*"
        }
        return if (mime.startsWith("image")) {
            FeedItem.Photo(uri)
        } else {
            FeedItem.Video(uri)
        }
    }

    // ---------- 保险箱：私有目录，相册和文件管理器都看不到 ----------

    /** 保险箱菜单：导入 / 导出 / 扫描播放 / 看路径（拷文件用）/ 清空 */
    private fun showVaultMenu() {
        val root = Vault.dir(this)
        val items = arrayOf(
            "从手机导入视频 / 图片（拷一份进来，原文件不动）",
            "导出到文件夹…（把保险箱里的内容拷出去）",
            "扫描保险箱并开始播放（替换随机池）",
            "电脑拷文件用的路径（点这里复制）",
            "清空保险箱（只删内容，不删目录）"
        )
        AlertDialog.Builder(this)
            .setTitle("保险箱 · ${Vault.summary(this)}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> runCatching {
                        pickVaultFiles.launch(arrayOf("video/*", "image/*"))
                    }.onFailure { toast("这个手机上找不到能选文件的应用") }

                    1 -> runCatching { pickVaultExportDir.launch(null) }
                        .onFailure { toast("这个手机上找不到能选文件夹的应用") }

                    2 -> scanVault()

                    3 -> {
                        val path = root.absolutePath
                        runCatching {
                            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("vault", path))
                        }
                        AlertDialog.Builder(this)
                            .setTitle("保险箱路径（已复制）")
                            .setMessage(
                                "$path\n\nUSB 连电脑，把文件拖进这个目录，" +
                                    "回来点「扫描保险箱并开始播放」就能看到。\n" +
                                    "Android 11 以上，手机自带文件管理器进不去这个目录。"
                            )
                            .setPositiveButton("知道了", null)
                            .show()
                    }

                    4 -> confirmClearVault()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 导入：后台拷，主线程刷进度条；中途可取消，已经拷完的留在保险箱里 */
    private fun importVault(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        val text = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
            text = "准备中…"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(4))
            addView(text)
            addView(bar)
        }
        var cancelled = false
        val dialog = AlertDialog.Builder(this)
            .setTitle("导入保险箱 · 0/${uris.size}")
            .setView(box)
            .setNegativeButton("取消") { _, _ -> cancelled = true }
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            var done = 0
            var ok = 0
            var failed = 0
            var curBytes = 0L
            var curTotal = 0L

            val ticker = launch {
                while (true) {
                    val frac = if (curTotal > 0L) {
                        (curBytes.toFloat() / curTotal).coerceIn(0f, 1f)
                    } else 0f
                    val overall = (((done + frac) / uris.size) * 100).toInt().coerceIn(0, 100)
                    bar.progress = overall
                    text.text = "第 ${(done + 1).coerceAtMost(uris.size)}/${uris.size} 个 · " +
                        "${Vault.sizeText(curBytes)} / ${Vault.sizeText(curTotal)}"
                    dialog.setTitle("导入保险箱 · $overall%")
                    delay(200L)
                }
            }

            val mismatch = ArrayList<Vault.Imported>()

            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    if (cancelled) break
                    curBytes = 0L
                    curTotal = Vault.sourceSize(this@MainActivity, uri).coerceAtLeast(0L)
                    val r = Vault.importOne(this@MainActivity, uri) { copied -> curBytes = copied }
                    if (r.file == null) {
                        failed++
                    } else {
                        ok++
                        // 源文件大小拿得到就比对一下，对不上单独列出来
                        if (!r.sizeOk) mismatch.add(r)
                    }
                    done++
                }
            }

            ticker.cancel()
            runCatching { dialog.dismiss() }
            if (ok == 0) {
                toast("一个都没导进来，检查一下选的文件还能不能读")
                return@launch
            }
            toast(
                "导入 $ok 个" + (if (failed > 0) "，失败 $failed 个" else "") +
                    (if (mismatch.isEmpty()) "，大小已核对" else "，${mismatch.size} 个大小不对") +
                    " · 保险箱现在 ${Vault.summary(this@MainActivity)}"
            )
            showImportReport(ok, failed, mismatch, cancelled)
        }
    }

    /**
     * 导出保险箱：选一个文件夹（SAF），把里面的视频 / 图片全部拷出去。
     * 原件不动；同名自动加 (2)；后台拷、带进度、可取消，失败或中途取消的半截文件会删掉。
     */
    private fun exportVaultTo(treeUri: Uri) {
        val entries = Vault.scan(this, Int.MAX_VALUE)
        if (entries.isEmpty()) {
            toast("保险箱是空的，没东西可导")
            return
        }
        // 记下这个文件夹的权限：下次再导同一个目录不用重新点授权
        runCatching {
            contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val picked = DocumentFile.fromTreeUri(this, treeUri)
        if (picked == null || !picked.canWrite()) {
            toast("这个文件夹写不进去，换一个再试")
            return
        }
        // 明确成非空类型：下面的子目录函数在 lambda 里捕获它，靠 if 的智能转换不够稳
        val tree: DocumentFile = picked

        val totalBytes = entries
            .sumOf { runCatching { it.file.length() }.getOrDefault(0L) }
            .coerceAtLeast(1L)
        val vaultRoot = Vault.dir(this)
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        val text = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
            text = "准备中…"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(4))
            addView(text)
            addView(bar)
        }
        var cancelled = false
        val dialog = AlertDialog.Builder(this)
            .setTitle("导出保险箱 · 0/${entries.size}")
            .setView(box)
            .setNegativeButton("取消") { _, _ -> cancelled = true }
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            var done = 0
            var ok = 0
            var failed = 0
            var copiedBytes = 0L

            val ticker = launch {
                while (true) {
                    val overall = ((copiedBytes.toFloat() / totalBytes) * 100)
                        .toInt().coerceIn(0, 100)
                    bar.progress = overall
                    text.text = "第 ${(done + 1).coerceAtMost(entries.size)}/${entries.size} 个 · " +
                        "${Vault.sizeText(copiedBytes)} / ${Vault.sizeText(totalBytes)}"
                    dialog.setTitle("导出保险箱 · $overall%")
                    delay(200L)
                }
            }

            withContext(Dispatchers.IO) {
                // 目录按「保险箱里的相对路径」建：同一个子目录只查/建一次
                val dirCache = HashMap<String, DocumentFile>()
                val namesCache = HashMap<String, MutableSet<String>>()

                fun dirAt(segments: List<String>): DocumentFile? {
                    var current = tree
                    val key = StringBuilder()
                    for (seg in segments) {
                        key.append('/').append(seg)
                        val cacheKey = key.toString()
                        val cached = dirCache[cacheKey]
                        if (cached != null) {
                            current = cached
                            continue
                        }
                        val found = current.listFiles().firstOrNull {
                            it.isDirectory && it.name == seg
                        }
                        val dir = found ?: current.createDirectory(seg) ?: return null
                        dirCache[cacheKey] = dir
                        current = dir
                    }
                    return current
                }

                fun namesIn(dir: DocumentFile, key: String): MutableSet<String> =
                    namesCache.getOrPut(key) {
                        runCatching { dir.listFiles().mapNotNull { it.name }.toHashSet() }
                            .getOrDefault(HashSet())
                    }

                for (entry in entries) {
                    if (cancelled) break
                    val src = entry.file
                    val size = runCatching { src.length() }.getOrDefault(0L)
                    var doc: DocumentFile? = null
                    try {
                        // 相对保险箱根目录的层级原样搬过去；根下的文件直接放目标目录
                        val rel = runCatching { src.relativeTo(vaultRoot) }.getOrNull()
                        val dirSegments = rel?.parentFile?.path
                            ?.split(File.separatorChar)?.filter { it.isNotBlank() }
                            ?: emptyList()
                        val targetDir = dirAt(dirSegments)
                            ?: throw IllegalStateException("建不了子目录")
                        val dirKey = dirSegments.joinToString("/")
                        val name = uniqueDocName(namesIn(targetDir, dirKey), src.name)
                        doc = targetDir.createFile(mimeOfFile(name), name)
                            ?: throw IllegalStateException("目标文件夹不让建文件")
                        contentResolver.openOutputStream(doc.uri)?.use { out ->
                            src.inputStream().use { input ->
                                val buf = ByteArray(1 shl 20)
                                while (true) {
                                    if (cancelled) throw IllegalStateException("已取消")
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    out.write(buf, 0, read)
                                    copiedBytes += read
                                }
                                out.flush()
                            }
                        }
                        // 拷完对一下大小，别导出个半截还以为成功
                        val written = runCatching { doc.length() }.getOrDefault(-1L)
                        if (size > 0L && written > 0L && written != size) {
                            throw IllegalStateException("大小不一致")
                        }
                        ok++
                    } catch (t: Throwable) {
                        runCatching { doc?.delete() }
                        failed++
                    } finally {
                        done++
                    }
                }
            }

            ticker.cancel()
            runCatching { dialog.dismiss() }
            if (cancelled) {
                toast("已取消：已导出的留着，没导完的那个已删掉")
                return@launch
            }
            if (ok == 0) {
                toast("一个都没导出，检查目标文件夹能不能写")
                return@launch
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("导出完成 · $ok 个")
                .setMessage(
                    buildString {
                        append("目标：").append(tree.name ?: "所选文件夹").append('\n')
                        append("大小：").append(Vault.sizeText(copiedBytes))
                        append("\n目录：按保险箱里的原子目录还原")
                        if (failed > 0) append("\n失败 ").append(failed).append(" 个（半截文件已删）")
                        append("\n\n保险箱里的原件没动。")
                    }
                )
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    /** createFile 的 MIME：按后缀给，省得个别网盘按 MIME 把扩展名改坏 */
    private fun mimeOfFile(name: String): String =
        when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "ts" -> "video/mp2t"
            "3gp" -> "video/3gpp"
            "avi" -> "video/x-msvideo"
            "flv" -> "video/x-flv"
            "f4v" -> "video/x-f4v"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "avif" -> "image/avif"
            else -> "application/octet-stream"
        }

    /** 目标文件夹里已有同名就加 (2)(3)，不覆盖别人文件 */
    private fun uniqueDocName(existing: MutableSet<String>, name: String): String {
        if (existing.add(name)) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 2
        while (true) {
            val candidate = "$base($i)$ext"
            if (existing.add(candidate)) return candidate
            i++
        }
    }

    /**
     * 导入结果：逐个比对源文件和落地文件的大小，对不上的用红字列出来。
     * 目的只有一个——别等删了原件才发现只拷了一半。
     */
    private fun showImportReport(
        ok: Int,
        failed: Int,
        mismatch: List<Vault.Imported>,
        cancelled: Boolean
    ) {
        if (mismatch.isEmpty()) {
            val msg = buildString {
                append(if (cancelled) "已取消：已经拷完的留在保险箱里，没轮到的不动。" else "全部拷完。")
                if (failed > 0) append("\n失败 $failed 个（原文件没动）。")
                append("\n\n大小校验：$ok 个全部一致。")
                append("\n原文件没动，确认能播再回相册删（相册删会进回收站 30 天）。")
            }
            AlertDialog.Builder(this)
                .setTitle("导入完成 · $ok 个")
                .setMessage(msg)
                .setPositiveButton("扫描并播放") { _, _ -> scanVault() }
                .setNegativeButton("稍后", null)
                .show()
            return
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val tip = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFF333333.toInt())
            text = buildString {
                append("下面 ${mismatch.size} 个拷进来以后大小对不上，多半是没读完（空间不足 / 传输中断）。\n")
                append("这些先别删原件，重导一次：")
                if (failed > 0) append("\n另外 $failed 个完全没导进来。")
            }
        }
        column.addView(tip)
        mismatch.sortedBy { it.file?.name ?: "" }.forEach { r ->
            val line = TextView(this).apply {
                textSize = 13f
                setTextColor(0xFFD32F2F.toInt())
                setPadding(0, dp(8), 0, 0)
                text = "✕ ${r.file?.name ?: "?"}\n" +
                    "    源 ${Vault.sizeText(r.expected)} · 落地 ${Vault.sizeText(r.actual)}"
            }
            column.addView(line)
        }
        val scroller = ScrollView(this).apply { addView(column) }
        AlertDialog.Builder(this)
            .setTitle("导入完成 · ${mismatch.size} 个大小不一致")
            .setView(scroller)
            .setPositiveButton("扫描并播放") { _, _ -> scanVault() }
            .setNegativeButton("稍后", null)
            .show()
    }

    /** 扫保险箱：视频和图片都按名字排，图片一张一条，整批当新的随机池 */
    private fun scanVault() {
        showHint("正在扫保险箱…")
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) { Vault.scan(this@MainActivity) }
            if (entries.isEmpty()) {
                hintView.visibility = View.GONE
                toast("保险箱里还没有视频或图片")
                return@launch
            }
            val videos = entries.filter { !it.isImage }
                .sortedWith { a, b -> VideoRepo.nameCompare(a.file.name, b.file.name) }
                .map { FeedItem.Video(Uri.fromFile(it.file)) }
            val photos = entries.filter { it.isImage }
                .sortedWith { a, b -> VideoRepo.nameCompare(a.file.name, b.file.name) }
                .map { FeedItem.Photo(Uri.fromFile(it.file)) }
            val items = videos + photos
            val poolUris = videos.map { it.uri.toString() } + photos.map { it.uri.toString() }
            source = Source.VAULT
            setTabHighlight()
            adoptPoolFromUris(poolUris, replace = true)
            applyList(items, "保险箱里没找到视频或图片", 0, rawSource = true)
            toast("保险箱：${videos.size} 个视频 · ${photos.size} 张图")
        }
    }

    private fun confirmClearVault() {
        val bytes = Vault.totalBytes(this)
        if (bytes <= 0L) {
            toast("保险箱是空的")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清空保险箱？")
            .setMessage("会删掉 ${Vault.sizeText(bytes)} 的文件，删了找不回来（除非电脑上还有备份）。")
            .setPositiveButton("清空") { _, _ ->
                lifecycleScope.launch {
                    val n = withContext(Dispatchers.IO) { Vault.clear(this@MainActivity) }
                    toast("删了 $n 个文件")
                    refreshAfterVaultClear()
                }
            }
            .setNegativeButton("算了", null)
            .show()
    }

    /** 清空后如果正放着保险箱的内容，退回空列表，别挂着已经删掉的 uri */
    private fun refreshAfterVaultClear() {
        if (source != Source.VAULT) return
        rawItems = emptyList()
        runCatching { savePool(loadPool().filterNot { it.startsWith("file://") }) }
        applyList(emptyList(), "保险箱已清空", 0, rawSource = true)
    }

    /** 这批内容直接当新的一组随机内容：替换（或追加）后清掉旧顺序，下一次铺列表自动重洗 */
    private fun adoptPoolFromUris(uris: List<String>, replace: Boolean) {
        val clean = uris.filter { it.isNotBlank() }
        val merged = if (replace) clean.distinct() else (loadPool() + clean).distinct()
        if (merged.isEmpty()) return
        savePool(merged)
        poolOrder = emptyList()
        poolMode = true
    }

    /** 池子洗一副新的顺序（单列 / 双列 / 四宫格共用这一份）；「暂时不播」的不进这副牌 */
    private fun reshufflePoolOrder() {
        val excluded = loadExcluded()
        poolOrder = loadPool().filterNot { it in excluded }.shuffled().map { poolItemOf(it) }
    }

    /** 池子现在该播的东西；加了/减了内容就按池子重算一次 */
    private fun poolPlaylist(): List<FeedItem> {
        val excluded = loadExcluded()
        val uris = loadPool().filterNot { it in excluded }
        if (uris.isEmpty()) {
            poolOrder = emptyList()
            return emptyList()
        }
        val want = uris.toHashSet()
        val have = poolOrder.mapNotNull { item ->
            when (item) {
                is FeedItem.Video -> item.uri.toString()
                is FeedItem.Photo -> item.uri.toString()
                else -> null
            }
        }.toHashSet()
        if (poolOrder.isEmpty() || have != want) reshufflePoolOrder()
        return poolOrder
    }

    /** 现在就按随机池开播：洗一遍，铺到当前布局（单列/双列/四宫格都吃同一份顺序） */
    private fun applyPoolNow(anchor: Int = 0) {
        val all = loadPool()
        if (all.isEmpty()) {
            toast("随机池是空的，先加点内容")
            return
        }
        val playable = all.size - loadExcluded().size
        if (playable <= 0) {
            toast("全都被「暂时不播」了，去面板里恢复几条")
            return
        }
        poolMode = true
        reshufflePoolOrder()
        applyList(rawItems, "列表是空的", anchor)
        refreshPoolTab()
        toast("随机池已重洗 · 可播 $playable 条")
    }

    /**
     * 长按底栏「宫格」：池子面板。
     * 每条前面一个状态：✓ 能播 / ⏸ 暂时不播 / ✕ 打不开（划掉）。
     * 先探一遍能不能打开，探完再弹面板，免得点进去才发现是黑的。
     */
    private fun showPoolDialog() {
        val all = loadPool()
        if (all.isEmpty()) {
            showPoolPanel()
            return
        }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { probePool(all) }
            if (!isFinishing) showPoolPanel()
        }
    }

    /**
     * 「池」面板：每条都带一张小预览图——光看文件名根本认不出是哪个片子。
     * 视频取一帧，图片直接缩略；解码放后台线程，结果进 LruCache，来回滚不重复解。
     */
    private fun showPoolPanel() {
        val all = loadPool()
        val excluded = loadExcluded()
        val dead = all.count { poolAlive[it] == false }

        val rows = ArrayList<PoolRow>()
        // 前两项是固定入口：备份 / 恢复、直链播放；下面才是池子里的内容
        rows.add(PoolRow(null, "⇩ 备份 / 恢复配置（重装、换手机用）", header = true))
        rows.add(PoolRow(null, "🔗 直链播放（每行一个 mp4 / m3u8，写进池子）", header = true))
        if (all.isEmpty()) {
            rows.add(PoolRow(null, "（池子是空的，点下面「加内容」）", dim = true))
        }
        all.forEach { u ->
            val base = poolItemOf(u).displayName
            val bad = poolAlive[u] == false
            val off = u in excluded
            val text = when {
                bad -> "✕ $base （打不开）"
                off -> "⏸ $base （暂时不播）"
                else -> "✓ $base"
            }
            val span = SpannableString(text)
            if (bad || off) {
                // 打不开的和暂时不播的都划一道，一眼能分开
                span.setSpan(
                    StrikethroughSpan(), 0, span.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            rows.add(PoolRow(u, span, dim = bad || off))
        }

        val list = ListView(this).apply {
            divider = null
            dividerHeight = 0
            setBackgroundColor(0x00000000)
        }
        list.adapter = object : BaseAdapter() {
            override fun getCount(): Int = rows.size
            override fun getItem(position: Int): Any = rows[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun isEnabled(position: Int): Boolean = true

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = rows[position]
                val view = convertView ?: buildPoolRow()
                val holder = view.tag as PoolRowHolder
                holder.text.text = row.title
                holder.text.alpha = if (row.dim) 0.55f else 1f
                holder.text.setTextColor(
                    if (row.header) 0xFFFFD25E.toInt() else 0xE6FFFFFF.toInt()
                )
                if (row.uri == null) {
                    holder.thumb.visibility = View.GONE
                } else {
                    holder.thumb.visibility = View.VISIBLE
                    loadPoolThumb(row.uri, holder.thumb)
                }
                return view
            }
        }
        list.setOnItemClickListener { _, _, which, _ ->
            val row = rows.getOrNull(which) ?: return@setOnItemClickListener
            val uri = row.uri
            when {
                row.header && which == 0 -> showBackupDialog()
                row.header && which == 1 -> showLinkDialog()
                uri != null -> showPoolEntryMenu(uri)
            }
        }

        val wrapper = FrameLayout(this).apply {
            setPadding(dp(4), dp(4), dp(4), 0)
            addView(
                list,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    dp(380)
                )
            )
        }
        AlertDialog.Builder(this)
            .setTitle("随机池 · 可播 ${all.size - excluded.size - dead} / 共 ${all.size} 条")
            .setView(wrapper)
            .setPositiveButton("加内容") { _, _ ->
                runCatching { pickPoolFiles.launch(arrayOf("video/*", "image/*")) }
                    .onFailure { toast("这个手机上找不到能选文件的应用") }
            }
            .setNeutralButton("现在就重洗") { _, _ -> applyPoolNow() }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 池面板里的一行：uri 为空时是固定入口或提示 */
    private class PoolRow(
        val uri: String?,
        val title: CharSequence,
        val dim: Boolean = false,
        val header: Boolean = false
    )

    private class PoolRowHolder(val thumb: ImageView, val text: TextView)

    private fun buildPoolRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(12), dp(7))
        }
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0x1FFFFFFF)
            visibility = View.GONE
        }
        row.addView(thumb, LinearLayout.LayoutParams(dp(56), dp(36)))
        val text = TextView(this).apply {
            textSize = 14f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setTextColor(0xE6FFFFFF.toInt())
        }
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        lp.setMargins(dp(10), 0, 0, 0)
        row.addView(text, lp)
        row.tag = PoolRowHolder(thumb, text)
        return row
    }

    /** 池面板的缩略图：先用缓存，没有就后台解一张 */
    private fun loadPoolThumb(uriStr: String, target: ImageView) {
        target.tag = uriStr
        val cached = poolThumbs.get(uriStr)
        if (cached != null) {
            target.setImageBitmap(cached)
            return
        }
        target.setImageDrawable(null)
        poolThumbPool.execute {
            val bmp = runCatching { buildPoolThumb(uriStr) }.getOrNull()
            if (bmp != null) poolThumbs.put(uriStr, bmp)
            runOnUiThread {
                if (target.tag == uriStr) target.setImageBitmap(bmp)
            }
        }
    }

    private fun buildPoolThumb(uriStr: String): Bitmap? {
        if (uriStr.startsWith("http")) return null
        val uri = Uri.parse(uriStr)
        val mime = runCatching { contentResolver.getType(uri) }.getOrNull().orEmpty()
        val lower = uriStr.lowercase()
        val image = mime.startsWith("image/") ||
            (mime.isEmpty() && IMAGE_SUFFIX.any { lower.endsWith(it) })
        return if (image) decodeImageThumb(uri) else videoFrameThumb(uri)
    }

    private fun decodeImageThumb(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            openMediaStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (w / sample > 240 && h / sample > 160) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = runCatching {
            openMediaStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }.getOrNull() ?: return null
        return scaleToThumb(raw)
    }

    /** 池面板/列表要一张图时走这里：SMB 开 jcifs 流，其余走系统的 contentResolver */
    private fun openMediaStream(uri: Uri): java.io.InputStream? =
        if (uri.scheme == "smb") {
            runCatching { Smb.openStream(this, uri) }.getOrNull()
        } else {
            contentResolver.openInputStream(uri)
        }

    private fun videoFrameThumb(uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            if (uri.scheme == "smb") {
                retriever.setDataSource(SmbMediaDataSource(this, uri))
            } else {
                retriever.setDataSource(this, uri)
            }
            val frame = retriever.getFrameAtTime(
                1_000_000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            ) ?: retriever.frameAtTime
            frame?.let { scaleToThumb(it) }
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** 缩到能盖住 56×36dp 的尺寸，剩下的交给 CENTER_CROP 裁 */
    private fun scaleToThumb(src: Bitmap): Bitmap {
        val tw = dp(56)
        val th = dp(36)
        val ratio = maxOf(tw.toFloat() / src.width, th.toFloat() / src.height)
        val w = (src.width * ratio).toInt().coerceAtLeast(1)
        val h = (src.height * ratio).toInt().coerceAtLeast(1)
        val out = Bitmap.createScaledBitmap(src, w, h, true)
        if (out !== src) src.recycle()
        return out
    }

    /** 点池子里某一条：移出 / 暂时不播 / 重新检查 */
    private fun showPoolEntryMenu(uriStr: String) {
        val excluded = loadExcluded()
        val name = poolItemOf(uriStr).displayName
        val labels = ArrayList<String>()
        labels.add("从池子里移出（文件不动）")
        labels.add(
            if (uriStr in excluded) "恢复播放（重新参与洗牌）" else "暂时不播（留在池子里）"
        )
        if (poolAlive[uriStr] == false) labels.add("重新检查这一条能不能打开")
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(labels.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        val left = loadPool().filterNot { it == uriStr }
                        savePool(left)
                        poolAlive.remove(uriStr)
                        if (left.isEmpty()) {
                            poolMode = false
                            toast("池子空了，已退出随机池")
                            applyList(rawItems, "列表是空的", 0)
                        } else {
                            toast("已移出：$name")
                            if (poolMode) applyPoolNow()
                        }
                        showPoolPanel()
                    }
                    1 -> {
                        val now = loadExcluded().toMutableSet()
                        if (!now.add(uriStr)) now.remove(uriStr)
                        saveExcluded(now)
                        toast(if (uriStr in now) "「$name」暂时不播" else "「$name」恢复播放")
                        if (poolMode) applyPoolNow()
                        showPoolPanel()
                    }
                    else -> {
                        poolAlive.remove(uriStr)
                        showPoolDialog()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 备份菜单：导出 / 导入 / 清空重选 */
    private fun showBackupDialog() {
        val options = arrayOf(
            "导出配置（存成一个文件）",
            "导入配置（从文件读回来）",
            "清空随机池（下次进来重新选内容）"
        )
        AlertDialog.Builder(this)
            .setTitle("配置备份 · 池子 ${loadPool().size} 条")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
                            .format(java.util.Date())
                        runCatching { exportBackup.launch("feedplayer-$stamp.json") }
                            .onFailure { toast("这个手机上找不到能存文件的应用") }
                    }
                    1 -> runCatching { importBackup.launch(arrayOf("application/json", "text/plain", "*/*")) }
                        .onFailure { toast("这个手机上找不到能读文件的应用") }
                    2 -> AlertDialog.Builder(this)
                        .setTitle("清空随机池？")
                        .setMessage("池子里的内容清单会清掉（视频/图片文件不动），下次进来会让你重新选一组。")
                        .setPositiveButton("清空") { _, _ ->
                            savePool(emptyList())
                            poolMode = false
                            poolOrder = emptyList()
                            refreshPoolTab()
                            toast("随机池已清空")
                            applyList(rawItems, "先选一组要随机播的内容", 0)
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 这个 uri 现在能不能读（重装后 SAF 授权没了的探针） */
    private fun uriReadable(uri: Uri): Boolean = runCatching {
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
    }.getOrDefault(false)

    /** 导入之后把界面全部按新设置重来一遍 */
    private fun doRestore(text: String) {
        // 重装之后这些文件还没授权：先别覆盖，让用户去「目录」里把那个文件夹重新选一次
        val probe = runCatching { Backup.poolFromText(text) }.getOrDefault(emptyList())
            .filter { it.startsWith("content://") || it.startsWith("file://") }
            .take(4)
        if (probe.isNotEmpty() && probe.none { uriReadable(Uri.parse(it)) }) {
            toast("这些文件现在还没授权：先点「目录」把那个文件夹重新选一次，再导入")
            return
        }
        val result = runCatching { Backup.restore(this, text) }
        if (result.isFailure) {
            toast("导入失败：${result.exceptionOrNull()?.message ?: "文件格式不对"}")
            return
        }
        toast(result.getOrThrow())
        updateSideButtons()
        applyRotationLock()
        applyPlayModes()
        refreshFavButton()
        if (loadPool().isNotEmpty()) {
            poolMode = true
            applyPoolNow()
        } else {
            applyList(rawItems, "列表是空的", 0)
        }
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
                    adoptPoolFromUris(uris.map { it.toString() }, replace = false)
                    applyPoolNow()
                    toast("已追加 ${uris.size} 条直链进随机池")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    /**
     * 开场：黑底上一个像素 logo 从 0.92 倍淡入到位，停一下再淡出，整段约 1.2 秒。
     * 只在冷启动出现一次；转屏走 onConfigurationChanged，不会重建 Activity。
     */
    private fun runSplash() {
        val layer = findViewById<View>(R.id.splash) ?: return
        val logo = findViewById<View>(R.id.splashLogo) ?: return
        logo.alpha = 0f
        logo.scaleX = 0.92f
        logo.scaleY = 0.92f
        logo.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(420L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        layer.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            layer.animate()
                .alpha(0f)
                .setDuration(320L)
                .withEndAction { (layer.parent as? ViewGroup)?.removeView(layer) }
                .start()
        }, 900L)
    }
}
