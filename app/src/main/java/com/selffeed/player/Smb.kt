package com.selffeed.player

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.util.Base64
import android.webkit.MimeTypeMap
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import jcifs.smb.SmbRandomAccessFile
import java.io.InputStream
import java.util.Properties

/**
 * SMB（Windows 共享 / NAS）直连。
 *
 * 只存「服务器（地址 + 共享名 + 账号密码）」这一层，文件本身不落地：
 * 文件夹扫描出来的是 smb:// 开头的 Uri，播放器用 SmbDataSource 边读边播，
 * 图片、缩略图各自按需开流，所以跟本地目录一样进池、进收藏、记进度。
 *
 * 地址形如 smb://192.168.1.2:445/Media/Movies/a.mp4，端口默认 445 时省略。
 *
 * 只读约束：这里只允许 list / length / openInputStream / openRandom("r") 这类读操作，
 * 不提供 delete、rename、mkdir、getOutputStream，App 不会删除、改名或上传 NAS 文件。
 */
object Smb {

    data class Server(
        val host: String,
        val port: Int,
        val share: String,
        val user: String,
        val password: String
    ) {
        val key: String get() = keyOf(host, port)
        val root: Uri get() = buildUri(host, port, listOf(share))
    }

    data class Entry(val name: String, val isDir: Boolean, val uri: Uri, val size: Long)

    private const val PREF = "feed_player_smb"
    private const val KEY_SERVERS = "servers"
    private const val KEY_LAST = "last_input"

    private val contexts = HashMap<String, CIFSContext>()
    private val lock = Any()

    // ---------- 服务器清单（密码只存这台手机） ----------

