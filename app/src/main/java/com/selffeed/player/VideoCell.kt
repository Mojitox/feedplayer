package com.selffeed.player

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.roundToInt

/**
 * 单个播放格：一个 SurfaceView 承载一路视频，自带进度条、暂停图标、菜单入口。
 *
 * 手势：
 *  - 单击 = 这一格暂停/继续（立即响应，不等双击判定）
 *  - 双击 = 收藏这一格
 *  - 长按 = 临时 2 倍速，松手恢复
 *
 * 因为长按被倍速占用了，菜单入口改成右上角那个 ⋯ 小按钮。
 */
@SuppressLint("ViewConstructor")
class VideoCell(context: Context) : FrameLayout(context) {

    private val surfaceView = GlVideoView(context)
    private val textureView = TextureView(context)
    private val imageView = ImageView(context)
    private val label = TextView(context)
    private val progressLine = ProgressLine(context)
    private val timeBubble = TextView(context)
    private val thumbView = ImageView(context)
    private val pauseBadge = TextView(context)
    private val loadingBadge = TextView(context)
    private val menuButton = TextView(context)

    /** 这一格画面是否转了 90°（只转内容，按钮始终是正的） */
    private var rotated = false

    /** 图片自己的宽高比，转屏时按它算显示尺寸 */
    private var photoAspect = 0f
    private val adjustHud = AdjustHud(context)

    /** 给 Activity 弹 PopupMenu 当锚点：菜单贴着右上角这个 ⋯ 出，不铺满整屏 */
    val menuAnchor: android.view.View get() = menuButton

    /** 多格时每格自己的「上一条」：格内顺序/随机走后想看回上一个 */
    private val prevButton = TextView(context)

    /** 「下一条」：和 ↩ 一对 */
    private val nextButton = TextView(context)

    /** 临时内容生效时才出现：一键回到原来的内容 */
    private val backButton = TextView(context)

    /** 多格时每格自己的小操作条：☰ 这一格的列表 + ♥ 收藏 + 播法（单循/连播/随机） */
    private val cellBar = LinearLayout(context)
    private val listButton = TextView(context)
    private val heartButton = TextView(context)
    private val rotateButton = TextView(context)
    private val soundButton = TextView(context)
    private val modeButton = TextView(context)

    var onFavClick: (() -> Unit)? = null
    var onModeClick: (() -> Unit)? = null
    var onListClick: (() -> Unit)? = null
    var onPrevClick: (() -> Unit)? = null
    var onNextClick: (() -> Unit)? = null
    var onBackClick: (() -> Unit)? = null

    private var aspect = 0f
    private var longPressed = false
    private var lastTapTime = 0L
    private var savedSpeed = 1f

    /** true = 铺满格子并裁掉溢出的边；false = 完整显示，四周留黑 */
    private var fill = true

    /** true = 画面过一遍 GL 锐化（只在单列生效） */
    private var sharpen = false

    // 左右拖动调进度
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var scrubbing = false
    private var scrubStartMs = 0L
    private var scrubSpanMs = 0L
    private var scrubDuration = 0L
    private var scrubTargetMs = 0L
    private var scrubResume = false

    // 贴着左右边竖滑：左边调亮度，右边调音量
    private var adjustKind = ADJUST_NONE
    private var adjustZone = ADJUST_NONE
    private var adjustDownY = 0f
    private var adjustStartVolume = 0
    private var adjustMaxVolume = 15
    private var adjustStartBrightness = 0.5f

    // 图片：ImageView + 自己的计时器，不占播放器
    private var photo: FeedItem.Photo? = null
    private var photoPaused = false
    private var photoWantResume = false
    private var photoFrameStart = 0L

    /** 这张图停留结束（不是循环）时通知外面：该换下一条了 */
    var onPhotoFinished: (() -> Unit)? = null

    /** 这张图打不开（SMB 断了 / 文件坏了）时通知外面，网络列表好跳下一条 */
    var onPhotoBroken: ((Uri) -> Unit)? = null

    // 拖动预览缩略图
    private var thumbFetcher: ThumbFetcher? = null
    private var thumbRequestMs = Long.MIN_VALUE
    private var lastScrubFraction = 0f

    var onTap: (() -> Unit)? = null
    var onDoubleTap: (() -> Unit)? = null
    var onMenuClick: (() -> Unit)? = null
    var onRotateClick: (() -> Unit)? = null

    private val longPressRunnable = Runnable {
        // 长按 = 按住 2 倍速（松手回到原速）。图片格没有播放器，长按不做事。
        val p = player ?: return@Runnable
        longPressed = true
        savedSpeed = p.playbackParameters.speed
        p.setPlaybackParameters(PlaybackParameters(2f))
    }

    /** 慢半拍再显示「连接中…」：本地视频一眨眼就出画，别让提示闪一下 */
    private val showLoadingRunnable = Runnable {
        if (player != null && photo == null) loadingBadge.visibility = VISIBLE
    }

    private fun scheduleLoading() {
        removeCallbacks(showLoadingRunnable)
        loadingBadge.visibility = GONE
        postDelayed(showLoadingRunnable, 300L)
    }

