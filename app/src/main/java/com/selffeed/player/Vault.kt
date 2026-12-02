package com.selffeed.player

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

/**
 * 保险箱：App 私有外置目录里的一个文件夹，相册和文件管理器都看不到，播放器直接按 File 读。
 *
 * 位置：/Android/data/<包名>/files/vault（Android 11+ 文件管理器进不去）
 * 里面放一个 .nomedia，别让 MediaStore 顺手索引。
 *
 * 放文件两条路：
 *  - 电脑 USB 直接拖进这个目录（最快，不经过 App）
 *  - App 里「从手机导入」，边读边写拷一份（原文件不动）
 */
object Vault {

    private const val DIR_NAME = "vault"

    /** 认后缀，别依赖 MIME：SAF 和 File 两边都可能给空 */
    private val VIDEO_SUFFIX = arrayOf(
        ".mp4", ".mkv", ".mov", ".webm", ".m4v", ".ts", ".3gp", ".avi", ".flv", ".f4v"
    )
    private val IMAGE_SUFFIX = arrayOf(
        ".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".heic", ".heif", ".avif"
    )

    /** 一条：文件本体 + 是图还是视频 + 所在子目录（图片按目录攒成组） */
    data class Entry(val file: File, val isImage: Boolean, val dirName: String)

    /** 保险箱目录，没有就建；顺手补一个 .nomedia */
    fun dir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: File(context.filesDir, "media")
        val d = File(base, DIR_NAME)
        if (!d.exists()) runCatching { d.mkdirs() }
        val noMedia = File(d, ".nomedia")
        if (!noMedia.exists()) runCatching { noMedia.createNewFile() }
        return d
    }

    /** 递归扫一遍：视频全收，图片上限 800 张（防一个目录几万张把列表撑爆） */
    fun scan(context: Context, imageLimit: Int = 800): List<Entry> {
        val out = ArrayList<Entry>()
        var images = 0
        fun walk(f: File, depth: Int) {
            if (depth > 8) return
            val children = runCatching { f.listFiles() }.getOrNull() ?: return
            for (c in children) {
                if (c.isDirectory) {
                    walk(c, depth + 1)
                    continue
                }
                val name = c.name.lowercase()
                if (name.startsWith(".")) continue
                if (VIDEO_SUFFIX.any { name.endsWith(it) }) {
                    out.add(Entry(c, false, c.parentFile?.name ?: "保险箱"))
                } else if (IMAGE_SUFFIX.any { name.endsWith(it) } && images < imageLimit) {
                    images++
                    out.add(Entry(c, true, c.parentFile?.name ?: "保险箱"))
                }
            }
        }
        walk(dir(context), 0)
        return out
    }

    /** 「3 个视频 · 12 张图 · 1.4 GB」，用在菜单标题上 */
    fun summary(context: Context): String {
        val list = scan(context)
        val videos = list.count { !it.isImage }
        val images = list.count { it.isImage }
        if (list.isEmpty()) return "空的"
        val bytes = list.sumOf { runCatching { it.file.length() }.getOrDefault(0L) }
        return "$videos 个视频 · $images 张图 · ${sizeText(bytes)}"
    }

    fun totalBytes(context: Context): Long =
        scan(context, Int.MAX_VALUE).sumOf { runCatching { it.file.length() }.getOrDefault(0L) }

    fun sizeText(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format("%.1f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1L shl 20 -> String.format("%.0f MB", bytes / 1024.0 / 1024)
        else -> String.format("%.0f KB", bytes / 1024.0)
    }

    /**
     * 一条导入的结果：file 为 null 表示没导成；
     * expected 是源文件大小（拿不到给 -1），actual 是落地文件实际大小。
     * 两个都有值时就能对一下，避免「删了原件才发现只拷了一半」。
     */
    data class Imported(val file: File?, val expected: Long, val actual: Long) {
        val sizeOk: Boolean get() = expected <= 0L || (file != null && actual == expected)
    }

    /**
     * 拷一条进保险箱。
     * 重名不覆盖，自动加 (2)(3)；中途出错把半截文件删掉，别留垃圾。
     */
    fun importOne(
        context: Context,
        uri: Uri,
        onBytes: (Long) -> Unit = {}
    ): Imported {
        val expected = sourceSize(context, uri)
        val targetDir = dir(context)
        val rawName = displayName(context, uri)
        val safeName = rawName.replace('/', '_').replace('\\', '_').ifBlank { "video_${System.currentTimeMillis()}" }
        val dest = uniqueFile(targetDir, safeName)
        var copied = 0L
        return try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return Imported(null, expected, 0L)
            input.use { from ->
                dest.outputStream().use { to ->
                    val buf = ByteArray(1 shl 20)
                    while (true) {
                        val read = from.read(buf)
                        if (read <= 0) break
                        to.write(buf, 0, read)
                        copied += read
                        onBytes(copied)
                    }
                    to.flush()
                }
            }
            if (copied <= 0L) {
                dest.delete()
                Imported(null, expected, 0L)
            } else {
                Imported(dest, expected, runCatching { dest.length() }.getOrDefault(copied))
            }
        } catch (t: Throwable) {
            runCatching { dest.delete() }
            Imported(null, expected, 0L)
        }
    }

    /**
     * 源文件多大：先问 AssetFileDescriptor，问不到再查 OpenableColumns.SIZE。
     * 两边都不给（少数网盘 / 虚拟目录）就返回 -1，这种情况跳过大小校验。
     */
    fun sourceSize(context: Context, uri: Uri): Long {
        val byFd = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        }.getOrDefault(-1L)
        if (byFd > 0L) return byFd
        val byColumn = runCatching {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.SIZE), null, null, null
            )?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
            } ?: -1L
        }.getOrDefault(-1L)
        return if (byColumn > 0L) byColumn else -1L
    }

    /** 清空保险箱：只删里面我们认识的内容，.nomedia 留着 */
    fun clear(context: Context): Int {
        val root = dir(context)
        var removed = 0
        fun walk(f: File) {
            val children = runCatching { f.listFiles() }.getOrNull() ?: return
            for (c in children) {
                if (c.isDirectory) {
                    walk(c)
                    runCatching { c.delete() }
                } else if (c.name != ".nomedia") {
                    if (runCatching { c.delete() }.getOrDefault(false)) removed++
                }
            }
        }
        walk(root)
        return removed
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 2
        while (f.exists()) {
            f = File(dir, "$base($i)$ext")
            i++
        }
        return f
    }

    private fun displayName(context: Context, uri: Uri): String {
        if (uri.scheme == "content") {
            val name = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
                    }
            }.getOrNull()
            if (!name.isNullOrBlank()) return name
        }
        val segment = uri.lastPathSegment ?: return "video_${System.currentTimeMillis()}"
        return Uri.decode(segment).substringAfterLast('/')
    }
}
