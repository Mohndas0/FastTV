package com.fasttv.app.subtitles

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class TranslationProgress(
    val currentCue: Int,
    val totalCues: Int,
    val currentBatch: Int,
    val totalBatches: Int,
    val statusMessage: String
)

data class TranslationResult(
    val outputFile: File,
    val totalCues: Int,
    val previewLines: List<String>
)

@Serializable
internal data class GeminiRequestDto(
    val contents: List<GeminiContentDto>,
    val generationConfig: GeminiGenerationConfigDto,
    val safetySettings: List<GeminiSafetySettingDto>
)

@Serializable
internal data class GeminiContentDto(
    val parts: List<GeminiPartDto>
)

@Serializable
internal data class GeminiPartDto(
    val text: String
)

@Serializable
internal data class GeminiGenerationConfigDto(
    val responseMimeType: String = "application/json",
    val temperature: Double = 0.3
)

@Serializable
internal data class GeminiSafetySettingDto(
    val category: String,
    val threshold: String = "BLOCK_NONE"
)

@Serializable
internal data class GeminiResponseDto(
    val candidates: List<GeminiCandidateDto> = emptyList()
)

@Serializable
internal data class GeminiCandidateDto(
    val content: GeminiContentDto? = null
)

@Serializable
internal data class TranslationCuePayload(
    val i: Int,
    val t: String
)

@Serializable
internal data class GeminiBatchInput(
    val previous_context: List<TranslationCuePayload> = emptyList(),
    val cues_to_translate: List<TranslationCuePayload>
)

/**
 * Context-aware Gemini AI cinematic Arabic subtitle translator.
 * - Uses a dedicated OkHttpClient (`readTimeout = 60s`, `callTimeout = 75s`).
 * - Configures `responseMimeType = "application/json"`, `temperature = 0.3`, and `BLOCK_NONE` safety
 *   thresholds so crime/thriller/action dialogue is never falsely blocked.
 * - Immutable Timestamp Guarantee: AI receives ONLY `[{"i": id, "t": text}]` and never touches timestamps.
 * - Processes batches of 45 cues with the last 3 cues as read-only continuity context.
 * - Retries only missing/failed cue IDs (up to 2 retries) and backs off exponentially on HTTP 429.
 */
