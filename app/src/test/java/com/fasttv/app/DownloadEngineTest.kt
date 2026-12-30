package com.fasttv.app

import com.fasttv.app.data.model.DownloadStatus
import com.fasttv.app.data.persistence.AppStateRepository
import com.fasttv.app.download.DownloadEngine
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.routing
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class DownloadEngineTest {
    private lateinit var tempDir: File
    private lateinit var stateDir: File

    private val rangeRequestsSeen = CopyOnWriteArrayList<String>()
    private val capturedHeaders = ConcurrentHashMap<String, String>()

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("download_engine_test").toFile()
        stateDir = File(tempDir, "state").apply { mkdirs() }
        rangeRequestsSeen.clear()
        capturedHeaders.clear()
    }

    @After
    fun teardown() {
        tempDir.deleteRecursively()
    }

    private fun startServer(engine: ApplicationEngine): Int {
        engine.start(wait = false)
        return runBlocking { engine.resolvedConnectors().first().port }
    }

    private suspend fun awaitCompletion(repo: AppStateRepository, taskId: String) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val status = repo.getDownload(taskId)?.status
            if (status == DownloadStatus.COMPLETED || status == DownloadStatus.FAILED) {
                return
            }
            delay(50)
        }
    }

    private fun encryptAes128(data: ByteArray, key: ByteArray, sequence: Long): ByteArray {
        val iv = ByteBuffer.allocate(16).putLong(0L).putLong(sequence).array()
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    @Test(timeout = 20_000L)
    fun testMultiSegmentRangeDownloadAndHeaderForwarding() {
        val fullPayload = ByteArray(120 * 1024) { ((it * 7) % 251).toByte() }
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                head("/movie.bin") {
                    call.request.header("Referer")?.let { capturedHeaders["Referer"] = it }
                    call.request.header("User-Agent")?.let { capturedHeaders["User-Agent"] = it }
                    call.response.header(HttpHeaders.AcceptRanges, "bytes")
                    call.response.header(HttpHeaders.ContentLength, fullPayload.size.toString())
                    call.respond(HttpStatusCode.OK)
                }
                get("/movie.bin") {
                    call.request.header("Referer")?.let { capturedHeaders["Referer"] = it }
                    call.request.header("User-Agent")?.let { capturedHeaders["User-Agent"] = it }
                    call.response.header(HttpHeaders.AcceptRanges, "bytes")
                    val range = call.request.header(HttpHeaders.Range)
                    if (range != null && range.startsWith("bytes=")) {
                        rangeRequestsSeen.add(range)
                        val spec = range.removePrefix("bytes=").split("-")
                        val start = spec[0].toInt()
                        val end = spec[1].toInt().coerceAtMost(fullPayload.size - 1)
                        val slice = fullPayload.copyOfRange(start, end + 1)
                        call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/${fullPayload.size}")
                        call.respondBytes(
                            bytes = slice,
                            contentType = ContentType.Application.OctetStream,
                            status = HttpStatusCode.PartialContent
                        )
                    } else {
                        call.respondBytes(
                            bytes = fullPayload,
                            contentType = ContentType.Application.OctetStream,
                            status = HttpStatusCode.OK
                        )
                    }
                }
            }
        }
        val port = startServer(server)
        try {
            runBlocking {
                val repo = AppStateRepository(stateDir)
                val engine = DownloadEngine(
                    repository = repo,
                    freeSpaceProvider = { 5L * 1024L * 1024L * 1024L },
                    segmentCount = 4,
                    multiSegmentThresholdBytes = 10_000L
                )
                val downloadDir = File(tempDir, "dl_multi").apply { mkdirs() }
                val taskId = engine.enqueue(
                    url = "http://127.0.0.1:$port/movie.bin",
                    targetDir = downloadDir,
                    fileName = "movie.mp4",
                    headers = mapOf(
                        "Referer" to "https://cinemana.test/",
                        "User-Agent" to "CustomAgent/2.0"
                    )
                )

                awaitCompletion(repo, taskId)
                val done = repo.getDownload(taskId)
                assertNotNull(done)
                assertEquals(done?.error ?: "", DownloadStatus.COMPLETED, done!!.status)
                assertTrue("Expected multiple range requests, got: $rangeRequestsSeen", rangeRequestsSeen.size >= 4)
                assertEquals("https://cinemana.test/", capturedHeaders["Referer"])
                assertEquals("CustomAgent/2.0", capturedHeaders["User-Agent"])
                assertArrayEquals(fullPayload, File(done.savedPath!!).readBytes())
            }
        } finally {
            server.stop(100, 500)
        }
    }

    @Test(timeout = 20_000L)
    fun testFallbackToSingleStreamWhenAcceptRangesAbsent() {
        val payload = ByteArray(48 * 1024) { ((it * 13) % 241).toByte() }
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                head("/single.mp4") {
                    call.response.header(HttpHeaders.ContentLength, payload.size.toString())
                    call.respond(HttpStatusCode.OK)
                }
                get("/single.mp4") {
                    call.respondBytes(
                        bytes = payload,
                        contentType = ContentType.Video.MP4,
                        status = HttpStatusCode.OK
                    )
                }
            }
        }
        val port = startServer(server)
        try {
            runBlocking {
                val repo = AppStateRepository(stateDir)
                val engine = DownloadEngine(
                    repository = repo,
                    freeSpaceProvider = { 5L * 1024L * 1024L * 1024L },
                    segmentCount = 6,
                    multiSegmentThresholdBytes = 1024L
                )
                val downloadDir = File(tempDir, "dl_single").apply { mkdirs() }
                val taskId = engine.enqueue(
                    url = "http://127.0.0.1:$port/single.mp4",
                    targetDir = downloadDir,
                    fileName = "single.mp4"
                )

                awaitCompletion(repo, taskId)
                val done = repo.getDownload(taskId)!!
                assertEquals(done.error ?: "", DownloadStatus.COMPLETED, done.status)
                assertArrayEquals(payload, File(done.savedPath!!).readBytes())
            }
        } finally {
            server.stop(100, 500)
        }
    }

    @Test(timeout = 20_000L)
    fun testHlsMasterMediaAes128MergeAndTempCleanup() {
        val aesKey = "0123456789abcdef".toByteArray(Charsets.US_ASCII)
        val seg0Plain = "SEGMENT_ZERO_PAYLOAD_".repeat(50).toByteArray(Charsets.UTF_8)
        val seg1Plain = "SEGMENT_ONE_PAYLOAD__".repeat(50).toByteArray(Charsets.UTF_8)
        val seg2Plain = "SEGMENT_TWO_PAYLOAD__".repeat(50).toByteArray(Charsets.UTF_8)
        val expectedMerged = ByteArrayOutputStream().apply {
            write(seg0Plain)
            write(seg1Plain)
            write(seg2Plain)
        }.toByteArray()

        val seg0Enc = encryptAes128(seg0Plain, aesKey, 10L)
        val seg1Enc = encryptAes128(seg1Plain, aesKey, 11L)
        val seg2Enc = encryptAes128(seg2Plain, aesKey, 12L)

        val masterM3u8 = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            low/playlist.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080
            high/playlist.m3u8
        """.trimIndent()

        val highMediaM3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
            #EXTINF:6.0,
            seg0.ts
            #EXTINF:6.0,
            seg1.ts
            #EXTINF:6.0,
            seg2.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val headerCheckFailures = CopyOnWriteArrayList<String>()
        fun checkReferer(path: String, referer: String?) {
            if (referer != "https://hls-host.test/") {
                headerCheckFailures.add("$path missing Referer (got $referer)")
            }
        }

        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                head("/hls/master.m3u8") {
                    checkReferer("/hls/master.m3u8 (HEAD)", call.request.header("Referer"))
                    call.response.header(HttpHeaders.ContentType, "application/vnd.apple.mpegurl")
                    call.respond(HttpStatusCode.OK)
                }
                get("/hls/master.m3u8") {
                    checkReferer("/hls/master.m3u8", call.request.header("Referer"))
                    call.respondText(
                        text = masterM3u8,
                        contentType = ContentType.parse("application/vnd.apple.mpegurl")
                    )
                }
                get("/hls/high/playlist.m3u8") {
                    checkReferer("/hls/high/playlist.m3u8", call.request.header("Referer"))
                    call.respondText(
                        text = highMediaM3u8,
                        contentType = ContentType.parse("application/vnd.apple.mpegurl")
                    )
                }
                get("/hls/high/key.bin") {
                    checkReferer("/hls/high/key.bin", call.request.header("Referer"))
                    call.respondBytes(aesKey, ContentType.Application.OctetStream)
                }
                get("/hls/high/seg0.ts") {
                    checkReferer("/hls/high/seg0.ts", call.request.header("Referer"))
                    call.respondBytes(seg0Enc, ContentType.Application.OctetStream)
                }
                get("/hls/high/seg1.ts") {
                    checkReferer("/hls/high/seg1.ts", call.request.header("Referer"))
                    call.respondBytes(seg1Enc, ContentType.Application.OctetStream)
                }
                get("/hls/high/seg2.ts") {
                    checkReferer("/hls/high/seg2.ts", call.request.header("Referer"))
                    call.respondBytes(seg2Enc, ContentType.Application.OctetStream)
                }
            }
        }
        val port = startServer(server)
        try {
            runBlocking {
                val repo = AppStateRepository(stateDir)
                val engine = DownloadEngine(
                    repository = repo,
                    freeSpaceProvider = { 5L * 1024L * 1024L * 1024L },
                    hlsConcurrency = 4
                )
                val downloadDir = File(tempDir, "dl_hls").apply { mkdirs() }
                val taskId = engine.enqueue(
                    url = "http://127.0.0.1:$port/hls/master.m3u8",
                    targetDir = downloadDir,
                    fileName = "ShowEpisode.m3u8",
                    headers = mapOf("Referer" to "https://hls-host.test/")
                )

                awaitCompletion(repo, taskId)
                val done = repo.getDownload(taskId)!!
                assertEquals(done.error ?: "", DownloadStatus.COMPLETED, done.status)
                assertTrue("Header forwarding failures: $headerCheckFailures", headerCheckFailures.isEmpty())

                val outputFile = File(done.savedPath!!)
                assertTrue(outputFile.name.endsWith(".ts"))
                assertArrayEquals(expectedMerged, outputFile.readBytes())

                // Temp HLS directory must be deleted immediately after merge
                val leftoverTemp = downloadDir.listFiles()?.filter { it.name.startsWith(".fasttv_hls_") }.orEmpty()
                assertTrue("Expected no leftover HLS temp files/dirs, found: $leftoverTemp", leftoverTemp.isEmpty())
            }
        } finally {
            server.stop(100, 500)
        }
    }
}
