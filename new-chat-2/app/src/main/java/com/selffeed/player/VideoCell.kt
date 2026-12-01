package com.selffeed.player

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer

/**
 * 单个播放格：一个 SurfaceView 承载一路视频。
 * 用 SurfaceView 而不是 TextureView，多路同屏时更稳、掉帧更少。
 */
@SuppressLint("ViewConstructor")
class VideoCell(context: Context) : FrameLayout(context), SurfaceHolder.Callback {

    private val surfaceView = SurfaceView(context)
    private val label = TextView(context)
    private var aspect = 0f

    private val videoListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width == 0 || videoSize.height == 0) return
            val ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
            if (ratio > 0f && ratio != aspect) {
                aspect = ratio
                requestLayout()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            label.text = "解码失败 ${error.errorCodeName}"
        }
    }

    /**
     * 绑定的播放器。切换时先解除旧的 surface 再挂新的，
     * 顺序反了会出现黑屏/花屏。
     */
    var player: ExoPlayer? = null
        set(value) {
            if (field === value) return
            field?.let { old ->
                old.removeListener(videoListener)
                if (surfaceView.holder.surface?.isValid == true) {
                    old.clearVideoSurfaceView(surfaceView)
                }
            }
            field = value
            value?.let { p ->
                p.addListener(videoListener)
                if (surfaceView.holder.surface?.isValid == true) {
                    p.setVideoSurfaceView(surfaceView)
                }
            }
            label.text = ""
        }

    init {
        setBackgroundColor(0xFF0A0A0A.toInt())
        addView(
            surfaceView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        label.setTextColor(0xFFFFFFFF.toInt())
        label.textSize = 11f
        label.setShadowLayer(6f, 0f, 0f, 0xFF000000.toInt())
        val lp = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.BOTTOM
        )
        lp.setMargins(dp(8), 0, 0, dp(8))
        addView(label, lp)
        surfaceView.holder.addCallback(this)
    }

    /** 视频画面按原始比例居中显示，不被拉伸变形 */
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val w = right - left
        val h = bottom - top
        if (w <= 0 || h <= 0) return
        if (aspect <= 0f) {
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

    override fun surfaceCreated(holder: SurfaceHolder) {
        player?.setVideoSurfaceView(surfaceView)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        player?.clearVideoSurfaceView(surfaceView)
    }

    fun showLabel(text: String) {
        label.text = text
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
