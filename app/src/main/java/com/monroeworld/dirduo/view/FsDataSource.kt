package com.monroeworld.dirduo.view

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.monroeworld.dirduo.vfs.FileSystem
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream

/** Lets the player stream and seek in any DirDuo file system. */
@OptIn(UnstableApi::class)
class FsDataSource(private val fs: FileSystem) : BaseDataSource(true) {
    private var stream: InputStream? = null
    private var uri: Uri? = null
    private var left = 0L

    override fun open(spec: DataSpec): Long {
        uri = spec.uri
        transferInitializing(spec)
        val path = spec.uri.path!!
        val size = fs.stat(path)?.size ?: throw IOException("The file is gone")
        stream = BufferedInputStream(fs.read(path, spec.position), 128 * 1024)
        left = if (spec.length != C.LENGTH_UNSET.toLong()) spec.length else (size - spec.position).coerceAtLeast(0)
        transferStarted(spec)
        return left
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (left == 0L) return C.RESULT_END_OF_INPUT
        val n = stream!!.read(b, off, minOf(len.toLong(), left).toInt())
        if (n < 0) return C.RESULT_END_OF_INPUT
        left -= n
        bytesTransferred(n)
        return n
    }
    override fun getUri() = uri
    override fun close() { val s = stream ?: return; stream = null; try { s.close() } finally { transferEnded() } }
    class Factory(private val fs: FileSystem) : DataSource.Factory { override fun createDataSource() = FsDataSource(fs) }
}

fun mediaUri(path: String): Uri = Uri.Builder().scheme("dirduo").authority("f").path(path).build()
