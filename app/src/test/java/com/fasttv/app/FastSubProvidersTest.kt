package com.fasttv.app

import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.subtitles.ArchiveExtractionResult
import com.fasttv.app.subtitles.ImdbMatch
import com.fasttv.app.subtitles.ImdbResolver
import com.fasttv.app.subtitles.MediaFilenameParser
import com.fasttv.app.subtitles.OpenSubtitlesRestProvider
import com.fasttv.app.subtitles.OpenSubtitlesV3PublicProvider
import com.fasttv.app.subtitles.SubDlProvider
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.subtitles.SubtitleProviderId
import com.fasttv.app.subtitles.SubtitleSearchOrchestrator
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FastSubProvidersTest {
    private lateinit var tempDir: File

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("fastsub_providers_test").toFile()
    }

    @After
    fun teardown() {
        tempDir.deleteRecursively()
    }

    private fun startServer(engine: ApplicationEngine): Int {
        engine.start(wait = false)
        return runBlocking { engine.resolvedConnectors().first().port }
    }

    private fun buildSeasonPackZip(): ByteArray {
        return ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("Show.S01E01.ar.srt"))
                zos.write("1\n00:00:01,000 --> 00:00:02,000\nالحلقة الأولى\n".toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("Show.S01E02.ar.srt"))
                zos.write("1\n00:00:01,000 --> 00:00:02,000\nالحلقة الثانية\n".toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("INFO.txt"))
                zos.write("junk".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            baos.toByteArray()
        }
    }

    @Test(timeout = 20_000L)
    fun testParallelSearchFaultIsolationAndSeasonPackAutoMatch() {
        val seasonZip = buildSeasonPackZip()
        val capturedSubDlType = AtomicReference<String?>()
        val capturedOsAccept = AtomicReference<String?>()
        val capturedOsContentType = AtomicReference<String?>()

        val imdbServer = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/suggestion/{bucket}/{query}") {
                    call.respondText(
                        """{"d":[{"id":"tt0903747","l":"Breaking Bad","y":2008,"qid":"tvSeries"}]}""",
                        ContentType.Application.Json
                    )
                }
            }
        }
        val osV3Server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/subtitles/series/{id}") {
                    call.respondText("down", ContentType.Text.Plain, HttpStatusCode.InternalServerError)
                }
            }
        }
        val subDlServer = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/api/v1/subtitles") {
                    capturedSubDlType.set(call.request.queryParameters["type"])
                    call.respondText(
                        """{"status":true,"subtitles":[{"release_name":"Breaking.Bad.S01E02.1080p.WEB-DL-NTb","name":"BB S01","lang":"AR","url":"subtitle/bb-pack.zip","hi":false}]}""",
                        ContentType.Application.Json
                    )
                }
                get("/subtitle/bb-pack.zip") {
                    call.respondBytes(seasonZip, ContentType.Application.Zip)
                }
            }
        }
        val osRestServer = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/api/v1/subtitles") {
                    capturedOsAccept.set(call.request.header("Accept"))
                    capturedOsContentType.set(call.request.header("Content-Type"))
                    call.respondText(
                        """{"data":[{"id":"99","attributes":{"language":"en","release":"Breaking.Bad.S01E02.WEB-DL","download_count":250,"hearing_impaired":false,"moviehash_match":true,"files":[{"file_id":777,"file_name":"bb.s01e02.en.srt"}]}}]}""",
                        ContentType.Application.Json
                    )
                }
                post("/api/v1/download") {
                    val dlUrl = "http://127.0.0.1:${call.request.local.serverPort}/temp/bb.en.srt"
                    call.respondText(
                        """{"link":"$dlUrl","file_name":"bb.en.srt","remaining":19}""",
                        ContentType.Application.Json
                    )
                }
                get("/temp/bb.en.srt") {
                    call.respondText("1\n00:00:01,000 --> 00:00:02,000\nHello Jesse\n", ContentType.Text.Plain)
                }
            }
        }

        val imdbPort = startServer(imdbServer)
        val osV3Port = startServer(osV3Server)
        val subDlPort = startServer(subDlServer)
        val osRestPort = startServer(osRestServer)

        try {
            val query = MediaFilenameParser.parse("Breaking.Bad.S01E02.1080p.WEB-DL-NTb.mkv")
            val orchestrator = SubtitleSearchOrchestrator(
                imdbResolver = ImdbResolver(baseUrl = "http://127.0.0.1:$imdbPort"),
                providers = listOf(
                    OpenSubtitlesV3PublicProvider(baseUrl = "http://127.0.0.1:$osV3Port"),
                    SubDlProvider(
                        apiKey = "subdl-key",
                        apiBaseUrl = "http://127.0.0.1:$subDlPort",
                        downloadBaseUrl = "http://127.0.0.1:$subDlPort"
                    ),
                    OpenSubtitlesRestProvider(
                        apiKey = "os-key",
                        baseUrl = "http://127.0.0.1:$osRestPort"
                    )
                )
            )

            val report = runBlocking { orchestrator.search(query, movieHash = "0123456789abcdef") }
            assertNotNull(report.imdbMatch)
            assertEquals("tt0903747", report.imdbMatch?.imdbId)

            // Verify OpenSubtitles v3 failure did NOT block SubDL or OpenSubtitles REST
            val osV3Note = report.providerNotes.first { it.provider == SubtitleProviderId.OPENSUBTITLES_V3_PUBLIC }
            assertTrue(!osV3Note.success)
            assertEquals(1, report.arabicResults.size)
            assertEquals(1, report.englishResults.size)
            assertTrue(report.englishResults[0].isHashMatch)

            // Verify hardening headers/params
            assertEquals("tv", capturedSubDlType.get())
            assertEquals("application/json", capturedOsAccept.get())
            assertEquals("application/json", capturedOsContentType.get())

            // Verify SubDL download handles missing leading `/` and season-pack auto-matches S01E02!
            val arPayload = runBlocking { orchestrator.download(report.arabicResults[0]) }
            val extraction = SubtitleProcessor.processSubtitleBytesFromMemory(
                bytes = arPayload.bytes,
                originalName = arPayload.fileName,
                targetDir = tempDir,
                pairVideoName = query.rawFileName,
                query = query,
                applyRtlFix = true
            )
            assertTrue("Expected SingleExtracted for S01E02, got $extraction", extraction is ArchiveExtractionResult.SingleExtracted)
            val savedFile = (extraction as ArchiveExtractionResult.SingleExtracted).file
            val savedText = savedFile.readText(Charsets.UTF_8)
            assertTrue("Expected Episode 2 text, got: $savedText", savedText.contains("الحلقة الثانية"))
            assertTrue("Zip archive must be deleted", tempDir.listFiles()?.none { it.name.endsWith(".zip") } == true)
        } finally {
            imdbServer.stop(50, 200)
            osV3Server.stop(50, 200)
            subDlServer.stop(50, 200)
            osRestServer.stop(50, 200)
        }
    }

    @Test
    fun testOpenSubtitlesV3UrlWrappingAndHttpsUpgrade() {
        val bridge = "https://fastsub-bridge.mohndas060.workers.dev/"
        val rawHttp = "http://dl.opensubtitles.org/en/download/file/123.gz"
        val rawHttps = "https://dl.opensubtitles.org/ar/download/file/456.srt"

        // Blank bridge leaves URL untouched
        assertEquals(rawHttp, OpenSubtitlesV3PublicProvider.resolveDownloadUrl(rawHttp, ""))
        assertEquals(rawHttps, OpenSubtitlesV3PublicProvider.resolveDownloadUrl(rawHttps, "   "))

        // Upgrades http:// -> https:// before encoding and strips trailing slash on bridge
        val wrappedHttp = OpenSubtitlesV3PublicProvider.resolveDownloadUrl(rawHttp, bridge)
        assertEquals(
            "https://fastsub-bridge.mohndas060.workers.dev/dl?url=https%3A%2F%2Fdl.opensubtitles.org%2Fen%2Fdownload%2Ffile%2F123.gz",
            wrappedHttp
        )

        // Skips double-wrapping if already prefixed with normalized bridge
        assertEquals(
            wrappedHttp,
            OpenSubtitlesV3PublicProvider.resolveDownloadUrl(wrappedHttp, bridge)
        )
    }

    @Test(timeout = 20_000L)
    fun testDynamicBridgeRoutingForOpenSubtitlesRestAndV3Providers() {
        val capturedRestApiKey = AtomicReference<String?>()
        val capturedRestDownloadApiKey = AtomicReference<String?>()
        val capturedDlUrlParam = AtomicReference<String?>()
        val capturedV3Path = AtomicReference<String?>()

        val bridgeServer = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/api/v1/subtitles") {
                    capturedRestApiKey.set(call.request.header("Api-Key"))
                    call.respondText(
                        """{"data":[{"id":"10","attributes":{"language":"ar","release":"The.Matrix.1999","download_count":100,"hearing_impaired":false,"moviehash_match":false,"files":[{"file_id":555,"file_name":"matrix.ar.srt"}]}}]}""",
                        ContentType.Application.Json
                    )
                }
                post("/api/v1/download") {
                    capturedRestDownloadApiKey.set(call.request.header("Api-Key"))
                    val rewritten = "http://127.0.0.1:${call.request.local.serverPort}/dl?url=https%3A%2F%2Fvip.opensubtitles.com%2Frest.srt"
                    call.respondText(
                        """{"link":"$rewritten","file_name":"matrix.ar.srt","remaining":15}""",
                        ContentType.Application.Json
                    )
                }
                get("/v3/subtitles/movie/{id}") {
                    capturedV3Path.set(call.request.local.uri)
                    val alreadyBridged = "http://127.0.0.1:${call.request.local.serverPort}/dl?url=https%3A%2F%2Fdl.opensubtitles.org%2Fprewrapped.srt"
                    call.respondText(
                        """{"subtitles":[
                            {"id":"v3-http","url":"http://dl.opensubtitles.org/ar/v3.srt","lang":"ara","name":"Matrix.V3.AR"},
                            {"id":"v3-wrapped","url":"$alreadyBridged","lang":"eng","name":"Matrix.V3.EN"}
                        ]}""",
                        ContentType.Application.Json
                    )
                }
                get("/dl") {
                    val target = call.request.queryParameters["url"].orEmpty()
                    capturedDlUrlParam.set(target)
                    // Simulate Cloudflare Worker HTTPS-only guard
                    if (!target.startsWith("https://", ignoreCase = true)) {
                        call.respondText("Forbidden: HTTPS only", ContentType.Text.Plain, HttpStatusCode.Forbidden)
                        return@get
                    }
                    call.respondText("1\n00:00:01,000 --> 00:00:02,000\nBridged OK: $target\n", ContentType.Text.Plain)
                }
            }
        }

        val bridgePort = startServer(bridgeServer)
        val bridgeUrl = "http://127.0.0.1:$bridgePort/"

        try {
            // Start with blank settings (simulates app startup before /setup push)
            val liveSettings = AtomicReference(AppSettings(openSubtitlesApiKey = "", openSubtitlesBridgeUrl = ""))
            val restProvider = OpenSubtitlesRestProvider(
                apiKeyProvider = { liveSettings.get().openSubtitlesApiKey },
                baseUrl = "https://should-not-be-called.invalid",
                bridgeUrlProvider = { liveSettings.get().openSubtitlesBridgeUrl }
            )
            val v3Provider = OpenSubtitlesV3PublicProvider(
                baseUrl = "https://should-not-be-called.invalid",
                bridgeUrlProvider = { liveSettings.get().openSubtitlesBridgeUrl }
            )

            assertFalse(restProvider.isEnabled)

            // Dynamically push key & bridge URL at runtime without recreating providers
            liveSettings.set(
                AppSettings(
                    openSubtitlesApiKey = " LIVE_OS_KEY ",
                    openSubtitlesBridgeUrl = bridgeUrl
                )
            )
            assertTrue(restProvider.isEnabled)

            val query = MediaFilenameParser.parse("The.Matrix.1999.1080p.mkv")
            val match = ImdbMatch(imdbId = "tt0133093", title = "The Matrix", year = 1999)

            // REST provider routes search + download through bridge with live trimmed key
            val restResults = runBlocking { restProvider.search(query, match, null) }
            assertEquals(1, restResults.size)
            assertEquals("LIVE_OS_KEY", capturedRestApiKey.get())

            val restPayload = runBlocking { restProvider.download(restResults[0]) }
            assertEquals("LIVE_OS_KEY", capturedRestDownloadApiKey.get())
            assertEquals("https://vip.opensubtitles.com/rest.srt", capturedDlUrlParam.get())
            assertTrue(String(restPayload.bytes, Charsets.UTF_8).contains("Bridged OK"))

            // V3 provider routes to /v3/..., upgrades http:// -> https://, skips double-wrap
            val v3Results = runBlocking { v3Provider.search(query, match, null) }
            assertEquals("/v3/subtitles/movie/tt0133093.json", capturedV3Path.get())
            assertEquals(2, v3Results.size)

            val httpCandidate = v3Results.first { it.id == "osv3_v3-http" }
            assertEquals(
                "http://127.0.0.1:$bridgePort/dl?url=https%3A%2F%2Fdl.opensubtitles.org%2Far%2Fv3.srt",
                httpCandidate.downloadUrl
            )
            val v3Payload = runBlocking { v3Provider.download(httpCandidate) }
            assertEquals("https://dl.opensubtitles.org/ar/v3.srt", capturedDlUrlParam.get())
            assertTrue(String(v3Payload.bytes, Charsets.UTF_8).contains("Bridged OK"))

            val preWrappedCandidate = v3Results.first { it.id == "osv3_v3-wrapped" }
            assertEquals(
                "http://127.0.0.1:$bridgePort/dl?url=https%3A%2F%2Fdl.opensubtitles.org%2Fprewrapped.srt",
                preWrappedCandidate.downloadUrl
            )
            val preWrappedPayload = runBlocking { v3Provider.download(preWrappedCandidate) }
            assertEquals("https://dl.opensubtitles.org/prewrapped.srt", capturedDlUrlParam.get())
            assertTrue(String(preWrappedPayload.bytes, Charsets.UTF_8).contains("Bridged OK"))
        } finally {
            bridgeServer.stop(50, 200)
        }
    }
}