    fun servers(context: Context): List<Server> {
        val raw = prefs(context).getString(KEY_SERVERS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').mapNotNull { decodeServer(it) }
    }

    /** 上一次填过的地址 / 共享名 / 账号密码：新增网络位置时自动带出来 */
    fun lastUsed(context: Context): Server? =
        decodeServer(prefs(context).getString(KEY_LAST, "").orEmpty())
            ?: servers(context).lastOrNull()

    fun saveServers(context: Context, list: List<Server>) {
        val text = list.joinToString("\n") { encodeServer(it) }
        prefs(context).edit().putString(KEY_SERVERS, text).apply()
        synchronized(lock) { contexts.clear() }
    }

    fun upsertServer(context: Context, server: Server) {
        val list = servers(context).filterNot { it.key == server.key && it.share == server.share }.toMutableList()
        list.add(server)
        saveServers(context, list)
        rememberLast(context, server)
    }

    private fun rememberLast(context: Context, server: Server) {
        prefs(context).edit().putString(KEY_LAST, encodeServer(server)).apply()
    }

    private fun encodeServer(s: Server): String = listOf(
        s.host,
        s.port.toString(),
        s.share,
        s.user,
        Base64.encodeToString(s.password.toByteArray(), Base64.NO_WRAP)
    ).joinToString("\t")

    private fun decodeServer(line: String): Server? {
        if (line.isBlank()) return null
        val parts = line.split('\t')
        if (parts.size < 5) return null
        return runCatching {
            Server(
                host = parts[0],
                port = parts[1].toIntOrNull() ?: 445,
                share = parts[2],
                user = parts[3],
                password = String(Base64.decode(parts[4], Base64.NO_WRAP))
            )
        }.getOrNull()
    }

    fun removeServer(context: Context, server: Server) {
        saveServers(context, servers(context).filterNot { it.key == server.key && it.share == server.share })
        synchronized(lock) { contexts.remove(server.key) }
    }

    fun serverFor(context: Context, host: String, port: Int): Server? =
        servers(context).firstOrNull { it.host.equals(host, true) && it.port == port }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun keyOf(host: String, port: Int) = host.lowercase() + ":" + port

    // ---------- Uri ----------

    fun buildUri(host: String, port: Int, segments: List<String>): Uri {
        val builder = Uri.Builder().scheme("smb")
        builder.encodedAuthority(if (port == 445 || port <= 0) host else "$host:$port")
        segments.forEach { builder.appendPath(it) }
        return builder.build()
    }

    fun hostOf(uri: Uri): String = uri.host.orEmpty()

    fun portOf(uri: Uri): Int = if (uri.port > 0) uri.port else 445

    /** 显示用：host/share/目录… */
    fun display(uri: Uri): String {
        val path = uri.pathSegments.joinToString("/")
        return hostOf(uri) + "/" + path
    }

    /** 共享根（smb://host/share）不能再往上 */
    fun parent(uri: Uri): Uri? {
        val segs = uri.pathSegments
        if (segs.size <= 1) return null
        return buildUri(hostOf(uri), portOf(uri), segs.dropLast(1))
    }

    // ---------- 连接 ----------

    private fun contextFor(context: Context, host: String, port: Int): CIFSContext {
        val key = keyOf(host, port)
        synchronized(lock) {
            contexts[key]?.let { return it }
        }
        val server = serverFor(context, host, port)
        val props = Properties().apply {
            // 老的 Windows 共享只认 SMB1，新 NAS 走 SMB2/3，这里一路放开
            setProperty("jcifs.smb.client.minVersion", "SMB1")
            setProperty("jcifs.smb.client.maxVersion", "SMB311")
            setProperty("jcifs.smb.client.connTimeout", "8000")
            setProperty("jcifs.smb.client.responseTimeout", "15000")
            setProperty("jcifs.smb.client.soTimeout", "20000")
            setProperty("jcifs.smb.client.dfs.disabled", "true")
            setProperty("jcifs.resolveOrder", "DNS")
        }
        val base = BaseContext(PropertyConfiguration(props))
        val ctx = if (server == null || (server.user.isBlank() && server.password.isEmpty())) {
            // 没填账号密码：先按匿名/访客连，NAS 的公开共享一般就吃这一套
            base.withAnonymousCredentials()
        } else {
            base.withCredentials(
                NtlmPasswordAuthenticator("", server.user, server.password)
            )
        }
        synchronized(lock) {
            contexts[key] = ctx
        }
        return ctx
    }

    private fun smbUrl(uri: Uri): String {
        val host = hostOf(uri)
        val port = portOf(uri)
        // jcifs 不会把 %E4%B8%AD 这种百分号编码还原，中文/空格必须原样给它；
        // Uri 里存的是编码后的，pathSegments 拿到的已经是解码后的名字。
        val path = uri.pathSegments.joinToString("/")
        return "smb://$host:$port/$path"
    }

    private fun file(context: Context, uri: Uri, dir: Boolean): SmbFile {
        val base = smbUrl(uri)
        val url = if (dir && !base.endsWith("/")) "$base/" else base
        return SmbFile(url, contextFor(context, hostOf(uri), portOf(uri)))
    }

    fun exists(context: Context, uri: Uri): Boolean =
        runCatching { file(context, uri, false).exists() }.getOrDefault(false)

    fun isDirectory(context: Context, uri: Uri): Boolean =
        runCatching { file(context, uri, false).isDirectory }.getOrDefault(false)

    fun length(context: Context, uri: Uri): Long =
        runCatching { file(context, uri, false).length() }.getOrDefault(0L)

    /** 列一层目录：先文件夹后文件，各自按名字排 */
    fun list(context: Context, dir: Uri): List<Entry> {
        val children = file(context, dir, true).listFiles()
        val out = ArrayList<Entry>(children.size)
        children.forEach { child ->
            val name = child.name.trimEnd('/')
            if (name.isBlank() || name == "." || name == "..") return@forEach
            val isDir = child.isDirectory
            out.add(
                Entry(
                    name = name,
                    isDir = isDir,
                    uri = dir.buildUpon().appendPath(name).build(),
                    size = if (isDir) 0L else runCatching { child.length() }.getOrDefault(0L)
                )
            )
        }
        out.sortWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
        return out
    }

    fun openStream(context: Context, uri: Uri): InputStream =
        file(context, uri, false).openInputStream()

    fun openRandom(context: Context, uri: Uri): SmbRandomAccessFile =
        SmbRandomAccessFile(file(context, uri, false), "r")

    // ---------- 类型 ----------

    private val VIDEO_EXT = setOf(
        "mp4", "m4v", "mkv", "webm", "avi", "mov", "wmv", "flv", "ts", "m2ts",
        "mpg", "mpeg", "3gp", "rmvb", "rm", "asf", "ogv", "vob"
    )
    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif")

    fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

    fun mimeOf(name: String): String {
        val ext = extOf(name)
        if (ext.isEmpty()) return "application/octet-stream"
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        return when (ext) {
            "mkv" -> "video/x-matroska"
            "avi" -> "video/x-msvideo"
            "ts", "m2ts" -> "video/mp2t"
            "rmvb", "rm" -> "video/vnd.rn-realvideo"
            "flv" -> "video/x-flv"
            "wmv" -> "video/x-ms-wmv"
            "heic", "heif" -> "image/heif"
            "avif" -> "image/avif"
            else -> when {
                ext in VIDEO_EXT -> "video/*"
                ext in IMAGE_EXT -> "image/*"
                else -> "application/octet-stream"
            }
        }
    }

    fun isMedia(name: String): Boolean {
        val ext = extOf(name)
        return ext in VIDEO_EXT || ext in IMAGE_EXT
    }

    fun isImage(name: String) = extOf(name) in IMAGE_EXT
}

/**
 * 扫 SMB 目录，产出和本地目录一样的 VideoRepo.TreeEntry，交给同一个池子/列表。
 */
object SmbRepo {