    private fun hideLoading() {
        removeCallbacks(showLoadingRunnable)
        loadingBadge.visibility = GONE
    }

    private val ticker = object : Runnable {
        override fun run() {
            refreshProgress()
            postDelayed(this, 250L)
        }
    }

    private val videoListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width == 0 || videoSize.height == 0) return
            surfaceView.setVideoSize(videoSize.width, videoSize.height)
            val ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
            if (ratio > 0f && ratio != aspect) {
                aspect = ratio
                requestLayout()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            hideLoading()
            label.text = "解码失败 ${error.errorCodeName}"
        }

        /** 第一帧真的画出来了才收起「连接中…」，READY 但还没出画时继续留着 */
        override fun onRenderedFirstFrame() {
            hideLoading()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (mediaItem != null && photo == null) scheduleLoading() else hideLoading()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePauseState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            updatePauseState()
        }
    }

    /** 只有「已经能播但没在播」才显示暂停图标，缓冲/加载中不显示 */
    private fun updatePauseState() {
        val p = player
        val paused = p != null && p.playbackState == Player.STATE_READY && !p.isPlaying
        pauseBadge.visibility = if (paused) VISIBLE else GONE
    }

    /**
     * 绑定的播放器。切换时先解除旧的 surface 再挂新的，
     * 顺序反了会出现黑屏/花屏。
     */
    var player: ExoPlayer? = null
        set(value) {
            if (field === value) return
            // 换成播视频了，图片通路让位
            if (value != null) clearPhoto()
            field?.let { old ->
                old.removeListener(videoListener)
                old.clearVideoSurface()
            }
            field = value
            value?.let { p ->
                p.addListener(videoListener)
                applyScalingMode(p)
                attachVideoSurface(p)
            }
            // 换片了，缩略图的分辨率和内容都变了，老的 retriever 作废
            thumbFetcher?.release()
            thumbRequestMs = Long.MIN_VALUE
            label.text = ""
            progressLine.visibility = if (value == null) GONE else VISIBLE
            progressLine.setProgress(0f)
            // 新挂上的播放器通常还在连 SMB / 解码，慢 300ms 再给「连接中…」，首帧到了立刻收
            if (value != null) scheduleLoading() else hideLoading()
            updatePauseState()
        }

    /**
     * 锐化开关。打开时把输出面换成 GL 那块纹理，关掉时退回普通 SurfaceView。
     * 多格模式下 PageView 会传 false，这里就不必管了。
     */
    fun setSharpenMode(enabled: Boolean) {
        if (sharpen == enabled) return
        sharpen = enabled
        surfaceView.strength = if (enabled) SHARPEN_STRENGTH else 0f
        surfaceView.setGlEnabled(enabled)
        player?.let { attachVideoSurface(it) }
        requestLayout()
    }

    /** 把当前应该用的输出面挂到播放器上 */
    private fun attachVideoSurface(p: ExoPlayer) {
        p.clearVideoSurface()
        if (rotated) {
            // 转 90°：SurfaceView 在部分机型上转不干净，改走 TextureView
            surfaceView.visibility = GONE
            textureView.visibility = VISIBLE
            p.setVideoTextureView(textureView)
            return
        }
        textureView.visibility = GONE
        if (photo == null) surfaceView.visibility = VISIBLE
        val glSurface = surfaceView.videoSurface
        if (sharpen && glSurface != null) {
            p.setVideoSurface(glSurface)
        } else if (surfaceView.holder.surface?.isValid == true) {
            p.setVideoSurfaceView(surfaceView)
        }
    }

    /** 只转这一格的画面：视频换到 TextureView，图片直接转 ImageView */
    fun setRotated(on: Boolean) {
        if (rotated == on) {
            updateRotateButton()
            return
        }
        rotated = on
        if (on) {
            if (photo != null) surfaceView.visibility = GONE
        } else {
            surfaceView.visibility = VISIBLE
        }
        player?.let { attachVideoSurface(it) }
        updateRotateButton()
        requestLayout()
    }

    private fun updateRotateButton() {
        rotateButton.setTextColor(if (rotated) 0xFFFFD25E.toInt() else 0xE6FFFFFF.toInt())
    }

    /** 铺满还是留黑，由外面统一切换 */
    fun setFillMode(fillScreen: Boolean) {
        if (fill == fillScreen) return
        fill = fillScreen
        val p = player
        if (p != null && !sharpen && !rotated) {
            applyScalingMode(p)
            // 有些机型要重新挂一次 Surface 才会按新的缩放模式出画
            if (surfaceView.holder.surface?.isValid == true) {
                p.clearVideoSurface()
                p.setVideoSurfaceView(surfaceView)
            }
        }
        requestLayout()
    }

    /**
     * 告诉解码器怎么把画面塞进 Surface：
     *  - 铺满：SCALE_TO_FIT_WITH_CROPPING，按比例放大到盖住整个 Surface，多出来的边由硬解裁掉
     *  - 完整：SCALE_TO_FIT，画面整体缩放到 Surface 内，不裁不拉伸
     * 靠这个而不是靠把 SurfaceView 伸出格子的做法——SurfaceView 不会被父布局裁切，
     * 一溢出就会盖到隔壁格子上。
     */
    private fun applyScalingMode(p: ExoPlayer) {
        p.videoScalingMode = if (fill) {
            C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
        } else {
            C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        }
    }

    init {
        setBackgroundColor(0xFF0A0A0A.toInt())

        addView(
            surfaceView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        // 转 90° 时视频改走 TextureView：SurfaceView 直接转会在部分机型上裁切/黑边
        textureView.isOpaque = true
        textureView.setBackgroundColor(0xFF0A0A0A.toInt())
        textureView.visibility = GONE
        addView(
            textureView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        // 图片通路：默认藏着，播图片时顶上来替掉 Surface
        imageView.scaleType = ImageView.ScaleType.FIT_CENTER
        imageView.setBackgroundColor(0xFF0A0A0A.toInt())
        imageView.visibility = GONE
        addView(
            imageView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        label.setTextColor(0xFFFFFFFF.toInt())
        label.textSize = 11f
        label.setShadowLayer(6f, 0f, 0f, 0xFF000000.toInt())
        val labelParams = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.BOTTOM
        )
        labelParams.setMargins(dp(8), 0, 0, dp(22))
        addView(label, labelParams)

        // 进度条压在画面底部，触摸区 16dp，看得见的只有中间 3dp 那条线
        addView(
            progressLine,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(16), Gravity.BOTTOM)
        )
        progressLine.onSeek = { fraction -> seekTo(fraction) }
        progressLine.onProgress = { fraction, dragging -> updateTimeBubble(fraction, dragging) }
        progressLine.visibility = GONE

        // 拖动进度条时，在手指上方浮一个「01:23 / 04:56」
        timeBubble.setTextColor(0xFFFFFFFF.toInt())
        timeBubble.textSize = 11f
        timeBubble.maxLines = 1
        timeBubble.setPadding(dp(8), dp(4), dp(8), dp(4))
        timeBubble.background = resources.getDrawable(R.drawable.bg_time_bubble, null)
        timeBubble.visibility = GONE
        val bubbleParams = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START
        )
        bubbleParams.setMargins(0, 0, 0, dp(20))
        addView(timeBubble, bubbleParams)

        // 拖动时气泡上面再浮一张目标帧的小图
        thumbView.visibility = GONE
        thumbView.setBackgroundColor(0xFF000000.toInt())
        thumbView.scaleType = ImageView.ScaleType.FIT_CENTER
        val thumbParams = LayoutParams(dp(132), dp(74), Gravity.BOTTOM or Gravity.START)
        thumbParams.setMargins(0, 0, 0, dp(50))
        addView(thumbView, thumbParams)

        // 暂停状态放最上面，不在画面中央压图标：
        // 顶部中间一颗小胶囊「暂停」，半透明黑底，不挡脸也不挡字幕。
        pauseBadge.text = "暂停"
        pauseBadge.setTextColor(0xE6FFFFFF.toInt())
        pauseBadge.textSize = 10f
        pauseBadge.gravity = Gravity.CENTER
        pauseBadge.setPadding(dp(9), dp(3), dp(9), dp(3))
        pauseBadge.background = GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            setColor(0x66000000)
        }
        pauseBadge.visibility = GONE
        val pauseParams = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        )
        pauseParams.setMargins(0, dp(8), 0, 0)
        addView(pauseBadge, pauseParams)

        // 首帧之前浮一句「连接中…」：SMB 开流、解码都要等，别让格子纯黑着
        loadingBadge.text = "连接中…"
        loadingBadge.setTextColor(0xCCFFFFFF.toInt())
        loadingBadge.textSize = 11f
        loadingBadge.gravity = Gravity.CENTER
        loadingBadge.setPadding(dp(10), dp(4), dp(10), dp(4))
        loadingBadge.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(0x66000000)
        }
        loadingBadge.visibility = GONE
        addView(
            loadingBadge,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        // 菜单入口：长按被倍速占了，改用一个左上角小圆点
        menuButton.text = "⋯"
        menuButton.textSize = 15f
        menuButton.setTextColor(0xE6FFFFFF.toInt())
        menuButton.gravity = Gravity.CENTER
        menuButton.background = resources.getDrawable(R.drawable.bg_circle, null)
        menuButton.isClickable = true
        menuButton.setOnClickListener { onMenuClick?.invoke() }
        val menuParams = LayoutParams(dp(32), dp(32), Gravity.TOP or Gravity.START)
        menuParams.setMargins(dp(8), dp(8), 0, 0)
        addView(menuButton, menuParams)

        // 「上一条」：多格里格内按顺序/随机走过之后，点它退回这一格上一个内容
        prevButton.text = "↩"
        prevButton.textSize = 14f
        prevButton.setTextColor(0xE6FFFFFF.toInt())
        prevButton.gravity = Gravity.CENTER
        prevButton.background = resources.getDrawable(R.drawable.bg_circle, null)
        prevButton.isClickable = true
        prevButton.alpha = 0.75f
        prevButton.visibility = GONE
        prevButton.setOnClickListener { onPrevClick?.invoke() }
        val prevParams = LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.START)
        prevParams.setMargins(dp(9), dp(44), 0, 0)
        addView(prevButton, prevParams)

        // 「下一条」：和 ↩ 并排；退回来看完了再往前，或者直接按播法往下一条
        nextButton.text = "↪"
        nextButton.textSize = 14f
        nextButton.setTextColor(0xE6FFFFFF.toInt())
        nextButton.gravity = Gravity.CENTER
        nextButton.background = resources.getDrawable(R.drawable.bg_circle, null)
        nextButton.isClickable = true
        nextButton.alpha = 0.75f
        nextButton.visibility = GONE
        nextButton.setOnClickListener { onNextClick?.invoke() }
        val nextParams = LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.START)
        nextParams.setMargins(dp(45), dp(44), 0, 0)
        addView(nextButton, nextParams)

        // 「原」：这一格被临时内容顶掉时，一键回到原来的那条
        backButton.text = "原"
        backButton.textSize = 11f
        backButton.setTextColor(0xFFFFD25E.toInt())
        backButton.gravity = Gravity.CENTER
        backButton.background = resources.getDrawable(R.drawable.bg_circle, null)
        backButton.isClickable = true
        backButton.alpha = 0.9f
        backButton.visibility = GONE
        backButton.setOnClickListener { onBackClick?.invoke() }
        val backParams = LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.START)
        backParams.setMargins(dp(81), dp(44), 0, 0)
        addView(backButton, backParams)

        // 多格时每格自己的操作条（右上角，竖着一列）：☰ / ♥ / 音 / 播法
        cellBar.orientation = LinearLayout.VERTICAL
        cellBar.gravity = Gravity.END or Gravity.TOP
        cellBar.visibility = GONE

        // 图片才有这个按钮：打开这一格自己的列表，加删都在这
        listButton.text = "☰"
        listButton.textSize = 13f
        listButton.setTextColor(0xE6FFFFFF.toInt())
        listButton.gravity = Gravity.CENTER
        listButton.background = resources.getDrawable(R.drawable.bg_circle, null)
        listButton.isClickable = true
        listButton.setOnClickListener { onListClick?.invoke() }
        listButton.visibility = GONE
        cellBar.addView(listButton, LinearLayout.LayoutParams(dp(30), dp(30)))

        heartButton.text = "♡"
        heartButton.textSize = 15f
        heartButton.setTextColor(0xE6FFFFFF.toInt())
        heartButton.gravity = Gravity.CENTER
        heartButton.background = resources.getDrawable(R.drawable.bg_circle, null)
        heartButton.isClickable = true
        heartButton.setOnClickListener { onFavClick?.invoke() }
        val heartParams = LinearLayout.LayoutParams(dp(30), dp(30))
        heartParams.setMargins(0, dp(6), 0, 0)
        cellBar.addView(heartButton, heartParams)

        // 旋转：只转这一格的画面，按钮本身始终是正的
        rotateButton.text = "⟳"
        rotateButton.textSize = 16f
        rotateButton.setTextColor(0xE6FFFFFF.toInt())
        rotateButton.gravity = Gravity.CENTER
        rotateButton.background = resources.getDrawable(R.drawable.bg_circle, null)
        rotateButton.isClickable = true
        rotateButton.setOnClickListener { onRotateClick?.invoke() }
        val rotateParams = LinearLayout.LayoutParams(dp(30), dp(30))
        rotateParams.setMargins(0, dp(6), 0, 0)
        cellBar.addView(rotateButton, rotateParams)

        // ♥ 下面这一颗：这一格的声音开关（多格默认静音，点这里开）
        soundButton.text = "静"
        soundButton.textSize = 11f
        soundButton.setTextColor(0xB3FFFFFF.toInt())
        soundButton.gravity = Gravity.CENTER
        soundButton.background = resources.getDrawable(R.drawable.bg_circle, null)
        soundButton.isClickable = true
        soundButton.setOnClickListener { onSoundClick?.invoke() }
        val soundParams = LinearLayout.LayoutParams(dp(30), dp(30))
        soundParams.setMargins(0, dp(6), 0, 0)
        cellBar.addView(soundButton, soundParams)


        modeButton.textSize = 10f
        modeButton.setTextColor(0xE6FFFFFF.toInt())
        modeButton.gravity = Gravity.CENTER
        modeButton.background = resources.getDrawable(R.drawable.bg_circle, null)
        modeButton.setPadding(dp(6), 0, dp(6), 0)
        modeButton.isClickable = true
        modeButton.setOnClickListener { onModeClick?.invoke() }
        val modeParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(30)
        )
        modeParams.setMargins(0, dp(6), 0, 0)
        cellBar.addView(modeButton, modeParams)

        val barParams = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        )
        barParams.setMargins(0, dp(8), dp(8), 0)
        addView(cellBar, barParams)

        // 竖滑调音量/亮度时浮在中间的竖条，放在最上层
        adjustHud.visibility = GONE
        addView(adjustHud, LayoutParams(dp(92), dp(190), Gravity.CENTER))

        // GL 通路建好之后才拿得到接收面，这时把播放器改挂过去
        surfaceView.onGlReady = {
            val p = player
            if (p != null && sharpen && !rotated) attachVideoSurface(p)
        }
        // Surface 建好 / 销毁由 GlVideoView 统一通知，保证先让播放器松手再释放 GL 资源
        surfaceView.onSurfaceEvent = { created ->
            val p = player
            // 转 90° 时走 TextureView，Surface 的生死与播放器无关
            if (p != null && !rotated) {
                if (created) {
                    applyScalingMode(p)
                    attachVideoSurface(p)
                } else {
                    p.clearVideoSurface()
                }
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        removeCallbacks(ticker)
        post(ticker)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        removeCallbacks(longPressRunnable)
        removeCallbacks(showLoadingRunnable)
        loadingBadge.visibility = GONE
        timeBubble.visibility = GONE
        thumbView.visibility = GONE
        thumbFetcher?.release()
        super.onDetachedFromWindow()
    }

    /**
     * 贴边竖滑调亮度/音量。多格（双列 / 宫格）时由 PageView 关掉：
     * 一格才半屏宽，48dp 的边带能占掉整格一半，翻页时极容易误触。
     */
    var edgeAdjust = true

    /** 多格才显示每格自己的 ♥ / 播法 */
    fun setCellActionsVisible(show: Boolean) {
        cellBar.visibility = if (show) VISIBLE else GONE
    }

    /**
     * 单列时格内那一列只留 ☰ 和 音/静：
     * ♥ 和播法由右侧竖排负责，否则同一动作两个入口，看着不知道该点哪个。
     */
    fun setCompactActions(compact: Boolean) {
        heartButton.visibility = if (compact) GONE else VISIBLE
        rotateButton.visibility = if (compact) GONE else VISIBLE
        modeButton.visibility = if (compact) GONE else VISIBLE
        // 四宫格格子只有半屏宽，顶部「暂停」胶囊也做小一档
        pauseBadge.textSize = if (compact) 9f else 10f
        val side = if (compact) dp(7) else dp(9)
        pauseBadge.setPadding(side, dp(2), side, dp(2))
    }


    /** 这一格的声音开关被点了 */
    var onSoundClick: (() -> Unit)? = null

    /** 声音开关状态：出声=「音」金色，静音=「静」灰白 */
    fun setSoundOn(on: Boolean) {
        soundButton.text = if (on) "音" else "静"
        soundButton.setTextColor(if (on) 0xFFFFD25E.toInt() else 0xB3FFFFFF.toInt())
    }

    /** 这一格自带清单（图片）时露出 ☰ */
    fun setListVisible(show: Boolean) {
        listButton.visibility = if (show) VISIBLE else GONE
    }

    /** 这一格有可回退的历史才露出 ↩ */
    fun setPrevVisible(show: Boolean) {
        prevButton.visibility = if (show) VISIBLE else GONE
    }

    /** 这一格能往前走（有退回过的，或播法不是单循）才露出 ↪ */
    fun setNextVisible(show: Boolean) {
        nextButton.visibility = if (show) VISIBLE else GONE
    }

    /** 有临时内容才露出「原」（回到原来的那条） */
    fun setBackVisible(show: Boolean) {
        backButton.visibility = if (show) VISIBLE else GONE
    }

    fun setFavState(on: Boolean) {
        heartButton.text = if (on) "♥" else "♡"
        heartButton.setTextColor(if (on) 0xFFFF4D6D.toInt() else 0xE6FFFFFF.toInt())
    }

    fun setModeText(text: String) {
        modeButton.text = text
        modeButton.setTextColor(
            if (text == "单循") 0x80FFFFFF.toInt() else 0xE6FFFFFF.toInt()
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                longPressed = false
                scrubbing = false
                adjustKind = ADJUST_NONE
                downX = event.x
                downY = event.y
                adjustDownY = event.y
                scrubTargetMs = 0L
                // 从左右两条边起手的竖滑用来调亮度/音量，这条手势不让翻页抢走
                adjustZone = if (edgeAdjust) zoneOf(event.x) else ADJUST_NONE
                if (adjustZone != ADJUST_NONE) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                postDelayed(longPressRunnable, 420L)
            }

            MotionEvent.ACTION_MOVE -> {
                if (!longPressed) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (adjustKind == ADJUST_NONE && adjustZone != ADJUST_NONE &&
                        kotlin.math.abs(dy) > touchSlop * 2 &&
                        kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.6f
                    ) {
                        beginAdjust(adjustZone)
                    }
                    if (adjustKind != ADJUST_NONE) {
                        updateAdjust(event.y)
                    } else {
                        if (!scrubbing &&
                            kotlin.math.abs(dx) > touchSlop &&
                            kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f
                        ) {
                            beginScrub()
                        }
                        if (scrubbing) updateScrub(dx)
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                if (adjustKind != ADJUST_NONE) {
                    endAdjust()
                } else if (scrubbing) {
                    finishScrub(commit = true)
                } else if (longPressed) {
                    restoreSpeed()
                    longPressed = false
                } else {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastTapTime < 280L) {
                        lastTapTime = 0L
                        onDoubleTap?.invoke()
                        // 第一次单击已经切换过一次了，双击时再切回来，净效果是不暂停
                        onTap?.invoke()
                    } else {
                        lastTapTime = now
                        onTap?.invoke()
                    }
                }
                adjustZone = ADJUST_NONE
                parent?.requestDisallowInterceptTouchEvent(false)
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                if (adjustKind != ADJUST_NONE) {
                    endAdjust()
                } else if (scrubbing) {
                    finishScrub(commit = false)
                } else if (longPressed) {
                    restoreSpeed()
                    longPressed = false
                }
                adjustZone = ADJUST_NONE
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    /** 手指落在哪条边：左边亮度、右边音量、中间不动 */
    private fun zoneOf(x: Float): Int {
        if (width <= 0) return ADJUST_NONE
        val edge = (width * 0.18f).coerceIn(dp(48).toFloat(), dp(110).toFloat())
        return when {
            x <= edge -> ADJUST_BRIGHTNESS
            x >= width - edge -> ADJUST_VOLUME
            else -> ADJUST_NONE
        }
    }

    private fun audioManager(): AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun beginAdjust(kind: Int) {
        adjustKind = kind
        removeCallbacks(longPressRunnable)
        if (kind == ADJUST_VOLUME) {
            val am = audioManager()
            adjustMaxVolume = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            adjustStartVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            adjustHud.show(
                "音量 $adjustStartVolume/$adjustMaxVolume",
                adjustStartVolume.toFloat() / adjustMaxVolume
            )
        } else {
            val fromWindow = (context as? Activity)?.window?.attributes?.screenBrightness ?: -1f
            adjustStartBrightness = if (fromWindow >= 0f) fromWindow else systemBrightness()
            adjustHud.show("亮度 ${(adjustStartBrightness * 100).roundToInt()}%", adjustStartBrightness)
        }
    }

    /** 整格高度 = 100%，往上滑是加 */
    private fun updateAdjust(y: Float) {
        val total = height.coerceAtLeast(1)
        val delta = (adjustDownY - y) / total
        if (adjustKind == ADJUST_VOLUME) {
            val target = (adjustStartVolume + delta * adjustMaxVolume)
                .roundToInt()
                .coerceIn(0, adjustMaxVolume)
            val am = audioManager()
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) != target) {
                runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
            }
            adjustHud.show("音量 $target/$adjustMaxVolume", target.toFloat() / adjustMaxVolume)
        } else {
            val target = (adjustStartBrightness + delta).coerceIn(0.02f, 1f)
            val activity = context as? Activity ?: return
            val attrs = activity.window.attributes
            attrs.screenBrightness = target
            activity.window.attributes = attrs
            adjustHud.show("亮度 ${(target * 100).roundToInt()}%", target)
        }
    }

    private fun endAdjust() {
        adjustKind = ADJUST_NONE
        adjustHud.hideSoon()
    }

    /** 还没手动调过亮度时，从系统亮度拿个起点，别一碰就跳到一半 */
    private fun systemBrightness(): Float {
        val value = runCatching {
            // 全限定名，避免和本工程里的 Settings 撞名
            android.provider.Settings.System.getInt(
                context.contentResolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS
            )
        }.getOrDefault(128)
        return (value / 255f).coerceIn(0.05f, 1f)
    }

    /** 左右拖动手势：整屏宽度 ≈ 两分钟（短视频则等于全片），细调长视频 */
    private fun beginScrub() {
        val p = player ?: return
        val duration = p.duration
        if (duration <= 0L) return
        removeCallbacks(longPressRunnable)
        scrubbing = true
        scrubDuration = duration
        scrubStartMs = p.currentPosition
        scrubSpanMs = minOf(duration, 120_000L)
        scrubResume = p.isPlaying
        scrubTargetMs = scrubStartMs
        // 别让 ViewPager 把这串横向手势抢去翻页
        parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun updateScrub(dx: Float) {
        if (width <= 0) return
        val delta = dx / width * scrubSpanMs
        val target = (scrubStartMs + delta.toLong()).coerceIn(0L, scrubDuration)
        scrubTargetMs = target
        val fraction = if (scrubDuration > 0L) target.toFloat() / scrubDuration else 0f
        lastScrubFraction = fraction
        progressLine.setProgress(fraction)
        updateTimeBubble(fraction, true)
        requestThumb(target, fraction)
    }

    /** 每 1.5 秒的目标位置才取一帧，关键帧粒度本来就粗，取密了纯属浪费 */
    private fun requestThumb(targetMs: Long, fraction: Float) {
        val p = player ?: return
        val uri = p.currentMediaItem?.localConfiguration?.uri ?: return
        if (thumbRequestMs != Long.MIN_VALUE &&
            kotlin.math.abs(targetMs - thumbRequestMs) < 1500L
        ) {
            return
        }
        thumbRequestMs = targetMs
        val fetcher = thumbFetcher ?: ThumbFetcher(context) { requestMs, bitmap ->
            post {
                if (scrubbing && requestMs == thumbRequestMs) {
                    thumbView.setImageBitmap(bitmap)
                    thumbView.visibility = VISIBLE
                    positionThumb(fraction)
                }
            }
        }.also { thumbFetcher = it }
        fetcher.request(uri, targetMs)
    }

    private fun positionThumb(fraction: Float) {
        val thumbWidth = thumbView.width.takeIf { it > 0 } ?: dp(132)
        if (width <= 0) return
        val center = width * fraction
        val maxX = (width - thumbWidth).coerceAtLeast(0)
        thumbView.translationX = (center - thumbWidth / 2f).coerceIn(0f, maxX.toFloat())
    }

    private fun finishScrub(commit: Boolean) {
        scrubbing = false
        thumbRequestMs = Long.MIN_VALUE
        thumbView.visibility = GONE
        parent?.requestDisallowInterceptTouchEvent(false)
        updateTimeBubble(0f, false)
        if (!commit) return
        val p = player ?: return
        p.seekTo(scrubTargetMs)
        if (scrubResume) p.play() else p.pause()
    }

    private fun restoreSpeed() {
        val p = player ?: return
        p.setPlaybackParameters(PlaybackParameters(savedSpeed))
    }

    /** 拖动时浮出时间气泡，松手立刻收起；拖动期间把左下那行小字让开 */
    private fun updateTimeBubble(fraction: Float, dragging: Boolean) {
        if (!dragging) {
            timeBubble.visibility = GONE
            label.alpha = 1f
            return
        }
        // 气泡和左下角的「目录名 3/42」「解码失败」会叠在一起，拖的时候先淡出
        val p = player ?: return
        val duration = p.duration
        if (duration <= 0L) return
        label.alpha = 0.15f
        timeBubble.text = "${clock((duration * fraction).toLong())} / ${clock(duration)}"
        timeBubble.visibility = VISIBLE

        // 先量出气泡宽度，再让它以手指位置为中心（左右贴边时自动收进来）
        val spec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        timeBubble.measure(spec, spec)
        val bubbleWidth = timeBubble.measuredWidth
        val center = width * fraction
        val maxX = (width - bubbleWidth).coerceAtLeast(0)
        timeBubble.translationX = (center - bubbleWidth / 2f).coerceIn(0f, maxX.toFloat())
    }

    private fun clock(millis: Long): String {
        val total = (millis / 1000).coerceAtLeast(0L)
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val seconds = total % 60
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format("%02d:%02d", minutes, seconds)
        }
    }

    /** 画面怎么摆：铺满就整格接管，完整显示则按原始比例居中；转 90° 时按旋转后的比例重算 */
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val w = right - left
        val h = bottom - top
        if (w <= 0 || h <= 0) return
        val aspectNow = if (photo != null) photoAspect else aspect
        if (rotated) {
            // 转 90° 后画面的宽高比是 1/aspect；先在“未转”的坐标里按这个比例摆好，再整体转
            var dw: Int
            var dh: Int
            if (aspectNow > 0f) {
                val r = 1f / aspectNow
                val cellAspect = w.toFloat() / h
                if (fill) {
                    if (r > cellAspect) {
                        dh = h
                        dw = (h * r).toInt()
                    } else {
                        dw = w
                        dh = (w / r).toInt()
                    }
                } else {
                    if (r > cellAspect) {
                        dw = w
                        dh = (w / r).toInt()
                    } else {
                        dh = h
                        dw = (h * r).toInt()
                    }
                }
            } else {
                dw = h
                dh = w
            }
            val preW = dh.coerceAtLeast(1)
            val preH = dw.coerceAtLeast(1)
            layoutRotated(surfaceView, w, h, preW, preH)
            layoutRotated(textureView, w, h, preW, preH)
            layoutRotated(imageView, w, h, preW, preH)
            return
        }
        surfaceView.rotation = 0f
        textureView.rotation = 0f
        imageView.rotation = 0f
        textureView.layout(0, 0, w, h)
        imageView.layout(0, 0, w, h)
        // 走 GL 时 Surface 永远铺满整格，铺满/留黑交给 shader 那边算
        if (sharpen) {
            surfaceView.layout(0, 0, w, h)
            surfaceView.setGeometry(aspect, fill)
            return
        }
        if (fill || aspect <= 0f) {
            surfaceView.layout(0, 0, w, h)
            return
        }
        var vw = w
        var vh = (w / aspect).toInt()
        if (vh > h) {
            vh = h
            vw = (h * aspect).toInt()
        }
        val l = (w - vw) / 2
        val t = (h - vh) / 2
        surfaceView.layout(l, t, l + vw, t + vh)
    }

    /** 旋转后的画面：按“未转”的宽高摆一个框，再把框转 90°，视觉上正好落回格子里 */
    private fun layoutRotated(view: View, w: Int, h: Int, preW: Int, preH: Int) {
        val l = (w - preW) / 2
        val t = (h - preH) / 2
        view.layout(l, t, l + preW, t + preH)
        view.rotation = 90f
    }

    fun showLabel(text: String) {
        label.text = text
    }
    // ---------- 单张图片 ----------

    /**
     * 把这一格切成「一张图」。进来自动清掉视频通路，图放在 ImageView 上，
     * 停留时长走全局 Settings.imageIntervalMs（和视频一样只负责「显示」这一件事）。
     */
    fun showPhoto(item: FeedItem.Photo) {
        player = null
        photo = item
        photoPaused = false
        photoWantResume = false
        // Surface 故意留着不隐藏：SurfaceView 一隐藏系统就销毁它的 Surface，
        // 下次这格再播视频要等 surfaceCreated 才能出画，中间会黑一下。
        // 图片是画在窗口层、盖在 Surface 上面的，Surface 留着也看不到。
        // 转 90° 时图片框不再铺满整格，留着旧视频会从黑边里露出来，这时才藏 Surface。
        textureView.visibility = GONE
        if (rotated) surfaceView.visibility = GONE
        photoAspect = 0f
        imageView.visibility = VISIBLE
        progressLine.visibility = VISIBLE
        pauseBadge.visibility = GONE
        label.text = ""
        showPhotoFrame()
        removeCallbacks(photoTicker)
        post(photoTicker)
    }

    fun clearPhoto() {
        onPhotoFinished = null
        onPhotoBroken = null
        photoAspect = 0f
        if (!rotated) surfaceView.visibility = VISIBLE
        textureView.visibility = GONE
        if (photo == null && imageView.visibility == GONE) return
        photo = null
        photoPaused = false
        removeCallbacks(photoTicker)
        imageView.animate().cancel()
        imageView.setImageDrawable(null)
        imageView.visibility = GONE
        if (!rotated) surfaceView.visibility = VISIBLE
        label.text = ""
        progressLine.setProgress(0f)
    }

    /** 单击图片格：停住 / 继续计时 */
    fun togglePhotoPause() {
        if (photo == null) return
        photoPaused = !photoPaused
        pauseBadge.visibility = if (photoPaused) VISIBLE else GONE
        if (!photoPaused) photoFrameStart = SystemClock.uptimeMillis()
    }

    /** 退到后台：停住，但记住原本在放 */
    fun pausePhoto() {
        if (photo == null) return
        photoWantResume = !photoPaused
        photoPaused = true
        pauseBadge.visibility = VISIBLE
    }

    fun resumePhoto() {
        if (photo == null || !photoWantResume) return
        photoWantResume = false
        photoPaused = false
        pauseBadge.visibility = GONE
        photoFrameStart = SystemClock.uptimeMillis()
    }

    /** 这一条重来一次（单条循环模式下用） */
    fun restartPhotoFrame() {
        if (photo == null) return
        photoFrameStart = SystemClock.uptimeMillis()
        progressLine.setProgress(0f)
        removeCallbacks(photoTicker)
        post(photoTicker)
    }

    private fun showPhotoFrame() {
        val item = photo ?: return
        photoFrameStart = SystemClock.uptimeMillis()
        progressLine.setProgress(0f)
        val targetWidth = if (width > 0) width else resources.displayMetrics.widthPixels
        ImageLoader.load(context, item.uri, targetWidth) { bitmap ->
            // 已经换片/换过了就别再塞旧图
            if (photo !== item) return@load
            if (bitmap == null) {
                // SMB 断开 / 文件坏了：让外面决定跳下一条还是提示
                onPhotoBroken?.invoke(item.uri)
                return@load
            }
            photoAspect = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)
            requestLayout()
            imageView.alpha = 0f
            imageView.setImageBitmap(bitmap)
            imageView.animate().alpha(1f).setDuration(180L).start()
        }
    }

    /** 100ms 一帧：推进计时进度条，走满就算这一条播完 */
    private val photoTicker = object : Runnable {
        override fun run() {
            if (photo == null) return
            val span = Settings.imageIntervalMs.coerceAtLeast(600L)
            if (!photoPaused) {
                val elapsed = SystemClock.uptimeMillis() - photoFrameStart
                progressLine.setProgress((elapsed.toFloat() / span).coerceIn(0f, 1f))
                if (elapsed >= span) {
                    removeCallbacks(this)
                    progressLine.setProgress(1f)
                    onPhotoFinished?.invoke()
                    return
                }
            }
            postDelayed(this, 100L)
        }
    }

    private fun refreshProgress() {
        val p = player ?: return
        if (progressLine.isDragging || scrubbing) return
        val duration = p.duration
        if (duration <= 0L) {
            progressLine.setProgress(0f)
            return
        }
        progressLine.setProgress((p.currentPosition.toFloat() / duration).coerceIn(0f, 1f))
    }

    private fun seekTo(fraction: Float) {
        val p = player ?: return
        val duration = p.duration
        if (duration <= 0L) return
        p.seekTo((duration * fraction).toLong())
        p.play()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        /** 锐化强度，0.6 左右是「一眼看得出更利但不出白边」的量 */
        private const val SHARPEN_STRENGTH = 0.6f

        /** 竖滑调整的三种状态 */
        private const val ADJUST_NONE = 0
        private const val ADJUST_BRIGHTNESS = 1
        private const val ADJUST_VOLUME = 2
    }
}




