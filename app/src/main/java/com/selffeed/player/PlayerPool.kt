package com.selffeed.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/**
 * 固定 4 个 ExoPlayer 实例循环复用，翻页只换素材和 Surface，不新建播放器。
 * 4 路也是手机硬解的安全上限，再往上会抛 CodecException。
 */
class PlayerPool(context: Context) {

    private val players: List<ExoPlayer> = List(MAX_PLAYERS) { index ->
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_ONE
            playWhenReady = true
            volume = if (index == 0) 1f else 0f
        }
    }

    private var focused = 0
    private var boundPage: PageView? = null
    private var boundUris: List<Uri> = emptyList()
    private var pausedByUser = false

    fun attach(page: PageView, uris: List<Uri>) {
        if (boundPage === page && boundUris == uris) return
        boundPage = page
        boundUris = uris
        pausedByUser = false

        val useCount = minOf(uris.size, page.paneCount, MAX_PLAYERS)
        if (focused >= useCount) focused = 0

        players.forEachIndexed { index, player ->
            val cell = page.cells.getOrNull(index)
            if (index >= useCount || cell == null) {
                player.clearVideoSurface()
                player.pause()
                cell?.player = null
                return@forEachIndexed
            }

            cell.player = player
            cell.showLabel("")
            val uri = uris[index]
            if (player.currentMediaItem?.localConfiguration?.uri != uri) {
                player.setMediaItem(MediaItem.fromUri(uri))
                player.prepare()
            }
            player.play()
        }

        applyVolumes()
    }

    /** 点击某一格：声音切到这一格；再点已聚焦的格子则暂停/继续 */
    fun onCellTap(index: Int) {
        val player = players.getOrNull(index) ?: return
        if (index >= boundUris.size || index >= (boundPage?.paneCount ?: 0)) return

        if (focused != index) {
            focused = index
            applyVolumes()
            player.play()
            pausedByUser = false
        } else {
            if (player.isPlaying) {
                player.pause()
                pausedByUser = true
            } else {
                player.play()
                pausedByUser = false
            }
        }
    }

    fun pauseAll() {
        players.forEach { it.pause() }
    }

    fun resumeAfterForeground() {
        if (pausedByUser) return
        players.getOrNull(focused)?.play()
    }

    fun release() {
        players.forEach { it.release() }
        boundPage = null
        boundUris = emptyList()
    }

    private fun applyVolumes() {
        players.forEachIndexed { index, player ->
            player.volume = if (index == focused) 1f else 0f
        }
    }

    companion object {
        const val MAX_PLAYERS = 4
    }
}
