package com.selffeed.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import jcifs.smb.SmbRandomAccessFile
import java.io.IOException

/**
 * Media3 的 SMB 数据源：ExoPlayer 拖进度、回看都靠 SmbRandomAccessFile 里真正的 seek，
 * 不会像管道那样一 seek 就得重新拉整段。
 *
 * 其余协议（file/content/http…）不归它管，DefaultDataSource 会先接走。
 */
@UnstableApi
class SmbDataSource(private val context: Context) : BaseDataSource(true) {

    private var file: SmbRandomAccessFile? = null
    private var uri: Uri? = null
    private var remaining: Long = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val f = Smb.openRandom(context, dataSpec.uri)
        val total = f.length()
        if (dataSpec.position > total) {
            runCatching { f.close() }
            throw IOException("SMB 位置超出文件长度")
        }
        f.seek(dataSpec.position)
        file = f
        uri = dataSpec.uri
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            total - dataSpec.position
        }
        if (remaining < 0L) remaining = 0L
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val f = file ?: return C.RESULT_END_OF_INPUT
        val want = minOf(length.toLong(), remaining).toInt()
        val read = f.read(buffer, offset, want)
        if (read <= 0) return C.RESULT_END_OF_INPUT
        remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        runCatching { file?.close() }
        file = null
        uri = null
        remaining = 0L
        transferEnded()
    }
}
