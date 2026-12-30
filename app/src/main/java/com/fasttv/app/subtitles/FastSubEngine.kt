package com.fasttv.app.subtitles

import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.util.FilenameSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Production FastSub Engine v1 implementing [SubtitleHook].
 * Coordinates OSDB hashing, multilingual filename parsing, zero-key IMDb resolution,
 * parallel multi-provider search, archive extraction (`.zip`/`.rar`/`.gz`),
 * RTL punctuation anchoring, timing sync shifting, and Gemini AI cinematic translation.
 */
class FastSubEngine(
    private val settingsProvider: () -> AppSettings,
    private val httpClient: OkHttpClient = defaultHttpClient()
) : SubtitleHook {
    override val engineName: String = "FastSub Engine v1"
    override val supportsOnlineSearch: Boolean = true

    private val imdbResolver = ImdbResolver(httpClient = httpClient)
    val aiTranslator = AiSubtitleTranslator(baseHttpClient = httpClient)
    private val orchestrator = SubtitleSearchOrchestrator(
        imdbResolver = imdbResolver,
        providers = listOf(
            OpenSubtitlesV3PublicProvider(
                httpClient = httpClient,
                bridgeUrlProvider = { settingsProvider().openSubtitlesBridgeUrl }
            ),
            SubDlProvider(
                apiKeyProvider = { settingsProvider().subdlApiKey },
                httpClient = httpClient
            ),
            OpenSubtitlesRestProvider(
                apiKeyProvider = { settingsProvider().openSubtitlesApiKey },
                httpClient = httpClient,
                bridgeUrlProvider = { settingsProvider().openSubtitlesBridgeUrl }
            )
        )
    )

    override suspend fun attachLocalSubtitle(
        videoFile: File,
        subtitleFile: File
    ): SubtitleHookResult {
        val targetDir = videoFile.parentFile ?: return SubtitleHookResult(
            success = false,
            message = "تعذّر الوصول إلى مجلد الفيديو"
        )
        val settings = settingsProvider()
        val res = withContext(Dispatchers.IO) {
            SubtitleProcessor.processIncomingWithSeasonPack(
                rawFile = subtitleFile,
                targetDir = targetDir,
                pairVideoName = videoFile.name,
                query = MediaFilenameParser.parse(videoFile.name),
                deleteSource = false,
                applyRtlFix = settings.rtlPunctuationFix
            )
        }
        return when (res) {
            is ArchiveExtractionResult.SingleExtracted -> SubtitleHookResult(
                success = true,
                subtitleFile = res.file,
                message = "تم ربط الترجمة بنجاح: ${res.file.name}"
            )
            is ArchiveExtractionResult.NeedsArchiveSelection -> {
                val chosen = res.entries.first()
                val file = withContext(Dispatchers.IO) {
                    SubtitleProcessor.processSubtitleBytes(
                        bytes = chosen.bytes,
                        originalName = chosen.entryName,
                        targetDir = targetDir,
                        pairVideoName = videoFile.name,
                        applyRtlFix = settings.rtlPunctuationFix
                    )
                }
                SubtitleHookResult(
                    success = true,
                    subtitleFile = file,
                    message = "تم ربط الترجمة بنجاح: ${file.name}"
                )
            }
            is ArchiveExtractionResult.Failed -> SubtitleHookResult(
                success = false,
                message = res.messageAr
            )
        }
    }

    override suspend fun findExistingSidecar(videoFile: File): File? =
        SubtitleProcessor.findMatchingSubtitle(videoFile)

    suspend fun searchForVideo(
        videoFile: File,
        manualTitleOverride: String? = null,
        manualSeasonOverride: Int? = null,
        manualEpisodeOverride: Int? = null
    ): SubtitleSearchReport {
        val parsed = MediaFilenameParser.parse(videoFile.name)
        val effectiveQuery = if (!manualTitleOverride.isNullOrBlank()) {
            val season = manualSeasonOverride
            val episode = manualEpisodeOverride
            parsed.copy(
                cleanTitle = manualTitleOverride.trim(),
                season = season,
                episode = episode,
                isSeries = season != null || episode != null
            )
        } else {
            parsed
        }

        val movieHash = withContext(Dispatchers.IO) {
            OsdbHash.compute(videoFile)
        }

        return orchestrator.search(effectiveQuery, movieHash)
    }

    suspend fun downloadCandidatePayload(candidate: SubtitleCandidate): DownloadedSubtitlePayload {
        return orchestrator.download(candidate)
    }

    suspend fun saveCandidateToVideo(
        payload: DownloadedSubtitlePayload,
        videoFile: File,
        query: ParsedMediaQuery
    ): ArchiveExtractionResult {
        val targetDir = videoFile.parentFile
            ?: return ArchiveExtractionResult.Failed("تعذّر الوصول إلى مجلد الفيديو")
        val settings = settingsProvider()
        return withContext(Dispatchers.IO) {
            SubtitleProcessor.processSubtitleBytesFromMemory(
                bytes = payload.bytes,
                originalName = payload.fileName,
                targetDir = targetDir,
                pairVideoName = videoFile.name,
                query = query,
                applyRtlFix = settings.rtlPunctuationFix
            )
        }
    }

    suspend fun saveArchiveEntryToVideo(
        entry: ArchiveSubtitleEntry,
        videoFile: File
    ): File {
        val targetDir = videoFile.parentFile
            ?: throw SubtitleProviderException("تعذّر الوصول إلى مجلد الفيديو")
        val settings = settingsProvider()
        return withContext(Dispatchers.IO) {
            SubtitleProcessor.processSubtitleBytes(
                bytes = entry.bytes,
                originalName = entry.entryName,
                targetDir = targetDir,
                pairVideoName = videoFile.name,
                applyRtlFix = settings.rtlPunctuationFix
            )
        }
    }

    suspend fun decodeSubtitleBytesToSrtText(payload: DownloadedSubtitlePayload): String {
        return withContext(Dispatchers.IO) {
            val ext = FilenameSanitizer.extension(payload.fileName)
            val rawBytes = if (ext == "zip" || ext == "rar" || ext == "gz") {
                val tmpDir = File.createTempFile("fastsub_ai_", "_dir").apply {
                    delete()
                    mkdirs()
                }
                try {
                    val res = SubtitleProcessor.processSubtitleBytesFromMemory(
                        bytes = payload.bytes,
                        originalName = payload.fileName,
                        targetDir = tmpDir,
                        pairVideoName = null,
                        query = null,
                        applyRtlFix = false
                    )
                    when (res) {
                        is ArchiveExtractionResult.SingleExtracted -> res.file.readText(Charsets.UTF_8)
                        is ArchiveExtractionResult.NeedsArchiveSelection -> {
                            val chosen = res.entries.first()
                            SubtitleProcessor.decodeSubtitleBytes(chosen.bytes)
                        }
                        is ArchiveExtractionResult.Failed -> throw SubtitleProviderException(res.messageAr)
                    }
                } finally {
                    tmpDir.deleteRecursively()
                }
            } else {
                val decoded = SubtitleProcessor.decodeSubtitleBytes(payload.bytes)
                when (ext) {
                    "vtt" -> SrtParser.convertVttToSrt(decoded)
                    "ass", "ssa" -> SrtParser.convertAssToSrt(decoded)
                    else -> decoded
                }
            }
            rawBytes
        }
    }

    suspend fun translateEnglishPayloadForVideo(
        payload: DownloadedSubtitlePayload,
        videoFile: File,
        onProgress: (TranslationProgress) -> Unit
    ): TranslationResult {
        val settings = settingsProvider()
        val srtText = decodeSubtitleBytesToSrtText(payload)
        val targetFile = targetSrtFileForVideo(videoFile)
        return aiTranslator.translateToFile(
            sourceSrtText = srtText,
            targetSrtFile = targetFile,
            apiKey = settings.geminiApiKey,
            model = settings.geminiModel,
            stripHiLines = settings.stripHiBeforeAi,
            applyRtlFix = settings.rtlPunctuationFix,
            onProgress = onProgress
        )
    }

    suspend fun translateLocalSubtitleForVideo(
        localSubFile: File,
        videoFile: File,
        onProgress: (TranslationProgress) -> Unit
    ): TranslationResult {
        val payload = withContext(Dispatchers.IO) {
            DownloadedSubtitlePayload(bytes = localSubFile.readBytes(), fileName = localSubFile.name)
        }
        return translateEnglishPayloadForVideo(payload, videoFile, onProgress)
    }

    fun targetSrtFileForVideo(videoFile: File): File {
        val parent = videoFile.parentFile ?: File(".")
        return File(parent, "${FilenameSanitizer.baseName(videoFile.name)}.srt")
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
