package com.selffeed.player

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile

/**
 * 视频源：SAF 选中的文件夹 / 系统媒体库。都统一成 content:// Uri 交给播放器，
 * 不需要把文件拷贝到应用目录。
 */
object VideoRepo {

    private const val PREF_NAME = "feed_player_pref"
    private const val KEY_TREE_URI = "tree_uri"

    fun saveTreeUri(context: Context, uri: Uri) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TREE_URI, uri.toString())
            .apply()
    }

    fun loadTreeUri(context: Context): Uri? =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null)
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }
    /** 直接子目录，按名字自然排序。用来让用户先挑一层再扫，别几百个片子混在一起 */
    fun subDirectories(context: Context, treeUri: Uri): List<Pair<String, Uri>> {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
        val children = runCatching { root.listFiles() }.getOrDefault(emptyArray())
        return children
            .filter { it.isDirectory }
            .map { (it.name ?: "未命名") to it.uri }
            .sortedWith { a, b -> naturalCompare(a.first, b.first) }
    }

    /** 递归遍历文件夹，按文件名自然排序（1、2、10 而不是 1、10、2）。耗时操作，放 IO 线程。 */
    fun listFromTree(context: Context, treeUri: Uri): List<Uri> {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
        val found = ArrayList<Pair<String, Uri>>()
        walk(root, found, 0)
        found.sortWith { a, b -> naturalCompare(a.first, b.first) }
        return found.map { it.second }
    }

    /** 媒体库里的一条视频：地址、所在相册、时长 */
    data class MediaVideo(val uri: Uri, val bucket: String, val durationMs: Long)

    /**
     * 读系统媒体库，按加入时间倒序。
     * 带上相册名（BUCKET_DISPLAY_NAME）和时长，选片界面要按相册分组、显示时长。
     */
    fun listVideosFromMediaStore(context: Context): List<MediaVideo> {
        val result = ArrayList<MediaVideo>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DURATION
        )
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            MediaStore.Video.Media.DATE_ADDED + " DESC"
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idColumn)
                val bucket = if (cursor.isNull(1)) null else cursor.getString(1)
                val duration = if (cursor.isNull(2)) 0L else cursor.getLong(2)
                result.add(
                    MediaVideo(
                        ContentUris.withAppendedId(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                            id
                        ),
                        bucket?.takeIf { it.isNotBlank() } ?: "其他",
                        duration
                    )
                )
            }
        }
        return result
    }

    /** 读系统媒体库，只拿地址（老接口，批量导入图片那边还在用同样的写法） */
    fun listFromMediaStore(context: Context): List<Uri> =
        listVideosFromMediaStore(context).map { it.uri }

    /** 读系统媒体库里的图片，按加入时间倒序，供「批量导入图片」用 */
    fun listImagesFromMediaStore(context: Context, limit: Int = 800): List<Uri> {
        val result = ArrayList<Uri>()
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID),
            null,
            null,
            MediaStore.Images.Media.DATE_ADDED + " DESC"
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            while (cursor.moveToNext() && result.size < limit) {
                val id = cursor.getLong(idColumn)
                result.add(
                    ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                )
            }
        }
        return result
    }

    /** 扫一个目录（含子目录）里的所有图片，按文件名自然排序 */
    fun listImagesFromTree(context: Context, treeUri: Uri, limit: Int = 500): List<Uri> {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
        val found = ArrayList<Pair<String, Uri>>()
        walkImages(root, found, 0, limit)
        found.sortWith { a, b -> naturalCompare(a.first, b.first) }
        return found.map { it.second }
    }

    private fun walkImages(
        dir: DocumentFile,
        out: MutableList<Pair<String, Uri>>,
        depth: Int,
        limit: Int
    ) {
        if (depth > 6 || out.size >= limit) return
        val children = runCatching { dir.listFiles() }.getOrDefault(emptyArray())
        for (file in children) {
            if (out.size >= limit) return
            if (file.isDirectory) {
                walkImages(file, out, depth + 1, limit)
            } else if (file.type?.startsWith("image/") == true) {
                out.add((file.name ?: "") to file.uri)
            }
        }
    }

    private fun walk(dir: DocumentFile, out: MutableList<Pair<String, Uri>>, depth: Int) {
        if (depth > 8) return
        val children = runCatching { dir.listFiles() }.getOrDefault(emptyArray())
        for (file in children) {
            if (file.isDirectory) {
                walk(file, out, depth + 1)
            } else if (file.type?.startsWith("video/") == true) {
                out.add((file.name ?: "") to file.uri)
            }
        }
    }

    /** 文件名自然排序：把连续数字当成数字比较 */
    private fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                val startA = i
                val startB = j
                while (i < a.length && a[i].isDigit()) i++
                while (j < b.length && b[j].isDigit()) j++
                val numA = a.substring(startA, i).trimStart('0')
                val numB = b.substring(startB, j).trimStart('0')
                if (numA.length != numB.length) return numA.length - numB.length
                val cmp = numA.compareTo(numB)
                if (cmp != 0) return cmp
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                i++
                j++
            }
        }
        return (a.length - i) - (b.length - j)
    }
}
