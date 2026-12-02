package com.selffeed.player

import android.net.Uri

/**
 * 流里的一条内容。视频和图片混在同一个列表里，靠这个类型区分。
 *
 * 一张图就是一个独立的 Photo，和视频一样以「一条」的身份参与洗牌和分页：
 * 不存在「几张图打包成一组」那种条目，图片停留多久由 Settings.imageIntervalMs 全局决定。
 */
sealed class FeedItem {

    /** 稳定唯一键，收藏 / 移除 / 去重都用它 */
    abstract val key: String

    /** 列表和菜单里显示的名字 */
    abstract val displayName: String

    class Video(val uri: Uri) : FeedItem() {
        override val key: String get() = uri.toString()
        override val displayName: String get() = nameOf(uri)

        override fun equals(other: Any?): Boolean = other is Video && other.uri == uri
        override fun hashCode(): Int = uri.hashCode()
    }

    class Photo(val uri: Uri) : FeedItem() {
        override val key: String get() = "photo:" + uri
        override val displayName: String get() = nameOf(uri)

        override fun equals(other: Any?): Boolean = other is Photo && other.uri == uri
        override fun hashCode(): Int = uri.hashCode()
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
