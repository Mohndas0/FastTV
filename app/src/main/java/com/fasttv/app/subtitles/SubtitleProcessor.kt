package com.fasttv.app.subtitles

import com.fasttv.app.util.FilenameSanitizer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

object SubtitleProcessor {
    private val WINDOWS_1256: Charset = try {
        Charset.forName("windows-1256")
    } catch (_: Exception) {
        Charset.forName("ISO-8859-1")
    }

    private const val MAX_SINGLE_SUB_BYTES = 25L * 1024L * 1024L // 25 MB safety limit
    private const val MAX_ZIP_ENTRIES = 64
    private val VTT_TIMECODE_REGEX = Regex(
        """^(\d{1,2}:)?\d{2}:\d{2}\.\d{3}\s*-->\s*(\d{1,2}:)?\d{2}:\d{2}\.\d{3}.*$"""
    )

    /**
     * Finds a matching sidecar subtitle (`.srt`, `.vtt`, `.ass`) in the same folder as [videoFile].
     * Prefers `.srt` first.
     */
    fun findMatchingSubtitle(videoFile: File): File? {
        val dir = videoFile.parentFile ?: return null
        val base = FilenameSanitizer.baseName(videoFile.name)
        val priority = listOf("srt", "vtt", "ass")
        for (ext in priority) {
            val candidate = File(dir, "$base.$ext")
            if (candidate.exists() && candidate.isFile && candidate.length() > 0L) {
                return candidate
            }
        }
        // Fallback case-insensitive match for FAT32/exFAT/Linux filesystems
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
     * Processes an incoming subtitle file (`.zip`, `.srt`, `.vtt`, `.ass`) into clean UTF-8.
     * - `.zip`: extracts only subtitle entries with Zip Slip protection, converts encoding/.vtt,
     *   pairs/renames if [pairVideoName] is supplied, and ALWAYS deletes the `.zip` archive immediately.
     * - `.vtt`: converts to `.srt` and normalizes encoding to UTF-8 without BOM.
     * - `.srt`/`.ass`: normalizes encoding to UTF-8 without BOM.
     */
    fun processIncomingSubtitle(
        rawFile: File,
        targetDir: File,
        pairVideoName: String? = null,
        deleteSource: Boolean = true
    ): File? {
        if (!targetDir.exists()) targetDir.mkdirs()
        val ext = FilenameSanitizer.extension(rawFile.name)
        return if (ext == "zip") {
            extractSubtitleFromZip(
                zipFile = rawFile,
                targetDir = targetDir,
                pairVideoName = pairVideoName,
                deleteZipAfter = deleteSource
            )
        } else if (ext in FilenameSanitizer.SUBTITLE_EXTENSIONS) {
            val result = processSubtitleBytes(
                bytes = rawFile.readBytes(),
                originalName = rawFile.name,
                targetDir = targetDir,
                pairVideoName = pairVideoName
            )
            if (deleteSource && rawFile.exists() && rawFile.absolutePath != result.absolutePath) {
                rawFile.delete()
            }
            result
        } else {
            if (deleteSource && rawFile.exists()) {
                rawFile.delete()
            }
            null
        }
    }

    /**
     * Extracts the best subtitle entry from [zipFile] into [targetDir], protecting against Zip Slip.
     * Junk files (`.txt`, `.nfo`, etc.) are NEVER written to disk.
     * The [zipFile] is always deleted immediately inside `finally` when [deleteZipAfter] is true.
     */
    fun extractSubtitleFromZip(
        zipFile: File,
        targetDir: File,
        pairVideoName: String? = null,
        deleteZipAfter: Boolean = true
    ): File? {
        if (!targetDir.exists()) targetDir.mkdirs()
        val extractedCandidates = mutableListOf<Pair<String, ByteArray>>()
        try {
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                var entriesRead = 0
                while (entriesRead < MAX_ZIP_ENTRIES) {
                    val entry = zis.nextEntry ?: break
                    entriesRead++
                    if (entry.isDirectory) {
                        zis.closeEntry()
                        continue
                    }

                    val entryName = entry.name
                    // Zip Slip guard: reject traversal paths outright
                    val normalizedEntry = entryName.replace('\\', '/')
                    if (normalizedEntry.contains("..") || normalizedEntry.startsWith("/")) {
                        zis.closeEntry()
                        continue
                    }
                    val leafName = normalizedEntry.substringAfterLast('/')
                    val safeLeaf = FilenameSanitizer.sanitizeStrict(leafName)
                    if (safeLeaf == null) {
                        zis.closeEntry()
                        continue
                    }

                    val canonicalTargetDir = targetDir.canonicalFile
                    val canonicalDest = File(canonicalTargetDir, safeLeaf).canonicalFile
                    if (!canonicalDest.path.startsWith(canonicalTargetDir.path + File.separator)) {
                        zis.closeEntry()
                        continue
                    }

                    val ext = FilenameSanitizer.extension(safeLeaf)
                    if (ext !in FilenameSanitizer.SUBTITLE_EXTENSIONS) {
                        // Skip junk files (.txt, .nfo, images, executables, etc.) without writing them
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
                        extractedCandidates.add(safeLeaf to baos.toByteArray())
                    }
                }
            }
        } finally {
            if (deleteZipAfter && zipFile.exists()) {
                zipFile.delete()
            }
        }

        if (extractedCandidates.isEmpty()) return null

        // Prefer .srt over .vtt/.ass, then Arabic-named hint, then largest subtitle file
        val chosen = extractedCandidates.maxByOrNull { (name, bytes) ->
            val ext = FilenameSanitizer.extension(name)
            val lower = name.lowercase()
            var score = 0
            when (ext) {
                "srt" -> score += 100
                "vtt" -> score += 60
                "ass" -> score += 40
            }
            if (lower.contains(".ar.") || lower.contains("_ar") || lower.contains("arabic")) {
                score += 30
            }
            score * 10_000_000L + bytes.size.toLong()
        } ?: return null

        return processSubtitleBytes(
            bytes = chosen.second,
            originalName = chosen.first,
            targetDir = targetDir,
            pairVideoName = pairVideoName
        )
    }

