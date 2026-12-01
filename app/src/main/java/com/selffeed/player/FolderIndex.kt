package com.selffeed.player

import android.content.Context
import android.net.Uri
import android.provider.MediaStore

/**
 * 把流里的条目按「所在文件夹」分组，给播放列表页用。
 *
 * 三种来源分别处理：
 *  - SAF 目录里的文件（document uri）：从 document id 里推出相对路径，如 primary:Movies/Sub/a.mp4 → Movies/Sub
 *  - 媒体库里的文件（content://media/...）：查一次 BUCKET_DISPLAY_NAME 建「id → 相册名」的表
 *  - 直链：统一算「网络」
 *
 * 分组顺序按第一次出现的顺序，所以置顶的条目、目录开头的那批会排在前面。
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

    /** id → 相册名，进程内只查一次 */
    private var buckets: Map<String, String>? = null

    fun sections(context: Context, items: List<FeedItem>): List<Section> {
        if (items.isEmpty()) return emptyList()
        val map = buckets ?: loadBuckets(context).also { buckets = it }

        val order = ArrayList<String>()
        val groups = HashMap<String, MutableList<Int>>()
        items.forEachIndexed { index, item ->
            val name = labelOf(item, map)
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

    fun labelOf(item: FeedItem, map: Map<String, String> = emptyMap()): String = when (item) {
        is FeedItem.Range -> "范围格 · ${item.name}"
        is FeedItem.Album -> "图片组"
        is FeedItem.Video -> labelOf(item.uri, map)
    }

    fun labelOf(uri: Uri, map: Map<String, String>): String {
        val scheme = uri.scheme ?: ""
        if (scheme.startsWith("http")) return "网络"

        val seg = runCatching { Uri.decode(uri.lastPathSegment ?: "") }.getOrDefault("")

        // 媒体库的 document 形式：video:12345
        if (seg.startsWith("video:")) {
            return map[seg.substringAfter(':')] ?: "媒体库"
        }

        // SAF 文件：primary:Movies/Sub/a.mp4
        if (seg.contains(':') && seg.contains('/')) {
            val dir = seg.substringAfter(':').substringBeforeLast('/', "")
            return if (dir.isBlank()) "根目录" else dir
        }

        // 媒体库直查形式：content://media/external/video/media/12345
        if (uri.host == "media") {
            return map[seg] ?: "媒体库"
        }

        // 存储根目录下的单个文件：primary:a.mp4
        if (seg.contains(':')) return "根目录"

        return "其他"
    }

    /** 一次查询建表；没权限或查不到就返回空表，分组退化成「媒体库」 */
    private fun loadBuckets(context: Context): Map<String, String> {
        val map = HashMap<String, String>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME
        )
        runCatching {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0).toString()
                    val bucket = if (cursor.isNull(1)) null else cursor.getString(1)
                    if (!bucket.isNullOrBlank()) map[id] = bucket
                }
            }
        }
        return map
    }
}
