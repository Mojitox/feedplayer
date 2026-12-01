package com.selffeed.player

import android.content.Context
import android.net.Uri

/**
 * 播放进度记忆：uri → 毫秒。
 * 看完的、只看了几秒的都不存，避免下次进来莫名其妙跳到最后或第 3 秒。
 *
 * 另外维护一份「最近播放」的 uri 队列（最近的在最前），和进度分开存：
 * 进度会因为播完被清掉，但看过的片还得留在最近列表里。
 */
object ProgressStore {

    private const val PREF_NAME = "feed_player_progress"
    private const val MIN_RESUME_MS = 3000L
    private const val NEAR_END_MS = 5000L
    private const val KEY_RECENT = "recent_list"
    private const val MAX_RECENT = 120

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

    /** 播放某个视频时调一下，把它挪到最近列表最前面 */
    fun touch(context: Context, uri: Uri) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val key = uri.toString()
        val list = prefs.getString(KEY_RECENT, "")
            .orEmpty()
            .split('\n')
            .filter { it.isNotEmpty() && it != key }
            .toMutableList()
        list.add(0, key)
        while (list.size > MAX_RECENT) list.removeAt(list.size - 1)
        prefs.edit().putString(KEY_RECENT, list.joinToString("\n")).apply()
    }

    /** 最近播放，最近的在前 */
    fun recent(context: Context): List<Uri> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_RECENT, "")
            .orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split('\n')
            .filter { it.isNotBlank() }
            .mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
    }
}
