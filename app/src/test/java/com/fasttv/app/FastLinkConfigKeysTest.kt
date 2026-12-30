package com.fasttv.app

import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.data.model.ConfigKeysRequestDto
import com.fasttv.app.data.model.ConfigKeysResponseDto
import com.fasttv.app.data.model.DownloadSummaryDto
import com.fasttv.app.data.model.LinkRequestDto
import com.fasttv.app.data.model.RootServiceDto
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.data.persistence.AppStateRepository
import com.fasttv.app.fastlink.ConfigPinManager
import com.fasttv.app.fastlink.FastLinkServer
import com.fasttv.app.fastlink.FastLinkServerCallbacks
import com.fasttv.app.fastlink.StorageSpace
import kotlinx.coroutines.runBlocking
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
    @Volatile
    private var storedOsKey = ""
    @Volatile
    private var storedBridgeUrl = ""
    @Volatile
    private var storedGithubToken = ""

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("fastlink_keys_test").toFile()
        client = OkHttpClient()
        pinManager = ConfigPinManager(ttlMs = 60_000L)
        storedGeminiKey = ""
        storedSubdlKey = ""
        storedOsKey = ""
        storedBridgeUrl = ""
        storedGithubToken = ""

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
                request.openSubtitlesApiKey?.let {
                    storedOsKey = it
                    updated.add("openSubtitlesApiKey")
                }
                request.openSubtitlesBridgeUrl?.let {
                    storedBridgeUrl = it
                    updated.add("openSubtitlesBridgeUrl")
                }
                request.githubToken?.let {
                    storedGithubToken = it
                    updated.add("githubToken")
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

    @Test
    fun testBridgeUrlNormalizationAndRepositoryPersistence() {
        assertEquals("", AppSettings.normalizeBridgeUrl(""))
        assertEquals("", AppSettings.normalizeBridgeUrl("   \n\t  "))
        assertEquals("", AppSettings.normalizeBridgeUrl("https://"))
        assertEquals("", AppSettings.normalizeBridgeUrl("http:///"))
        assertEquals(
            "https://fastsub-bridge.mohndas060.workers.dev",
            AppSettings.normalizeBridgeUrl("  fastsub-bridge.mohndas060.workers.dev/  \n")
        )
        assertEquals(
            "https://fastsub-bridge.mohndas060.workers.dev",
            AppSettings.normalizeBridgeUrl("HTTPS://fastsub-bridge.mohndas060.workers.dev///")
        )
        assertEquals(
            "http://192.168.1.50:8787",
            AppSettings.normalizeBridgeUrl("  http://192.168.1.50:8787/ ")
        )
        assertEquals(
            "fastsub-bridge.mohndas060.workers.dev",
            AppSettings.extractBridgeHost("https://fastsub-bridge.mohndas060.workers.dev/")
        )
        assertEquals(
            "192.168.1.50:8787",
            AppSettings.extractBridgeHost("http://192.168.1.50:8787/")
        )
        assertEquals("", AppSettings.extractBridgeHost(""))

        val repo = AppStateRepository(File(tempDir, "repo_state"))
        val updated = runBlocking {
            repo.updateSettings {
                it.copy(
                    openSubtitlesBridgeUrl = "  fastsub-bridge.mohndas060.workers.dev/  ",
                    openSubtitlesApiKey = "  OS_KEY_TRIM \n",
                    subdlApiKey = "\tSUBDL_TRIM  "
                )
            }
        }
        assertEquals("https://fastsub-bridge.mohndas060.workers.dev", updated.openSubtitlesBridgeUrl)
        assertEquals("OS_KEY_TRIM", updated.openSubtitlesApiKey)
        assertEquals("SUBDL_TRIM", updated.subdlApiKey)
    }

    @Test
    fun testConfigKeysTrimsValuesAndUpdatesOrClearsBridgeUrl() {
        val jsonMedia = "application/json".toMediaType()

        // Push keys with accidental mobile copy-paste spaces/newlines and scheme-less bridge URL
        val pin1 = pinManager.generatePin()
        val req1 = ConfigKeysRequestDto(
            pin = " ${pin1.pin} ",
            subdlApiKey = "  SECRET_SUBDL \t",
            openSubtitlesApiKey = "  SECRET_OS_KEY \n",
            openSubtitlesBridgeUrl = "  fastsub-bridge.example.workers.dev///  ",
            geminiApiKey = "\nSECRET_GEMINI_999  "
        )
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/config/keys")
                .post(json.encodeToString(req1).toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val dto = json.decodeFromString<ConfigKeysResponseDto>(resp.body!!.string())
            assertTrue(dto.updatedFields.contains("openSubtitlesBridgeUrl"))
        }
        assertEquals("SECRET_SUBDL", storedSubdlKey)
        assertEquals("SECRET_OS_KEY", storedOsKey)
        assertEquals("https://fastsub-bridge.example.workers.dev", storedBridgeUrl)
        assertEquals("SECRET_GEMINI_999", storedGeminiKey)

        // Push with openSubtitlesBridgeUrl = null leaves existing bridge URL unchanged
        val pin2 = pinManager.generatePin()
        val req2 = ConfigKeysRequestDto(
            pin = pin2.pin,
            openSubtitlesBridgeUrl = null,
            subdlApiKey = "UPDATED_SUBDL"
        )
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/config/keys")
                .post(json.encodeToString(req2).toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val dto = json.decodeFromString<ConfigKeysResponseDto>(resp.body!!.string())
            assertFalse(dto.updatedFields.contains("openSubtitlesBridgeUrl"))
        }
        assertEquals("UPDATED_SUBDL", storedSubdlKey)
        assertEquals("https://fastsub-bridge.example.workers.dev", storedBridgeUrl)

        // Push with openSubtitlesBridgeUrl = "" clears bridge URL back to direct mode
        val pin3 = pinManager.generatePin()
        val req3 = ConfigKeysRequestDto(
            pin = pin3.pin,
            openSubtitlesBridgeUrl = ""
        )
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/config/keys")
                .post(json.encodeToString(req3).toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val dto = json.decodeFromString<ConfigKeysResponseDto>(resp.body!!.string())
            assertTrue(dto.updatedFields.contains("openSubtitlesBridgeUrl"))
        }
        assertEquals("", storedBridgeUrl)
    }

    @Test
    fun testSetupPageServesUtf8HtmlWithNoLeakedSecretsAndRootRedirectsForBrowsers() {
        storedGeminiKey = "SECRET_GEMINI_123"
        storedSubdlKey = "SECRET_SUBDL_456"
        storedOsKey = "SECRET_OS_789"
        storedBridgeUrl = "https://secret-bridge.workers.dev"
        storedGithubToken = "ghp_SECRET_999"
        val activePin = pinManager.generatePin()

        client.newCall(Request.Builder().url("${baseUrl()}/setup").get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            val contentType = resp.header("Content-Type").orEmpty()
            assertTrue("Expected text/html, got: $contentType", contentType.contains("text/html", ignoreCase = true))
            assertTrue("Expected UTF-8 charset, got: $contentType", contentType.contains("utf-8", ignoreCase = true))
            assertEquals("no-store", resp.header("Cache-Control"))

            val html = resp.body!!.string()
            assertTrue(html.contains("<meta charset=\"UTF-8\">"))
            assertTrue(html.contains("dir=\"rtl\""))
            assertTrue(html.contains("رمز PIN"))
            assertTrue(html.contains("id=\"pin\""))
            assertTrue(html.contains("id=\"subdlApiKey\""))
            assertTrue(html.contains("id=\"openSubtitlesApiKey\""))
            assertTrue(html.contains("id=\"openSubtitlesBridgeUrl\""))
            assertTrue(html.contains("id=\"geminiApiKey\""))
            assertTrue(html.contains("id=\"geminiModel\""))
            assertTrue(html.contains("/api/v1/config/keys"))

            // SECURITY: ZERO secrets or active PIN leaked in HTML
            assertFalse(html.contains("SECRET_GEMINI_123"))
            assertFalse(html.contains("SECRET_SUBDL_456"))
            assertFalse(html.contains("SECRET_OS_789"))
            assertFalse(html.contains("secret-bridge.workers.dev"))
            assertFalse(html.contains("ghp_SECRET_999"))
            assertFalse(html.contains(activePin.pin))
        }

        // Browser GET / redirects to /setup; API GET / stays JSON
        val noRedirectClient = client.newBuilder().followRedirects(false).build()
        noRedirectClient.newCall(
            Request.Builder()
                .url("${baseUrl()}/")
                .header("Accept", "text/html,application/xhtml+xml")
                .get()
                .build()
        ).execute().use { resp ->
            assertEquals(302, resp.code)
            assertEquals("/setup", resp.header("Location"))
        }

        noRedirectClient.newCall(
            Request.Builder()
                .url("${baseUrl()}/")
                .header("Accept", "application/json")
                .get()
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val dto = json.decodeFromString<RootServiceDto>(resp.body!!.string())
            assertEquals("fastlink-v1", dto.service)
        }
    }
}
