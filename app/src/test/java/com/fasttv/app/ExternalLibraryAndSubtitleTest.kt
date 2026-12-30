package com.fasttv.app

import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.storage.LibraryVideoScanner
import com.fasttv.app.storage.MediaStoreVideoEntry
import com.fasttv.app.storage.StorageCleaner
import com.fasttv.app.subtitles.DownloadedSubtitlePayload
import com.fasttv.app.subtitles.FastSubEngine
import com.fasttv.app.subtitles.MediaFilenameParser
import com.fasttv.app.subtitles.SubtitleProcessor
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ExternalLibraryAndSubtitleTest {
    private lateinit var tempRoot: File
    private lateinit var managedDir: File
    private lateinit var managedSubsDir: File
    private lateinit var downloadDir: File
    private lateinit var downloadsDir: File
    private lateinit var moviesDir: File
    private lateinit var videoDir: File
    private lateinit var dcimDir: File
    private lateinit var usbDir: File

    @Before
    fun setup() {
        tempRoot = Files.createTempDirectory("fasttv_ext_lib_test").toFile()
        managedDir = File(tempRoot, "FastTV").apply { mkdirs() }
        managedSubsDir = File(tempRoot, "subtitles").apply { mkdirs() }
        downloadDir = File(tempRoot, "Download").apply { mkdirs() }
        downloadsDir = File(tempRoot, "Downloads").apply { mkdirs() }
        moviesDir = File(tempRoot, "Movies").apply { mkdirs() }
        videoDir = File(tempRoot, "Video").apply { mkdirs() }
        dcimDir = File(tempRoot, "DCIM").apply { mkdirs() }
        usbDir = File(tempRoot, "usb_drive").apply { mkdirs() }
    }

    @After
    fun teardown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun testScanAndDeduplicateAcrossAllSources() {
        val managedMovie = File(managedDir, "FastMovie.mp4").apply { writeBytes(ByteArray(1000)) }
        val dlMovie = File(downloadDir, "FromDownload.mkv").apply { writeBytes(ByteArray(2000)) }
        val dlsMovie = File(downloadsDir, "FromDownloads.mp4").apply { writeBytes(ByteArray(2100)) }
        val movMovie = File(moviesDir, "FromMovies.mp4").apply { writeBytes(ByteArray(3000)) }
        val vidMovie = File(videoDir, "FromVideo.mkv").apply { writeBytes(ByteArray(3100)) }
        val dcimMovie = File(dcimDir, "Clip.mp4").apply { writeBytes(ByteArray(4000)) }
        val usbMovie = File(usbDir, "UsbFilm.mkv").apply { writeBytes(ByteArray(5000)) }

        // Duplicate of FastMovie with identical name + size in Download folder
        File(downloadDir, "FastMovie.mp4").apply { writeBytes(ByteArray(1000)) }

        // MediaStore entry duplicating FromDownload by canonical path + a unique MediaStore item
        val mediaStoreEntries = listOf(
            MediaStoreVideoEntry(
                name = dlMovie.name,
                path = dlMovie.absolutePath,
                sizeBytes = dlMovie.length(),
                lastModified = dlMovie.lastModified(),
                relativePath = "Download/",
                contentUri = "content://media/external/video/media/1"
            ),
            MediaStoreVideoEntry(
                name = "ManagedCopy.mp4",
                path = managedMovie.absolutePath,
                sizeBytes = managedMovie.length(),
                lastModified = managedMovie.lastModified(),
                relativePath = "Movies/FastTV/",
                contentUri = "content://media/external/video/media/2"
            )
        )

        val items = LibraryVideoScanner.scanAndDeduplicate(
            managedDirs = listOf(managedDir),
            mediaStoreEntries = mediaStoreEntries,
            publicDirs = listOf(downloadDir, downloadsDir, moviesDir, videoDir, dcimDir),
            usbRootDirs = listOf(usbDir),
            managedSubtitlesDir = managedSubsDir
        )

        // 7 unique videos (duplicate FastMovie.mp4 & duplicate FromDownload.mkv removed)
        assertEquals(7, items.size)

        val byName = items.associateBy { it.name }

        // Managed item wins deduplication and stays non-external with null sourceTag
        val managed = byName.getValue("FastMovie.mp4")
        assertFalse(managed.isExternal)
        assertNull(managed.sourceTag)
        assertEquals(managedMovie.canonicalPath, File(managed.path).canonicalPath)

        // External items carry proper tags
        assertTrue(byName.getValue("FromDownload.mkv").isExternal)
        assertEquals("Download", byName.getValue("FromDownload.mkv").sourceTag)
        assertEquals("Download", byName.getValue("FromDownloads.mp4").sourceTag)
        assertEquals("Movies", byName.getValue("FromMovies.mp4").sourceTag)
        assertEquals("Video", byName.getValue("FromVideo.mkv").sourceTag)
        assertEquals("DCIM", byName.getValue("Clip.mp4").sourceTag)
        assertEquals("USB", byName.getValue("UsbFilm.mkv").sourceTag)

        // Source tag classification for Android /storage/<usb-uuid>/ paths
        assertEquals(
            "USB",
            LibraryVideoScanner.classifySourceTag(
                path = "/storage/1234-ABCD/Movies/Film.mkv",
                relativePath = "Movies/",
                managedCanonicalDirs = setOf("/storage/emulated/0/Android/data/com.fasttv.app/files/Movies/FastTV"),
                primaryExternalRootPath = "/storage/emulated/0"
            )
        )
        // Confirm usbMovie path is valid and present
        assertEquals(usbMovie.absolutePath, byName.getValue("UsbFilm.mkv").path)
        assertEquals(movMovie.absolutePath, byName.getValue("FromMovies.mp4").path)
        assertEquals(vidMovie.absolutePath, byName.getValue("FromVideo.mkv").path)
        assertEquals(dcimMovie.absolutePath, byName.getValue("Clip.mp4").path)
        assertEquals(dlsMovie.absolutePath, byName.getValue("FromDownloads.mp4").path)
    }

    @Test
    fun testCleanerStrictlyScopedToManagedDir() {
        val managedVideo = File(managedDir, "Own.mp4").apply { writeBytes(ByteArray(500)) }
        val externalVideo = File(downloadDir, "UserPrivate.mp4").apply { writeBytes(ByteArray(50_000)) }
        val externalArchive = File(downloadDir, "UserDocs.zip").apply { writeBytes(ByteArray(20_000)) }
        val mappedSub = SubtitleProcessor.mappedSubtitleFile(externalVideo, managedSubsDir).apply {
            writeText("1\n00:00:01,000 --> 00:00:02,000\nمرحباً\n")
        }

        val largest = StorageCleaner.scanLargestFiles(listOf(managedDir))
        val junk = StorageCleaner.scanJunkAndArchives(listOf(managedDir))

        assertEquals(listOf(managedVideo.name), largest.map { it.name })
        assertTrue(junk.isEmpty())
        assertTrue(externalVideo.exists())
        assertTrue(externalArchive.exists())
        assertTrue(mappedSub.exists())
    }

    @Test
    fun testSubtitleSaveWritesSidecarWhenWritable() = runTest {
        val video = File(moviesDir, "Dune.2024.mp4").apply { writeBytes(ByteArray(128)) }
        val engine = FastSubEngine(
            settingsProvider = { AppSettings(rtlPunctuationFix = false) },
            fallbackSubtitlesDir = managedSubsDir,
            sidecarWritableCheck = { true }
        )
        val payload = DownloadedSubtitlePayload(
            bytes = "1\n00:00:01,000 --> 00:00:03,000\nمرحبا بالعالم\n".toByteArray(Charsets.UTF_8),
            fileName = "dune.srt"
        )
        val query = MediaFilenameParser.parse(video.name)

        val result = engine.saveCandidateToVideo(payload, video, query)
        assertTrue(result is com.fasttv.app.subtitles.ArchiveExtractionResult.SingleExtracted)
        val saved = (result as com.fasttv.app.subtitles.ArchiveExtractionResult.SingleExtracted).file
        assertEquals(moviesDir.canonicalPath, saved.parentFile?.canonicalPath)
        assertEquals("Dune.2024.srt", saved.name)
        assertEquals(saved.canonicalPath, SubtitleProcessor.findMatchingSubtitle(video, managedSubsDir)?.canonicalPath)
    }

    @Test
    fun testSubtitleSaveFallsBackToManagedDirWhenScopedStorageDeniesWrite() = runTest {
        val video = File(downloadDir, "External.Film.2025.mkv").apply { writeBytes(ByteArray(128)) }
        val localSub = File(tempRoot, "sample.srt").apply {
            writeText("1\n00:00:01,000 --> 00:00:03,000\nترجمة خارجية\n")
        }
        val engine = FastSubEngine(
            settingsProvider = { AppSettings(rtlPunctuationFix = false) },
            fallbackSubtitlesDir = managedSubsDir,
            sidecarWritableCheck = { false }
        )

        val hookResult = engine.attachLocalSubtitle(video, localSub)
        assertTrue(hookResult.success)
        assertNotNull(hookResult.subtitleFile)
        val saved = hookResult.subtitleFile!!

        // Saved inside managed subtitles dir, NOT next to the read-only external video
        assertEquals(managedSubsDir.canonicalPath, saved.parentFile?.canonicalPath)
        assertFalse(File(downloadDir, "External.Film.2025.srt").exists())

        // Deterministic mapping resolves it on library scan & playback
        val resolved = SubtitleProcessor.findMatchingSubtitle(video, managedSubsDir)
        assertNotNull(resolved)
        assertEquals(saved.canonicalPath, resolved!!.canonicalPath)

        // targetSrtFileForVideo (used by AI translation) also maps to managed dir
        assertEquals(
            saved.canonicalPath,
            engine.targetSrtFileForVideo(video).canonicalPath
        )

        // pairExistingSubtitleToVideo also respects fallback
        val paired = SubtitleProcessor.pairExistingSubtitleToVideo(
            subtitleFile = localSub,
            videoFile = video,
            applyRtlFix = false,
            fallbackSubtitlesDir = managedSubsDir,
            sidecarWritableCheck = { false }
        )
        assertNotNull(paired)
        assertEquals(managedSubsDir.canonicalPath, paired!!.parentFile?.canonicalPath)
        assertTrue(localSub.exists())
    }

    @Test
    fun testCentralizedStaleMappedSubtitleCleanup() = runTest {
        val video = File(moviesDir, "Cleanup.Film.2025.mp4").apply { writeBytes(ByteArray(64)) }
        val mapped = SubtitleProcessor.mappedSubtitleFile(video, managedSubsDir).apply {
            writeText("1\n00:00:01,000 --> 00:00:02,000\nترجمة قديمة\n")
        }
        assertTrue(mapped.exists())

        // Saving directly to the mapped file must NEVER delete it
        val deletedSame = SubtitleProcessor.clearStaleMappedSubtitle(video, mapped, managedSubsDir)
        assertFalse(deletedSame)
        assertTrue(mapped.exists())

        // Saving a fresh sidecar next to the video deletes the stale mapped subtitle
        val freshSidecar = File(moviesDir, "Cleanup.Film.2025.srt").apply {
            writeText("1\n00:00:01,000 --> 00:00:02,000\nترجمة جديدة\n")
        }
        val deletedStale = SubtitleProcessor.clearStaleMappedSubtitle(video, freshSidecar, managedSubsDir)
        assertTrue(deletedStale)
        assertFalse(mapped.exists())
        assertTrue(freshSidecar.exists())

        // Also verify FastSubEngine clears stale mapped file when sidecar save succeeds
        mapped.writeText("1\n00:00:01,000 --> 00:00:02,000\nترجمة قديمة ثانية\n")
        val engine = FastSubEngine(
            settingsProvider = { AppSettings(rtlPunctuationFix = false) },
            fallbackSubtitlesDir = managedSubsDir,
            sidecarWritableCheck = { true }
        )
        val localSub = File(tempRoot, "new.srt").apply {
            writeText("1\n00:00:01,000 --> 00:00:02,000\nترجمة محدثة\n")
        }
        val attached = engine.attachLocalSubtitle(video, localSub)
        assertTrue(attached.success)
        assertFalse("Stale mapped file must be removed after sidecar save", mapped.exists())
        assertEquals(freshSidecar.canonicalPath, attached.subtitleFile?.canonicalPath)
    }
}
