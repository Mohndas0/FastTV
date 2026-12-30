package com.fasttv.app

import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.subtitles.AiSubtitleTranslator
import com.fasttv.app.subtitles.DownloadedSubtitlePayload
import com.fasttv.app.subtitles.FastSubEngine
import com.fasttv.app.subtitles.SrtCue
import com.fasttv.app.subtitles.SrtParser
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.subtitles.SubtitleSyncTool
import com.fasttv.app.subtitles.TranslationProgress
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class AiSubtitleTranslatorTest {
    private lateinit var tempDir: File
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("ai_translator_test").toFile()
    }

    @After
    fun teardown() {
        tempDir.deleteRecursively()
    }

    private fun startServer(engine: ApplicationEngine): Int {
        engine.start(wait = false)
        return runBlocking { engine.resolvedConnectors().first().port }
    }

    private fun wrapGeminiTextResponse(innerJson: String): String {
        val escaped = innerJson.replace("\\", "\\\\").replace("\"", "\\\"")
        return """{"candidates":[{"content":{"parts":[{"text":"$escaped"}]}}]}"""
    }

    @Test(timeout = 20_000L)
    fun testMultiBatchContextMissingCueRetry429BackoffAndHiStrip() {
        val callCount = AtomicInteger(0)
        val capturedRequestBodies = CopyOnWriteArrayList<String>()
        val simulated429Once = AtomicInteger(0)
        val simulatedMissingOnce = AtomicInteger(0)

        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                post("/v1beta/models/{model}:generateContent") {
                    val body = call.receiveText()
                    capturedRequestBodies.add(body)
                    val seq = callCount.incrementAndGet()

                    // Verify hardening: BLOCK_NONE safety settings & responseMimeType JSON
                    val reqObj = json.parseToJsonElement(body).jsonObject
                    val genCfg = reqObj["generationConfig"]?.jsonObject
                    assertEquals("application/json", genCfg?.get("responseMimeType")?.jsonPrimitive?.content)
                    val safety = reqObj["safetySettings"]?.jsonArray
                    assertEquals(4, safety?.size)
                    assertTrue(safety!!.all { it.jsonObject["threshold"]?.jsonPrimitive?.content == "BLOCK_NONE" })

                    // Simulate HTTP 429 once on the second HTTP call
                    if (simulated429Once.getAndIncrement() == 1) {
                        call.response.header(HttpHeaders.RetryAfter, "0")
                        call.respondText("{}", ContentType.Application.Json, HttpStatusCode.TooManyRequests)
                        return@post
                    }

                    // Extract requested cue IDs from the prompt text
                    val promptText = reqObj["contents"]!!.jsonArray[0].jsonObject["parts"]!!.jsonArray[0]
                        .jsonObject["text"]!!.jsonPrimitive.content
                    val inputJsonText = promptText.substringAfter("Input JSON:\n").trim()
                    val inputObj = json.parseToJsonElement(inputJsonText).jsonObject
                    val cuesToTranslate = inputObj["cues_to_translate"]!!.jsonArray

                    val ids = cuesToTranslate.map { it.jsonObject["i"]!!.jsonPrimitive.content.toInt() }
                    // Simulate one missing cue on the first batch call to test targeted retry
                    val returnIds = if (seq == 1 && simulatedMissingOnce.getAndIncrement() == 0 && ids.size > 1) {
                        ids.dropLast(1)
                    } else {
                        ids
                    }

                    val translatedArray = returnIds.joinToString(",", "[", "]") { id ->
                        """{"i":$id,"t":"ترجمة سطر $id؟"}"""
                    }
                    call.respondText(
                        wrapGeminiTextResponse(translatedArray),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }
            }
        }

        val port = startServer(server)
        try {
            // 100 real dialogue cues + 5 pure HI sound cues (should be stripped)
            val cues = mutableListOf<SrtCue>()
            var idx = 1
            for (n in 1..100) {
                val start = n * 2000L
                val end = start + 1500L
                cues.add(SrtCue(idx++, start, end, "English line $n"))
                if (n <= 5) {
                    cues.add(SrtCue(idx++, end + 50L, end + 500L, "[music playing]"))
                }
            }
            val sourceSrt = SrtParser.serializeSrt(cues)
            val targetFile = File(tempDir, "Movie.srt")
            val progressEvents = mutableListOf<TranslationProgress>()

            val translator = AiSubtitleTranslator(
                baseUrl = "http://127.0.0.1:$port",
                batchSize = 45,
                contextWindowSize = 3,
                maxMissingRetries = 2,
                rateLimitBaseDelayMs = 250L
            )

            val result = runBlocking {
                translator.translateToFile(
                    sourceSrtText = sourceSrt,
                    targetSrtFile = targetFile,
                    apiKey = "test-gemini-key",
                    model = "gemini-2.5-flash",
                    stripHiLines = true,
                    applyRtlFix = true,
                    onProgress = { progressEvents.add(it) }
                )
            }

            assertEquals(100, result.totalCues)
            assertTrue(targetFile.exists())
            assertTrue(result.previewLines.isNotEmpty())
            assertTrue(progressEvents.any { it.totalBatches == 3 })

            // Verify HI cues were stripped, timestamps are IMMUTABLE, and RTL mark is prepended
            val parsedOut = SrtParser.parseSrt(targetFile.readText(Charsets.UTF_8))
            assertEquals(100, parsedOut.size)
            assertFalse(targetFile.readText(Charsets.UTF_8).contains("[music playing]"))
            for (n in 1..100) {
                val outCue = parsedOut[n - 1]
                assertEquals("Start timestamp must stay immutable", n * 2000L, outCue.startMs)
                assertEquals("End timestamp must stay immutable", n * 2000L + 1500L, outCue.endMs)
                assertEquals("${SrtParser.RLM}ترجمة سطر $n؟", outCue.text)
            }

            // Confirm at least: 1 initial batch + 1 missing retry + 1 429 retry + 2 remaining batches = 5+ calls
            assertTrue("Expected >= 5 calls (missing retry + 429 backoff), got ${callCount.get()}", callCount.get() >= 5)

            // Confirm batch 2+ carried previous_context with 3 cues
            val secondBatchPrompt = capturedRequestBodies.any { body ->
                val obj = json.parseToJsonElement(body).jsonObject
                val text = obj["contents"]!!.jsonArray[0].jsonObject["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
                val inp = json.parseToJsonElement(text.substringAfter("Input JSON:\n").trim()).jsonObject
                inp["previous_context"]?.jsonArray?.size == 3
            }
            assertTrue("Expected batch to carry 3-cue continuity context", secondBatchPrompt)
        } finally {
            server.stop(100, 500)
        }
    }

    @Test(timeout = 15_000L)
    fun testAiTranslationInvokesGeminiOnceEvenWhenSidecarWriteFails() {
        val geminiCalls = AtomicInteger(0)
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                post("/v1beta/models/{model}:generateContent") {
                    geminiCalls.incrementAndGet()
                    val arr = """[{"i":1,"t":"مرحباً من الذكاء الاصطناعي"}]"""
                    call.respondText(
                        wrapGeminiTextResponse(arr),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }
            }
        }

        val port = startServer(server)
        try {
            val videoDir = File(tempDir, "readonly_videos").apply { mkdirs() }
            val managedSubsDir = File(tempDir, "managed_subs").apply { mkdirs() }
            val videoFile = File(videoDir, "Movie.2025.mp4").apply { writeBytes(ByteArray(32)) }

            val translator = AiSubtitleTranslator(
                baseUrl = "http://127.0.0.1:$port",
                batchSize = 45,
                maxMissingRetries = 0
            )
            val engine = FastSubEngine(
                settingsProvider = {
                    AppSettings(
                        geminiApiKey = "test-key",
                        geminiModel = "gemini-2.5-flash",
                        rtlPunctuationFix = false,
                        stripHiBeforeAi = true
                    )
                },
                fallbackSubtitlesDir = managedSubsDir,
                sidecarWritableCheck = { true },
                aiTranslator = translator,
                atomicWriter = { target, content ->
                    if (target.parentFile?.canonicalPath == videoDir.canonicalPath) {
                        throw IOException("Simulated sidecar write failure")
                    }
                    SubtitleSyncTool.writeAtomicUtf8(target, content)
                }
            )

            val payload = DownloadedSubtitlePayload(
                bytes = "1\n00:00:02,000 --> 00:00:04,000\nHello from AI\n".toByteArray(Charsets.UTF_8),
                fileName = "movie.en.srt"
            )
            val result = runBlocking {
                engine.translateEnglishPayloadForVideo(payload, videoFile) {}
            }

            assertEquals("Gemini must be invoked ONLY ONCE on write fallback", 1, geminiCalls.get())
            assertEquals(managedSubsDir.canonicalPath, result.outputFile.parentFile?.canonicalPath)
            assertEquals(
                SubtitleProcessor.mappedSubtitleFile(videoFile, managedSubsDir).canonicalPath,
                result.outputFile.canonicalPath
            )
            assertTrue(result.outputFile.readText(Charsets.UTF_8).contains("مرحباً من الذكاء الاصطناعي"))
            assertFalse(File(videoDir, "Movie.2025.srt").exists())
        } finally {
            server.stop(100, 500)
        }
    }
}