    fun scan(
        context: Context,
        root: Uri,
        imageLimit: Int = 800
    ): VideoRepo.TreeScan {
        val out = ArrayList<VideoRepo.TreeEntry>()
        val issues = ArrayList<VideoRepo.TreeIssue>()
        val imageCount = intArrayOf(0)
        val visited = HashSet<String>()
        walk(context, root, 0, out, imageLimit, imageCount, visited, issues)
        return VideoRepo.TreeScan(out, issues)
    }

    fun listMixed(
        context: Context,
        root: Uri,
        imageLimit: Int = 800
    ): List<VideoRepo.TreeEntry> = scan(context, root, imageLimit).entries

    /** 连不上时给一句人话：优先取最里层原因（Connection refused / Logon failure…） */
    fun reason(t: Throwable): String {
        var e: Throwable = t
        while (true) {
            val next = e.cause ?: break
            if (next === e) break
            e = next
        }
        return e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }

    private fun walk(
        context: Context,
        dir: Uri,
        depth: Int,
        out: MutableList<VideoRepo.TreeEntry>,
        imageLimit: Int,
        imageCount: IntArray,
        visited: MutableSet<String>,
        issues: MutableList<VideoRepo.TreeIssue>
    ) {
        if (depth > 8) return
        if (!visited.add(dir.toString())) return
        val entries = try {
            Smb.list(context, dir)
        } catch (t: Throwable) {
            if (issues.size < 5) {
                issues.add(VideoRepo.TreeIssue(dir, reason(t)))
            }
            return
        }
        val dirName = dir.pathSegments.lastOrNull().orEmpty()
        entries.forEach { entry ->
            if (entry.isDir) {
                walk(context, entry.uri, depth + 1, out, imageLimit, imageCount, visited, issues)
                return@forEach
            }
            val mime = Smb.mimeOf(entry.name)
            when {
                mime.startsWith("video/") ->
                    out.add(VideoRepo.TreeEntry(entry.name, entry.uri, mime, dirName))
                mime.startsWith("image/") && imageCount[0] < imageLimit -> {
                    imageCount[0]++
                    out.add(VideoRepo.TreeEntry(entry.name, entry.uri, mime, dirName))
                }
            }
        }
    }
}

/**
 * 给 MediaMetadataRetriever 用的桥梁：它要随机读，SMB 的流不能 seek，
 * 所以用 SmbRandomAccessFile 现开现读，取一帧就关。
 */
class SmbMediaDataSource(
    private val context: Context,
    private val uri: Uri
) : MediaDataSource() {

    private var file: SmbRandomAccessFile? = runCatching { Smb.openRandom(context, uri) }.getOrNull()
    private val total: Long = runCatching { file?.length() ?: -1L }.getOrDefault(-1L)

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        val f = file ?: return -1
        return runCatching {
            f.seek(position)
            f.read(buffer, offset, size)
        }.getOrDefault(-1)
    }

    override fun getSize(): Long = total

    override fun close() {
        runCatching { file?.close() }
        file = null
    }
}
