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
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.file.Files
import java.security.MessageDigest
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

        // Second upload with same filename -> deduplicated to "Movie (1).mkv"
        val secondResp = client.newCall(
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
        assertEquals("Movie (1).mkv", secondResp.savedFileName)
        assertArrayEquals(payload, File(secondResp.savedPath).readBytes())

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
}
