package com.fasttv.app

import com.fasttv.app.data.model.ConfigKeysRequestDto
import com.fasttv.app.data.model.ConfigKeysResponseDto
import com.fasttv.app.data.model.DownloadSummaryDto
import com.fasttv.app.data.model.LinkRequestDto
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.fastlink.ConfigPinManager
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FastLinkConfigKeysTest {
    private lateinit var tempDir: File
    private lateinit var server: FastLinkServer
    private lateinit var pinManager: ConfigPinManager
    private lateinit var client: OkHttpClient
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile
    private var storedGeminiKey = ""
    @Volatile
    private var storedSubdlKey = ""

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("fastlink_keys_test").toFile()
        client = OkHttpClient()
        pinManager = ConfigPinManager(ttlMs = 60_000L)
        storedGeminiKey = ""
        storedSubdlKey = ""

        val callbacks = object : FastLinkServerCallbacks {
            override fun getDeviceName(): String = "Test TV"
            override fun getAppVersion(): String = "1.1.0-phase2"
            override fun getLanIp(): String = "127.0.0.1"
            override fun getStorageDir(): File = tempDir
            override fun getStorageSpace(): StorageSpace = StorageSpace(5_000_000_000L, 10_000_000_000L, tempDir.absolutePath)
            override fun getDownloadSummaries(): List<DownloadSummaryDto> = emptyList()
            override fun getActiveDownloadCount(): Int = 0
            override fun getActiveTransferCount(): Int = 0
            override suspend fun enqueueLink(request: LinkRequestDto): String = "id"
            override suspend fun onTransferUpdated(record: TransferRecord, persist: Boolean) = Unit
            override suspend fun onVideoUploaded(file: File, sizeBytes: Long) = Unit
            override suspend fun onSubtitleNeedsPairing(subtitleFile: File, targetDir: File) = Unit
            override suspend fun onSubtitlePaired(videoName: String, subtitleFile: File) = Unit
            override suspend fun onConfigKeysPush(request: ConfigKeysRequestDto): List<String> {
                val updated = mutableListOf<String>()
                request.geminiApiKey?.let {
                    storedGeminiKey = it
                    updated.add("geminiApiKey")
                }
                request.subdlApiKey?.let {
                    storedSubdlKey = it
                    updated.add("subdlApiKey")
                }
                return updated
            }
        }

        server = FastLinkServer(callbacks = callbacks, pinManager = pinManager)
        server.start(0)
    }

    @After
    fun teardown() {
        server.stop()
        tempDir.deleteRecursively()
    }

    private fun baseUrl(): String = "http://127.0.0.1:${server.actualPort}"

    @Test
    fun testRejectsWrongAndExpiredPinAndAcceptsValidSingleUsePinWithoutLeaking() {
        val jsonMedia = "application/json".toMediaType()
        val activePin = pinManager.generatePin()

        // Wrong PIN -> 403
        val wrongReq = ConfigKeysRequestDto(pin = "0000".takeIf { it != activePin.pin } ?: "9999", geminiApiKey = "SECRET_GEMINI_123")
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/config/keys")
                .post(json.encodeToString(wrongReq).toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            assertEquals(403, resp.code)
        }
        assertEquals("", storedGeminiKey)

        // Valid PIN -> 200 OK
        val validReq = ConfigKeysRequestDto(
            pin = activePin.pin,
            geminiApiKey = "SECRET_GEMINI_123",
            subdlApiKey = "SECRET_SUBDL_456"
        )
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/config/keys")
                .post(json.encodeToString(validReq).toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val dto = json.decodeFromString<ConfigKeysResponseDto>(resp.body!!.string())
            assertEquals("ok", dto.status)
            assertTrue(dto.updatedFields.contains("geminiApiKey"))
            assertTrue(dto.updatedFields.contains("subdlApiKey"))
        }
        assertEquals("SECRET_GEMINI_123", storedGeminiKey)
        assertEquals("SECRET_SUBDL_456", storedSubdlKey)

        // Reuse same PIN -> 403 (invalidated after successful use)
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/config/keys")
                .post(json.encodeToString(validReq).toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            assertEquals(403, resp.code)
        }

        // Security: ZERO secrets leak in /api/v1/info or /api/v1/status
        client.newCall(Request.Builder().url("${baseUrl()}/api/v1/info").get().build()).execute().use { resp ->
            val body = resp.body!!.string()
            assertFalse(body.contains("SECRET_GEMINI_123"))
            assertFalse(body.contains("SECRET_SUBDL_456"))
            assertFalse(body.contains(activePin.pin))
        }
        client.newCall(Request.Builder().url("${baseUrl()}/api/v1/status").get().build()).execute().use { resp ->
            val body = resp.body!!.string()
            assertFalse(body.contains("SECRET_GEMINI_123"))
            assertFalse(body.contains("SECRET_SUBDL_456"))
        }
    }

    @Test
    fun testExpiredPinRejected() {
        val expiredManager = ConfigPinManager(ttlMs = 1_000L)
        val generated = expiredManager.generatePin(nowMs = 10_000L)
        assertFalse(expiredManager.validateAndConsume(generated.pin, nowMs = 12_000L))
    }
}
