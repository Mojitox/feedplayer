package com.selffeed.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.Executors

/**
 * 图片解码：按目标宽度采样，RGB_565 省一半内存，解出来的图进 LRU。
 *
 * 只用来显示图片格和列表缩略图，和 ExoPlayer 那条通路完全无关。
 */
object ImageLoader {

    private val cache = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "image-loader").apply { isDaemon = true }
    }

    private val main = Handler(Looper.getMainLooper())

    fun load(context: Context, uri: Uri, targetWidth: Int, onReady: (Bitmap?) -> Unit) {
        val width = targetWidth.coerceIn(160, 2048)
        val key = uri.toString() + "@" + width

        val cached = cache.get(key)
        if (cached != null) {
            onReady(cached)
            return
        }

        executor.execute {
            val bitmap = decode(context, uri, width)
            if (bitmap != null) cache.put(key, bitmap)
            main.post { onReady(bitmap) }
        }
    }

    private fun decode(context: Context, uri: Uri, targetWidth: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            open(context, uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
        }

        var sample = 1
        if (bounds.outWidth > 0) {
            while (bounds.outWidth / (sample * 2) >= targetWidth) sample *= 2
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching {
            open(context, uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            }
        }.getOrNull()
    }

    /** SMB 走 jcifs 的流，其余（file / content / 直链）还是系统那一套 */
    private fun open(context: Context, uri: Uri): java.io.InputStream? =
        if (uri.scheme == "smb") {
            runCatching { Smb.openStream(context, uri) }.getOrNull()
        } else {
            context.contentResolver.openInputStream(uri)
        }
}
