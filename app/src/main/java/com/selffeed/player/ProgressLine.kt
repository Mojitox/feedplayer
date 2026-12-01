package com.selffeed.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * 单格自己的进度条：一条细线，可点可拖。
 * 每个 VideoCell 各持有独立一份，互不影响。
 */
@SuppressLint("ViewConstructor")
class ProgressLine(context: Context) : View(context) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(80, 255, 255, 255)
    }
    private val playedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }

    private val rect = RectF()
    private var progress = 0f

    var isDragging = false
        private set

    var onSeek: ((Float) -> Unit)? = null

    /** 拖动过程回调：0~1 位置 + 是否还在拖（用来浮出时间气泡） */
    var onProgress: ((Float, Boolean) -> Unit)? = null

    private val lineHeight = dp(3f)
    private val knobRadius = dp(5f)

    fun setProgress(value: Float) {
        if (isDragging) return
        val clamped = value.coerceIn(0f, 1f)
        if (kotlin.math.abs(clamped - progress) < 0.001f) return
        progress = clamped
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        if (w <= 0f) return
        val cy = height / 2f
        val half = lineHeight / 2f

        rect.set(0f, cy - half, w, cy + half)
        canvas.drawRect(rect, trackPaint)

        val playedWidth = w * progress
        if (playedWidth > 0f) {
            rect.set(0f, cy - half, playedWidth, cy + half)
            canvas.drawRect(rect, playedPaint)
        }

        if (isDragging) {
            canvas.drawCircle(playedWidth, cy, knobRadius, playedPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isDragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                progress = fractionOf(event.x)
                invalidate()
                onProgress?.invoke(progress, true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                progress = fractionOf(event.x)
                invalidate()
                onProgress?.invoke(progress, true)
                return true
            }

            MotionEvent.ACTION_UP -> {
                val target = fractionOf(event.x)
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                progress = target
                invalidate()
                onProgress?.invoke(target, false)
                onSeek?.invoke(target)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                onProgress?.invoke(progress, false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun fractionOf(x: Float): Float =
        if (width <= 0) 0f else (x / width).coerceIn(0f, 1f)

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
