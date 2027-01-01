package com.fasttv.app

import com.fasttv.app.data.model.DownloadSummaryDto
import com.fasttv.app.data.model.LinkRequestDto
import com.fasttv.app.data.model.MediaItem
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.data.model.TransferStatus
import com.fasttv.app.data.persistence.AppStateRepository
import com.fasttv.app.fastlink.FastLinkServer
import com.fasttv.app.fastlink.FastLinkServerCallbacks
import com.fasttv.app.fastlink.StorageSpace
import com.fasttv.app.storage.PublicDownloadsSpec
import com.fasttv.app.util.LocalVideoLaunchPlan
import com.fasttv.app.util.LocalVideoLaunchPlanner
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

class PublicStorageAndLocalLaunchTest {
    private lateinit var tempDir: File

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("fasttv_public_storage_test").toFile()
    }

    @After
    fun teardown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun testSubtitleSidecarNamingAndMediaStoreMimeMapping() {
        // Sidecar naming from actual finalized DISPLAY_NAME: "(1)" suffixes, dots, spaces, Arabic text
        assertEquals(
            "Episode (1).srt",
            PublicDownloadsSpec.buildPairedSubtitleName("Episode (1).mkv", "srt")
        )
        assertEquals(
            "Dune.Part.Two.2024.2160p.srt",
            PublicDownloadsSpec.buildPairedSubtitleName("Dune.Part.Two.2024.2160p.mp4", ".srt")
        )
        assertEquals(
            "المسلسل الحلقة 01 (2).vtt",
            PublicDownloadsSpec.buildPairedSubtitleName("المسلسل الحلقة 01 (2).mkv", "vtt")
        )
        assertEquals(
            "My Show S01 E02.ass",
            PublicDownloadsSpec.buildPairedSubtitleName("My Show S01 E02.webm", "ass")
        )

        // Pending filename for API 29+: no leading dot, no .part suffix, keeps real extension
        val pendingMkv = PublicDownloadsSpec.buildPendingDisplayName("Episode (1).mkv", 1700000000000L)
        assertFalse(pendingMkv.startsWith("."))
        assertFalse(pendingMkv.endsWith(".part"))
        assertTrue(pendingMkv.endsWith(".mkv"))
        assertTrue(pendingMkv.startsWith("fasttv_pending_"))

        // Critical MediaStore MIME types: NEVER text/plain for subtitles, NEVER video/* wildcard
        assertEquals("application/x-subrip", PublicDownloadsSpec.resolveMediaStoreMimeType("Episode.srt"))
        assertNotEquals("text/plain", PublicDownloadsSpec.resolveMediaStoreMimeType("Episode.srt"))
        assertEquals("text/vtt", PublicDownloadsSpec.resolveMediaStoreMimeType("Episode.vtt"))
        assertEquals("application/octet-stream", PublicDownloadsSpec.resolveMediaStoreMimeType("Episode.ass"))
        assertEquals("application/octet-stream", PublicDownloadsSpec.resolveMediaStoreMimeType("Episode.ssa"))
        assertEquals("video/x-matroska", PublicDownloadsSpec.resolveMediaStoreMimeType("Episode.mkv"))
        assertEquals("video/mp4", PublicDownloadsSpec.resolveMediaStoreMimeType("Episode.mp4"))
        assertEquals("application/octet-stream", PublicDownloadsSpec.resolveMediaStoreMimeType("Episode.unknownvid"))
        assertNotEquals("video/*", PublicDownloadsSpec.resolveMediaStoreMimeType("Episode.unknownvid"))
    }

    @Test
    fun testTruncatedUploadPreservesExistingFileNeverRegistersPlayableAndStartupSweepsOrphans() {
        val storageDir = File(tempDir, "Download/FastTV").apply { mkdirs() }
        val stalePart = File(storageDir, ".fastlink_orphan.part").apply { writeText("stale") }
        val validVideo = File(storageDir, "KeepMe.mkv").apply { writeText("keep") }

        val uploadedEvents = CopyOnWriteArrayList<String>()
        val transferHistory = CopyOnWriteArrayList<TransferRecord>()

        val callbacks = object : FastLinkServerCallbacks {
            override fun getDeviceName(): String = "Test TV"
            override fun getAppVersion(): String = "1.2.5"
            override fun getLanIp(): String = "127.0.0.1"
            override fun getStorageDir(): File = storageDir
            override fun getStorageSpace(): StorageSpace = StorageSpace(
                freeBytes = 5L * 1024L * 1024L * 1024L,
                totalBytes = 10L * 1024L * 1024L * 1024L,
                storagePath = storageDir.absolutePath
            )
            override fun getDownloadSummaries(): List<DownloadSummaryDto> = emptyList()
            override fun getActiveDownloadCount(): Int = 0
            override fun getActiveTransferCount(): Int = 0
            override suspend fun enqueueLink(request: LinkRequestDto): String = "dl-1"
            override suspend fun onTransferUpdated(record: TransferRecord, persist: Boolean) {
                transferHistory.add(record)
            }
            override suspend fun onVideoUploaded(file: File, sizeBytes: Long) {
                uploadedEvents.add(file.name)
            }
            override suspend fun onSubtitleNeedsPairing(subtitleFile: File, targetDir: File) = Unit
            override suspend fun onSubtitlePaired(videoName: String, subtitleFile: File) = Unit
        }

        val server = FastLinkServer(callbacks)
        try {
            // Startup orphan sweep must delete stale .part file BEFORE accepting connections, keeping valid videos
            server.start(0)
            assertFalse("Stale .part must be deleted on startup", stalePart.exists())
            assertTrue("Valid video must remain untouched", validVideo.exists())

            // 1. Complete upload of Episode.mkv
            val originalBytes = ByteArray(32 * 1024) { (it % 200).toByte() }
            val client = OkHttpClient()
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:${server.actualPort}/api/v1/upload")
                    .header(FastLinkServer.HEADER_FILENAME, "Episode.mkv")
                    .header(FastLinkServer.HEADER_KIND, "video")
                    .header(FastLinkServer.HEADER_FILE_SIZE, originalBytes.size.toString())
                    .post(originalBytes.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            val episodeFile = File(storageDir, "Episode.mkv")
            assertTrue(episodeFile.exists())
            assertArrayEquals(originalBytes, episodeFile.readBytes())
            assertEquals(1, uploadedEvents.size)

            // 2. Truncated/aborted re-upload of Episode.mkv -> must delete ONLY pending .part,
            // leave existing Episode.mkv intact, and NEVER register a playable item
            Socket("127.0.0.1", server.actualPort).use { sock ->
                val out = sock.getOutputStream()
                val hdr = buildString {
                    append("POST /api/v1/upload HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:${server.actualPort}\r\n")
                    append("Content-Length: ${64 * 1024}\r\n")
                    append("${FastLinkServer.HEADER_FILENAME}: Episode.mkv\r\n")
                    append("${FastLinkServer.HEADER_KIND}: video\r\n")
                    append("${FastLinkServer.HEADER_FILE_SIZE}: ${64 * 1024}\r\n\r\n")
                }
                out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                out.write(ByteArray(8 * 1024) { 0x55 })
                out.flush()
            }

            // Wait for server cleanup
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline) {
                val hasFailedRecord = transferHistory.any {
                    it.fileName == "Episode.mkv" && it.status == TransferStatus.FAILED
                }
                val parts = storageDir.listFiles()?.filter { it.name.endsWith(".part") }.orEmpty()
                if (hasFailedRecord && parts.isEmpty()) break
                Thread.sleep(50)
            }

            val leftoverParts = storageDir.listFiles()?.filter { it.name.endsWith(".part") }.orEmpty()
            assertTrue("Pending .part must be deleted on abort", leftoverParts.isEmpty())
            assertArrayEquals("Existing Episode.mkv must remain intact", originalBytes, episodeFile.readBytes())
            assertEquals("Aborted upload must NEVER trigger onVideoUploaded", 1, uploadedEvents.size)

            val failedRecord = transferHistory.last { it.fileName == "Episode.mkv" && it.status == TransferStatus.FAILED }
            assertNull("Failed transfer must have null savedPath (never playable)", failedRecord.savedPath)
            assertNull("Failed transfer must have null savedContentUri", failedRecord.savedContentUri)
        } finally {
            server.stop()
        }

        // Verify AppStateRepository replaces old library entry cleanly with zero duplicates
        val repo = AppStateRepository(File(tempDir, "state"))
        runBlocking {
            repo.upsertLibraryItem(
                MediaItem(
                    name = "Episode.mkv",
                    path = "/storage/emulated/0/Download/FastTV/Episode.mkv",
                    sizeBytes = 1000L,
                    extension = "MKV",
                    lastModified = 100L,
                    contentUri = "content://media/external/downloads/10"
                )
            )
            repo.upsertLibraryItem(
                MediaItem(
                    name = "Episode.mkv",
                    path = "/storage/emulated/0/Download/FastTV/Episode.mkv",
                    sizeBytes = 2000L,
                    extension = "MKV",
                    lastModified = 200L,
                    contentUri = "content://media/external/downloads/11"
                ),
                replacedName = "Episode.mkv"
            )
        }
        assertEquals(1, repo.libraryEntries.value.size)
        assertEquals("content://media/external/downloads/11", repo.libraryEntries.value.first().contentUri)
        assertEquals(2000L, repo.libraryEntries.value.first().sizeBytes)
    }

    @Test
    fun testLocalVideoLaunchIntentSpecHardUriGrantRuleLoopbackSubAndVideoFallback() {
        val mediaStoreVideoUri = "content://media/external/downloads/101"
        val mediaStoreSubUri = "content://media/external/downloads/102"
        val ownProviderVideoUri = "content://com.fasttv.app.fileprovider/public_downloads_fasttv/Episode%20(1).mkv"
        val ownProviderSubUri = "content://com.fasttv.app.fileprovider/subtitles_cache/Episode.srt"
        val loopbackVideoUrl = "http://127.0.0.1:47655/api/v1/local-video/abcdef0123456789.mkv"
        val loopbackSubUrl = "http://127.0.0.1:47655/api/v1/local-sub/abcdef0123456789_aaa_v2.srt"

        // 1. Never double-wrap an existing content:// URI in FileProvider
        var providerWrapCalls = 0
        val resolvedExisting = LocalVideoLaunchPlanner.resolveUriWithoutDoubleWrapping(
            existingContentUri = mediaStoreVideoUri,
            filePath = "/storage/emulated/0/Download/FastTV/Episode (1).mkv",
            wrapFileWithProvider = {
                providerWrapCalls++
                ownProviderVideoUri
            }
        )
        assertEquals(mediaStoreVideoUri, resolvedExisting)
        assertEquals("Must NOT invoke FileProvider when content:// URI already exists", 0, providerWrapCalls)

        // 2. HARD RULE: NEVER pass content://media/... OR http:// URLs to ClipData or grantUriPermission!
        val mediaStorePlan = LocalVideoLaunchPlanner.plan(
            videoUri = mediaStoreVideoUri,
            videoFileName = "Episode (1).mkv",
            subtitleUri = mediaStoreSubUri,
            subtitleDisplayName = "Episode (1).srt",
            preferredPackage = "org.courville.nova",
            canResolve = { mime, _ -> mime == "video/*" },
            queryTargetPackages = { _, _ -> listOf("org.courville.nova", "org.videolan.vlc") }
        ) as LocalVideoLaunchPlan.Ready
        assertFalse("MediaStore URIs must NEVER set grantReadUriPermission", mediaStorePlan.primary.grantReadUriPermission)
        assertTrue("MediaStore URIs must NEVER enter clipDataUris", mediaStorePlan.primary.clipDataUris.isEmpty())
        assertTrue("MediaStore URIs must NEVER enter grantTargetPackages", mediaStorePlan.primary.grantTargetPackages.isEmpty())

        // Loopback HTTP video + Loopback HTTP subtitle -> zero ClipData, zero URI permission grants, all subtitle extras kept
        val loopbackPlan = LocalVideoLaunchPlanner.plan(
            videoUri = loopbackVideoUrl,
            videoFileName = "Episode (1).mkv",
            subtitleUri = loopbackSubUrl,
            subtitleDisplayName = "Episode (1).srt",
            preferredPackage = "org.courville.nova",
            canResolve = { mime, _ -> mime == "video/x-matroska" },
            queryTargetPackages = { _, _ -> listOf("org.courville.nova") }
        ) as LocalVideoLaunchPlan.Ready
        assertFalse("HTTP URLs must NEVER set grantReadUriPermission", loopbackPlan.primary.grantReadUriPermission)
        assertTrue("HTTP URLs must NEVER enter clipDataUris", loopbackPlan.primary.clipDataUris.isEmpty())
        assertTrue("HTTP URLs must NEVER enter grantTargetPackages", loopbackPlan.primary.grantTargetPackages.isEmpty())
        assertTrue(loopbackPlan.primary.hasSubtitleExtras)
        assertEquals(loopbackSubUrl, loopbackPlan.primary.subtitlesLocation)
        assertEquals(listOf(loopbackSubUrl), loopbackPlan.primary.subsUris)
        assertEquals(listOf(loopbackSubUrl), loopbackPlan.primary.subsEnableUris)
        assertEquals(listOf("Episode (1).srt"), loopbackPlan.primary.subsNames)

        // 3. FastTV FileProvider video + Loopback HTTP subtitle -> ONLY FileProvider video enters ClipData/grants (NOT http sub!)
        val hybridPlan = LocalVideoLaunchPlanner.plan(
            videoUri = ownProviderVideoUri,
            videoFileName = "Episode (1).mkv",
            subtitleUri = loopbackSubUrl,
            subtitleDisplayName = "Episode (1).srt",
            preferredPackage = null,
            canResolve = { mime, _ -> mime == "video/*" },
            queryTargetPackages = { _, _ -> listOf("org.courville.nova", "org.videolan.vlc") }
        ) as LocalVideoLaunchPlan.Ready
        assertTrue(hybridPlan.primary.grantReadUriPermission)
        assertEquals(listOf(ownProviderVideoUri), hybridPlan.primary.clipDataUris)
        assertEquals(listOf("org.courville.nova", "org.videolan.vlc"), hybridPlan.primary.grantTargetPackages)
        assertEquals(loopbackSubUrl, hybridPlan.primary.subtitlesLocation)

        // 4. Both FastTV FileProvider video + cache FileProvider subtitle (stopped server fallback) -> both granted safely
        val cacheFallbackPlan = LocalVideoLaunchPlanner.plan(
            videoUri = ownProviderVideoUri,
            videoFileName = "Episode (1).mkv",
            subtitleUri = ownProviderSubUri,
            subtitleDisplayName = "Episode (1).srt",
            preferredPackage = null,
            canResolve = { mime, _ -> mime == "video/x-matroska" },
            queryTargetPackages = { _, _ -> listOf("org.courville.nova") }
        ) as LocalVideoLaunchPlan.Ready
        assertTrue(cacheFallbackPlan.primary.grantReadUriPermission)
        assertEquals(listOf(ownProviderVideoUri, ownProviderSubUri), cacheFallbackPlan.primary.clipDataUris)
        assertEquals(listOf("org.courville.nova"), cacheFallbackPlan.primary.grantTargetPackages)

        // 5. Subtitle delivery policy: prefers loopback HTTP when server running; uses cache FileProvider ONLY when stopped
        var cacheStageCalls = 0
        val subWhenRunning = LocalVideoLaunchPlanner.resolveSubtitleDeliveryUri(
            serverRunning = true,
            loopbackSubtitleUrl = loopbackSubUrl,
            stageSubtitleToCacheFileProvider = {
                cacheStageCalls++
                ownProviderSubUri
            }
        )
        assertEquals(loopbackSubUrl, subWhenRunning)
        assertEquals(0, cacheStageCalls)

        val subWhenStopped = LocalVideoLaunchPlanner.resolveSubtitleDeliveryUri(
            serverRunning = false,
            loopbackSubtitleUrl = loopbackSubUrl,
            stageSubtitleToCacheFileProvider = {
                cacheStageCalls++
                ownProviderSubUri
            }
        )
        assertEquals(ownProviderSubUri, subWhenStopped)
        assertEquals(1, cacheStageCalls)

        // 6. Video candidate fallback chain: FileProvider first, loopback HTTP automatic fallback if FileProvider fails
        val candidatesWhenFpWorks = LocalVideoLaunchPlanner.resolveVideoLaunchCandidates(
            readableFilePath = "/storage/emulated/0/Download/FastTV/Episode (1).mkv",
            loopbackVideoUrl = loopbackVideoUrl,
            existingContentUri = mediaStoreVideoUri,
            wrapFileWithProvider = { ownProviderVideoUri }
        )
        assertEquals(listOf(ownProviderVideoUri, loopbackVideoUrl, mediaStoreVideoUri), candidatesWhenFpWorks)

        val candidatesWhenFpFails = LocalVideoLaunchPlanner.resolveVideoLaunchCandidates(
            readableFilePath = "/storage/emulated/0/Download/FastTV/Episode (1).mkv",
            loopbackVideoUrl = loopbackVideoUrl,
            existingContentUri = mediaStoreVideoUri,
            wrapFileWithProvider = { throw IllegalArgumentException("Failed to find configured root") }
        )
        assertEquals(listOf(loopbackVideoUrl, mediaStoreVideoUri), candidatesWhenFpFails)
    }
}
