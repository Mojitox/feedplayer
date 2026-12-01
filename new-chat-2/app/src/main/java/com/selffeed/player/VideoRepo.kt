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

    /** 递归遍历文件夹，按文件名自然排序（1、2、10 而不是 1、10、2）。耗时操作，放 IO 线程。 */
    fun listFromTree(context: Context, treeUri: Uri): List<Uri> {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
        val found = ArrayList<Pair<String, Uri>>()
        walk(root, found, 0)
        found.sortWith { a, b -> naturalCompare(a.first, b.first) }
        return found.map { it.second }
    }

    /** 读系统媒体库，按加入时间倒序。 */
    fun listFromMediaStore(context: Context): List<Uri> {
        val result = ArrayList<Uri>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME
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
                result.add(
                    ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                )
            }
        }
        return result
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
