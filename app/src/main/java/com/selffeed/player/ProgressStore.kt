package com.selffeed.player

import android.content.Context
import android.net.Uri

/**
 * 播放进度记忆：uri → 毫秒。
 * 看完的、只看了几秒的都不存，避免下次进来莫名其妙跳到最后或第 3 秒。
 */
object ProgressStore {

    private const val PREF_NAME = "feed_player_progress"
    private const val MIN_RESUME_MS = 3000L
    private const val NEAR_END_MS = 5000L

    fun save(context: Context, uri: Uri, positionMs: Long, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val key = uri.toString()
        when {
            positionMs <= 0L -> prefs.edit().remove(key).apply()
            durationMs > 0L && positionMs > durationMs - NEAR_END_MS ->
                prefs.edit().remove(key).apply()
            positionMs < MIN_RESUME_MS -> prefs.edit().remove(key).apply()
            else -> prefs.edit().putLong(key, positionMs).apply()
        }
    }

    fun position(context: Context, uri: Uri): Long =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(uri.toString(), 0L)

    fun clear(context: Context, uri: Uri) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(uri.toString())
            .apply()
    }
}
