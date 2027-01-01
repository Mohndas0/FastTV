package com.fasttv.app.fastlink

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.fasttv.app.util.FilenameSanitizer
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Android LocalMediaSource supporting both MediaStore `content://` URIs (via seekable
 * ParcelFileDescriptor + FileChannel) and direct filesystem [File] paths.
 */
class AndroidLocalMediaSource(
    context: Context,
    override val displayName: String,
    private val contentUri: Uri? = null,
    private val fallbackFile: File? = null
) : LocalMediaSource {
    private val resolver = context.applicationContext.contentResolver

    override val extension: String =
        FilenameSanitizer.extension(displayName)
            .ifBlank { fallbackFile?.let { FilenameSanitizer.extension(it.name) }.orEmpty() }

    override fun sizeBytes(): Long {
        if (contentUri != null) {
            try {
                resolver.openFileDescriptor(contentUri, "r")?.use { pfd ->
                    val stat = pfd.statSize
                    if (stat >= 0L) return stat
                    FileInputStream(pfd.fileDescriptor).use { fis ->
                        return fis.channel.size()
                    }
                }
            } catch (_: Exception) {
            }
        }
        val file = fallbackFile
        if (file != null && file.exists() && file.isFile) {
            return file.length()
        }
        return -1L
    }

    override fun openSeekable(): SeekableMediaStream? {
        if (contentUri != null) {
            val pfd: ParcelFileDescriptor? = try {
                resolver.openFileDescriptor(contentUri, "r")
            } catch (_: Exception) {
                null
            }
            if (pfd != null) {
                try {
                    val fis = FileInputStream(pfd.fileDescriptor)
                    val channel = fis.channel
                    val totalSize = pfd.statSize.takeIf { it >= 0L } ?: channel.size()
                    return object : SeekableMediaStream {
                        override val sizeBytes: Long = totalSize

                        override fun seek(position: Long) {
                            channel.position(position)
                        }

                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            return channel.read(ByteBuffer.wrap(buffer, offset, length))
                        }

                        override fun close() {
                            try {
                                fis.close()
                            } catch (_: Exception) {
                            } finally {
                                try {
                                    pfd.close()
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    try {
                        pfd.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        val file = fallbackFile ?: return null
        if (!file.exists() || !file.isFile || !file.canRead()) return null
        val raf = RandomAccessFile(file, "r")
        val len = raf.length()
        return object : SeekableMediaStream {
            override val sizeBytes: Long = len
            override fun seek(position: Long) = raf.seek(position)
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = raf.read(buffer, offset, length)
            override fun close() = raf.close()
        }
    }

    override fun openInputStream(): InputStream? {
        if (contentUri != null) {
            try {
                resolver.openInputStream(contentUri)?.let { return it }
            } catch (_: Exception) {
            }
        }
        val file = fallbackFile ?: return null
        if (!file.exists() || !file.isFile || !file.canRead()) return null
        return FileInputStream(file)
    }
}
