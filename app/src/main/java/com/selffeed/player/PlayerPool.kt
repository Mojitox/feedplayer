package com.selffeed.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlin.random.Random

/**
 * 固定 4 个 ExoPlayer 实例循环复用，翻页只换素材和 Surface，不新建播放器。
 * 4 路也是手机硬解的安全上限，再往上会抛 CodecException。
 *
 * 图片组（FeedItem.Album）不占播放器：那一格改走 ImageView + 计时器，
 * 四格里放两张图反而比四路 1080p 轻松得多。
 *
 * 声音规则：
 *  - 默认全部静音（1 格、2 格、4 格都一样），进来先不出声
 *  - 点哪一格哪一格出声，开始播放时声音自动切到这一格
 *  - 模式切换时才重置默认值（回到全静音），同一模式内翻页会保留用户的选择
 */
class PlayerPool(private val context: Context) {

    /** 某一路播完时回调，参数是格子下标 */
    var onEnded: ((Int) -> Unit)? = null

    private val players: List<ExoPlayer> = List(MAX_PLAYERS) { index ->
        ExoPlayer.Builder(context).build().apply {
            // 四路播放器不各自抢音频焦点，统一由 MainActivity 申请一次；
            // 否则任意一格开播都会把另外三格的焦点抢掉。
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                false
            )
            // 耳机一拔立刻停，不然声音会从外放喷出来
            setHandleAudioBecomingNoisy(true)
            repeatMode = Player.REPEAT_MODE_ONE
            playWhenReady = true
            volume = 0f
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) onEnded?.invoke(index)
                }

                override fun onPlayerError(error: PlaybackException) {
                    // 硬解失败（4 路 1080p 时最容易）记一笔，回来时重新 prepare；
                    // 同时在格子上留句话，用户点一下就能重试
                    broken[index] = true
                    boundPage?.cells?.getOrNull(index)
                        ?.showLabel("这一格解码失败，点一下重试")
                }
            })
        }
    }

    private val muted = BooleanArray(MAX_PLAYERS) { true }
    private val wasPlaying = BooleanArray(MAX_PLAYERS)
    private var lastPaneCount = -1

    /** 每一路的播法，见 MODE_LOOP / MODE_ORDER / MODE_RANDOM */
    private val modes = IntArray(MAX_PLAYERS) { MODE_LOOP }

    private var focused = 0
    private var boundPage: PageView? = null
    private var boundItems: List<FeedItem> = emptyList()

    /** 每一格「正在放」的条目：多格联播时某一格会先换片，和页面原始列表对不上了 */
    private val cellItems = arrayOfNulls<FeedItem>(MAX_PLAYERS)

    /** 每一格实际在放的那条片子；图片格是 null */
    private val cellPlaying = arrayOfNulls<Uri>(MAX_PLAYERS)

    /** 范围格自己的游标 */
    private val rangeCursor = IntArray(MAX_PLAYERS)

    /** 记住每个范围走到哪儿了，翻页回来接着走，不用每次从第一条开始 */
    private val rangePositions = HashMap<String, Int>()

    /** 这一路是不是解码失败过（失败后播放器退到 IDLE，必须重新 prepare 才能再播） */
    private val broken = BooleanArray(MAX_PLAYERS)

    fun attach(page: PageView, items: List<FeedItem>) {
        if (isBound(page, items)) return

        // 翻页前先把旧页面的播放进度存下来
        saveBoundProgress()

        // 关键：先把旧页面的格子解绑。
        // 否则同一个 VideoCell 复用到同一个 player 时，VideoCell 的 setter 会因为
        // "field === value" 直接返回，Surface 不会重新挂上——表现就是滑走再滑回来黑屏。
        boundPage?.cells?.forEach {
            it.player = null
            it.clearAlbum()
        }

        boundPage = page
        boundItems = items

        val useCount = minOf(items.size, page.paneCount, MAX_PLAYERS)
        if (focused >= useCount) focused = 0

        // 声音默认全关（单列也一样），点哪一格才哪一格出声；
        // 只有格数变化时才重置默认值，同一模式里翻页保留用户的选择
        if (page.paneCount != lastPaneCount) {
            lastPaneCount = page.paneCount
            muted.fill(true)
        }

        players.forEachIndexed { index, player ->
            val cell = page.cells.getOrNull(index)
            if (index >= useCount || cell == null) {
                player.clearVideoSurface()
                player.pause()
                cell?.player = null
                cell?.clearAlbum()
                cellItems[index] = null
                return@forEachIndexed
            }

            cell.showLabel("")
            cellItems[index] = items[index]

            when (val item = items[index]) {
                is FeedItem.Album -> {
                    // 图片格不占播放器，交给格子自己的计时器
                    player.clearVideoSurface()
                    player.pause()
                    cell.player = null
                    cellPlaying[index] = null
                    cell.showAlbum(item)
                }

                is FeedItem.Video -> bindVideo(index, cell, player, item.uri)

                is FeedItem.Range -> bindRange(index, cell, player, item, reset = true)
            }
        }

        applyVolumes()
        refreshCellActions()
    }

    /** 把每格右上角的 ♥ 状态和播法文字刷一遍（收藏变了、播法变了、换片了都调） */
    fun refreshCellActions() {
        val page = boundPage ?: return
        val useCount = minOf(boundItems.size, page.paneCount, MAX_PLAYERS)
        for (index in 0 until useCount) {
            val cell = page.cells.getOrNull(index) ?: continue
            val uri = cellPlaying.getOrNull(index)
            cell.setFavState(uri != null && Favorites.contains(context, uri))
            cell.setModeText(modeText(index))
            // 只有自带清单的格（置顶格 / 范围格 / 图片组）才有 ☰
            val item = cellItems.getOrNull(index)
            cell.setListVisible(item is FeedItem.Range || item is FeedItem.Album)
        }
        for (index in useCount until MAX_PLAYERS) {
            page.cells.getOrNull(index)?.setListVisible(false)
        }
    }

    private fun modeText(index: Int): String {
        // 置顶格 / 范围格自带清单，按钮显示的是它自己的走法
        val item = cellItems.getOrNull(index)
        if (item is FeedItem.Range && rangeActive()) {
            return when (item.mode) {
                FeedItem.Range.MODE_SINGLE -> "单条"
                FeedItem.Range.MODE_RANDOM -> "随机"
                else -> "顺序"
            }
        }
        return when (modeAt(index)) {
            MODE_ORDER -> "连播"
            MODE_RANDOM -> "随机"
            else -> "单循"
        }
    }

    /** 把一个视频挂到格子上，续播、默认倍速、ENDED 复位都在这里 */
    private fun bindVideo(index: Int, cell: VideoCell, player: ExoPlayer, uri: Uri) {
        cell.clearAlbum()
        cell.player = player
        cellPlaying[index] = uri
        player.repeatMode = if (modeAt(index) == MODE_LOOP) {
            Player.REPEAT_MODE_ONE
        } else {
            Player.REPEAT_MODE_OFF
        }
        playUri(index, player, uri)
    }

    /**
     * 范围格：这一格在自己的清单里循环。
     * 双列/宫格下播完就自己换片，不去翻主列表；单列（只有一格）仍然按原来的翻页逻辑走。
     */
    private fun bindRange(
        index: Int,
        cell: VideoCell,
        player: ExoPlayer,
        item: FeedItem.Range,
        reset: Boolean
    ) {
        if (item.uris.isEmpty()) return
        cell.clearAlbum()
        cell.player = player
        if (reset) {
            val saved = rangePositions[item.key]
            rangeCursor[index] = when {
                saved != null -> saved
                item.mode == FeedItem.Range.MODE_RANDOM -> Random.nextInt(item.uris.size)
                else -> 0
            }
        }
        rangeCursor[index] = rangeCursor[index].coerceIn(0, item.uris.size - 1)
        rangePositions[item.key] = rangeCursor[index]
        val uri = item.uris[rangeCursor[index]]
        cellPlaying[index] = uri
        applyRepeatMode(index)
        playUri(index, player, uri)
        cell.showLabel(rangeLabel(item, rangeCursor[index]))
    }

    /** 范围格播完了：按这一格自己的走法决定换不换片 */
    fun advanceRangeAt(index: Int) {
        val item = cellItems.getOrNull(index) as? FeedItem.Range ?: return
        val player = players.getOrNull(index) ?: return
        val cell = boundPage?.cells?.getOrNull(index) ?: return
        if (item.uris.isEmpty()) return

        // 单条循环 / 只有一条：原地重来
        if (item.uris.size == 1 || item.mode == FeedItem.Range.MODE_SINGLE) {
            player.seekTo(0)
            player.play()
            return
        }

        saveProgressAt(index)
        var next = if (item.mode == FeedItem.Range.MODE_RANDOM) {
            Random.nextInt(item.uris.size)
        } else {
            (rangeCursor[index] + 1) % item.uris.size
        }
        if (next == rangeCursor[index]) next = (next + 1) % item.uris.size
        jumpRangeTo(index, next)
    }

    /** 直接跳到这一格范围里的第 pos 条（范围列表里点某一条用） */
    fun jumpRangeTo(index: Int, pos: Int) {
        val item = cellItems.getOrNull(index) as? FeedItem.Range ?: return
        val player = players.getOrNull(index) ?: return
        val cell = boundPage?.cells?.getOrNull(index) ?: return
        if (item.uris.isEmpty()) return
        saveProgressAt(index)
        val target = pos.coerceIn(0, item.uris.size - 1)
        rangeCursor[index] = target
        rangePositions[item.key] = target
        val uri = item.uris[target]
        cellPlaying[index] = uri
        playUri(index, player, uri)
        cell.showLabel(rangeLabel(item, target))
        refreshCellActions()
    }

    private fun rangeLabel(item: FeedItem.Range, cursor: Int): String =
        "${item.name}  ${cursor + 1}/${item.uris.size}"

    /**
     * 换片：地址一样就不动，省一次解码器重建。
     * 但「地址一样」有两种情况必须重来一遍：
     *  - 这一路之前解码失败过（playerError 还在，播放器退到了 IDLE，此时 play() 是空操作）
     *  - 播放器被 stop 过，停在 IDLE
     * 否则滑走再滑回来，那一格就永远黑着。
     */
    private fun playUri(index: Int, player: ExoPlayer, uri: Uri) {
        val sameUri = player.currentMediaItem?.localConfiguration?.uri == uri
        if (!sameUri) {
            broken[index] = false
            player.setMediaItem(MediaItem.fromUri(uri))
            // 续播：上次看到哪儿就从哪儿开始
            val resume = ProgressStore.position(context, uri)
            if (resume > 0L) player.seekTo(resume)
            // 新片子按全局默认倍速起，翻页不会掉回 1.0
            player.setPlaybackParameters(PlaybackParameters(Settings.defaultSpeed))
            player.prepare()
            ProgressStore.touch(context, uri)
        } else if (broken[index] || player.playbackState == Player.STATE_IDLE) {
            restart(index, player, uri)
        }
        // 播完之后再滑回来的，重新从头开始，避免卡在结尾不动
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        player.play()
    }

    /** 出错/停死之后重来一次：同一个地址也要重新 prepare，否则 play() 不会动 */
    private fun restart(index: Int, player: ExoPlayer, uri: Uri) {
        broken[index] = false
        runCatching { player.stop() }
        player.setMediaItem(MediaItem.fromUri(uri))
        val resume = ProgressStore.position(context, uri)
        if (resume > 0L) player.seekTo(resume)
        player.setPlaybackParameters(PlaybackParameters(Settings.defaultSpeed))
        player.prepare()
        boundPage?.cells?.getOrNull(index)?.showLabel("")
    }

    /** 单列时范围格不接管播放，仍然按原来的模式走 */
    private fun rangeActive(): Boolean = (boundPage?.paneCount ?: 1) > 1

    private fun applyRepeatMode(index: Int) {
        val item = cellItems.getOrNull(index)
        val repeatOne = when (item) {
            is FeedItem.Album -> false
            // 多格里按这一格自己的走法；单条循环交给播放器自己绕回去
            is FeedItem.Range -> if (rangeActive()) {
                item.mode == FeedItem.Range.MODE_SINGLE
            } else {
                modeAt(index) == MODE_LOOP
            }

            else -> modeAt(index) == MODE_LOOP
        }
        players[index].repeatMode =
            if (repeatOne) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    /** 判断这一页的每个格子是否都已经挂在正确的播放器 / 正确的素材上 */
    private fun isBound(page: PageView, items: List<FeedItem>): Boolean {
        if (boundPage !== page || boundItems != items) return false
        val useCount = minOf(items.size, page.paneCount, MAX_PLAYERS)
        for (index in 0 until useCount) {
            if (page.cells.getOrNull(index)?.player !== players[index]) return false
            // 多格联播时某一格可能已经走到别处了，这种也算「没绑好」，重新按页面铺一遍
            if (cellItems[index] != items[index]) return false
        }
        return true
    }

    fun itemAt(index: Int): FeedItem? =
        cellItems.getOrNull(index) ?: boundItems.getOrNull(index)

    /** 需要 Uri 的老地方用这个：图片组返回第一张，范围格返回它此刻在放的那条 */
    fun uriAt(index: Int): Uri? = cellPlaying.getOrNull(index) ?: when (val item = itemAt(index)) {
        is FeedItem.Video -> item.uri
        is FeedItem.Album -> item.uris.firstOrNull()
        is FeedItem.Range -> item.uris.firstOrNull()
        null -> null
    }

    fun currentUri(): Uri? = uriAt(focused)

    fun playerAt(index: Int): ExoPlayer? = players.getOrNull(index)

    fun focusedIndex(): Int = focused

    fun isMuted(index: Int): Boolean = muted.getOrElse(index) { true }

    /** 返回 true 表示现在是静音状态 */
    fun toggleMute(index: Int): Boolean {
        if (index !in muted.indices) return true
        muted[index] = !muted[index]
        if (!muted[index]) focused = index
        applyVolumes()
        return muted[index]
    }

    /** 单击某一格 = 这一格播放/暂停；开始播放时声音也切到这一格 */
    fun onCellTap(index: Int) {
        val player = players.getOrNull(index) ?: return
        val cell = boundPage?.cells?.getOrNull(index) ?: return
        if (index >= boundItems.size || index >= (boundPage?.paneCount ?: 0)) return

        // 图片格：暂停/继续自己的轮播计时
        if (itemAt(index) is FeedItem.Album) {
            focused = index
            cell.toggleAlbumPause()
            return
        }

        // 这一格之前解码失败过：点一下 = 重新 prepare 再试一次
        if (broken[index] || player.playbackState == Player.STATE_IDLE) {
            val uri = cellPlaying.getOrNull(index) ?: return
            focused = index
            muted[index] = false
            applyVolumes()
            restart(index, player, uri)
            player.play()
            return
        }

        if (player.isPlaying) {
            player.pause()
        } else {
            focused = index
            muted[index] = false
            applyVolumes()
            player.play()
        }
    }

    /** 自动连播开关：开启时每条播完就停住并通知外面翻页，关闭时单曲循环 */
    fun setAutoNext(enabled: Boolean) {
        setAllModes(if (enabled) MODE_ORDER else MODE_LOOP)
    }

    /** 每一路单独的播法：单循环 / 顺序 / 随机 */
    fun modeAt(index: Int): Int = modes.getOrElse(index) { MODE_LOOP }

    fun setMode(index: Int, mode: Int) {
        if (index !in modes.indices) return
        modes[index] = mode
        // 单循环交给播放器自己绕回去；另外两种要「播完停住」再由外面换片
        applyRepeatMode(index)
    }

    fun setAllModes(mode: Int) {
        for (index in modes.indices) setMode(index, mode)
    }

    /**
     * 给某一格单独换内容（多格联播用），视频和图片组都能接。
     * 双列时两列各走各的，不会因为一列播完把另一列掐断。
     */
    fun showItem(index: Int, item: FeedItem) {
        val player = players.getOrNull(index) ?: return
        val cell = boundPage?.cells?.getOrNull(index) ?: return
        if (index >= (boundPage?.paneCount ?: 0) || index >= boundItems.size) return
        saveProgressAt(index)
        cellItems[index] = item
        when (item) {
            is FeedItem.Album -> {
                player.clearVideoSurface()
                player.pause()
                cell.player = null
                cellPlaying[index] = null
                cell.showAlbum(item)
            }

            is FeedItem.Video -> bindVideo(index, cell, player, item.uri)

            is FeedItem.Range -> bindRange(index, cell, player, item, reset = true)
        }
        refreshCellActions()
    }

    /** 改了默认倍速之后，把已经在播的几路也立刻切过去 */
    fun applyDefaultSpeed() {
        val params = PlaybackParameters(Settings.defaultSpeed)
        players.forEach { it.setPlaybackParameters(params) }
    }

    fun pauseAll() {
        saveBoundProgress()
        // 记住各自的状态，回前台时只恢复原本在播的那几路
        players.forEachIndexed { index, player ->
            wasPlaying[index] = player.isPlaying
            player.pause()
        }
        boundPage?.cells?.forEach { it.pauseAlbum() }
    }

    fun resumeAfterForeground() {
        players.forEachIndexed { index, player ->
            if (wasPlaying[index]) player.play()
        }
        boundPage?.cells?.forEach { it.resumeAlbum() }
    }

    /** 永久丢失音频焦点时调用：清掉待恢复状态，别让回到前台后突然自己出声 */
    fun forgetResume() {
        wasPlaying.fill(false)
    }

    fun release() {
        saveBoundProgress()
        players.forEach { it.release() }
        boundPage?.cells?.forEach { it.clearAlbum() }
        boundPage = null
        boundItems = emptyList()
    }

    private fun saveBoundProgress() {
        for (index in 0 until MAX_PLAYERS) saveProgressAt(index)
    }

    private fun saveProgressAt(index: Int) {
        val item = cellItems.getOrNull(index)
        // 图片格没有进度；范围格记它当下在放的那条
        if (item is FeedItem.Album || item == null) return
        val uri = cellPlaying.getOrNull(index) ?: (item as? FeedItem.Video)?.uri ?: return
        val player = players.getOrNull(index) ?: return
        if (player.currentMediaItem?.localConfiguration?.uri != uri) return
        ProgressStore.save(context, uri, player.currentPosition, player.duration)
    }

    private fun applyVolumes() {
        players.forEachIndexed { index, player ->
            player.volume = if (index == focused && !muted[index]) 1f else 0f
        }
    }

    companion object {
        const val MAX_PLAYERS = 4

        /** 单条循环 */
        const val MODE_LOOP = 0

        /** 播完顺序下一条 */
        const val MODE_ORDER = 1

        /** 播完随机下一条 */
        const val MODE_RANDOM = 2
    }
}
