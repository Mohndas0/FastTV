package com.fasttv.app

import com.fasttv.app.data.model.DownloadSummaryDto
import com.fasttv.app.data.model.LinkRequestDto
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.fastlink.ByteRangeParseResult
import com.fasttv.app.fastlink.FastLinkServer
import com.fasttv.app.fastlink.FastLinkServerCallbacks
import com.fasttv.app.fastlink.FileLocalMediaSource
import com.fasttv.app.fastlink.LocalMediaHttpHelper
import com.fasttv.app.fastlink.LocalMediaSource
import com.fasttv.app.fastlink.StorageSpace
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class LoopbackLocalMediaServerTest {
    private lateinit var tempDir: File
    private lateinit var client: OkHttpClient

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("fasttv_loopback_media_test").toFile()
        client = OkHttpClient()
    }

    @After
    fun teardown() {
        tempDir.deleteRecursively()
    }

    private fun createCallbacks(
        videoFallback: (String) -> LocalMediaSource? = { null },
        subFallback: (String, String) -> LocalMediaSource? = { _, _ -> null }
    ): FastLinkServerCallbacks = object : FastLinkServerCallbacks {
        override fun getDeviceName(): String = "Test TV"
        override fun getAppVersion(): String = "1.2.6"
        override fun getLanIp(): String = "127.0.0.1"
        override fun getStorageDir(): File = tempDir
        override fun getStorageSpace(): StorageSpace =
            StorageSpace(10L * 1024 * 1024 * 1024, 20L * 1024 * 1024 * 1024, tempDir.absolutePath)
        override fun getDownloadSummaries(): List<DownloadSummaryDto> = emptyList()
        override fun getActiveDownloadCount(): Int = 0
        override fun getActiveTransferCount(): Int = 0
        override suspend fun enqueueLink(request: LinkRequestDto): String = "dl-1"
        override suspend fun onTransferUpdated(record: TransferRecord, persist: Boolean) = Unit
        override suspend fun onVideoUploaded(file: File, sizeBytes: Long) = Unit
        override suspend fun onSubtitleNeedsPairing(subtitleFile: File, targetDir: File) = Unit
        override suspend fun onSubtitlePaired(videoName: String, subtitleFile: File) = Unit
        override fun resolveLocalVideoByStableId(stableId: String): LocalMediaSource? = videoFallback(stableId)
        override fun resolveLocalSubtitleByToken(token: String, rawSegment: String): LocalMediaSource? =
            subFallback(token, rawSegment)
    }

    @Test
    fun testLoopbackSubtitleAndVideoRoutesRangesHeadAndNonLoopback403() {
        val allowLoopback = AtomicBoolean(true)
        val server = FastLinkServer(
            callbacks = createCallbacks(),
            loopbackClientValidator = { allowLoopback.get() && it.isLoopbackClient }
        )
        server.start(0)
        try {
            // 1. Subtitle encoded in Windows-1256 Arabic -> served as UTF-8 without BOM + Cache-Control: no-store
            val arabicSrt = "1\n00:00:01,000 --> 00:00:03,000\nمرحباً بالعالم!\n"
            val subFile = File(tempDir, "Episode.01.srt").apply {
                writeBytes(arabicSrt.toByteArray(Charset.forName("windows-1256")))
            }
            val subUrl1 = server.registerLocalSubtitle(FileLocalMediaSource(subFile), videoDisplayName = "Episode.01.mkv")
            val subUrl2 = server.registerLocalSubtitle(FileLocalMediaSource(subFile), videoDisplayName = "Episode.01.mkv")
            assertNotEquals("Every subtitle registration must issue a fresh versioned URL", subUrl1, subUrl2)
            assertTrue(subUrl1.startsWith("http://127.0.0.1:${server.actualPort}/api/v1/local-sub/"))

            val expectedUtf8 = arabicSrt.toByteArray(Charsets.UTF_8)
            // HEAD subtitle
            client.newCall(Request.Builder().url(subUrl2).head().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("application/x-subrip; charset=utf-8", resp.header("Content-Type"))
                assertEquals("no-store", resp.header("Cache-Control"))
                assertEquals(expectedUtf8.size.toString(), resp.header("Content-Length"))
            }
            // GET subtitle
            client.newCall(Request.Builder().url(subUrl2).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("application/x-subrip; charset=utf-8", resp.header("Content-Type"))
                assertEquals("no-store", resp.header("Cache-Control"))
                val body = resp.body!!.bytes()
                assertArrayEquals(expectedUtf8, body)
                assertTrue(String(body, Charsets.UTF_8).contains("مرحباً بالعالم!"))
            }

            // VTT & ASS Content-Types
            val vttFile = File(tempDir, "Sub.vtt").apply { writeText("WEBVTT\n\n00:01.000 --> 00:02.000\nHi\n") }
            val assFile = File(tempDir, "Sub.ass").apply { writeText("[Script Info]\nTitle: T\n") }
            val vttUrl = server.registerLocalSubtitle(FileLocalMediaSource(vttFile))
            val assUrl = server.registerLocalSubtitle(FileLocalMediaSource(assFile))
            client.newCall(Request.Builder().url(vttUrl).head().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("text/vtt; charset=utf-8", resp.header("Content-Type"))
            }
            client.newCall(Request.Builder().url(assUrl).head().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("text/plain; charset=utf-8", resp.header("Content-Type"))
            }

            // 2. Local video with full 64-bit Range support
            val videoBytes = ByteArray(100_000) { idx -> ((idx * 19 + 5) and 0xFF).toByte() }
            val videoFile = File(tempDir, "Episode.01.mkv").apply { writeBytes(videoBytes) }
            val videoUrl1 = server.registerLocalVideo(FileLocalMediaSource(videoFile))
            val videoUrl2 = server.registerLocalVideo(FileLocalMediaSource(videoFile))
            assertEquals("Video URL must use deterministic stableId for Nova resume position", videoUrl1, videoUrl2)

            // HEAD video
            client.newCall(Request.Builder().url(videoUrl1).head().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("bytes", resp.header("Accept-Ranges"))
                assertEquals(videoBytes.size.toString(), resp.header("Content-Length"))
                assertEquals("video/x-matroska", resp.header("Content-Type"))
            }

            // Full 200 OK GET
            client.newCall(Request.Builder().url(videoUrl1).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("bytes", resp.header("Accept-Ranges"))
                assertArrayEquals(videoBytes, resp.body!!.bytes())
            }

            // Open-ended Range: bytes=90000-
            client.newCall(
                Request.Builder().url(videoUrl1).header("Range", "bytes=90000-").get().build()
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("bytes", resp.header("Accept-Ranges"))
                assertEquals("bytes 90000-99999/100000", resp.header("Content-Range"))
                assertEquals("10000", resp.header("Content-Length"))
                assertArrayEquals(videoBytes.copyOfRange(90_000, 100_000), resp.body!!.bytes())
            }

            // Closed Range: bytes=1000-2499
            client.newCall(
                Request.Builder().url(videoUrl1).header("Range", "bytes=1000-2499").get().build()
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("bytes 1000-2499/100000", resp.header("Content-Range"))
                assertEquals("1500", resp.header("Content-Length"))
                assertArrayEquals(videoBytes.copyOfRange(1000, 2500), resp.body!!.bytes())
            }

            // Suffix Range: bytes=-512
            client.newCall(
                Request.Builder().url(videoUrl1).header("Range", "bytes=-512").get().build()
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("bytes 99488-99999/100000", resp.header("Content-Range"))
                assertEquals("512", resp.header("Content-Length"))
                assertArrayEquals(videoBytes.copyOfRange(100_000 - 512, 100_000), resp.body!!.bytes())
            }

            // Invalid/unsatisfiable Range -> 416 with Content-Range: bytes */totalSize
            client.newCall(
                Request.Builder().url(videoUrl1).header("Range", "bytes=200000-").get().build()
            ).execute().use { resp ->
                assertEquals(416, resp.code)
                assertEquals("bytes */100000", resp.header("Content-Range"))
            }

            // Non-loopback client check -> 403 Forbidden for both local-sub and local-video
            allowLoopback.set(false)
            client.newCall(Request.Builder().url(subUrl2).get().build()).execute().use { resp ->
                assertEquals(403, resp.code)
            }
            client.newCall(Request.Builder().url(videoUrl1).get().build()).execute().use { resp ->
                assertEquals(403, resp.code)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun test64BitLargeFileRangeParsingOver4GiB() {
        val tenGiB = 10L * 1024L * 1024L * 1024L // 10,737,418,240 bytes (> Int.MAX_VALUE & > 4 GiB)

        val openEnded = LocalMediaHttpHelper.parseRangeHeader("bytes=5000000000-", tenGiB)
        assertTrue(openEnded is ByteRangeParseResult.Partial)
        val oe = openEnded as ByteRangeParseResult.Partial
        assertEquals(5_000_000_000L, oe.start)
        assertEquals(tenGiB - 1L, oe.end)
        assertEquals(tenGiB - 5_000_000_000L, oe.length)

        val closed = LocalMediaHttpHelper.parseRangeHeader("bytes=6000000000-6001048575", tenGiB)
        assertTrue(closed is ByteRangeParseResult.Partial)
        val cl = closed as ByteRangeParseResult.Partial
        assertEquals(6_000_000_000L, cl.start)
        assertEquals(6_001_048_575L, cl.end)
        assertEquals(1_048_576L, cl.length)

        val suffix = LocalMediaHttpHelper.parseRangeHeader("bytes=-4096", tenGiB)
        assertTrue(suffix is ByteRangeParseResult.Partial)
        val sf = suffix as ByteRangeParseResult.Partial
        assertEquals(tenGiB - 4096L, sf.start)
        assertEquals(tenGiB - 1L, sf.end)
        assertEquals(4096L, sf.length)

        assertEquals(ByteRangeParseResult.FullContent, LocalMediaHttpHelper.parseRangeHeader(null, tenGiB))
        assertEquals(
            ByteRangeParseResult.Unsatisfiable,
            LocalMediaHttpHelper.parseRangeHeader("bytes=${tenGiB}-", tenGiB)
        )
        assertEquals(
            ByteRangeParseResult.Unsatisfiable,
            LocalMediaHttpHelper.parseRangeHeader("bytes=500-200", tenGiB)
        )
        assertEquals(
            ByteRangeParseResult.Unsatisfiable,
            LocalMediaHttpHelper.parseRangeHeader("items=0-10", tenGiB)
        )
    }

    @Test
    fun testPersistedFallbackResolvesAfterRestartWhenInMemoryMapEmpty() {
        val videoFile = File(tempDir, "Movie.2026.mkv").apply { writeBytes(ByteArray(4096) { 0x2A }) }
        val subFile = File(tempDir, "Movie.2026.srt").apply {
            writeText("1\n00:00:02,000 --> 00:00:04,000\nسطر بعد إعادة التشغيل\n")
        }
        val expectedStableId = LocalMediaHttpHelper.computeStableVideoId(videoFile.name)

        // Fresh server with EMPTY in-memory maps (simulating process restart)
        val restartedServer = FastLinkServer(
            callbacks = createCallbacks(
                videoFallback = { sid ->
                    if (sid == expectedStableId) FileLocalMediaSource(videoFile) else null
                },
                subFallback = { token, _ ->
                    if (token.startsWith(expectedStableId)) FileLocalMediaSource(subFile) else null
                }
            )
        )
        restartedServer.start(0)
        try {
            val videoUrl = "http://127.0.0.1:${restartedServer.actualPort}/api/v1/local-video/$expectedStableId.mkv"
            val subUrl = "http://127.0.0.1:${restartedServer.actualPort}/api/v1/local-sub/${expectedStableId}_oldtok_v3.srt"

            client.newCall(Request.Builder().url(videoUrl).header("Range", "bytes=0-15").get().build()).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals(16, resp.body!!.bytes().size)
            }
            client.newCall(Request.Builder().url(subUrl).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body!!.string().contains("سطر بعد إعادة التشغيل"))
            }
        } finally {
            restartedServer.stop()
        }
    }
}
