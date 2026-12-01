package com.selffeed.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * 竖滑调音量 / 亮度时中间浮出来的那根竖条。
 * 画一根轨道 + 白色填充 + 下面的百分比文字，松开 0.7 秒后自己消失。
 */
class AdjustHud(context: Context) : View(context) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x4DFFFFFF
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = dp(12f)
        textAlign = Paint.Align.CENTER
        setShadowLayer(6f, 0f, 0f, 0xFF000000.toInt())
    }
    private val rect = RectF()

    private var progress = 0.5f
    private var label = ""

    private val hideTask = Runnable { visibility = GONE }

    init {
        visibility = GONE
    }

    fun show(label: String, progress: Float) {
        this.label = label
        this.progress = progress.coerceIn(0f, 1f)
        removeCallbacks(hideTask)
        visibility = VISIBLE
        invalidate()
    }

    fun hideSoon() {
        removeCallbacks(hideTask)
        postDelayed(hideTask, 700L)
    }

    override fun onDraw(canvas: Canvas) {
        val barWidth = dp(5f)
        val top = dp(8f)
        val barHeight = height - dp(34f)
        if (barHeight <= 0f) return
        val left = (width - barWidth) / 2f

        rect.set(left, top, left + barWidth, top + barHeight)
        canvas.drawRoundRect(rect, barWidth / 2f, barWidth / 2f, trackPaint)

        val filled = barHeight * progress
        if (filled > 0f) {
            rect.set(left, top + barHeight - filled, left + barWidth, top + barHeight)
            canvas.drawRoundRect(rect, barWidth / 2f, barWidth / 2f, fillPaint)
        }

        canvas.drawText(label, width / 2f, height - dp(6f), textPaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
