package com.selffeed.player

import android.net.Uri

/**
 * 流里的一条内容。视频和图片组混在同一个列表里，靠这个类型区分。
 *
 * 图片组（Album）当成「一个」条目参与分页：单张图就是一个只有一个 uri 的 Album，
 * 所以「循环播放几张图片」和「刷一张图」是同一套代码。
 */
sealed class FeedItem {

    /** 稳定唯一键，收藏/置顶/移除/去重都用它 */
    abstract val key: String

    /** 列表和菜单里显示的名字 */
    abstract val displayName: String

    class Video(val uri: Uri) : FeedItem() {
        override val key: String get() = uri.toString()
        override val displayName: String get() = nameOf(uri)

        override fun equals(other: Any?): Boolean = other is Video && other.uri == uri
        override fun hashCode(): Int = uri.hashCode()
    }

    class Album(val uris: List<Uri>, val intervalMs: Long) : FeedItem() {
        override val key: String get() = "album:" + uris.joinToString("|") { it.toString() }

        override val displayName: String
            get() {
                if (uris.isEmpty()) return "图片"
                val first = nameOf(uris.first())
                return if (uris.size == 1) first else "$first 等 ${uris.size} 张"
            }

        override fun equals(other: Any?): Boolean =
            other is Album && other.intervalMs == intervalMs && other.uris == uris

        override fun hashCode(): Int = 31 * uris.hashCode() + intervalMs.hashCode()
    }

    /**
     * 置顶格 / 范围格：这一格自带一份片子清单和自己的游标，在自己的范围里走，
     * 和主列表完全隔离。走法三选一（见 MODE_SINGLE / MODE_ORDER / MODE_RANDOM）。
     */
    class Range(
        val name: String,
        val uris: List<Uri>,
        /** 见 MODE_SINGLE（只循环一条）/ MODE_ORDER（列表顺序）/ MODE_RANDOM（列表随机） */
        val mode: Int = MODE_ORDER
    ) : FeedItem() {
        override val key: String get() = "range:" + uris.joinToString("|") { it.toString() }

        override val displayName: String get() = "$name（${uris.size} 条）"

        /** 老代码还按这个判断随机 */
        val shuffle: Boolean get() = mode == MODE_RANDOM

        override fun equals(other: Any?): Boolean =
            other is Range && other.mode == mode && other.uris == uris

        override fun hashCode(): Int = 31 * uris.hashCode() + mode

        companion object {
            /** 只循环这一条（默认）：清单里加了别的也不动 */
            const val MODE_SINGLE = 0

            /** 列表里按顺序循环 */
            const val MODE_ORDER = 1

            /** 列表里随机挑 */
            const val MODE_RANDOM = 2

            fun modeLabel(mode: Int): String = when (mode) {
                MODE_SINGLE -> "单条循环"
                MODE_RANDOM -> "列表随机"
                else -> "列表顺序"
            }

            /** 点一下往后切：单条 → 顺序 → 随机 → 单条 */
            fun nextMode(mode: Int): Int = when (mode) {
                MODE_SINGLE -> MODE_ORDER
                MODE_ORDER -> MODE_RANDOM
                else -> MODE_SINGLE
            }
        }
    }

    companion object {
        fun nameOf(uri: Uri): String {
            val segment = uri.lastPathSegment ?: return uri.toString()
            val decoded = runCatching { Uri.decode(segment) }.getOrDefault(segment)
            return decoded.substringAfterLast('/')
        }

        fun videos(list: List<Uri>): List<FeedItem> = list.map { Video(it) }
    }
}
