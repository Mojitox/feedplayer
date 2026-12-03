package com.selffeed.player

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile

/**
 * 视频源：SAF 选中的文件夹。统一成 content:// Uri 交给播放器，
 * 不需要把文件拷贝到应用目录。
 */
object VideoRepo {

    private const val PREF_NAME = "feed_player_pref"
    private const val KEY_TREE_URI = "tree_uri"

    /** 老版本只存了一个树地址，新版本改用 Settings.folderScopes，这里留着做迁移读取 */
    fun loadTreeUri(context: Context): Uri? =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null)
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

    /** 目录里的一条文件：视频或图片，dir 用来把同一目录的图片攒成一组（图片） */
    data class TreeEntry(val name: String, val uri: Uri, val mime: String, val dir: String)

    /** 某个目录扫不动的原因（连不上、授权失效），用来给用户一句能看懂的话 */
    data class TreeIssue(val uri: Uri, val message: String)

    data class TreeScan(val entries: List<TreeEntry>, val issues: List<TreeIssue>)

    /**
     * 递归扫目录，视频和图片一起收（图片上限 800 张，防一个相册目录把列表撑爆）。
     * 扫不动的目录把原因带回去，别只给一个「没找到」。
     */
    fun scanTree(context: Context, treeUri: Uri, imageLimit: Int = 800): TreeScan {
        if (treeUri.scheme == "smb") {
            return SmbRepo.scan(context, treeUri, imageLimit)
        }
        val root = runCatching { DocumentFile.fromTreeUri(context, treeUri) }.getOrNull()
            ?: return TreeScan(
                emptyList(),
                listOf(TreeIssue(treeUri, "目录授权失效，需要重新选一次这个文件夹"))
            )
        val out = ArrayList<TreeEntry>()
        walkMixed(root, out, 0, imageLimit, IntArray(1))
        return TreeScan(out, emptyList())
    }

    fun listMixedFromTree(context: Context, treeUri: Uri, imageLimit: Int = 800): List<TreeEntry> =
        scanTree(context, treeUri, imageLimit).entries

    private fun walkMixed(
        dir: DocumentFile,
        out: MutableList<TreeEntry>,
        depth: Int,
        imageLimit: Int,
        imageCount: IntArray
    ) {
        if (depth > 8) return
        val children = runCatching { dir.listFiles() }.getOrDefault(emptyArray())
        val dirName = dir.name?.takeIf { it.isNotBlank() } ?: "图片"
        for (file in children) {
            if (file.isDirectory) {
                walkMixed(file, out, depth + 1, imageLimit, imageCount)
                continue
            }
            val mime = file.type.orEmpty()
            val name = file.name ?: ""
            if (mime.startsWith("video/")) {
                out.add(TreeEntry(name, file.uri, mime, dirName))
            } else if (mime.startsWith("image/") && imageCount[0] < imageLimit) {
                imageCount[0]++
                out.add(TreeEntry(name, file.uri, mime, dirName))
            }
        }
    }

    /** 给外面用的名字比较：图片条目按名字插进视频序列时用 */
    fun nameCompare(a: String, b: String): Int = naturalCompare(a, b)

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


