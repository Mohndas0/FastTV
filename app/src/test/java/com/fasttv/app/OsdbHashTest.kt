package com.fasttv.app

import com.fasttv.app.subtitles.OsdbHash
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Locale

class OsdbHashTest {
    private lateinit var tempDir: File

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("osdb_hash_test").toFile()
    }

    @After
    fun teardown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun testReturnsNullForMissingOrSmallFile() {
        assertNull(OsdbHash.compute(File(tempDir, "does_not_exist.mkv")))

        val small = File(tempDir, "tiny.mkv").apply {
            writeBytes(ByteArray(65535) { 1 })
        }
        assertNull(OsdbHash.compute(small))
    }

    @Test
    fun testExact64BitLittleEndianHash() {
        val totalSize = 200_000
        val data = ByteArray(totalSize) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val file = File(tempDir, "movie.mkv").apply { writeBytes(data) }

        // Independent reference calculation matching the exact OpenSubtitles spec
        var expected = totalSize.toLong()
        val head = ByteBuffer.wrap(data, 0, 65536).order(ByteOrder.LITTLE_ENDIAN)
        repeat(65536 / 8) { expected += head.getLong() }
        val tail = ByteBuffer.wrap(data, totalSize - 65536, 65536).order(ByteOrder.LITTLE_ENDIAN)
        repeat(65536 / 8) { expected += tail.getLong() }
        val expectedHex = String.format(Locale.US, "%016x", expected)

        val actual = OsdbHash.compute(file)
        assertEquals(expectedHex, actual)
        assertEquals(16, actual?.length)
    }

    @Test
    fun testExactBoundary65536Bytes() {
        val data = ByteArray(65536) { 0x01 }
        val file = File(tempDir, "exact64k.mp4").apply { writeBytes(data) }

        val chunkLong = 0x0101010101010101L
        val expected = 65536L + 2L * (8192L * chunkLong)
        assertEquals(String.format(Locale.US, "%016x", expected), OsdbHash.compute(file))
    }
}
