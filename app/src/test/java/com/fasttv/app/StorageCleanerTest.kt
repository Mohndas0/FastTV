package com.fasttv.app

import com.fasttv.app.data.model.CleanerItemCategory
import com.fasttv.app.storage.StorageCleaner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StorageCleanerTest {
    private lateinit var rootDir: File

    @Before
    fun setup() {
        rootDir = Files.createTempDirectory("storage_cleaner_test").toFile()
    }

    @After
    fun teardown() {
        rootDir.deleteRecursively()
    }

    @Test
    fun testLargestFilesSortedDescending() {
        File(rootDir, "small.mp4").writeBytes(ByteArray(100))
        File(rootDir, "large.mkv").writeBytes(ByteArray(5000))
        File(rootDir, "medium.mp4").writeBytes(ByteArray(1200))

        val largest = StorageCleaner.scanLargestFiles(listOf(rootDir))
        assertEquals(3, largest.size)
        assertEquals("large.mkv", largest[0].name)
        assertEquals("medium.mp4", largest[1].name)
        assertEquals("small.mp4", largest[2].name)
    }

    @Test
    fun testPairedDeletionRemovesVideoAndMatchingSubtitles() {
        val movie = File(rootDir, "Movie.mkv").apply { writeBytes(ByteArray(2000)) }
        val srt = File(rootDir, "Movie.srt").apply { writeBytes(ByteArray(300)) }
        val vtt = File(rootDir, "Movie.vtt").apply { writeBytes(ByteArray(200)) }
        val otherSub = File(rootDir, "Other.srt").apply { writeBytes(ByteArray(150)) }

        val result = StorageCleaner.deleteFileWithPairedSubtitles(movie)
        assertTrue(result.success)
        assertEquals(2500L, result.freedBytes)
        assertFalse(movie.exists())
        assertFalse(srt.exists())
        assertFalse(vtt.exists())
        assertTrue("Unrelated subtitle must remain intact", otherSub.exists())
    }

    @Test
    fun testJunkAndOrphanSubtitleDetection() {
        // Video with matching subtitle (NOT orphan)
        File(rootDir, "FilmA.mp4").writeBytes(ByteArray(1000))
        File(rootDir, "FilmA.srt").writeBytes(ByteArray(100))

        // Orphaned subtitle (video deleted)
        File(rootDir, "DeletedFilm.srt").writeBytes(ByteArray(250))

        // Archives, APK, partial, and leftover HLS temp dir
        File(rootDir, "subs.zip").writeBytes(ByteArray(400))
        File(rootDir, "installer.apk").writeBytes(ByteArray(800))
        File(rootDir, "broken.part").writeBytes(ByteArray(600))
        val hlsTemp = File(rootDir, ".fasttv_hls_abc123").apply { mkdirs() }
        File(hlsTemp, "seg0.bin").writeBytes(ByteArray(500))

        val junk = StorageCleaner.scanJunkAndArchives(listOf(rootDir))
        val names = junk.map { it.name }.toSet()

        assertTrue(names.contains("DeletedFilm.srt"))
        assertTrue(names.contains("subs.zip"))
        assertTrue(names.contains("installer.apk"))
        assertTrue(names.contains("broken.part"))
        assertTrue(names.contains(".fasttv_hls_abc123"))
        assertFalse("Matched subtitle must not be flagged as junk", names.contains("FilmA.srt"))
        assertFalse("Video file must not be flagged as junk", names.contains("FilmA.mp4"))

        val orphan = junk.first { it.name == "DeletedFilm.srt" }
        assertEquals(CleanerItemCategory.ORPHAN_SUBTITLE, orphan.category)
    }
}
