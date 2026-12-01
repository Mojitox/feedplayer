package com.selffeed.player

import android.content.Context
import android.net.Uri

/**
 * 收藏夹：只存 Uri 字符串，按收藏顺序排列，够个人用。
 * 想换成数据库或按文件夹分组，替换这一层即可。
 */
object Favorites {

    private const val PREF_NAME = "feed_player_favorites"
    private const val KEY_URIS = "uris"

    private fun read(context: Context): MutableList<String> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_URIS, "")
            .orEmpty()
        return raw.split("\n")
            .filter { it.isNotBlank() }
            .toMutableList()
    }

    private fun write(context: Context, list: List<String>) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URIS, list.joinToString("\n"))
            .apply()
    }

    fun all(context: Context): List<Uri> =
        read(context).mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }

    fun size(context: Context): Int = read(context).size

    fun contains(context: Context, uri: Uri): Boolean = read(context).contains(uri.toString())

    /** 返回 true 表示本次是「加入收藏」，false 表示「取消收藏」 */
    fun toggle(context: Context, uri: Uri): Boolean {
        val list = read(context)
        val key = uri.toString()
        val added = if (list.contains(key)) {
            list.remove(key)
            false
        } else {
            list.add(key)
            true
        }
        write(context, list)
        return added
    }
}