    /**
     * Normalizes subtitle bytes (UTF-16 / UTF-8 BOM / Windows-1256 -> clean UTF-8 without BOM),
     * converts `.vtt` to `.srt`, and writes to [targetDir] paired to [pairVideoName] if given.
     */
    fun processSubtitleBytes(
        bytes: ByteArray,
        originalName: String,
        targetDir: File,
        pairVideoName: String? = null
    ): File {
        if (!targetDir.exists()) targetDir.mkdirs()
        val sourceExt = FilenameSanitizer.extension(originalName)
        val decoded = decodeSubtitleBytes(bytes)
        val normalizedText = if (sourceExt == "vtt") {
            convertVttToSrt(decoded)
        } else {
            decoded.replace("\r\n", "\n").replace("\r", "\n").removePrefix("\uFEFF")
        }
        val outputExt = if (sourceExt == "ass") "ass" else "srt"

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
        val tmpFile = File(targetDir, ".${baseName}.${System.nanoTime()}.tmp")
        FileOutputStream(tmpFile).use { fos ->
            fos.write(normalizedText.toByteArray(Charsets.UTF_8))
            fos.flush()
        }
        if (targetFile.exists() && !pairVideoName.isNullOrBlank()) {
            targetFile.delete()
        }
        val finalTarget = if (!pairVideoName.isNullOrBlank()) {
            targetFile
        } else {
            FilenameSanitizer.deduplicateFile(targetDir, targetFile.name)
        }
        if (!tmpFile.renameTo(finalTarget)) {
            tmpFile.copyTo(finalTarget, overwrite = true)
            tmpFile.delete()
        }
        return finalTarget
    }

    fun pairExistingSubtitleToVideo(
        subtitleFile: File,
        videoFile: File
    ): File? {
        if (!subtitleFile.exists() || !videoFile.exists()) return null
        val targetDir = videoFile.parentFile ?: return null
        return processIncomingSubtitle(
            rawFile = subtitleFile,
            targetDir = targetDir,
            pairVideoName = videoFile.name,
            deleteSource = subtitleFile.parentFile?.canonicalPath == targetDir.canonicalPath
        )
    }

    /**
     * Detects UTF-8 BOM, UTF-16 LE/BE BOM, strict UTF-8, else falls back to Windows-1256 (Arabic).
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
            // Fallback to Windows-1256 (Arabic)
        }
        return String(bytes, WINDOWS_1256)
    }

    /**
     * Converts WebVTT content into clean SubRip (.srt) format.
     */
    fun convertVttToSrt(vttText: String): String {
        val normalized = vttText
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        val lines = normalized.split("\n")
        val out = StringBuilder()
        var cueIndex = 1
        var i = 0

        // Skip WEBVTT header block
        if (i < lines.size && lines[i].trim().startsWith("WEBVTT", ignoreCase = true)) {
            i++
            while (i < lines.size && lines[i].isNotBlank()) i++
        }

        while (i < lines.size) {
            while (i < lines.size && lines[i].isBlank()) i++
            if (i >= lines.size) break

            val line = lines[i].trim()
            if (line.startsWith("NOTE", ignoreCase = true) ||
                line.startsWith("STYLE", ignoreCase = true) ||
                line.startsWith("REGION", ignoreCase = true)
            ) {
                while (i < lines.size && lines[i].isNotBlank()) i++
                continue
            }

            // Optional cue identifier line before timestamp
            val timeLine = if (VTT_TIMECODE_REGEX.matches(line)) {
                line
            } else if (i + 1 < lines.size && VTT_TIMECODE_REGEX.matches(lines[i + 1].trim())) {
                i++
                lines[i].trim()
            } else {
                while (i < lines.size && lines[i].isNotBlank()) i++
                continue
            }

            val srtTimeLine = convertVttTimeLine(timeLine)
            i++
            val cueLines = mutableListOf<String>()
            while (i < lines.size && lines[i].isNotBlank()) {
                cueLines.add(lines[i])
                i++
            }
            if (cueLines.isNotEmpty()) {
                out.append(cueIndex++).append('\n')
                out.append(srtTimeLine).append('\n')
                cueLines.forEach { out.append(it).append('\n') }
                out.append('\n')
            }
        }
        return out.toString()
    }

    private fun convertVttTimeLine(line: String): String {
        val parts = line.split("-->")
        if (parts.size < 2) return line
        val start = normalizeVttTimestamp(parts[0].trim())
        // Drop trailing WebVTT cue settings (e.g., "align:start position:10%")
        val endRaw = parts[1].trim().substringBefore(' ').substringBefore('\t')
        val end = normalizeVttTimestamp(endRaw)
        return "$start --> $end"
    }

    private fun normalizeVttTimestamp(ts: String): String {
        val withComma = ts.replace('.', ',')
        val colonCount = withComma.count { it == ':' }
        return when {
            colonCount == 1 -> "00:$withComma"
            colonCount == 2 && withComma.substringBefore(':').length == 1 -> "0$withComma"
            else -> withComma
        }
    }
}
