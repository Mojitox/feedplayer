package com.selffeed.player

import android.net.Uri

/**
 * 把流里的条目按「所在文件夹」分组，给播放列表页用。
 *
 * 两种来源分别处理：
 *  - SAF 目录里的文件（document uri）：从 document id 里推出相对路径，如 primary:Movies/Sub/a.mp4 → Movies/Sub
 *  - 直链：统一算「网络」
 *
 * 分组顺序按第一次出现的顺序，所以目录开头的那批、临时塞进来的那几条会排在前面。
 */
object FolderIndex {

    /**
     * 一个文件夹分组。
     * positions 是这些条目在原始列表里的序号——分组会打乱顺序，
     * 点缩略图跳转必须用原始序号，不能用在分组里的第几条。
     */
    data class Section(
        val name: String,
        val items: List<FeedItem>,
        val positions: List<Int>
    )

    fun sections(items: List<FeedItem>): List<Section> {
        if (items.isEmpty()) return emptyList()

        val order = ArrayList<String>()
        val groups = HashMap<String, MutableList<Int>>()
        items.forEachIndexed { index, item ->
            val name = labelOf(item)
            val bucket = groups[name]
            if (bucket == null) {
                order.add(name)
                groups[name] = mutableListOf(index)
            } else {
                bucket.add(index)
            }
        }

        return order.map { name ->
            val positions = groups[name] ?: emptyList()
            Section(
                name = name,
                items = positions.map { items[it] },
                positions = positions
            )
        }
    }

    fun labelOf(item: FeedItem): String = when (item) {
        is FeedItem.Photo -> "图片"
        is FeedItem.Video -> labelOf(item.uri)
    }

    fun labelOf(uri: Uri): String {
        val scheme = uri.scheme ?: ""
        if (scheme.startsWith("http")) return "网络"
        if (scheme == "smb") {
            val dir = uri.pathSegments.drop(1).dropLast(1).joinToString("/")
            return if (dir.isBlank()) "SMB · 根目录" else "SMB · $dir"
        }

        val seg = runCatching { Uri.decode(uri.lastPathSegment ?: "") }.getOrDefault("")

        // SAF 文件：primary:Movies/Sub/a.mp4
        if (seg.contains(':') && seg.contains('/')) {
            val dir = seg.substringAfter(':').substringBeforeLast('/', "")
            return if (dir.isBlank()) "根目录" else dir
        }

        // 存储根目录下的单个文件：primary:a.mp4
        if (seg.contains(':')) return "根目录"

        return "其他"
    }
}
