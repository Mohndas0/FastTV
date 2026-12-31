package com.fasttv.app

import com.fasttv.app.data.model.DeviceInfoDto
import com.fasttv.app.data.model.DownloadSummaryDto
import com.fasttv.app.data.model.LinkAcceptedDto
import com.fasttv.app.data.model.LinkRequestDto
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.data.model.UploadCheckRequestDto
import com.fasttv.app.data.model.UploadCheckResponseDto
import com.fasttv.app.data.model.UploadSuccessDto
import com.fasttv.app.fastlink.FastLinkServer
import com.fasttv.app.fastlink.FastLinkServerCallbacks
import com.fasttv.app.fastlink.StorageSpace
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.fasttv.app.data.model.ErrorResponseDto
import com.fasttv.app.fastlink.RawHttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FastLinkServerTest {
    private lateinit var tempDir: File
    private lateinit var server: FastLinkServer
    private lateinit var client: OkHttpClient
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile
    private var simulatedFreeBytes: Long = 5L * 1024L * 1024L * 1024L // 5 GB
    private val queuedLinks = mutableListOf<LinkRequestDto>()
    private val uploadedVideos = mutableListOf<File>()
    private val pairedSubtitles = mutableListOf<Pair<String, File>>()

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("fastlink_server_test").toFile()
        client = OkHttpClient()
        queuedLinks.clear()
        uploadedVideos.clear()
        pairedSubtitles.clear()
        simulatedFreeBytes = 5L * 1024L * 1024L * 1024L

        val callbacks = object : FastLinkServerCallbacks {
            override fun getDeviceName(): String = "Test TV"
            override fun getAppVersion(): String = "1.0.0-test"
            override fun getLanIp(): String = "127.0.0.1"
            override fun getStorageDir(): File = tempDir
            override fun getStorageSpace(): StorageSpace = StorageSpace(
                freeBytes = simulatedFreeBytes,
                totalBytes = 10L * 1024L * 1024L * 1024L,
                storagePath = tempDir.absolutePath
            )

            override fun getDownloadSummaries(): List<DownloadSummaryDto> = emptyList()
            override fun getActiveDownloadCount(): Int = 0
            override fun getActiveTransferCount(): Int = 0
            override suspend fun enqueueLink(request: LinkRequestDto): String {
                queuedLinks.add(request)
                return "dl-test-1"
            }

            override suspend fun onTransferUpdated(record: TransferRecord, persist: Boolean) = Unit
            override suspend fun onVideoUploaded(file: File, sizeBytes: Long) {
                uploadedVideos.add(file)
            }

            override suspend fun onSubtitleNeedsPairing(subtitleFile: File, targetDir: File) = Unit
            override suspend fun onSubtitlePaired(videoName: String, subtitleFile: File) {
                pairedSubtitles.add(videoName to subtitleFile)
            }
        }

        server = FastLinkServer(callbacks)
        server.start(0)
    }

    @After
    fun teardown() {
        server.stop()
        tempDir.deleteRecursively()
    }

    private fun baseUrl(): String = "http://127.0.0.1:${server.actualPort}"

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun testInfoEndpoint() {
        val req = Request.Builder().url("${baseUrl()}/api/v1/info").get().build()
        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
            val body = resp.body!!.string()
            val dto = json.decodeFromString<DeviceInfoDto>(body)
            assertEquals("fastlink-v1", dto.protocol)
            assertEquals("FastTV", dto.app)
            assertEquals("Test TV", dto.deviceName)
            assertEquals(server.actualPort, dto.port)
            assertEquals(simulatedFreeBytes, dto.freeBytes)
        }
    }

    @Test
    fun testUploadCheckAcceptAndLowSpaceReject() {
        val jsonMedia = "application/json".toMediaType()
        val acceptReq = UploadCheckRequestDto("Movie.mkv", 100L * 1024L * 1024L, "video")
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/upload/check")
                .post(json.encodeToString(acceptReq).toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val dto = json.decodeFromString<UploadCheckResponseDto>(resp.body!!.string())
            assertTrue(dto.accepted)
        }

        // Low space: 100 MB file requires 250 MB free (150 MB margin)
        simulatedFreeBytes = 200L * 1024L * 1024L
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/upload/check")
                .post(json.encodeToString(acceptReq).toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val dto = json.decodeFromString<UploadCheckResponseDto>(resp.body!!.string())
            assertFalse(dto.accepted)
            assertNotNull(dto.reason)
        }
    }

    @Test
    fun testStreamingVideoUploadSha256AndDuplicateSafety() {
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val checksum = sha256Hex(payload)
        val octet = "application/octet-stream".toMediaType()

        // First upload
        val firstResp = client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/upload")
                .header(FastLinkServer.HEADER_FILENAME, "Movie.mkv")
                .header(FastLinkServer.HEADER_KIND, "video")
                .header(FastLinkServer.HEADER_TOTAL_BYTES, payload.size.toString())
                .header(FastLinkServer.HEADER_SHA256, checksum)
                .post(payload.toRequestBody(octet))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            json.decodeFromString<UploadSuccessDto>(resp.body!!.string())
        }
        assertEquals("ok", firstResp.status)
        assertEquals("Movie.mkv", firstResp.savedFileName)
        assertEquals(payload.size.toLong(), firstResp.bytes)
        assertArrayEquals(payload, File(firstResp.savedPath).readBytes())

        // Second upload with same filename -> safely replaces "Movie.mkv" after verification
        val payloadV2 = ByteArray(96 * 1024) { ((it * 7 + 3) % 251).toByte() }
        val checksumV2 = sha256Hex(payloadV2)
        val secondResp = client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/upload")
                .header(FastLinkServer.HEADER_FILENAME, "Movie.mkv")
                .header(FastLinkServer.HEADER_KIND, "video")
                .header(FastLinkServer.HEADER_TOTAL_BYTES, payloadV2.size.toString())
                .header(FastLinkServer.HEADER_SHA256, checksumV2)
                .post(payloadV2.toRequestBody(octet))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            json.decodeFromString<UploadSuccessDto>(resp.body!!.string())
        }
        assertEquals("Movie.mkv", secondResp.savedFileName)
        assertArrayEquals(payloadV2, File(secondResp.savedPath).readBytes())

        // Ensure no leftover .part files
        val leftoverParts = tempDir.listFiles()?.filter { it.name.endsWith(".part") }.orEmpty()
        assertTrue("Expected no .part files, found: $leftoverParts", leftoverParts.isEmpty())
    }

    @Test
    fun testPathTraversalRejected() {
        val payload = "evil".toByteArray()
        val encoded = URLEncoder.encode("../../evil.mp4", "UTF-8")
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/upload")
                .header(FastLinkServer.HEADER_FILENAME, encoded)
                .header(FastLinkServer.HEADER_KIND, "video")
                .header(FastLinkServer.HEADER_TOTAL_BYTES, payload.size.toString())
                .post(payload.toRequestBody("application/octet-stream".toMediaType()))
                .build()
        ).execute().use { resp ->
            assertEquals(400, resp.code)
        }
    }

    @Test
    fun testZipSubtitleWindows1256ExtractionPairingAndCleanup() {
        // Create a dummy target video
        val videoFile = File(tempDir, "Cinema (1).mkv").apply { writeText("video") }

        val arabicText = "1\n00:00:01,000 --> 00:00:03,000\nمرحباً بك في Fast TV\n"
        val win1256Bytes = arabicText.toByteArray(Charset.forName("windows-1256"))

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("movie.ar.srt"))
                zos.write(win1256Bytes)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("README.txt"))
                zos.write("junk promo text".toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("../escape.srt"))
                zos.write("bad zip slip".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val respDto = client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/upload")
                .header(FastLinkServer.HEADER_FILENAME, "arabic_pack.zip")
                .header(FastLinkServer.HEADER_KIND, "subtitle")
                .header(FastLinkServer.HEADER_TOTAL_BYTES, zipBytes.size.toString())
                .header(FastLinkServer.HEADER_PAIR_VIDEO, URLEncoder.encode(videoFile.name, "UTF-8"))
                .post(zipBytes.toRequestBody("application/octet-stream".toMediaType()))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            json.decodeFromString<UploadSuccessDto>(resp.body!!.string())
        }

        assertEquals("Cinema (1).srt", respDto.savedFileName)
        assertEquals("Cinema (1).srt", respDto.pairedSubtitle)

        val pairedFile = File(tempDir, "Cinema (1).srt")
        assertTrue(pairedFile.exists())
        val contentUtf8 = pairedFile.readText(Charsets.UTF_8)
        assertTrue("Expected Arabic UTF-8 text, got: $contentUtf8", contentUtf8.contains("مرحباً بك في Fast TV"))

        // Verify .zip and .txt junk are NOT present anywhere in tempDir
        val files = tempDir.listFiles()?.map { it.name }.orEmpty()
        assertFalse("Zip should be deleted immediately: $files", files.any { it.endsWith(".zip") })
        assertFalse("Junk .txt should never exist: $files", files.any { it.endsWith(".txt") })
        assertFalse("Zip Slip file must never exist: $files", File(tempDir.parentFile, "escape.srt").exists())
    }

    @Test
    fun testLinkEndpointQueuesWithCustomHeaders() {
        val req = LinkRequestDto(
            url = "https://cdn.example.com/stream/master.m3u8",
            fileName = "Episode1.ts",
            headers = mapOf(
                "Referer" to "https://cinemana.example.com/",
                "User-Agent" to "FastDownloader/1.0"
            ),
            subtitleUrl = "https://cdn.example.com/sub.srt"
        )
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/link")
                .post(json.encodeToString(req).toRequestBody("application/json".toMediaType()))
                .build()
        ).execute().use { resp ->
            assertEquals(202, resp.code)
            val accepted = json.decodeFromString<LinkAcceptedDto>(resp.body!!.string())
            assertEquals("dl-test-1", accepted.id)
            assertEquals("queued", accepted.status)
        }

        assertEquals(1, queuedLinks.size)
        assertEquals("https://cinemana.example.com/", queuedLinks[0].headers?.get("Referer"))
        assertEquals("FastDownloader/1.0", queuedLinks[0].headers?.get("User-Agent"))
    }

    @Test
    fun test404And405AndOversizedHeader431AndOversizedBody413() {
        // 404 Not Found
        client.newCall(Request.Builder().url("${baseUrl()}/api/v1/unknown").get().build()).execute().use { resp ->
            assertEquals(404, resp.code)
        }

        // 405 Method Not Allowed
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/info")
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
        ).execute().use { resp ->
            assertEquals(405, resp.code)
            assertEquals("GET", resp.header("Allow"))
        }

        // 431 Request Header Fields Too Large (> 32 KiB)
        Socket("127.0.0.1", server.actualPort).use { sock ->
            sock.soTimeout = 5_000
            val bigValue = "A".repeat(RawHttpServer.MAX_HEADER_BYTES + 1024)
            val rawReq = "GET /api/v1/info HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Huge: $bigValue\r\n\r\n"
            val out = sock.getOutputStream()
            try {
                out.write(rawReq.toByteArray(Charsets.ISO_8859_1))
                out.flush()
            } catch (_: Exception) {
                // Server may respond and close before huge write completes
            }
            val respText = sock.getInputStream().readBytes().toString(Charsets.UTF_8)
            assertTrue("Expected 431 response, got: $respText", respText.startsWith("HTTP/1.1 431"))
        }

        // 413 Payload Too Large (> 1 MiB control JSON body)
        val hugeJson = ByteArray(RawHttpServer.MAX_CONTROL_BODY_BYTES + 4096) { 'a'.code.toByte() }
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/link")
                .post(hugeJson.toRequestBody("application/json".toMediaType()))
                .build()
        ).execute().use { resp ->
            assertEquals(413, resp.code)
            val err = json.decodeFromString<ErrorResponseDto>(resp.body!!.string())
            assertEquals("error", err.status)
        }
    }

    @Test
    fun testFixedContentLengthSingleTcpWriteZeroByteStealing() {
        val payload = ByteArray(256 * 1024) { idx -> ((idx * 37 + 11) and 0xFF).toByte() }
        val headers = buildString {
            append("POST /api/v1/upload HTTP/1.1\r\n")
            append("Host: 127.0.0.1:${server.actualPort}\r\n")
            append("Content-Length: ${payload.size}\r\n")
            append("${FastLinkServer.HEADER_FILENAME}: SingleWrite.mkv\r\n")
            append("${FastLinkServer.HEADER_KIND}: video\r\n")
            append("${FastLinkServer.HEADER_TOTAL_BYTES}: ${payload.size}\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)

        // Combine HTTP headers + first 8 KiB of body into ONE single TCP write
        val firstBodySlice = 8 * 1024
        val combinedFirstWrite = ByteArray(headers.size + firstBodySlice)
        System.arraycopy(headers, 0, combinedFirstWrite, 0, headers.size)
        System.arraycopy(payload, 0, combinedFirstWrite, headers.size, firstBodySlice)

        Socket("127.0.0.1", server.actualPort).use { sock ->
            sock.soTimeout = 10_000
            val out = sock.getOutputStream()
            out.write(combinedFirstWrite)
            out.flush()
            out.write(payload, firstBodySlice, payload.size - firstBodySlice)
            out.flush()

            val rawResp = sock.getInputStream().readBytes().toString(Charsets.UTF_8)
            assertTrue("Expected HTTP/1.1 200, got: $rawResp", rawResp.startsWith("HTTP/1.1 200"))
            val jsonBody = rawResp.substringAfter("\r\n\r\n")
            val dto = json.decodeFromString<UploadSuccessDto>(jsonBody)
            assertEquals("ok", dto.status)
            assertEquals("SingleWrite.mkv", dto.savedFileName)
            assertEquals(payload.size.toLong(), dto.bytes)
            assertArrayEquals(payload, File(dto.savedPath).readBytes())
        }
    }

    @Test(timeout = 15_000L)
    fun testConcurrentInfoDuringUploadAndUploadConcurrencyCapRejectsExcess() {
        val part1 = ByteArray(4096) { 0x11 }
        val part2 = ByteArray(4096) { 0x22 }
        val totalLen = part1.size + part2.size
        val releaseUploads = CountDownLatch(1)
        val uploadsStarted = CountDownLatch(FastLinkServer.MAX_CONCURRENT_UPLOADS)
        val pool = Executors.newFixedThreadPool(FastLinkServer.MAX_CONCURRENT_UPLOADS)

        try {
            val futures = (1..FastLinkServer.MAX_CONCURRENT_UPLOADS).map { idx ->
                pool.submit<Int> {
                    Socket("127.0.0.1", server.actualPort).use { sock ->
                        sock.soTimeout = 10_000
                        val out = sock.getOutputStream()
                        val hdr = buildString {
                            append("POST /api/v1/upload HTTP/1.1\r\n")
                            append("Host: 127.0.0.1:${server.actualPort}\r\n")
                            append("Content-Length: $totalLen\r\n")
                            append("${FastLinkServer.HEADER_FILENAME}: Slow_$idx.mkv\r\n")
                            append("${FastLinkServer.HEADER_KIND}: video\r\n")
                            append("${FastLinkServer.HEADER_TOTAL_BYTES}: $totalLen\r\n")
                            append("Expect: 100-continue\r\n\r\n")
                        }
                        out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                        out.flush()

                        // Wait for 100 Continue so we know this upload acquired a semaphore slot
                        val buf = ByteArray(256)
                        val n = sock.getInputStream().read(buf)
                        val line = String(buf, 0, n.coerceAtLeast(0), Charsets.ISO_8859_1)
                        assertTrue("Expected 100 Continue, got: $line", line.startsWith("HTTP/1.1 100"))

                        out.write(part1)
                        out.flush()
                        uploadsStarted.countDown()

                        assertTrue(releaseUploads.await(10, TimeUnit.SECONDS))
                        out.write(part2)
                        out.flush()

                        val resp = sock.getInputStream().readBytes().toString(Charsets.UTF_8)
                        if (resp.startsWith("HTTP/1.1 200")) 200 else 0
                    }
                }
            }

            assertTrue("Expected active uploads to acquire slots", uploadsStarted.await(5, TimeUnit.SECONDS))

            // 1. Control route /api/v1/info must still respond 200 immediately
            client.newCall(Request.Builder().url("${baseUrl()}/api/v1/info").get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
            }

            // 2. Excess upload (3rd concurrent) must be rejected immediately with 503
            client.newCall(
                Request.Builder()
                    .url("${baseUrl()}/api/v1/upload")
                    .header(FastLinkServer.HEADER_FILENAME, "Excess.mkv")
                    .header(FastLinkServer.HEADER_KIND, "video")
                    .header(FastLinkServer.HEADER_TOTAL_BYTES, "16")
                    .post(ByteArray(16).toRequestBody("application/octet-stream".toMediaType()))
                    .build()
            ).execute().use { resp ->
                assertEquals(503, resp.code)
                val err = json.decodeFromString<ErrorResponseDto>(resp.body!!.string())
                assertEquals("error", err.status)
            }

            releaseUploads.countDown()
            for (f in futures) {
                assertEquals(200, f.get(10, TimeUnit.SECONDS))
            }
        } finally {
            releaseUploads.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun testExpect100ContinueAndGracefulEarlyErrorRejection() {
        // 1. Expect: 100-continue accepted -> receives 100 Continue, then 200 OK
        val payload = ByteArray(16 * 1024) { (it and 0xFF).toByte() }
        Socket("127.0.0.1", server.actualPort).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val hdr = buildString {
                append("POST /api/v1/upload HTTP/1.1\r\n")
                append("Host: 127.0.0.1:${server.actualPort}\r\n")
                append("Content-Length: ${payload.size}\r\n")
                append("Expect: 100-continue\r\n")
                append("${FastLinkServer.HEADER_FILENAME}: ExpectOk.mkv\r\n")
                append("${FastLinkServer.HEADER_KIND}: video\r\n")
                append("${FastLinkServer.HEADER_TOTAL_BYTES}: ${payload.size}\r\n\r\n")
            }
            out.write(hdr.toByteArray(Charsets.ISO_8859_1))
            out.flush()

            val contBuf = ByteArray(128)
            val contLen = sock.getInputStream().read(contBuf)
            val contStr = String(contBuf, 0, contLen, Charsets.ISO_8859_1)
            assertTrue("Expected 100 Continue, got: $contStr", contStr.startsWith("HTTP/1.1 100 Continue\r\n\r\n"))

            out.write(payload)
            out.flush()

            val finalResp = sock.getInputStream().readBytes().toString(Charsets.UTF_8)
            assertTrue("Expected 200 OK, got: $finalResp", finalResp.startsWith("HTTP/1.1 200"))
        }

        // 2. Early rejection with Expect: 100-continue (507) -> NO 100 Continue, immediate 507 JSON
        simulatedFreeBytes = 1024L
        Socket("127.0.0.1", server.actualPort).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val hdr = buildString {
                append("POST /api/v1/upload HTTP/1.1\r\n")
                append("Host: 127.0.0.1:${server.actualPort}\r\n")
                append("Content-Length: ${payload.size}\r\n")
                append("Expect: 100-continue\r\n")
                append("${FastLinkServer.HEADER_FILENAME}: NoSpace.mkv\r\n")
                append("${FastLinkServer.HEADER_KIND}: video\r\n")
                append("${FastLinkServer.HEADER_TOTAL_BYTES}: ${payload.size}\r\n\r\n")
            }
            out.write(hdr.toByteArray(Charsets.ISO_8859_1))
            out.flush()

            val respText = sock.getInputStream().readBytes().toString(Charsets.UTF_8)
            assertFalse("Must NOT send 100 Continue on early rejection: $respText", respText.contains("100 Continue"))
            assertTrue("Expected 507 response, got: $respText", respText.startsWith("HTTP/1.1 507"))
            val err = json.decodeFromString<ErrorResponseDto>(respText.substringAfter("\r\n\r\n"))
            assertEquals("error", err.status)
        }

        // 3. Graceful early error close: client streaming body without Expect receives 507 JSON cleanly (no TCP RST)
        val streamingBody = ByteArray(64 * 1024) { 0x42 }
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/upload")
                .header(FastLinkServer.HEADER_FILENAME, "EarlyRejectStream.mkv")
                .header(FastLinkServer.HEADER_KIND, "video")
                .header(FastLinkServer.HEADER_TOTAL_BYTES, streamingBody.size.toString())
                .post(streamingBody.toRequestBody("application/octet-stream".toMediaType()))
                .build()
        ).execute().use { resp ->
            assertEquals(507, resp.code)
            val err = json.decodeFromString<ErrorResponseDto>(resp.body!!.string())
            assertEquals("error", err.status)
        }
    }

    @Test
    fun testTruncatedUploadDeletesPartFileAndCleanStopRestartOnSamePort() {
        // Send headers declaring 128 KiB, write only 16 KiB, and abruptly close socket
        Socket("127.0.0.1", server.actualPort).use { sock ->
            val out = sock.getOutputStream()
            val hdr = buildString {
                append("POST /api/v1/upload HTTP/1.1\r\n")
                append("Host: 127.0.0.1:${server.actualPort}\r\n")
                append("Content-Length: ${128 * 1024}\r\n")
                append("${FastLinkServer.HEADER_FILENAME}: Truncated.mkv\r\n")
                append("${FastLinkServer.HEADER_KIND}: video\r\n")
                append("${FastLinkServer.HEADER_TOTAL_BYTES}: ${128 * 1024}\r\n\r\n")
            }
            out.write(hdr.toByteArray(Charsets.ISO_8859_1))
            out.write(ByteArray(16 * 1024) { 0x7F })
            out.flush()
        }

        // Wait briefly for server worker to detect EOF and clean up .part
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            val parts = tempDir.listFiles()?.filter { it.name.endsWith(".part") }.orEmpty()
            if (parts.isEmpty()) break
            Thread.sleep(50)
        }
        val leftoverParts = tempDir.listFiles()?.filter { it.name.endsWith(".part") }.orEmpty()
        assertTrue("Expected truncated .part file to be deleted, found: $leftoverParts", leftoverParts.isEmpty())
        assertFalse("Truncated final file must never be saved", File(tempDir, "Truncated.mkv").exists())

        // Clean stop and restart on the exact same port
        val originalPort = server.actualPort
        server.stop()
        assertFalse(server.isRunning)

        val restartedPort = server.start(originalPort)
        assertEquals(originalPort, restartedPort)
        assertTrue(server.isRunning)
        client.newCall(Request.Builder().url("http://127.0.0.1:$restartedPort/api/v1/info").get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
        }
    }
}
