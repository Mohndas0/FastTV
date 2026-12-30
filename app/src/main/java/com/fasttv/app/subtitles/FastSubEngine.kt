package com.fasttv.app.subtitles

import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.util.FilenameSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Production FastSub Engine v1 implementing [SubtitleHook].
 * Coordinates OSDB hashing, multilingual filename parsing, zero-key IMDb resolution,
 * parallel multi-provider search, archive extraction (`.zip`/`.rar`/`.gz`),
 * RTL punctuation anchoring, timing sync shifting, and Gemini AI cinematic translation.
 */
class FastSubEngine(
    private val settingsProvider: () -> AppSettings,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val fallbackSubtitlesDir: File? = null,
    private val sidecarWritableCheck: (File) -> Boolean = SubtitleProcessor::isDirectoryWritable,
    val aiTranslator: AiSubtitleTranslator = AiSubtitleTranslator(baseHttpClient = httpClient),
    private val atomicWriter: (File, String) -> Unit = SubtitleSyncTool::writeAtomicUtf8
) : SubtitleHook {
    override val engineName: String = "FastSub Engine v1"
    override val supportsOnlineSearch: Boolean = true

    private val imdbResolver = ImdbResolver(httpClient = httpClient)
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
        val (targetDir, pairName) = resolveSubtitleTarget(videoFile)
        val settings = settingsProvider()
        val query = MediaFilenameParser.parse(videoFile.name)
        val res = withContext(Dispatchers.IO) {
            runWithFallback(videoFile, targetDir, pairName) { dir, name ->
                SubtitleProcessor.processIncomingWithSeasonPack(
                    rawFile = subtitleFile,
                    targetDir = dir,
                    pairVideoName = name,
                    query = query,
                    deleteSource = false,
                    applyRtlFix = settings.rtlPunctuationFix
                )
            }
        }
        return when (res) {
            is ArchiveExtractionResult.SingleExtracted -> {
                SubtitleProcessor.clearStaleMappedSubtitle(videoFile, res.file, fallbackSubtitlesDir)
                SubtitleHookResult(
                    success = true,
                    subtitleFile = res.file,
                    message = "تم ربط الترجمة بنجاح: ${res.file.name}"
                )
            }
            is ArchiveExtractionResult.NeedsArchiveSelection -> {
                val chosen = res.entries.first()
                val file = withContext(Dispatchers.IO) {
                    runBytesWithFallback(videoFile, targetDir, pairName) { dir, name ->
                        SubtitleProcessor.processSubtitleBytes(
                            bytes = chosen.bytes,
                            originalName = chosen.entryName,
                            targetDir = dir,
                            pairVideoName = name,
                            applyRtlFix = settings.rtlPunctuationFix
                        )
                    }
                }
                SubtitleProcessor.clearStaleMappedSubtitle(videoFile, file, fallbackSubtitlesDir)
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
        SubtitleProcessor.findMatchingSubtitle(videoFile, fallbackSubtitlesDir)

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
        val (targetDir, pairName) = resolveSubtitleTarget(videoFile)
        val settings = settingsProvider()
        return withContext(Dispatchers.IO) {
            val result = runWithFallback(videoFile, targetDir, pairName) { dir, name ->
                SubtitleProcessor.processSubtitleBytesFromMemory(
                    bytes = payload.bytes,
                    originalName = payload.fileName,
                    targetDir = dir,
                    pairVideoName = name,
                    query = query,
                    applyRtlFix = settings.rtlPunctuationFix
                )
            }
            if (result is ArchiveExtractionResult.SingleExtracted) {
                SubtitleProcessor.clearStaleMappedSubtitle(videoFile, result.file, fallbackSubtitlesDir)
            }
            result
        }
    }

    suspend fun saveArchiveEntryToVideo(
        entry: ArchiveSubtitleEntry,
        videoFile: File
    ): File {
        val (targetDir, pairName) = resolveSubtitleTarget(videoFile)
        val settings = settingsProvider()
        return withContext(Dispatchers.IO) {
            val saved = runBytesWithFallback(videoFile, targetDir, pairName) { dir, name ->
                SubtitleProcessor.processSubtitleBytes(
                    bytes = entry.bytes,
                    originalName = entry.entryName,
                    targetDir = dir,
                    pairVideoName = name,
                    applyRtlFix = settings.rtlPunctuationFix
                )
            }
            SubtitleProcessor.clearStaleMappedSubtitle(videoFile, saved, fallbackSubtitlesDir)
            saved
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
        val sourceCues = SrtParser.parseSrt(srtText)

        // Call Gemini ONLY ONCE; keep serialized Arabic SRT in memory so a sidecar write
        // failure retries ONLY the file write to mapped storage (never re-invoking Gemini).
        val translatedCues = aiTranslator.translateCues(
            sourceCues = sourceCues,
            apiKey = settings.geminiApiKey,
            model = settings.geminiModel.ifBlank { AiSubtitleTranslator.DEFAULT_MODEL },
            stripHiLines = settings.stripHiBeforeAi,
            applyRtlFix = settings.rtlPunctuationFix,
            onProgress = onProgress
        )
        val serialized = SrtParser.serializeSrt(translatedCues)
        val targetFile = targetSrtFileForVideo(videoFile)

        val savedFile = withContext(Dispatchers.IO) {
            try {
                atomicWriter(targetFile, serialized)
                targetFile
            } catch (e: Exception) {
                val fallbackDir = fallbackSubtitlesDir
                if (fallbackDir != null && (e is IOException || e is SecurityException)) {
                    if (!fallbackDir.exists()) fallbackDir.mkdirs()
                    val mapped = SubtitleProcessor.mappedSubtitleFile(videoFile, fallbackDir)
                    if (!isSameFile(mapped, targetFile)) {
                        atomicWriter(mapped, serialized)
                        mapped
                    } else {
                        throw e
                    }
                } else {
                    throw e
                }
            }
        }

        SubtitleProcessor.clearStaleMappedSubtitle(videoFile, savedFile, fallbackSubtitlesDir)
        val preview = SubtitleSyncTool.extractPreviewLinesFromText(serialized, 5)
        return TranslationResult(
            outputFile = savedFile,
            totalCues = translatedCues.size,
            previewLines = preview
        )
    }

    private fun isSameFile(a: File, b: File): Boolean =
        try {
            a.canonicalPath == b.canonicalPath
        } catch (_: Exception) {
            a.absolutePath == b.absolutePath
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
        val parent = videoFile.parentFile
        if (parent != null && sidecarWritableCheck(parent)) {
            return File(parent, "${FilenameSanitizer.baseName(videoFile.name)}.srt")
        }
        val fallbackDir = fallbackSubtitlesDir
        if (fallbackDir != null) {
            if (!fallbackDir.exists()) fallbackDir.mkdirs()
            return SubtitleProcessor.mappedSubtitleFile(videoFile, fallbackDir)
        }
        return File(parent ?: File("."), "${FilenameSanitizer.baseName(videoFile.name)}.srt")
    }

    private fun resolveSubtitleTarget(videoFile: File): Pair<File, String> {
        val parent = videoFile.parentFile
        if (parent != null && sidecarWritableCheck(parent)) {
            return parent to videoFile.name
        }
        val fallbackDir = fallbackSubtitlesDir
        if (fallbackDir != null) {
            if (!fallbackDir.exists()) fallbackDir.mkdirs()
            return fallbackDir to SubtitleProcessor.mappedSubtitleFile(videoFile, fallbackDir).name
        }
        return (parent ?: File(".")) to videoFile.name
    }

    private fun runWithFallback(
        videoFile: File,
        initialDir: File,
        initialPairName: String,
        action: (dir: File, pairName: String) -> ArchiveExtractionResult
    ): ArchiveExtractionResult {
        return try {
            action(initialDir, initialPairName)
        } catch (e: Exception) {
            val fallbackDir = fallbackSubtitlesDir
            if (fallbackDir != null && (e is IOException || e is SecurityException) && !isSameDir(initialDir, fallbackDir)) {
                if (!fallbackDir.exists()) fallbackDir.mkdirs()
                action(fallbackDir, SubtitleProcessor.mappedSubtitleFile(videoFile, fallbackDir).name)
            } else {
                ArchiveExtractionResult.Failed(e.message ?: "تعذّر حفظ الترجمة")
            }
        }
    }

    private fun runBytesWithFallback(
        videoFile: File,
        initialDir: File,
        initialPairName: String,
        action: (dir: File, pairName: String) -> File
    ): File {
        return try {
            action(initialDir, initialPairName)
        } catch (e: Exception) {
            val fallbackDir = fallbackSubtitlesDir
            if (fallbackDir != null && (e is IOException || e is SecurityException) && !isSameDir(initialDir, fallbackDir)) {
                if (!fallbackDir.exists()) fallbackDir.mkdirs()
                action(fallbackDir, SubtitleProcessor.mappedSubtitleFile(videoFile, fallbackDir).name)
            } else {
                throw e
            }
        }
    }

    private fun isSameDir(a: File, b: File): Boolean =
        try {
            a.canonicalPath == b.canonicalPath
        } catch (_: Exception) {
            a.absolutePath == b.absolutePath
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
