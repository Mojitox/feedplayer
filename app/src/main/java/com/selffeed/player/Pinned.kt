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

    /** 这个地址落在哪个置顶格里（单条视频格 / 视频清单 / 图片组），没有就 null */
    fun stackOf(context: Context, uri: Uri): FeedItem? = all(context).firstOrNull { item ->
        when (item) {
            is FeedItem.Range -> item.uris.contains(uri)
            is FeedItem.Album -> item.uris.contains(uri)
            is FeedItem.Video -> item.uri == uri
        }
    }

    fun containsUri(context: Context, uri: Uri): Boolean = stackOf(context, uri) != null

    /**
     * 置顶一个视频：给它单开一格，格里只有它自己，
     * 于是这一格就一直循环这一条；之后用户在这一格自己的列表里加删才会换片。
     * 它已经在某个置顶格里了就从这个格里删掉（删空了那个格就散掉）。
     */
    fun toggleVideo(context: Context, uri: Uri): Boolean {
        val stack = stackOf(context, uri)
        if (stack != null) {
            removeUri(context, stack, uri)
            return false
        }
        // 新置顶的格子默认「单条循环」：清单里只有它自己，加了别的也不动
        val item = FeedItem.Range(
            FeedItem.nameOf(uri),
            listOf(uri),
            FeedItem.Range.MODE_SINGLE
        )
        val current = all(context).filter { it.key != item.key }.toMutableList()
        current.add(0, item)
        save(context, current)
        return true
    }

    /** 从某个置顶格里删掉一条；删空了这个格就拆掉 */
    fun removeUri(context: Context, stack: FeedItem, uri: Uri) {
        val current = all(context).toMutableList()
        val index = current.indexOfFirst { it.key == stack.key }
        if (index < 0) return
        when (val target = current[index]) {
            is FeedItem.Range -> {
                val left = target.uris.filter { it != uri }
                if (left.isEmpty()) current.removeAt(index)
                else current[index] = FeedItem.Range(target.name, left, target.mode)
            }

            is FeedItem.Album -> {
                val left = target.uris.filter { it != uri }
                if (left.isEmpty()) current.removeAt(index)
                else current[index] = FeedItem.Album(left, target.intervalMs)
            }

            else -> current.removeAt(index)
        }
        save(context, current)
    }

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
        // R2 = 带走法的新格式：0 单条循环 / 1 列表顺序 / 2 列表随机
        is FeedItem.Range -> {
            if (item.uris.isEmpty()) null
            else "R2\t${item.mode}\t${item.name}\t" +
                item.uris.joinToString("\t") { it.toString() }
        }
    }

    private fun decode(line: String): FeedItem? {
        val parts = line.split('\t')
        if (parts.size < 2) return null
        return when (parts[0]) {
            // 老数据里的单条视频也按「一格一条」的清单读，行为跟新置顶一致
            "V" -> parts.getOrNull(1)
                ?.let { runCatching { Uri.parse(it) }.getOrNull() }
                ?.let { one ->
                    FeedItem.Range(
                        FeedItem.nameOf(one),
                        listOf(one),
                        FeedItem.Range.MODE_SINGLE
                    )
                }

            "A" -> {
                val interval = parts.getOrNull(1)?.toLongOrNull() ?: 4000L
                val uris = parts.drop(2)
                    .mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
                if (uris.isEmpty()) null else FeedItem.Album(uris, interval)
            }

            "R2" -> {
                val mode = parts.getOrNull(1)?.toIntOrNull() ?: FeedItem.Range.MODE_ORDER
                val name = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "置顶格"
                val uris = parts.drop(3)
                    .mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
                if (uris.isEmpty()) null else FeedItem.Range(name, uris, mode)
            }

            // 老格式：R \t shuffle(0/1) \t name \t uri...
            "R" -> {
                val mode = if (parts.getOrNull(1) == "1") {
                    FeedItem.Range.MODE_RANDOM
                } else {
                    FeedItem.Range.MODE_ORDER
                }
                val name = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "范围"
                val uris = parts.drop(3)
                    .mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
                if (uris.isEmpty()) null else FeedItem.Range(name, uris, mode)
            }

            else -> null
        }
    }
}
