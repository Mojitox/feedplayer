package com.selffeed.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory


/**
 * 固定 4 个 ExoPlayer 实例循环复用，翻页只换素材和 Surface，不新建播放器。
 * 4 路也是手机硬解的安全上限，再往上会抛 CodecException。
 *
 * 图片（FeedItem.Photo）不占播放器：那一格改走 ImageView + 计时器，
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

    /** 某一路打不开时回调（格子下标 + 那条 uri），随机池靠它把坏文件剔掉 */
    var onBroken: ((Int, Uri?) -> Unit)? = null

    /** SMB 走自己的数据源，其余协议仍然交给 DefaultDataSource */
    private val dataSourceFactory: DataSource.Factory =
        DefaultDataSource.Factory(context, DataSource.Factory { SmbDataSource(context) })
    private val mediaSourceFactory: DefaultMediaSourceFactory =
        DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory)

    private val players: List<ExoPlayer> = List(MAX_PLAYERS) { index ->
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaSourceFactory)
            .build().apply {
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
                    // 交给外面判断：池子里的坏文件要剔掉，别一直随机到它
                    onBroken?.invoke(index, cellPlaying[index])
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
            it.clearPhoto()
        }

        boundPage = page
        boundItems = items

        val useCount = minOf(items.size, page.paneCount, MAX_PLAYERS)
        if (focused >= useCount) focused = 0

        // 声音默认全关（单列也一样），点哪一格才哪一格出声；
        // 只有格数变化时才重置默认值，同一模式里翻页保留用户的选择
        if (page.paneCount != lastPaneCount) {
            lastPaneCount = page.paneCount
            // 三种布局都默认静音，每格自己点「音」才出声
            muted.fill(true)
        }

        players.forEachIndexed { index, player ->
            val cell = page.cells.getOrNull(index)
            if (index >= useCount || cell == null) {
                player.clearVideoSurface()
                player.pause()
                cell?.player = null
                cell?.clearPhoto()
                cellItems[index] = null
                return@forEachIndexed
            }

            cell.showLabel("")
            cellItems[index] = items[index]

            when (val item = items[index]) {
                is FeedItem.Photo -> bindPhoto(index, cell, player, item)

                is FeedItem.Video -> bindVideo(index, cell, player, item.uri)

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
            cell.setSoundOn(!muted[index])
            cell.setModeText(modeText(index))
            // 只有自带清单的格（图片）才有 ☰
            val item = cellItems.getOrNull(index)
            cell.setListVisible(item is FeedItem.Photo)
        }
        for (index in useCount until MAX_PLAYERS) {
            page.cells.getOrNull(index)?.setListVisible(false)
        }
    }

    private fun modeText(index: Int): String {
        return when (modeAt(index)) {
            MODE_ORDER -> "连播"
            MODE_RANDOM -> "随机"
            else -> "单循"
        }
    }

    /**
     * 图片格：不占播放器，交给格子自己的计时器。
     * 一张图停留结束就算「这一条播完」：单条循环原地重来，其余按播法换下一条。
     */
    private fun bindPhoto(index: Int, cell: VideoCell, player: ExoPlayer, item: FeedItem.Photo) {
        player.clearVideoSurface()
        player.pause()
        cell.player = null
        cellPlaying[index] = null
        // 图片拉不下来（SMB 断开 / 坏图）也交给外面：网络列表会自动跳下一条
        cell.onPhotoBroken = { brokenUri -> onBroken?.invoke(index, brokenUri) }
        cell.showPhoto(item)
        cell.onPhotoFinished = {
            if (modeAt(index) == MODE_LOOP) {
                cell.restartPhotoFrame()
            } else {
                onEnded?.invoke(index)
            }
        }
    }

    /** 把一个视频挂到格子上，续播、默认倍速、ENDED 复位都在这里 */
    private fun bindVideo(index: Int, cell: VideoCell, player: ExoPlayer, uri: Uri) {
        cell.clearPhoto()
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

    private fun applyRepeatMode(index: Int) {
        val item = cellItems.getOrNull(index)
        val repeatOne = when (item) {
            is FeedItem.Photo -> false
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

    /** 需要 Uri 的老地方用这个：图片直接给它的那张 */
    fun uriAt(index: Int): Uri? = cellPlaying.getOrNull(index) ?: when (val item = itemAt(index)) {
        is FeedItem.Video -> item.uri
        is FeedItem.Photo -> item.uri
        null -> null
    }

    /** 某一格的播放器实例（图片格也返回，只是没挂 surface 和素材） */
    fun playerAt(index: Int): ExoPlayer? = players.getOrNull(index)

    /** 最后一格被点到的格子：单击、双击、收藏都作用在它身上 */
    fun focusedIndex(): Int = focused.coerceIn(0, MAX_PLAYERS - 1)

    /** 焦点格正在放的那条（图片格给它的那张图） */
    fun currentUri(): Uri? = uriAt(focusedIndex())

    fun isMuted(index: Int): Boolean = muted.getOrElse(index) { true }

    /** 返回 true 表示现在是静音状态 */
    fun toggleMute(index: Int): Boolean {
        if (index !in muted.indices) return true
        muted[index] = !muted[index]
        applyVolumes()
        return muted[index]
    }

    /** 单击某一格 = 这一格播放/暂停；开始播放时声音也切到这一格 */
    fun onCellTap(index: Int) {
        val player = players.getOrNull(index) ?: return
        val cell = boundPage?.cells?.getOrNull(index) ?: return
        if (index >= boundItems.size || index >= (boundPage?.paneCount ?: 0)) return

        // 图片格：暂停/继续自己的轮播计时
        if (itemAt(index) is FeedItem.Photo) {
            focused = index
            cell.togglePhotoPause()
            return
        }
        // 这一格之前解码失败过：点一下 = 重新 prepare 再试一次
        if (broken[index] || player.playbackState == Player.STATE_IDLE) {
            val uri = cellPlaying.getOrNull(index) ?: return
            restart(index, player, uri)
            player.play()
            return
        }

        if (player.isPlaying) {
            player.pause()
        } else {
            focused = index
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
     * 给某一格单独换内容（多格联播用），视频和图片都能接。
     * 双列时两列各走各的，不会因为一列播完把另一列掐断。
     */
    fun showItem(index: Int, item: FeedItem) {
        val player = players.getOrNull(index) ?: return
        val cell = boundPage?.cells?.getOrNull(index) ?: return
        if (index >= (boundPage?.paneCount ?: 0) || index >= boundItems.size) return
        saveProgressAt(index)
        cellItems[index] = item
        when (item) {
            is FeedItem.Photo -> bindPhoto(index, cell, player, item)

            is FeedItem.Video -> bindVideo(index, cell, player, item.uri)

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
        boundPage?.cells?.forEach { it.pausePhoto() }
    }

    fun resumeAfterForeground() {
        players.forEachIndexed { index, player ->
            if (wasPlaying[index]) player.play()
        }
        boundPage?.cells?.forEach { it.resumePhoto() }
    }

    /** 永久丢失音频焦点时调用：清掉待恢复状态，别让回到前台后突然自己出声 */
    fun forgetResume() {
        wasPlaying.fill(false)
    }

    fun release() {
        saveBoundProgress()
        players.forEach { it.release() }
        boundPage?.cells?.forEach { it.clearPhoto() }
        boundPage = null
        boundItems = emptyList()
    }

    private fun saveBoundProgress() {
        for (index in 0 until MAX_PLAYERS) saveProgressAt(index)
    }

    private fun saveProgressAt(index: Int) {
        val item = cellItems.getOrNull(index)
        // 图片格没有进度
        if (item is FeedItem.Photo || item == null) return
        val uri = cellPlaying.getOrNull(index) ?: (item as? FeedItem.Video)?.uri ?: return
        val player = players.getOrNull(index) ?: return
        if (player.currentMediaItem?.localConfiguration?.uri != uri) return
        ProgressStore.save(context, uri, player.currentPosition, player.duration)
    }

    /**
     * 声音不再跟着「焦点」走：多格默认全静音，每一格右上角有自己的声音按钮，
     * 谁开了谁响（可以同时开两格）。单列只有一格，直接出声。
     */
    private fun applyVolumes() {
        val pane = boundPage?.paneCount ?: 1
        players.forEachIndexed { index, player ->
            player.volume = when {
                index >= pane -> 0f
                muted[index] -> 0f
                else -> 1f
            }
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



