package com.fasttv.app.subtitles

import com.fasttv.app.util.FilenameSanitizer
import com.github.junrar.Archive
import com.github.junrar.exception.UnsupportedRarV5Exception
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

data class ArchiveSubtitleEntry(
    val entryName: String,
    val bytes: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ArchiveSubtitleEntry) return false
        return entryName == other.entryName && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = 31 * entryName.hashCode() + bytes.contentHashCode()
}

sealed interface ArchiveExtractionResult {
    data class SingleExtracted(val file: File) : ArchiveExtractionResult
    data class NeedsArchiveSelection(
        val entries: List<ArchiveSubtitleEntry>,
        val messageAr: String
    ) : ArchiveExtractionResult
    data class Failed(val messageAr: String) : ArchiveExtractionResult
}

object SubtitleProcessor {
    private val WINDOWS_1256: Charset = try {
        Charset.forName("windows-1256")
    } catch (_: Exception) {
        Charset.forName("ISO-8859-1")
    }

    private val ISO_8859_6: Charset = try {
        Charset.forName("ISO-8859-6")
    } catch (_: Exception) {
        WINDOWS_1256
    }

    private val RAR5_MAGIC = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)
    private const val MAX_SINGLE_SUB_BYTES = 25L * 1024L * 1024L // 25 MB safety limit
    private const val MAX_ARCHIVE_ENTRIES = 128

    /**
     * Computes a deterministic mapped subtitle file path inside [managedSubtitlesDir]
     * for external videos whose parent directory is read-only under Scoped Storage.
     */
    fun mappedSubtitleFile(videoFile: File, managedSubtitlesDir: File): File {
        val pathKey = try {
            videoFile.canonicalPath
        } catch (_: Exception) {
            videoFile.absolutePath
        }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(pathKey.toByteArray(Charsets.UTF_8))
            .take(6)
            .joinToString("") { "%02x".format(it) }
        val safeBase = FilenameSanitizer.baseName(
            FilenameSanitizer.sanitizeOrFallback(videoFile.name, "video")
        )
        return File(managedSubtitlesDir, "${safeBase}_${hash}.srt")
    }

    /**
     * Probes whether [dir] can actually accept newly created files on this device/ROM.
     */
    fun isDirectoryWritable(dir: File): Boolean {
        if (!dir.exists() || !dir.isDirectory) return false
        return try {
            val probe = File(dir, ".fasttv_probe_${System.nanoTime()}.tmp")
            val created = probe.createNewFile()
            if (created) probe.delete()
            created
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Finds a matching subtitle for [videoFile].
     * When [managedSubtitlesDir] is provided, checks the deterministic mapped subtitle first
     * (so FastSub-attached/translated subtitles for external videos always take priority),
     * then searches for sidecar files (`.srt`, `.vtt`, `.ass`, `.ssa`) in the same folder.
     */
    fun findMatchingSubtitle(videoFile: File, managedSubtitlesDir: File? = null): File? {
        if (managedSubtitlesDir != null) {
            val mapped = mappedSubtitleFile(videoFile, managedSubtitlesDir)
            if (mapped.exists() && mapped.isFile && mapped.length() > 0L) {
                return mapped
            }
        }
        val dir = videoFile.parentFile ?: return null
        val base = FilenameSanitizer.baseName(videoFile.name)
        val priority = listOf("srt", "vtt", "ass", "ssa")
        for (ext in priority) {
            val candidate = File(dir, "$base.$ext")
            if (candidate.exists() && candidate.isFile && candidate.length() > 0L) {
                return candidate
            }
        }
        val baseLower = base.lowercase()
        val siblings = dir.listFiles() ?: return null
        return priority.firstNotNullOfOrNull { ext ->
            siblings.firstOrNull { file ->
                file.isFile &&
                    file.length() > 0L &&
                    FilenameSanitizer.baseName(file.name).lowercase() == baseLower &&
                    FilenameSanitizer.extension(file.name) == ext
            }
        }
    }

    /**
     * Processes an incoming subtitle file (`.zip`, `.rar`, `.gz`, `.srt`, `.vtt`, `.ass`, `.ssa`) into clean UTF-8.
     * Preserves Phase 1 API contract.
     */
    fun processIncomingSubtitle(
        rawFile: File,
        targetDir: File,
        pairVideoName: String? = null,
        deleteSource: Boolean = true,
        applyRtlFix: Boolean = false
    ): File? {
        val res = processIncomingWithSeasonPack(
            rawFile = rawFile,
            targetDir = targetDir,
            pairVideoName = pairVideoName,
            query = pairVideoName?.let { MediaFilenameParser.parse(it) },
            deleteSource = deleteSource,
            applyRtlFix = applyRtlFix
        )
        return when (res) {
            is ArchiveExtractionResult.SingleExtracted -> res.file
            is ArchiveExtractionResult.NeedsArchiveSelection -> {
                val fallback = chooseBestEntry(res.entries)
                processSubtitleBytes(
                    bytes = fallback.bytes,
                    originalName = fallback.entryName,
                    targetDir = targetDir,
                    pairVideoName = pairVideoName,
                    applyRtlFix = applyRtlFix
                )
            }
            is ArchiveExtractionResult.Failed -> null
        }
    }

    /**
     * Processes a subtitle or archive file with smart season-pack auto-matching.
     * Deletes the source archive and ignores junk files (`.txt`, `.nfo`, etc.) inside `finally`.
     */
    fun processIncomingWithSeasonPack(
        rawFile: File,
        targetDir: File,
        pairVideoName: String? = null,
        query: ParsedMediaQuery? = null,
        deleteSource: Boolean = true,
        applyRtlFix: Boolean = true
    ): ArchiveExtractionResult {
        if (!targetDir.exists()) targetDir.mkdirs()
        val ext = FilenameSanitizer.extension(rawFile.name)

        return try {
            when (ext) {
                "zip" -> {
                    val entries = readZipSubtitleEntries(rawFile, targetDir)
                    resolveExtractedEntries(entries, targetDir, pairVideoName, query, applyRtlFix)
                }
                "rar" -> {
                    readRarSubtitleEntries(rawFile, targetDir)?.let { result ->
                        when (result) {
                            is RarReadOutcome.Entries ->
                                resolveExtractedEntries(result.entries, targetDir, pairVideoName, query, applyRtlFix)
                            is RarReadOutcome.Error ->
                                ArchiveExtractionResult.Failed(result.messageAr)
                        }
                    } ?: ArchiveExtractionResult.Failed("تعذّر قراءة ملف RAR")
                }
                "gz" -> {
                    val extracted = readGzipSubtitleBytes(rawFile.readBytes())
                    if (extracted == null || extracted.isEmpty()) {
                        ArchiveExtractionResult.Failed("ملف .gz فارغ أو غير صالح")
                    } else {
                        val innerName = FilenameSanitizer.baseName(rawFile.name).let {
                            if (FilenameSanitizer.isSubtitle(it)) it else "$it.srt"
                        }
                        val outFile = processSubtitleBytes(
                            bytes = extracted,
                            originalName = innerName,
                            targetDir = targetDir,
                            pairVideoName = pairVideoName,
                            applyRtlFix = applyRtlFix
                        )
                        ArchiveExtractionResult.SingleExtracted(outFile)
                    }
                }
                in FilenameSanitizer.SUBTITLE_EXTENSIONS -> {
                    val outFile = processSubtitleBytes(
                        bytes = rawFile.readBytes(),
                        originalName = rawFile.name,
                        targetDir = targetDir,
                        pairVideoName = pairVideoName,
                        applyRtlFix = applyRtlFix
                    )
                    ArchiveExtractionResult.SingleExtracted(outFile)
                }
                else -> ArchiveExtractionResult.Failed("صيغة الملف غير مدعومة ($ext)")
            }
        } finally {
            if (deleteSource && rawFile.exists()) {
                val safeKeep = if (!pairVideoName.isNullOrBlank()) {
                    File(targetDir, "${FilenameSanitizer.baseName(pairVideoName)}.srt").canonicalPath
                } else null
                if (safeKeep == null || rawFile.canonicalPath != safeKeep) {
                    // Only delete source if it wasn't the exact newly produced file
                    if (ext in FilenameSanitizer.SUPPORTED_SUB_ARCHIVE_EXTENSIONS || rawFile.name.startsWith(".fastlink_") || rawFile.name.startsWith(".fastsub_")) {
                        rawFile.delete()
                    } else {
                        rawFile.delete()
                    }
                }
            }
        }
    }

    /**
     * Backward-compatible Zip helper used by Phase 1 callers.
     */
    fun extractSubtitleFromZip(
        zipFile: File,
        targetDir: File,
        pairVideoName: String? = null,
        deleteZipAfter: Boolean = true,
        applyRtlFix: Boolean = false
    ): File? {
        if (!targetDir.exists()) targetDir.mkdirs()
        val entries = try {
            readZipSubtitleEntries(zipFile, targetDir)
        } finally {
            if (deleteZipAfter && zipFile.exists()) {
                zipFile.delete()
            }
        }
        if (entries.isEmpty()) return null
        val chosen = chooseBestEntry(entries)
        return processSubtitleBytes(
            bytes = chosen.bytes,
            originalName = chosen.entryName,
            targetDir = targetDir,
            pairVideoName = pairVideoName,
            applyRtlFix = applyRtlFix
        )
    }

    fun processSubtitleBytesFromMemory(
        bytes: ByteArray,
        originalName: String,
        targetDir: File,
        pairVideoName: String? = null,
        query: ParsedMediaQuery? = null,
        applyRtlFix: Boolean = true
    ): ArchiveExtractionResult {
        val ext = FilenameSanitizer.extension(originalName)
        if (ext == "zip" || ext == "rar" || ext == "gz") {
            val tempArchive = File(targetDir, ".fastsub_${System.nanoTime()}.$ext")
            if (!targetDir.exists()) targetDir.mkdirs()
            tempArchive.writeBytes(bytes)
            return processIncomingWithSeasonPack(
                rawFile = tempArchive,
                targetDir = targetDir,
                pairVideoName = pairVideoName,
                query = query,
                deleteSource = true,
                applyRtlFix = applyRtlFix
            )
        }
        val outFile = processSubtitleBytes(
            bytes = bytes,
            originalName = originalName,
            targetDir = targetDir,
            pairVideoName = pairVideoName,
            applyRtlFix = applyRtlFix
        )
        return ArchiveExtractionResult.SingleExtracted(outFile)
    }

    private fun resolveExtractedEntries(
        entries: List<ArchiveSubtitleEntry>,
        targetDir: File,
        pairVideoName: String?,
        query: ParsedMediaQuery?,
        applyRtlFix: Boolean
    ): ArchiveExtractionResult {
        if (entries.isEmpty()) {
            return ArchiveExtractionResult.Failed("لم يتم العثور على ملف ترجمة صالح داخل الأرشيف")
        }
        if (entries.size == 1) {
            val single = entries.first()
            val file = processSubtitleBytes(
                bytes = single.bytes,
                originalName = single.entryName,
                targetDir = targetDir,
                pairVideoName = pairVideoName,
                applyRtlFix = applyRtlFix
            )
            return ArchiveExtractionResult.SingleExtracted(file)
        }

        // Smart season-pack episode matcher
        if (query != null && query.episode != null) {
            val matched = entries.filter { entry ->
                val parsed = MediaFilenameParser.parse(entry.entryName)
                val episodeMatches = parsed.episode == query.episode
                val seasonMatches = query.season == null || parsed.season == null || parsed.season == query.season
                episodeMatches && seasonMatches
            }
            if (matched.size == 1) {
                val chosen = matched.first()
                val file = processSubtitleBytes(
                    bytes = chosen.bytes,
                    originalName = chosen.entryName,
                    targetDir = targetDir,
                    pairVideoName = pairVideoName,
                    applyRtlFix = applyRtlFix
                )
                return ArchiveExtractionResult.SingleExtracted(file)
            }
        }

        return ArchiveExtractionResult.NeedsArchiveSelection(
            entries = entries.sortedBy { it.entryName.lowercase() },
            messageAr = "يحتوي الأرشيف على ${entries.size} ملفات ترجمة — اختر الملف المناسب:"
        )
    }

    private fun readZipSubtitleEntries(zipFile: File, targetDir: File): List<ArchiveSubtitleEntry> {
        val extracted = mutableListOf<ArchiveSubtitleEntry>()
        val canonicalTargetDir = targetDir.canonicalFile
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entriesRead = 0
            while (entriesRead < MAX_ARCHIVE_ENTRIES) {
                val entry = zis.nextEntry ?: break
                entriesRead++
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val safeLeaf = sanitizeArchiveLeaf(entry.name, canonicalTargetDir)
                if (safeLeaf == null || FilenameSanitizer.extension(safeLeaf) !in FilenameSanitizer.SUBTITLE_EXTENSIONS) {
                    zis.closeEntry()
                    continue
                }
                val baos = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var totalRead = 0L
                var exceeded = false
                while (true) {
                    val read = zis.read(buffer)
                    if (read <= 0) break
                    totalRead += read
                    if (totalRead > MAX_SINGLE_SUB_BYTES) {
                        exceeded = true
                        break
                    }
                    baos.write(buffer, 0, read)
                }
                zis.closeEntry()
                if (!exceeded && totalRead > 0L) {
                    extracted.add(ArchiveSubtitleEntry(safeLeaf, baos.toByteArray()))
                }
            }
        }
        return extracted
    }

    private sealed interface RarReadOutcome {
        data class Entries(val entries: List<ArchiveSubtitleEntry>) : RarReadOutcome
        data class Error(val messageAr: String) : RarReadOutcome
    }

    private fun readRarSubtitleEntries(rarFile: File, targetDir: File): RarReadOutcome {
        if (isRar5File(rarFile)) {
            return RarReadOutcome.Error(
                "هذا الأرشيف بصيغة RAR5 غير مدعومة — يرجى اختيار نتيجة ترجمة أخرى"
            )
        }
        val canonicalTargetDir = targetDir.canonicalFile
        val extracted = mutableListOf<ArchiveSubtitleEntry>()
        return try {
            Archive(rarFile).use { archive ->
                var entriesRead = 0
                while (entriesRead < MAX_ARCHIVE_ENTRIES) {
                    val header = archive.nextFileHeader() ?: break
                    entriesRead++
                    if (header.isDirectory) continue
                    val rawName = header.fileName ?: continue
                    val safeLeaf = sanitizeArchiveLeaf(rawName, canonicalTargetDir) ?: continue
                    if (FilenameSanitizer.extension(safeLeaf) !in FilenameSanitizer.SUBTITLE_EXTENSIONS) {
                        continue
                    }
                    val baos = ByteArrayOutputStream()
                    archive.extractFile(header, baos)
                    val bytes = baos.toByteArray()
                    if (bytes.isNotEmpty() && bytes.size.toLong() <= MAX_SINGLE_SUB_BYTES) {
                        extracted.add(ArchiveSubtitleEntry(safeLeaf, bytes))
                    }
                }
            }
            RarReadOutcome.Entries(extracted)
        } catch (_: UnsupportedRarV5Exception) {
            RarReadOutcome.Error("هذا الأرشيف بصيغة RAR5 غير مدعومة — يرجى اختيار نتيجة ترجمة أخرى")
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (msg.contains("rar5", ignoreCase = true) || msg.contains("v5", ignoreCase = true)) {
                RarReadOutcome.Error("هذا الأرشيف بصيغة RAR5 غير مدعومة — يرجى اختيار نتيجة ترجمة أخرى")
            } else {
                RarReadOutcome.Error("تعذّر فك ضغط ملف RAR — يرجى اختيار نتيجة ترجمة أخرى")
            }
        }
    }

    private fun isRar5File(file: File): Boolean {
        return try {
            val header = ByteArray(RAR5_MAGIC.size)
            file.inputStream().use { input ->
                val read = input.read(header)
                read == RAR5_MAGIC.size && header.contentEquals(RAR5_MAGIC)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readGzipSubtitleBytes(gzBytes: ByteArray): ByteArray? {
        return try {
            GZIPInputStream(ByteArrayInputStream(gzBytes)).use { gis ->
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0L
                while (true) {
                    val read = gis.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_SINGLE_SUB_BYTES) return null
                    baos.write(buf, 0, read)
                }
                baos.toByteArray()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeArchiveLeaf(entryName: String, canonicalTargetDir: File): String? {
        val normalized = entryName.replace('\\', '/')
        if (normalized.contains("..") || normalized.startsWith("/")) return null
        val leafName = normalized.substringAfterLast('/')
        val safeLeaf = FilenameSanitizer.sanitizeStrict(leafName) ?: return null
        val canonicalDest = File(canonicalTargetDir, safeLeaf).canonicalFile
        if (!canonicalDest.path.startsWith(canonicalTargetDir.path + File.separator)) return null
        return safeLeaf
    }

    private fun chooseBestEntry(entries: List<ArchiveSubtitleEntry>): ArchiveSubtitleEntry {
        return entries.maxBy { entry ->
            val ext = FilenameSanitizer.extension(entry.entryName)
            val lower = entry.entryName.lowercase()
            var score = when (ext) {
                "srt" -> 100
                "vtt" -> 60
                "ass", "ssa" -> 40
                else -> 0
            }
            if (lower.contains(".ar.") || lower.contains("_ar") || lower.contains("arabic")) {
                score += 30
            }
            score * 10_000_000L + entry.bytes.size.toLong()
        }
    }

    /**
     * Centralized cleanup: deletes the deterministic mapped subtitle for [videoFile] inside
     * [managedSubtitlesDir] ONLY when [savedFile] is a DIFFERENT file (e.g. a freshly saved
     * sidecar next to the video). Never deletes [savedFile] itself.
     */
    fun clearStaleMappedSubtitle(
        videoFile: File,
        savedFile: File,
        managedSubtitlesDir: File?
    ): Boolean {
        if (managedSubtitlesDir == null) return false
        val mapped = mappedSubtitleFile(videoFile, managedSubtitlesDir)
        if (!mapped.exists()) return false
        if (safeCanonical(mapped) == safeCanonical(savedFile)) return false
        return try {
            mapped.delete()
        } catch (_: Exception) {
            false
        }
    }

    private fun safeCanonical(file: File): String =
        try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }

    /**
     * Normalizes subtitle bytes (UTF-16 / UTF-8 BOM / strict UTF-8 / Windows-1256 / ISO-8859-6 -> clean UTF-8 without BOM),
     * converts `.vtt` and `.ass`/`.ssa` to `.srt` (with header fallback), strips ASS override & HTML formatting tags
     * while preserving `{normal text}`, optionally applies RTL punctuation anchoring, and writes atomically to [targetDir].
     */
    fun processSubtitleBytes(
        bytes: ByteArray,
        originalName: String,
        targetDir: File,
        pairVideoName: String? = null,
        applyRtlFix: Boolean = false
    ): File {
        if (!targetDir.exists()) targetDir.mkdirs()
        val decoded = decodeSubtitleBytes(bytes)
        val format = SubtitleSyncTool.detectFormat(decoded, originalName)
        val convertedText = when (format) {
            SubtitleFormat.VTT -> SrtParser.convertVttToSrt(decoded)
            SubtitleFormat.ASS -> SrtParser.convertAssToSrt(decoded)
            SubtitleFormat.SRT -> decoded.replace("\r\n", "\n").replace("\r", "\n").removePrefix("\uFEFF")
        }
        val parsedCues = SrtParser.parseSrt(convertedText)
        val finalText = if (parsedCues.isNotEmpty()) {
            val preparedCues = if (applyRtlFix) {
                SrtParser.applyRtlFixToSrtCues(parsedCues)
            } else {
                parsedCues
            }
            SrtParser.serializeSrt(preparedCues)
        } else {
            val stripped = SrtParser.stripFormattingTags(convertedText)
            if (applyRtlFix) SrtParser.applyRtlPunctuationFix(stripped) else stripped
        }

        val outputExt = "srt"
        val baseName = if (!pairVideoName.isNullOrBlank()) {
            val safePair = FilenameSanitizer.sanitizeStrict(pairVideoName)
                ?: FilenameSanitizer.sanitizeOrFallback(pairVideoName, FilenameSanitizer.baseName(originalName))
            FilenameSanitizer.baseName(safePair)
        } else {
            val safeOrig = FilenameSanitizer.sanitizeStrict(originalName)
                ?: FilenameSanitizer.sanitizeOrFallback(originalName, "subtitle_${System.currentTimeMillis()}.$outputExt")
            FilenameSanitizer.baseName(safeOrig)
        }

        val targetFile = File(targetDir, "$baseName.$outputExt")
        val finalTarget = if (!pairVideoName.isNullOrBlank()) {
            targetFile
        } else {
            FilenameSanitizer.deduplicateFile(targetDir, targetFile.name)
        }
        SubtitleSyncTool.writeAtomicUtf8(finalTarget, finalText)
        return finalTarget
    }

    fun pairExistingSubtitleToVideo(
        subtitleFile: File,
        videoFile: File,
        applyRtlFix: Boolean = false,
        fallbackSubtitlesDir: File? = null,
        sidecarWritableCheck: (File) -> Boolean = ::isDirectoryWritable
    ): File? {
        if (!subtitleFile.exists() || !videoFile.exists()) return null
        val parentDir = videoFile.parentFile
        if (parentDir != null && sidecarWritableCheck(parentDir)) {
            try {
                val sidecar = processIncomingSubtitle(
                    rawFile = subtitleFile,
                    targetDir = parentDir,
                    pairVideoName = videoFile.name,
                    deleteSource = subtitleFile.parentFile?.canonicalPath == parentDir.canonicalPath,
                    applyRtlFix = applyRtlFix
                )
                if (sidecar != null) {
                    clearStaleMappedSubtitle(videoFile, sidecar, fallbackSubtitlesDir)
                    return sidecar
                }
            } catch (_: IOException) {
                // Fall back to managed subtitle storage below
            } catch (_: SecurityException) {
                // Fall back to managed subtitle storage below
            }
        }
        if (fallbackSubtitlesDir != null) {
            if (!fallbackSubtitlesDir.exists()) fallbackSubtitlesDir.mkdirs()
            val mapped = mappedSubtitleFile(videoFile, fallbackSubtitlesDir)
            return processIncomingSubtitle(
                rawFile = subtitleFile,
                targetDir = fallbackSubtitlesDir,
                pairVideoName = mapped.name,
                deleteSource = false,
                applyRtlFix = applyRtlFix
            )
        }
        return null
    }

    /**
     * Pure-Kotlin Arabic charset heuristic detector:
     * Checks UTF-8 BOM, UTF-16 LE/BE BOM, strict UTF-8, then scores Windows-1256 vs ISO-8859-6
     * based on valid Arabic Unicode ranges (`\u0600..\u06FF`) and natural spacing/punctuation.
     */
    fun decodeSubtitleBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // UTF-8 BOM
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        // UTF-16 LE BOM
        if (bytes.size >= 2 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xFE.toByte()
        ) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        // UTF-16 BE BOM
        if (bytes.size >= 2 &&
            bytes[0] == 0xFE.toByte() &&
            bytes[1] == 0xFF.toByte()
        ) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        // Strict UTF-8 validation
        try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            // Fall through to legacy Arabic heuristic
        }

        val win1256 = String(bytes, WINDOWS_1256)
        val iso88596 = String(bytes, ISO_8859_6)
        return if (scoreArabicText(iso88596) > scoreArabicText(win1256)) {
            iso88596
        } else {
            win1256
        }
    }

    private fun scoreArabicText(text: String): Int {
        var score = 0
        for (ch in text) {
            when (ch) {
                in '\u0621'..'\u064A' -> score += 3 // Core Arabic letters
                in '\u064B'..'\u0652' -> score += 1 // Diacritics
                '\u060C', '\u061B', '\u061F' -> score += 2 // Arabic comma/semicolon/question
                ' ', '\n', '\r', '.', '!', '?' -> score += 1
                '\uFFFD' -> score -= 5
                in '\u0080'..'\u009F' -> score -= 4
            }
        }
        return score
    }

    /**
     * Legacy convenience delegate to [SrtParser.convertVttToSrt].
     */
    fun convertVttToSrt(vttText: String): String = SrtParser.convertVttToSrt(vttText)
}