class AiSubtitleTranslator(
    baseHttpClient: OkHttpClient = OkHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val contextWindowSize: Int = DEFAULT_CONTEXT_WINDOW,
    private val maxMissingRetries: Int = 2,
    private val maxRateLimitRetries: Int = 3,
    private val rateLimitBaseDelayMs: Long = 1_500L,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
) {
    // Dedicated client with generous timeouts so 45-cue batches never hit OkHttp's default 10s read timeout
    private val geminiClient: OkHttpClient = baseHttpClient.newBuilder()
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(75, TimeUnit.SECONDS)
        .build()

    suspend fun translateToFile(
        sourceSrtText: String,
        targetSrtFile: File,
        apiKey: String,
        model: String = DEFAULT_MODEL,
        stripHiLines: Boolean = true,
        applyRtlFix: Boolean = true,
        onProgress: (TranslationProgress) -> Unit = {}
    ): TranslationResult {
        if (apiKey.isBlank()) {
            throw SubtitleProviderException("مفتاح Gemini API غير مُعدّ — أضفه من الإعدادات أو عبر PIN")
        }

        val translatedCues = translateCues(
            sourceCues = SrtParser.parseSrt(sourceSrtText),
            apiKey = apiKey,
            model = model.ifBlank { DEFAULT_MODEL },
            stripHiLines = stripHiLines,
            applyRtlFix = applyRtlFix,
            onProgress = onProgress
        )

        val serialized = SrtParser.serializeSrt(translatedCues)
        withContext(Dispatchers.IO) {
            SubtitleSyncTool.writeAtomicUtf8(targetSrtFile, serialized)
        }
        val preview = SubtitleSyncTool.extractPreviewLinesFromText(serialized, 5)
        return TranslationResult(
            outputFile = targetSrtFile,
            totalCues = translatedCues.size,
            previewLines = preview
        )
    }

    suspend fun translateCues(
        sourceCues: List<SrtCue>,
        apiKey: String,
        model: String = DEFAULT_MODEL,
        stripHiLines: Boolean = true,
        applyRtlFix: Boolean = true,
        onProgress: (TranslationProgress) -> Unit = {}
    ): List<SrtCue> {
        if (apiKey.isBlank()) {
            throw SubtitleProviderException("مفتاح Gemini API غير مُعدّ")
        }
        if (sourceCues.isEmpty()) {
            throw SubtitleProviderException("ملف الترجمة لا يحتوي على أسطر حوار صالحة")
        }

        val preparedCues = if (stripHiLines) {
            SrtParser.stripHearingImpairedCues(sourceCues)
        } else {
            sourceCues.mapIndexed { idx, cue -> cue.copy(index = idx + 1) }
        }
        if (preparedCues.isEmpty()) {
            throw SubtitleProviderException("لم يتبقَّ أسطر حوار بعد تنظيف المؤثرات الصوتية")
        }

        val batches = preparedCues.chunked(batchSize.coerceAtLeast(1))
        val translatedMap = LinkedHashMap<Int, String>(preparedCues.size)

        onProgress(
            TranslationProgress(
                currentCue = 0,
                totalCues = preparedCues.size,
                currentBatch = 0,
                totalBatches = batches.size,
                statusMessage = "جارٍ بدء الترجمة السينمائية بالذكاء الاصطناعي..."
            )
        )

        var previousContext = emptyList<TranslationCuePayload>()

        batches.forEachIndexed { batchIndex, batchCues ->
            coroutineContext.ensureActive()

            onProgress(
                TranslationProgress(
                    currentCue = translatedMap.size,
                    totalCues = preparedCues.size,
                    currentBatch = batchIndex + 1,
                    totalBatches = batches.size,
                    statusMessage = "ترجمة الدفعة ${batchIndex + 1} من ${batches.size}..."
                )
            )

            val batchResult = translateBatchWithRecovery(
                cues = batchCues,
                previousContext = previousContext,
                apiKey = apiKey,
                model = model
            )
            translatedMap.putAll(batchResult)

            // Carry last 3 cues (source + translated context cue text) as read-only continuity context
            previousContext = batchCues.takeLast(contextWindowSize).map { cue ->
                TranslationCuePayload(
                    i = cue.index,
                    t = batchResult[cue.index] ?: cue.text
                )
            }

            onProgress(
                TranslationProgress(
                    currentCue = translatedMap.size,
                    totalCues = preparedCues.size,
                    currentBatch = batchIndex + 1,
                    totalBatches = batches.size,
                    statusMessage = "تمت ترجمة ${translatedMap.size} / ${preparedCues.size} سطر"
                )
            )
        }

        // Rebuild cues preserving ORIGINAL immutable startMs/endMs timestamps
        val finalCues = preparedCues.map { original ->
            val translatedText = translatedMap[original.index]?.takeIf { it.isNotBlank() } ?: original.text
            original.copy(text = translatedText)
        }

        return if (applyRtlFix) {
            SrtParser.applyRtlFixToSrtCues(finalCues)
        } else {
            finalCues
        }
    }

    private suspend fun translateBatchWithRecovery(
        cues: List<SrtCue>,
        previousContext: List<TranslationCuePayload>,
        apiKey: String,
        model: String
    ): Map<Int, String> {
        val collected = LinkedHashMap<Int, String>(cues.size)
        var missing = cues
        var attempt = 0

        while (missing.isNotEmpty() && attempt <= maxMissingRetries) {
            coroutineContext.ensureActive()
            val payload = GeminiBatchInput(
                previous_context = previousContext,
                cues_to_translate = missing.map { TranslationCuePayload(it.index, it.text) }
            )
            val parsedMap = executeGeminiCallWithRateLimitBackoff(
                batchInput = payload,
                apiKey = apiKey,
                model = model
            )

            for (cue in missing) {
                val translated = parsedMap[cue.index]?.trim()
                if (!translated.isNullOrEmpty()) {
                    collected[cue.index] = translated
                }
            }

            missing = missing.filter { !collected.containsKey(it.index) }
            attempt++
        }

        // Last-resort fallback: keep original line for any cue still missing after retries
        for (cue in missing) {
            collected.putIfAbsent(cue.index, cue.text)
        }
        return collected
    }

    private suspend fun executeGeminiCallWithRateLimitBackoff(
        batchInput: GeminiBatchInput,
        apiKey: String,
        model: String
    ): Map<Int, String> {
        val endpoint = "${baseUrl.trimEnd('/')}/v1beta/models/${model.trim()}:generateContent?key=${apiKey.trim()}"
        val promptText = buildPrompt(batchInput)
        val requestDto = GeminiRequestDto(
            contents = listOf(GeminiContentDto(parts = listOf(GeminiPartDto(text = promptText)))),
            generationConfig = GeminiGenerationConfigDto(
                responseMimeType = "application/json",
                temperature = 0.3
            ),
            safetySettings = DEFAULT_SAFETY_SETTINGS
        )
        val requestBodyString = json.encodeToString(requestDto)

        var rateAttempt = 0
        while (true) {
            coroutineContext.ensureActive()
            val req = Request.Builder()
                .url(endpoint)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json; charset=utf-8")
                .post(requestBodyString.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val callResult = awaitCall(geminiClient.newCall(req))
            when {
                callResult.code == 429 && rateAttempt < maxRateLimitRetries -> {
                    rateAttempt++
                    val retryAfterMs = callResult.retryAfterSeconds?.times(1000L)
                    val backoffMs = retryAfterMs ?: (rateLimitBaseDelayMs * (1L shl (rateAttempt - 1)))
                    delay(backoffMs.coerceIn(250L, 30_000L))
                }
                callResult.code == 429 -> {
                    throw SubtitleProviderException(
                        messageAr = "تم تجاوز حد طلبات Gemini (429) — حاول مجدداً بعد قليل",
                        httpCode = 429
                    )
                }
                callResult.code in 401..403 -> {
                    throw SubtitleProviderException(
                        messageAr = "مفتاح Gemini API غير صالح أو مرفوض (${callResult.code})",
                        httpCode = callResult.code
                    )
                }
                !callResult.isSuccessful -> {
                    throw SubtitleProviderException(
                        messageAr = "خطأ من Gemini API (HTTP ${callResult.code})",
                        httpCode = callResult.code
                    )
                }
                else -> {
                    return parseGeminiTranslationJson(callResult.body)
                }
            }
        }
    }

    private fun buildPrompt(batchInput: GeminiBatchInput): String {
        val inputJson = json.encodeToString(batchInput)
        return """
You are an elite cinematic Arabic subtitle translator for movies and TV series.
Translate every item in `cues_to_translate` into natural, fluent, idiomatic Modern Standard Arabic crafted for screen subtitles.
Strict Rules:
1. NEVER translate word-for-word or literally. Convey the true meaning, emotion, sarcasm, urgency, and register with natural cinematic phrasing.
2. Keep character names, gender agreement, pronouns, and tone consistent using `previous_context` (DO NOT include `previous_context` entries in your output).
3. Keep lines concise and easy to read on TV (1-2 short lines max). Always preserve speaker dialogue dashes (`- `) and `\n` line breaks whenever two speakers appear in one cue.
4. Preserve exact one-to-one cue numbering `i`: NEVER merge, split, skip, or reorder cues. Do NOT output timestamps.
5. Do NOT add notes, explanations, markdown fences, or extra keys.
6. Return ONLY a strict JSON array matching EVERY cue ID `i` from `cues_to_translate`:
[{"i": <int>, "t": "<arabic translation>"}]

Input JSON:
$inputJson
        """.trimIndent()
    }

    internal fun parseGeminiTranslationJson(rawApiResponse: String): Map<Int, String> {
        return try {
            val responseDto = json.decodeFromString<GeminiResponseDto>(rawApiResponse)
            val textContent = responseDto.candidates
                .firstOrNull()
                ?.content
                ?.parts
                ?.joinToString("") { it.text }
                ?.trim()
                .orEmpty()
            if (textContent.isEmpty()) return emptyMap()

            val cleanedJson = stripMarkdownFences(textContent)
            val items = json.decodeFromString<List<TranslationCuePayload>>(cleanedJson)
            items.associate { it.i to it.t }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun stripMarkdownFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val withoutStart = trimmed.substringAfter('\n', trimmed.removePrefix("```"))
        return withoutStart.substringBeforeLast("```").trim()
    }

    private data class HttpCallOutcome(
        val code: Int,
        val isSuccessful: Boolean,
        val body: String,
        val retryAfterSeconds: Long?
    )

    private suspend fun awaitCall(call: Call): HttpCallOutcome =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                try {
                    call.cancel()
                } catch (_: Exception) {
                }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isCancelled) return
                    cont.resumeWithException(
                        CancellationException("Gemini call failed").apply { initCause(e) }
                            .takeIf { call.isCanceled() }
                            ?: SubtitleProviderException("تعذّر الاتصال بخدمة Gemini: ${e.message}", cause = e)
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val body = try {
                            resp.body?.string().orEmpty()
                        } catch (_: Exception) {
                            ""
                        }
                        val retryAfter = resp.header("Retry-After")?.trim()?.toLongOrNull()
                        if (!cont.isCancelled) {
                            cont.resume(
                                HttpCallOutcome(
                                    code = resp.code,
                                    isSuccessful = resp.isSuccessful,
                                    body = body,
                                    retryAfterSeconds = retryAfter
                                )
                            )
                        }
                    }
                }
            })
        }

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
        const val DEFAULT_MODEL = "gemini-2.5-flash"
        const val DEFAULT_BATCH_SIZE = 45
        const val DEFAULT_CONTEXT_WINDOW = 3

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal val DEFAULT_SAFETY_SETTINGS: List<GeminiSafetySettingDto> = listOf(
            GeminiSafetySettingDto("HARM_CATEGORY_HARASSMENT", "BLOCK_NONE"),
            GeminiSafetySettingDto("HARM_CATEGORY_HATE_SPEECH", "BLOCK_NONE"),
            GeminiSafetySettingDto("HARM_CATEGORY_SEXUALLY_EXPLICIT", "BLOCK_NONE"),
            GeminiSafetySettingDto("HARM_CATEGORY_DANGEROUS_CONTENT", "BLOCK_NONE")
        )
    }
}
