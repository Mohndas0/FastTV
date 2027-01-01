package com.fasttv.app.fastlink

import com.fasttv.app.util.FilenameSanitizer
import com.fasttv.app.util.LocalVideoLaunchPlanner
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale

sealed class ByteRangeParseResult {
    data object FullContent : ByteRangeParseResult()
    data class Partial(val start: Long, val end: Long) : ByteRangeParseResult() {
        val length: Long
            get() = end - start + 1L
    }
    data object Unsatisfiable : ByteRangeParseResult()
}

/**
 * Pure-JVM 64-bit HTTP Range parser & loopback local-media helper.
 * Supports >4 GB video files using 64-bit Long arithmetic.
 */
object LocalMediaHttpHelper {
    const val STREAM_CHUNK_BYTES = 256 * 1024 // 256 KiB

    /**
     * Parses an HTTP `Range` header against a 64-bit [totalSize].
     * Supports:
     * - Absent/blank header -> [ByteRangeParseResult.FullContent]
     * - `bytes=start-` (open-ended, required by Nova/VLC/ExoPlayer)
     * - `bytes=start-end` (closed range, clamping end to totalSize - 1)
     * - `bytes=-N` (suffix range of last N bytes)
     * - Invalid or out-of-bounds range -> [ByteRangeParseResult.Unsatisfiable] (416)
     */
    fun parseRangeHeader(rangeHeader: String?, totalSize: Long): ByteRangeParseResult {
        val raw = rangeHeader?.trim()
        if (raw.isNullOrEmpty()) return ByteRangeParseResult.FullContent
        if (totalSize <= 0L) return ByteRangeParseResult.Unsatisfiable
        if (!raw.startsWith("bytes=", ignoreCase = true)) {
            return ByteRangeParseResult.Unsatisfiable
        }

        val spec = raw.substring(6).trim()
        if (spec.isEmpty() || spec.contains(',')) {
            return ByteRangeParseResult.Unsatisfiable
        }

        val dashIdx = spec.indexOf('-')
        if (dashIdx < 0) return ByteRangeParseResult.Unsatisfiable

        val startPart = spec.substring(0, dashIdx).trim()
        val endPart = spec.substring(dashIdx + 1).trim()

        // Suffix range: bytes=-N
        if (startPart.isEmpty()) {
            val suffixLen = endPart.toLongOrNull() ?: return ByteRangeParseResult.Unsatisfiable
            if (suffixLen <= 0L) return ByteRangeParseResult.Unsatisfiable
            val start = (totalSize - suffixLen).coerceAtLeast(0L)
            return ByteRangeParseResult.Partial(start = start, end = totalSize - 1L)
        }

        val start = startPart.toLongOrNull() ?: return ByteRangeParseResult.Unsatisfiable
        if (start < 0L || start >= totalSize) {
            return ByteRangeParseResult.Unsatisfiable
        }

        // Open-ended range: bytes=start-
        if (endPart.isEmpty()) {
            return ByteRangeParseResult.Partial(start = start, end = totalSize - 1L)
        }

        // Closed range: bytes=start-end
        val parsedEnd = endPart.toLongOrNull() ?: return ByteRangeParseResult.Unsatisfiable
        if (parsedEnd < start) {
            return ByteRangeParseResult.Unsatisfiable
        }
        val clampedEnd = parsedEnd.coerceAtMost(totalSize - 1L)
        return ByteRangeParseResult.Partial(start = start, end = clampedEnd)
    }

    /**
     * Deterministic stable ID derived from the file's normalized display name so Nova Player
     * preserves playback resume position across sessions and restarts.
     */
    fun computeStableVideoId(displayName: String): String {
        val normalized = displayName.trim().lowercase(Locale.ROOT)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun subtitleContentType(fileNameOrExt: String): String {
        val ext = if (fileNameOrExt.contains('.')) {
            FilenameSanitizer.extension(fileNameOrExt)
        } else {
            fileNameOrExt.trim().trimStart('.').lowercase(Locale.ROOT)
        }
        return when (ext) {
            "srt" -> "application/x-subrip; charset=utf-8"
            "vtt" -> "text/vtt; charset=utf-8"
            "ass", "ssa" -> "text/plain; charset=utf-8"
            else -> "application/x-subrip; charset=utf-8"
        }
    }

    fun videoContentType(fileNameOrExt: String): String {
        val candidate = if (fileNameOrExt.contains('.')) fileNameOrExt else "video.$fileNameOrExt"
        val resolved = LocalVideoLaunchPlanner.resolveVideoMimeType(candidate)
        return if (resolved == "video/*") "application/octet-stream" else resolved
    }

    fun sanitizeUrlExtension(ext: String, fallback: String): String {
        val clean = ext.trim().trimStart('.').lowercase(Locale.ROOT)
            .filter { it in 'a'..'z' || it in '0'..'9' }
        return clean.ifEmpty { fallback }
    }
}

interface SeekableMediaStream : Closeable {
    val sizeBytes: Long
    fun seek(position: Long)
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
}

interface LocalMediaSource {
    val displayName: String
    val extension: String
    fun sizeBytes(): Long
    fun openSeekable(): SeekableMediaStream?
    fun openInputStream(): InputStream?
}

class FileLocalMediaSource(
    private val file: File,
    override val displayName: String = file.name
) : LocalMediaSource {
    override val extension: String =
        FilenameSanitizer.extension(displayName).ifBlank { FilenameSanitizer.extension(file.name) }

    override fun sizeBytes(): Long = if (file.exists() && file.isFile) file.length() else -1L

    override fun openSeekable(): SeekableMediaStream? {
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
        if (!file.exists() || !file.isFile || !file.canRead()) return null
        return FileInputStream(file)
    }
}
