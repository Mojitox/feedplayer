package com.selffeed.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.util.concurrent.Executors

/**
 * SMB 浏览页的大图标缩略图。
 *
 * 只读：图片走 Smb.openStream，视频走 SmbMediaDataSource + MediaMetadataRetriever，
 * 不会对远端做任何写操作。缩略图只放内存缓存，关掉页面就随进程回收。
 */
object SmbThumbLoader {

    private val cache = LruCache<String, Bitmap>(64)
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "smb-browser-thumb").apply { isDaemon = true }
    }

    fun load(
        context: Context,
        uri: Uri,
        image: Boolean,
        targetWidthPx: Int,
        target: ImageView,
        fallbackRes: Int,
        fallbackPaddingPx: Int = 0
    ) {
        val key = uri.toString() + "@" + targetWidthPx
        target.tag = key
        // 先用文件类型图标占位；大图解码出来后换成缩略图
        target.setPadding(fallbackPaddingPx, fallbackPaddingPx, fallbackPaddingPx, fallbackPaddingPx)
        target.scaleType = ImageView.ScaleType.CENTER_INSIDE
        target.setImageResource(fallbackRes)
        cache.get(key)?.let {
            show(target, it, key)
            return
        }
        executor.execute {
            val bmp = runCatching {
                if (image) decodeImage(context, uri, targetWidthPx)
                else videoFrame(context, uri, targetWidthPx)
            }.getOrNull()
            if (bmp != null) cache.put(key, bmp)
            main.post {
                if (target.tag == key) {
                    if (bmp != null) show(target, bmp, key)
                    else target.setImageResource(fallbackRes)
                }
            }
        }
    }

    private fun show(target: ImageView, bitmap: Bitmap, key: String) {
        if (target.tag != key) return
        target.setPadding(0, 0, 0, 0)
        target.scaleType = ImageView.ScaleType.CENTER_CROP
        target.setImageBitmap(bitmap)
    }

    private fun decodeImage(context: Context, uri: Uri, targetWidthPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            Smb.openStream(context, uri).use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (w / sample > targetWidthPx * 2 || h / sample > targetWidthPx * 2) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = runCatching {
            Smb.openStream(context, uri).use { BitmapFactory.decodeStream(it, null, opts) }
        }.getOrNull() ?: return null
        return scale(raw, targetWidthPx)
    }

    private fun videoFrame(context: Context, uri: Uri, targetWidthPx: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(SmbMediaDataSource(context, uri))
            val frame = retriever.getFrameAtTime(
                1_000_000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            ) ?: retriever.frameAtTime ?: return null
            scale(frame, targetWidthPx)
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun scale(src: Bitmap, targetWidthPx: Int): Bitmap {
        if (src.width <= targetWidthPx) return src
        val scale = targetWidthPx.toFloat() / src.width
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val out = Bitmap.createScaledBitmap(src, targetWidthPx, h, true)
        if (out !== src) src.recycle()
        return out
    }
}
