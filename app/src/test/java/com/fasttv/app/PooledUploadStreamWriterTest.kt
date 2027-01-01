package com.fasttv.app

import com.fasttv.app.data.model.DownloadSummaryDto
import com.fasttv.app.data.model.LinkRequestDto
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.data.model.UploadSuccessDto
import com.fasttv.app.fastlink.FastLinkServer
import com.fasttv.app.fastlink.FastLinkServerCallbacks
import com.fasttv.app.fastlink.PooledUploadStreamWriter
import com.fasttv.app.fastlink.StorageSpace
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PooledUploadStreamWriterTest {
    private lateinit var tempDir: File
    private lateinit var server: FastLinkServer
    private lateinit var client: OkHttpClient
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val diagLogs = CopyOnWriteArrayList<String>()

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("fastlink_pooled_upload_test").toFile()
        client = OkHttpClient()
        diagLogs.clear()

        val callbacks = object : FastLinkServerCallbacks {
            override fun getDeviceName(): String = "Test TV"
            override fun getAppVersion(): String = "1.2.3-test"
            override fun getLanIp(): String = "127.0.0.1"
            override fun getStorageDir(): File = tempDir
            override fun getStorageSpace(): StorageSpace =
                StorageSpace(20L * 1024L * 1024L * 1024L, 32L * 1024L * 1024L * 1024L, tempDir.absolutePath)

            override fun getDownloadSummaries(): List<DownloadSummaryDto> = emptyList()
            override fun getActiveDownloadCount(): Int = 0
            override fun getActiveTransferCount(): Int = 0
            override suspend fun enqueueLink(request: LinkRequestDto): String = "dl-1"
            override suspend fun onTransferUpdated(record: TransferRecord, persist: Boolean) = Unit
            override suspend fun onVideoUploaded(file: File, sizeBytes: Long) = Unit
            override suspend fun onSubtitleNeedsPairing(subtitleFile: File, targetDir: File) = Unit
            override suspend fun onSubtitlePaired(videoName: String, subtitleFile: File) = Unit
        }

        server = FastLinkServer(
            callbacks = callbacks,
            diagnosticsLogger = { msg -> diagLogs.add(msg) }
        )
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
    fun testFillsBuffersCompletelyAcrossPartialReadsAndPreservesMultiMegabyteIntegrity() = runBlocking {
        // 3.5 MiB + 137 bytes (7 full 512 KiB buffers + 1 tail chunk of 137 bytes)
        val bufferSize = 512 * 1024
        val totalSize = 7 * bufferSize + 137
        val inputData = ByteArray(totalSize) { idx -> ((idx * 31 + 17) and 0xFF).toByte() }

        val chunkWriteSizes = mutableListOf<Int>()
        val output = ByteArrayOutputStream(totalSize)
        val trackingStream = object : OutputStream() {
            override fun write(b: Int) {
                chunkWriteSizes.add(1)
                output.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                chunkWriteSizes.add(len)
                output.write(b, off, len)
            }
        }

        // Feed irregular small partial reads (e.g., 1021, 7919, 16384 bytes) to simulate fragmented TCP reads
        val readSizes = intArrayOf(1021, 7919, 16384, 4093, 65535)
        var cursor = 0
        var step = 0
        val writer = PooledUploadStreamWriter(bufferSize = bufferSize, poolSize = 24)
        val stats = writer.transfer(
            readInto = { buf, off, len ->
                if (cursor >= inputData.size) {
                    -1
                } else {
                    val maxStep = readSizes[step++ % readSizes.size]
                    val toCopy = minOf(len, maxStep, inputData.size - cursor)
                    System.arraycopy(inputData, cursor, buf, off, toCopy)
                    cursor += toCopy
                    toCopy
                }
            },
            outputStream = trackingStream,
            cancelFlag = AtomicBoolean(false),
            computeSha256 = false
        )

        assertEquals(totalSize.toLong(), stats.bytesWritten)
        assertNull("SHA-256 must be skipped when computeSha256=false", stats.sha256Hex)
        assertArrayEquals(inputData, output.toByteArray())

        // Every write except the final tail chunk must be a completely filled 512 KiB buffer
        assertEquals(8, chunkWriteSizes.size)
        for (i in 0 until 7) {
            assertEquals("Chunk $i should be fully filled 512 KiB", bufferSize, chunkWriteSizes[i])
        }
        assertEquals(137, chunkWriteSizes[7])
    }

    @Test(timeout = 5000L)
    fun testExitsCleanlyWithoutDeadlockWhenDiskWriterThrowsIoException() = runBlocking {
        // Tiny poolSize=2 with huge virtual stream guarantees queue backpressure before/during disk failure
        val bufferSize = 64 * 1024
        val writer = PooledUploadStreamWriter(bufferSize = bufferSize, poolSize = 2, pollTimeoutMs = 15L)
        val writesAttempted = AtomicInteger(0)

        val failingStream = object : OutputStream() {
            override fun write(b: Int) {
                throw IOException("Simulated disk full")
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (writesAttempted.incrementAndGet() >= 3) {
                    throw IOException("Simulated ENOSPC on Android TV storage")
                }
            }
        }

        val totalToProduce = 64L * 1024L * 1024L // 64 MiB
        var produced = 0L
        var caught: Throwable? = null
        try {
            writer.transfer(
                readInto = { buf, off, len ->
                    if (produced >= totalToProduce) {
                        -1
                    } else {
                        val n = minOf(len.toLong(), 8192L, totalToProduce - produced).toInt()
                        buf.fill(0x5A, off, off + n)
                        produced += n
                        n
                    }
                },
                outputStream = failingStream,
                cancelFlag = AtomicBoolean(false),
                computeSha256 = false
            )
        } catch (t: Throwable) {
            caught = t
        }

        assertNotNull("Expected IOException from disk writer", caught)
        assertTrue("Expected IOException, got ${caught?.javaClass}", caught is IOException)
        assertTrue(caught!!.message.orEmpty().contains("ENOSPC"))
    }

    @Test
    fun testSha256SkippedWhenHeaderAbsentAndVerifiedWhenProvidedIncludingChunkedUpload() {
        val payload = ByteArray(2 * 1024 * 1024 + 513) { ((it * 13 + 7) and 0xFF).toByte() }
        val expectedSha = sha256Hex(payload)
        val octet = "application/octet-stream".toMediaType()

        // 1. Upload WITHOUT X-FastLink-Sha256 using Transfer-Encoding: chunked + Connection: close
        val chunkedBody = object : RequestBody() {
            override fun contentType(): MediaType = octet
            override fun contentLength(): Long = -1L // forces Transfer-Encoding: chunked
            override fun writeTo(sink: BufferedSink) {
                var offset = 0
                while (offset < payload.size) {
                    val count = minOf(32 * 1024, payload.size - offset)
                    sink.write(payload, offset, count)
                    offset += count
                }
            }
        }

        val noHashResp = client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/upload")
                .header("Connection", "close")
                .header(FastLinkServer.HEADER_FILENAME, "ChunkedNoHash.mkv")
                .header(FastLinkServer.HEADER_KIND, "video")
                .header(FastLinkServer.HEADER_TOTAL_BYTES, payload.size.toString())
                .post(chunkedBody)
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            json.decodeFromString<UploadSuccessDto>(resp.body!!.string())
        }
        assertEquals("ok", noHashResp.status)
        assertEquals(payload.size.toLong(), noHashResp.bytes)
        assertArrayEquals(payload, File(noHashResp.savedPath).readBytes())
        assertTrue(
            "Expected diagnostics log showing sha256=skipped, readCalls, writeCalls, avgWriteKiB, poolMiB, maxDiskWriteMs, got: $diagLogs",
            diagLogs.any {
                it.contains("ChunkedNoHash.mkv") &&
                    it.contains("sha256=skipped") &&
                    it.contains("MB/s") &&
                    it.contains("readCalls=") &&
                    it.contains("avgReadKiB=") &&
                    it.contains("writeCalls=") &&
                    it.contains("avgWriteKiB=") &&
                    it.contains("poolMiB=") &&
                    it.contains("maxDiskWriteMs=") &&
                    it.contains("socketWaitMs=") &&
                    it.contains("diskWaitMs=")
            }
        )

        // 2. Upload WITH valid X-FastLink-Sha256 (fixed Content-Length) -> 200 OK & sha256=verified
        val withHashResp = client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/upload")
                .header("Connection", "close")
                .header(FastLinkServer.HEADER_FILENAME, "FixedWithHash.mkv")
                .header(FastLinkServer.HEADER_KIND, "video")
                .header(FastLinkServer.HEADER_TOTAL_BYTES, payload.size.toString())
                .header(FastLinkServer.HEADER_SHA256, expectedSha)
                .post(payload.toRequestBody(octet))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            json.decodeFromString<UploadSuccessDto>(resp.body!!.string())
        }
        assertEquals(payload.size.toLong(), withHashResp.bytes)
        assertArrayEquals(payload, File(withHashResp.savedPath).readBytes())
        assertTrue(
            "Expected diagnostics log showing sha256=verified, got: $diagLogs",
            diagLogs.any { it.contains("FixedWithHash.mkv") && it.contains("sha256=verified") }
        )

        // 3. Upload WITH wrong X-FastLink-Sha256 -> 422 and no leftover .part files
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/upload")
                .header(FastLinkServer.HEADER_FILENAME, "BadHash.mkv")
                .header(FastLinkServer.HEADER_KIND, "video")
                .header(FastLinkServer.HEADER_TOTAL_BYTES, payload.size.toString())
                .header(FastLinkServer.HEADER_SHA256, "0".repeat(64))
                .post(payload.toRequestBody(octet))
                .build()
        ).execute().use { resp ->
            assertEquals(422, resp.code)
        }
        val leftoverParts = tempDir.listFiles()?.filter { it.name.endsWith(".part") }.orEmpty()
        assertTrue("Expected no leftover .part files after mismatch, found: $leftoverParts", leftoverParts.isEmpty())
    }

    @Test
    fun testSmall32KiBReadsCoalesceIntoFull1MiBDiskWritesAndSmoothSpeedWindow() {
        // 4 MiB fed in 32 KiB fragments -> 128 readCalls coalesced into exactly 4 x 1 MiB writeCalls!
        val oneMiB = PooledUploadStreamWriter.DEFAULT_BUFFER_SIZE
        assertEquals(1024 * 1024, oneMiB)
        val totalSize = 4 * oneMiB
        val inputData = ByteArray(totalSize) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }

        val fragmentedInput = object : java.io.InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < inputData.size) inputData[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= inputData.size) return -1
                val chunk = minOf(len, 32 * 1024, inputData.size - pos)
                System.arraycopy(inputData, pos, b, off, chunk)
                pos += chunk
                return chunk
            }
        }

        val writeSizes = mutableListOf<Int>()
        val outBytes = ByteArrayOutputStream(totalSize)
        val trackingOut = object : OutputStream() {
            override fun write(b: Int) {
                writeSizes.add(1)
                outBytes.write(b)
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                writeSizes.add(len)
                outBytes.write(b, off, len)
            }
        }

        val writer = PooledUploadStreamWriter() // default 1 MiB blocks + adaptive 16..32 MiB pool
        val stats = writer.transferBlocking(
            inputStream = fragmentedInput,
            outputStream = trackingOut,
            cancelFlag = AtomicBoolean(false),
            computeSha256 = false
        )

        assertEquals(totalSize.toLong(), stats.bytesWritten)
        assertArrayEquals(inputData, outBytes.toByteArray())
        assertEquals(128L, stats.readCalls)
        assertEquals(4L, stats.writeCalls)
        assertTrue("writeCalls (${stats.writeCalls}) must be << readCalls (${stats.readCalls})", stats.writeCalls < stats.readCalls / 16)
        assertEquals(1024.0, stats.avgWriteKiB, 0.5)
        assertEquals(listOf(oneMiB, oneMiB, oneMiB, oneMiB), writeSizes)
        assertTrue("Adaptive poolMiB should be in 16..32, got ${stats.poolMiB}", stats.poolMiB in 16..32)

        // Adaptive pool sizing bounds check across 128 MiB, 192 MiB, 512 MiB heaps
        assertEquals(16, PooledUploadStreamWriter.computeAdaptivePoolCount(128L * 1024 * 1024))
        assertEquals(24, PooledUploadStreamWriter.computeAdaptivePoolCount(192L * 1024 * 1024))
        assertEquals(32, PooledUploadStreamWriter.computeAdaptivePoolCount(512L * 1024 * 1024))

        // Sliding-window 3-second UI speed smoothing absorbs a 600ms storage pause cleanly
        val meter = com.fasttv.app.fastlink.SlidingWindowSpeedMeter(windowMs = 3_000L)
        val mb = 1024L * 1024L
        assertEquals(0L, meter.recordAndComputeBytesPerSec(0L, 0L))
        assertEquals(30L * mb, meter.recordAndComputeBytesPerSec(1_000L, 30L * mb))
        assertEquals(30L * mb, meter.recordAndComputeBytesPerSec(2_000L, 60L * mb))
        // Simulate a 600ms eMMC writeback stall (0 new bytes for 600ms): speed stays ~23 MB/s, NOT 0 KB/s!
        val duringPause = meter.recordAndComputeBytesPerSec(2_600L, 60L * mb)
        assertTrue("Smoothed speed during 600ms pause should stay > 20 MB/s, got $duringPause", duringPause > 20L * mb)
    }
}
