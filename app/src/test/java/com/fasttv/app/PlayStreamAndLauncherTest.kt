package com.fasttv.app

import com.fasttv.app.data.model.DownloadSummaryDto
import com.fasttv.app.data.model.ErrorResponseDto
import com.fasttv.app.data.model.LinkRequestDto
import com.fasttv.app.data.model.PlayStreamResponseDto
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.data.persistence.AppStateRepository
import com.fasttv.app.fastlink.FastLinkServer
import com.fasttv.app.fastlink.FastLinkServerCallbacks
import com.fasttv.app.fastlink.PlayStreamValidationResult
import com.fasttv.app.fastlink.PlayStreamValidator
import com.fasttv.app.fastlink.StorageSpace
import com.fasttv.app.fastlink.ValidatedPlayStreamRequest
import com.fasttv.app.util.PlayStreamLaunchResult
import com.fasttv.app.util.StreamLaunchPlan
import com.fasttv.app.util.StreamPlayerIntentSpec
import com.fasttv.app.util.StreamPlayerLaunchPlanner
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PlayStreamAndLauncherTest {
    private lateinit var tempDir: File
    private lateinit var server: FastLinkServer
    private lateinit var client: OkHttpClient
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile
    private var nextLaunchResult: PlayStreamLaunchResult = PlayStreamLaunchResult.Launched("Launched")

    private val receivedRequests = mutableListOf<ValidatedPlayStreamRequest>()

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("fastlink_play_stream_test").toFile()
        client = OkHttpClient()
        receivedRequests.clear()
        nextLaunchResult = PlayStreamLaunchResult.Launched("Launched")

        val callbacks = object : FastLinkServerCallbacks {
            override fun getDeviceName(): String = "Test TV"
            override fun getAppVersion(): String = "1.2.3-test"
            override fun getLanIp(): String = "192.168.1.50"
            override fun getStorageDir(): File = tempDir
            override fun getStorageSpace(): StorageSpace =
                StorageSpace(5_000_000_000L, 10_000_000_000L, tempDir.absolutePath)

            override fun getDownloadSummaries(): List<DownloadSummaryDto> = emptyList()
            override fun getActiveDownloadCount(): Int = 0
            override fun getActiveTransferCount(): Int = 0
            override suspend fun enqueueLink(request: LinkRequestDto): String = "dl-1"
            override suspend fun onTransferUpdated(record: TransferRecord, persist: Boolean) = Unit
            override suspend fun onVideoUploaded(file: File, sizeBytes: Long) = Unit
            override suspend fun onSubtitleNeedsPairing(subtitleFile: File, targetDir: File) = Unit
            override suspend fun onSubtitlePaired(videoName: String, subtitleFile: File) = Unit
            override suspend fun onPlayStream(request: ValidatedPlayStreamRequest): PlayStreamLaunchResult {
                receivedRequests.add(request)
                return nextLaunchResult
            }
        }

        server = FastLinkServer(callbacks = callbacks)
        server.start(0)
    }

    @After
    fun teardown() {
        server.stop()
        tempDir.deleteRecursively()
    }

    private fun baseUrl(): String = "http://127.0.0.1:${server.actualPort}"

    @Test
    fun testPlayStreamValidationValidMkvWithSubtitleAndTenGbSize() {
        val raw = """
            {
              "protocol_version": 1,
              "stream_url": "http://192.168.1.25:47680/stream/0123456789abcdef0123456789abcdef/video.mkv",
              "subtitle_url": "http://192.168.1.25:47680/sub/0123456789abcdef0123456789abcdef/sub.srt",
              "title": "Dune.Part.Two.2024.2160p.mkv",
              "mime_type": "video/x-matroska",
              "file_size": 10146860236
            }
        """.trimIndent()

        val result = PlayStreamValidator.parseAndValidate(raw)
        assertTrue(result is PlayStreamValidationResult.Valid)
        val req = (result as PlayStreamValidationResult.Valid).request
        assertEquals(1, req.protocolVersion)
        assertEquals("http://192.168.1.25:47680/stream/0123456789abcdef0123456789abcdef/video.mkv", req.streamUrl)
        assertEquals("http://192.168.1.25:47680/sub/0123456789abcdef0123456789abcdef/sub.srt", req.subtitleUrl)
        assertEquals("Dune.Part.Two.2024.2160p.mkv", req.title)
        assertEquals("video/x-matroska", req.mimeType)
        assertEquals(10_146_860_236L, req.fileSize)
    }

    @Test
    fun testPlayStreamValidationExplicitJsonNullSubtitleIsNullNotLiteralString() {
        val raw = """
            {
              "protocol_version": 1,
              "stream_url": "http://10.0.0.15:8080/stream/abcdef0123456789abcdef0123456789/video.mp4",
              "subtitle_url": null,
              "title": "Sample.mp4",
              "mime_type": "video/mp4",
              "file_size": 12884901888
            }
        """.trimIndent()

        val result = PlayStreamValidator.parseAndValidate(raw)
        assertTrue(result is PlayStreamValidationResult.Valid)
        val req = (result as PlayStreamValidationResult.Valid).request
        assertNull("Explicit JSON null must become Kotlin null, never \"null\"", req.subtitleUrl)
        assertEquals(12_884_901_888L, req.fileSize)
    }

    @Test
    fun testPrivateIpv4LiteralValidationCoversAllPrivateRangesAndRejectsUnsafeInputs() {
        // Valid private IPv4 ranges
        assertTrue(PlayStreamValidator.isValidPrivateLanHttpUrl("http://10.0.0.1:8080/stream/a/video.mkv"))
        assertTrue(PlayStreamValidator.isValidPrivateLanHttpUrl("http://10.255.255.254:65535/stream/a/video.mkv"))
        assertTrue(PlayStreamValidator.isValidPrivateLanHttpUrl("http://172.16.0.1:1/stream/a/video.mkv"))
        assertTrue(PlayStreamValidator.isValidPrivateLanHttpUrl("http://172.31.255.254:8080/stream/a/video.mkv"))
        assertTrue(PlayStreamValidator.isValidPrivateLanHttpUrl("http://192.168.0.1:8080/stream/a/video.mkv"))
        assertTrue(PlayStreamValidator.isValidPrivateLanHttpUrl("http://169.254.12.34:9000/stream/a/video.mkv"))

        // Reject hostnames, public IPs, loopback, non-http schemes, invalid ports, octal IPs, userinfo
        val rejected = listOf(
            "http://phone.local:8080/stream/a/video.mkv",
            "http://localhost:8080/stream/a/video.mkv",
            "http://example.com:8080/stream/a/video.mkv",
            "http://127.0.0.1:8080/stream/a/video.mkv",
            "http://8.8.8.8:8080/stream/a/video.mkv",
            "http://172.15.255.255:8080/stream/a/video.mkv",
            "http://172.32.0.1:8080/stream/a/video.mkv",
            "https://192.168.1.10:8080/stream/a/video.mkv",
            "file:///storage/emulated/0/movie.mkv",
            "content://media/external/video/media/42",
            "javascript:alert(1)",
            "http://192.168.1.10:0/stream/a/video.mkv",
            "http://192.168.1.10:65536/stream/a/video.mkv",
            "http://010.0.0.1:8080/stream/a/video.mkv",
            "http://user@192.168.1.10:8080/stream/a/video.mkv",
            "http://192.168.1.256:8080/stream/a/video.mkv",
            "http://[::1]:8080/stream/a/video.mkv"
        )
        for (url in rejected) {
            assertFalse("Expected URL to be rejected: $url", PlayStreamValidator.isValidPrivateLanHttpUrl(url))
        }
    }

    @Test
    fun testPlayStreamHttpEndpointSuccessValidationAndBalRefusal() {
        val jsonMedia = "application/json; charset=UTF-8".toMediaType()

        // 1. Valid request -> 200 OK with exact {"status":"ok","message":"Launched"}
        val validBody = """
            {
              "protocol_version": 1,
              "stream_url": "http://192.168.1.40:49152/stream/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/video.mkv",
              "subtitle_url": null,
              "title": "Movie.mkv",
              "mime_type": "video/x-matroska",
              "file_size": 10146860236
            }
        """.trimIndent()
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/play-stream")
                .header("Accept", "application/json")
                .post(validBody.toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val bodyStr = resp.body!!.string()
            val dto = json.decodeFromString<PlayStreamResponseDto>(bodyStr)
            assertEquals("ok", dto.status)
            assertEquals("Launched", dto.message)
        }
        assertEquals(1, receivedRequests.size)
        assertNull(receivedRequests[0].subtitleUrl)
        assertEquals(10_146_860_236L, receivedRequests[0].fileSize)

        // 2. Hostname / public IP / non-http -> 400 Bad Request
        val badPayloads = listOf(
            """{"protocol_version":1,"stream_url":"http://myhost.local:8080/v.mkv","subtitle_url":null,"title":"x","mime_type":"video/x-matroska","file_size":100}""",
            """{"protocol_version":1,"stream_url":"http://8.8.8.8:8080/v.mkv","subtitle_url":null,"title":"x","mime_type":"video/x-matroska","file_size":100}""",
            """{"protocol_version":1,"stream_url":"file:///sdcard/v.mkv","subtitle_url":null,"title":"x","mime_type":"video/x-matroska","file_size":100}""",
            """{"protocol_version":1,"stream_url":"http://192.168.1.40:8080/v.mkv","subtitle_url":"http://evil.com:8080/s.srt","title":"x","mime_type":"video/x-matroska","file_size":100}"""
        )
        for (bad in badPayloads) {
            client.newCall(
                Request.Builder()
                    .url("${baseUrl()}/api/v1/play-stream")
                    .post(bad.toRequestBody(jsonMedia))
                    .build()
            ).execute().use { resp ->
                assertEquals("Expected 400 for payload: $bad", 400, resp.code)
            }
        }

        // 3. BAL refusal when Fast TV Activity is not visible -> 409 (NEVER 404/405/501)
        nextLaunchResult = PlayStreamLaunchResult.ForegroundRequired()
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/v1/play-stream")
                .post(validBody.toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            assertEquals(409, resp.code)
            assertNotEquals(404, resp.code)
            assertNotEquals(405, resp.code)
            assertNotEquals(501, resp.code)
            val err = json.decodeFromString<ErrorResponseDto>(resp.body!!.string())
            assertEquals("error", err.status)
            assertEquals("افتح تطبيق Fast TV على التلفزيون أولاً", err.message)
        }
    }

    @Test
    fun testStreamPlayerLaunchPlannerMimeFallbackSubtitlesPreferredPackageAndBal() {
        val reqWithSub = ValidatedPlayStreamRequest(
            protocolVersion = 1,
            streamUrl = "http://192.168.1.20:8080/stream/deadbeefdeadbeefdeadbeefdeadbeef/video.mkv",
            subtitleUrl = "http://192.168.1.20:8080/sub/deadbeefdeadbeefdeadbeefdeadbeef/sub.srt",
            title = "Interstellar.mkv",
            mimeType = "video/x-matroska",
            fileSize = 10_146_860_236L
        )
        val reqNoSub = reqWithSub.copy(subtitleUrl = null)

        // 1. BAL refusal when not in foreground and no exemption
        val blocked = StreamPlayerLaunchPlanner.plan(
            request = reqWithSub,
            preferredPackage = null,
            hasForegroundActivity = false,
            hasBalExemption = false,
            canResolve = { _, _ -> true }
        )
        assertTrue(blocked is StreamLaunchPlan.BlockedByBackground)
        assertEquals(
            "افتح تطبيق Fast TV على التلفزيون أولاً",
            (blocked as StreamLaunchPlan.BlockedByBackground).message
        )

        // 2. Exact MIME fails -> automatically falls back to video/* with subtitle extras present
        val fallbackMimePlan = StreamPlayerLaunchPlanner.plan(
            request = reqWithSub,
            preferredPackage = null,
            hasForegroundActivity = true,
            hasBalExemption = false,
            canResolve = { mime, _ -> mime == "video/*" }
        )
        assertTrue(fallbackMimePlan is StreamLaunchPlan.Ready)
        val spec = (fallbackMimePlan as StreamLaunchPlan.Ready).primary
        assertEquals(StreamPlayerIntentSpec.ACTION_VIEW, spec.action)
        assertEquals("video/*", spec.mimeType)
        assertEquals("Interstellar.mkv", spec.title)
        assertTrue(spec.useChooser)
        assertFalse(spec.addNewTaskFlag)
        assertTrue(spec.hasSubtitleExtras)
        assertEquals(reqWithSub.subtitleUrl, spec.subtitlesLocation)
        assertEquals(listOf(reqWithSub.subtitleUrl!!), spec.subsUris)
        assertEquals(listOf(reqWithSub.subtitleUrl!!), spec.subsEnableUris)
        assertEquals(listOf("Interstellar.mkv"), spec.subsNames)

        // 3. When subtitleUrl is null -> subtitle extras completely omitted
        val noSubPlan = StreamPlayerLaunchPlanner.plan(
            request = reqNoSub,
            preferredPackage = null,
            hasForegroundActivity = true,
            hasBalExemption = false,
            canResolve = { mime, _ -> mime == "video/x-matroska" }
        ) as StreamLaunchPlan.Ready
        assertEquals("video/x-matroska", noSubPlan.primary.mimeType)
        assertFalse(noSubPlan.primary.hasSubtitleExtras)
        assertNull(noSubPlan.primary.subtitlesLocation)
        assertTrue(noSubPlan.primary.subsUris.isEmpty())
        assertTrue(noSubPlan.primary.subsEnableUris.isEmpty())
        assertTrue(noSubPlan.primary.subsNames.isEmpty())

        // 4. Preferred package installed -> targets preferred package directly + keeps chooser fallback
        val preferredPlan = StreamPlayerLaunchPlanner.plan(
            request = reqWithSub,
            preferredPackage = "com.brouken.player",
            hasForegroundActivity = true,
            hasBalExemption = false,
            canResolve = { _, _ -> true }
        ) as StreamLaunchPlan.Ready
        assertEquals("com.brouken.player", preferredPlan.primary.targetPackage)
        assertFalse(preferredPlan.primary.useChooser)
        assertEquals("video/x-matroska", preferredPlan.primary.mimeType)
        assertEquals(null, preferredPlan.fallback?.targetPackage)
        assertEquals(true, preferredPlan.fallback?.useChooser)

        // 5. Preferred package uninstalled -> seamlessly falls back to default chooser
        val uninstalledPreferredPlan = StreamPlayerLaunchPlanner.plan(
            request = reqWithSub,
            preferredPackage = "com.removed.player",
            hasForegroundActivity = false,
            hasBalExemption = true,
            canResolve = { mime, pkg -> pkg == null && mime == "video/*" }
        ) as StreamLaunchPlan.Ready
        assertNull(uninstalledPreferredPlan.primary.targetPackage)
        assertTrue(uninstalledPreferredPlan.primary.useChooser)
        assertTrue("Non-Activity BAL-exempt launch must set NEW_TASK flag", uninstalledPreferredPlan.primary.addNewTaskFlag)
        assertEquals("video/*", uninstalledPreferredPlan.primary.mimeType)

        // 6. No player installed -> NoPlayerInstalled
        val noPlayerPlan = StreamPlayerLaunchPlanner.plan(
            request = reqNoSub,
            preferredPackage = null,
            hasForegroundActivity = true,
            hasBalExemption = false,
            canResolve = { _, _ -> false }
        )
        assertTrue(noPlayerPlan is StreamLaunchPlan.NoPlayerInstalled)
    }

    @Test
    fun testPreferredPlayerSettingPersistenceInRepository() {
        val repo = AppStateRepository(File(tempDir, "pref_player_state"))
        assertNull(repo.settings.value.preferredStreamPlayerPackage)

        val saved = runBlocking {
            repo.updateSettings { it.copy(preferredStreamPlayerPackage = "  org.videolan.vlc  ") }
        }
        assertEquals("org.videolan.vlc", saved.preferredStreamPlayerPackage)

        // Reload from disk
        val reloaded = AppStateRepository(File(tempDir, "pref_player_state"))
        assertEquals("org.videolan.vlc", reloaded.settings.value.preferredStreamPlayerPackage)

        // Clear back to auto/chooser
        val cleared = runBlocking {
            reloaded.updateSettings { it.copy(preferredStreamPlayerPackage = "   ") }
        }
        assertNull(cleared.preferredStreamPlayerPackage)
    }
}
