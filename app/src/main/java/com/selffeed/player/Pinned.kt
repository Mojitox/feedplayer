package com.selffeed.player

import android.content.Context
import android.net.Uri

/**
 * 置顶清单：单独存，永远是当前列表的最前面那几条，
 * 换目录、换来源都还在（不想看就取消置顶）。
 *
 * 存成一个纯文本串，一行一条：
 *  V \t uri
 *  A \t 间隔毫秒 \t uri1 \t uri2 ...
 */
object Pinned {

    private const val PREF_NAME = "feed_player_pinned"
    private const val KEY_ITEMS = "items"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun all(context: Context): List<FeedItem> {
        val raw = prefs(context).getString(KEY_ITEMS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').mapNotNull { decode(it) }
    }

    fun contains(context: Context, key: String): Boolean = all(context).any { it.key == key }

    /** 已经是置顶就取消，否则加到最前面 */
    fun toggle(context: Context, item: FeedItem): Boolean {
        val current = all(context).toMutableList()
        val index = current.indexOfFirst { it.key == item.key }
        return if (index >= 0) {
            current.removeAt(index)
            save(context, current)
            false
        } else {
            current.add(0, item)
            save(context, current)
            true
        }
    }

    fun add(context: Context, item: FeedItem) {
        val current = all(context).filter { it.key != item.key }.toMutableList()
        current.add(0, item)
        save(context, current)
    }

    /** 加到置顶队列最后：范围格按顺序占格子（第一个目录在左，第二个在右） */
    fun addLast(context: Context, item: FeedItem) {
        val current = all(context).filter { it.key != item.key }.toMutableList()
        current.add(item)
        save(context, current)
    }

    fun remove(context: Context, key: String) {
        save(context, all(context).filter { it.key != key })
    }

    /** 换了停留时长：用同样的图片重新塞进去 */
    fun replace(context: Context, oldKey: String, item: FeedItem) {
        val current = all(context).toMutableList()
        val index = current.indexOfFirst { it.key == oldKey }
        if (index >= 0) current[index] = item else current.add(0, item)
        save(context, current)
    }

    private fun save(context: Context, list: List<FeedItem>) {
        val text = list.mapNotNull { encode(it) }.joinToString("\n")
        prefs(context).edit().putString(KEY_ITEMS, text).apply()
    }

    private fun encode(item: FeedItem): String? = when (item) {
        is FeedItem.Video -> "V\t${item.uri}"
        is FeedItem.Album -> {
            if (item.uris.isEmpty()) null
            else "A\t${item.intervalMs}\t" + item.uris.joinToString("\t") { it.toString() }
        }
        is FeedItem.Range -> {
            if (item.uris.isEmpty()) null
            else "R\t${if (item.shuffle) 1 else 0}\t${item.name}\t" +
                item.uris.joinToString("\t") { it.toString() }
        }
    }

    private fun decode(line: String): FeedItem? {
        val parts = line.split('\t')
        if (parts.size < 2) return null
        return when (parts[0]) {
            "V" -> parts.getOrNull(1)
                ?.let { runCatching { Uri.parse(it) }.getOrNull() }
                ?.let { FeedItem.Video(it) }

            "A" -> {
                val interval = parts.getOrNull(1)?.toLongOrNull() ?: 4000L
                val uris = parts.drop(2)
                    .mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
                if (uris.isEmpty()) null else FeedItem.Album(uris, interval)
            }

            "R" -> {
                val shuffle = parts.getOrNull(1) == "1"
                val name = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "范围"
                val uris = parts.drop(3)
                    .mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
                if (uris.isEmpty()) null else FeedItem.Range(name, uris, shuffle)
            }

            else -> null
        }
    }
}
