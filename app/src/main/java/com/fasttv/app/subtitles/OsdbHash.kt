package com.fasttv.app.subtitles

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Computes the exact 64-bit OpenSubtitles (OSDB) movie hash.
 * Algorithm:
 * - Return null if the file does not exist or is smaller than 65,536 bytes.
 * - Initialize hash = fileSize.
 * - Add the first 65,536 bytes interpreted as little-endian 64-bit integers.
 * - Add the last 65,536 bytes interpreted as little-endian 64-bit integers.
 * - Format as 16-character lowercase hexadecimal.
 */
object OsdbHash {
    const val HASH_CHUNK_SIZE: Int = 65536

    fun compute(file: File): String? {
        if (!file.exists() || !file.isFile) return null
        val fileSize = file.length()
        if (fileSize < HASH_CHUNK_SIZE.toLong()) return null

        return try {
            var hash = fileSize
            val headBytes = ByteArray(HASH_CHUNK_SIZE)
            val tailBytes = ByteArray(HASH_CHUNK_SIZE)

            RandomAccessFile(file, "r").use { raf ->
                raf.readFully(headBytes)
                raf.seek(fileSize - HASH_CHUNK_SIZE.toLong())
                raf.readFully(tailBytes)
            }

            hash += sumLittleEndianLongs(headBytes)
            hash += sumLittleEndianLongs(tailBytes)
            String.format(Locale.US, "%016x", hash)
        } catch (_: Exception) {
            null
        }
    }

    private fun sumLittleEndianLongs(bytes: ByteArray): Long {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var sum = 0L
        val longCount = bytes.size / 8
        for (i in 0 until longCount) {
            sum += buf.getLong()
        }
        return sum
    }
}
