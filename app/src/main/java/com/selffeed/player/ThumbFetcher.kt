package com.selffeed.player

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import java.util.concurrent.Executors

/**
 * 拖动进度时取目标帧的小图。
 *
 * MediaMetadataRetriever 不是线程安全的，也不便宜，所以：
 *  - 所有调用都压到一条后台线程里，主线程一次都不碰
 *  - retriever 懒加载并复用，换片才重建
 *  - 只取同步帧（关键帧），快、但位置是键帧对齐的 —— 预览要的就是「大概到哪儿」，
 *    用 OPTION_CLOSEST 每帧都真的去解码，拖动会明显卡
 */
class ThumbFetcher(
    private val context: Context,
    private val onFrame: (requestTimeMs: Long, bitmap: Bitmap) -> Unit
) {

    private val executor = EXECUTOR

    private var retriever: MediaMetadataRetriever? = null
    private var smbSource: SmbMediaDataSource? = null
    private var uriKey: String? = null
    private var lastRequestMs = Long.MIN_VALUE

    /** 只能从主线程调 */
    fun request(uri: Uri, timeMs: Long) {
        val key = uri.toString()
        if (key == uriKey && timeMs == lastRequestMs) return
        lastRequestMs = timeMs
        executor.execute {
            val r = ensureRetriever(key) ?: return@execute
            val bitmap = runCatching { frameAt(r, timeMs) }.getOrNull() ?: return@execute
            onFrame(timeMs, bitmap)
        }
    }

    private fun frameAt(r: MediaMetadataRetriever, timeMs: Long): Bitmap? {
        val timeUs = timeMs * 1000L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            return r.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                THUMB_WIDTH,
                THUMB_HEIGHT
            )
        }
        val full = r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
        val scale = THUMB_WIDTH.toFloat() / maxOf(full.width, full.height, 1)
        if (scale >= 1f) return full
        val small = Bitmap.createScaledBitmap(
            full,
            (full.width * scale).toInt().coerceAtLeast(1),
            (full.height * scale).toInt().coerceAtLeast(1),
            true
        )
        if (small !== full) full.recycle()
        return small
    }

    /** 在渲染线程里调用 */
    private fun ensureRetriever(key: String): MediaMetadataRetriever? {
        if (retriever != null && uriKey == key) return retriever
        releaseNow()
        val r = MediaMetadataRetriever()
        val uri = Uri.parse(key)
        val ok = runCatching {
            if (uri.scheme == "smb") {
                SmbMediaDataSource(context, uri).also { smbSource = it }.let { r.setDataSource(it) }
            } else {
                r.setDataSource(context, uri)
            }
        }.isSuccess
        if (!ok) {
            runCatching { r.release() }
            runCatching { smbSource?.close() }
            smbSource = null
            return null
        }
        retriever = r
        uriKey = key
        return r
    }

    /** 放掉当前 retriever，但线程是全局共用的，不关 */
    fun release() {
        EXECUTOR.execute { releaseNow() }
    }

    fun shutdown() {
        EXECUTOR.execute { releaseNow() }
    }

    private fun releaseNow() {
        val r = retriever
        if (r == null && smbSource == null) return
        retriever = null
        uriKey = null
        lastRequestMs = Long.MIN_VALUE
        runCatching { r?.release() }
        runCatching { smbSource?.close() }
        smbSource = null
    }

    companion object {
        private const val THUMB_WIDTH = 320
        private const val THUMB_HEIGHT = 320

        /** 四个格子共一条线程，反正同一时刻只有一个在拖 */
        private val EXECUTOR = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "thumb-fetcher").apply { isDaemon = true }
        }
    }
}
