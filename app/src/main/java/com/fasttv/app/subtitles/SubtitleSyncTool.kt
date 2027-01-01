package com.fasttv.app.subtitles

import android.annotation.SuppressLint
import android.os.Build
import com.fasttv.app.util.FilenameSanitizer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class SubtitleFormat {
    SRT,
    VTT,
    ASS
}

data class SubtitleShiftSaveResult(
    val savedFile: File,
    val cues: List<SrtCue>,
    val usedManagedFallback: Boolean
)

/**
 * Decodes, converts, shifts (clamping cleanly at 0ms), previews, and atomically writes
 * subtitles without truncating external files or leaving leftover `.tmp` files.
 */
object SubtitleSyncTool {
    /**
     * Detects subtitle format by extension first, with header fallback for misnamed files.
     */
    fun detectFormat(decodedText: String, fileName: String = ""): SubtitleFormat {
        when (FilenameSanitizer.extension(fileName)) {
            "vtt" -> return SubtitleFormat.VTT
            "ass", "ssa" -> return SubtitleFormat.ASS
        }
        val cleaned = decodedText.removePrefix("\uFEFF").trimStart()
        if (cleaned.startsWith("WEBVTT", ignoreCase = true)) {
            return SubtitleFormat.VTT
        }
        val head = cleaned.take(4096)
        if (head.contains("[Events]", ignoreCase = true) ||
            head.contains("[Script Info]", ignoreCase = true) ||
            head.lineSequence().any { it.trimStart().startsWith("Dialogue:", ignoreCase = true) }
        ) {
            return SubtitleFormat.ASS
        }
        return SubtitleFormat.SRT
    }

    /**
     * Parses already-decoded subtitle text into normalized SRT cues according to format.
     */
    fun parseToCues(decodedText: String, fileName: String = ""): List<SrtCue> {
        return when (detectFormat(decodedText, fileName)) {
            SubtitleFormat.VTT -> SrtParser.parseSrt(SrtParser.convertVttToSrt(decodedText))
            SubtitleFormat.ASS -> SrtParser.parseSrt(SrtParser.convertAssToSrt(decodedText))
            SubtitleFormat.SRT -> SrtParser.parseSrt(decodedText)
        }
    }

    /**
     * Reads raw bytes and decodes via [SubtitleProcessor.decodeSubtitleBytes] (UTF-8, UTF-16,
     * Windows-1256, ISO-8859-6), then parses `.srt` / `.vtt` / `.ass` / `.ssa` into cues.
     */
    fun loadCuesFromFile(file: File): List<SrtCue> {
        if (!file.exists() || !file.isFile) return emptyList()
        val bytes = file.readBytes()
        val decoded = SubtitleProcessor.decodeSubtitleBytes(bytes)
        return parseToCues(decoded, file.name)
    }

    fun shiftCues(cues: List<SrtCue>, deltaMs: Long): List<SrtCue> {
        return cues.map { cue ->
            val newStart = (cue.startMs + deltaMs).coerceAtLeast(0L)
            val newEnd = (cue.endMs + deltaMs).coerceAtLeast(newStart)
            cue.copy(startMs = newStart, endMs = newEnd)
        }
    }

    fun shiftSubtitleFile(srtFile: File, deltaMs: Long): List<SrtCue> {
        val parsed = loadCuesFromFile(srtFile)
        if (parsed.isEmpty()) {
            throw IllegalStateException("ملف الترجمة لا يحتوي على أسطر صالحة للتعديل")
        }
        val shifted = shiftCues(parsed, deltaMs)
        val serialized = SrtParser.serializeSrt(shifted)
        writeAtomicUtf8(srtFile, serialized)
        return shifted
    }

    /**
     * Shifts immutable [baseCues] by [totalDeltaMs] (zero cumulative drift) and writes safely:
     * - Never truncates or deletes an external file before replacement succeeds.
     * - Attempts in-place atomic replace ONLY for `.srt` files (no `File.canWrite()` pre-check).
     * - On any `IOException` / `SecurityException` (or for VTT/ASS/SSA sources), writes to
     *   [SubtitleProcessor.mappedSubtitleFile] inside [managedSubtitlesDir].
     * - Cleans up any stale mapped subtitle only when saving successfully in-place to a different file.
     */
    fun saveShiftedCuesSafely(
        sourceFile: File,
        videoFile: File,
        baseCues: List<SrtCue>,
        totalDeltaMs: Long,
        managedSubtitlesDir: File?,
        atomicWriter: (File, String) -> Unit = ::writeAtomicUtf8
    ): SubtitleShiftSaveResult {
        if (baseCues.isEmpty()) {
            throw IllegalStateException("ملف الترجمة لا يحتوي على أسطر صالحة للحفظ")
        }
        val shifted = shiftCues(baseCues, totalDeltaMs)
        val serialized = SrtParser.serializeSrt(shifted)
        if (serialized.isBlank()) {
            throw IllegalStateException("تعذّر تجهيز ملف الترجمة المعدّل")
        }

        val isSrtSource = FilenameSanitizer.extension(sourceFile.name) == "srt"
        if (isSrtSource) {
            try {
                atomicWriter(sourceFile, serialized)
                SubtitleProcessor.clearStaleMappedSubtitle(videoFile, sourceFile, managedSubtitlesDir)
                return SubtitleShiftSaveResult(
                    savedFile = sourceFile,
                    cues = shifted,
                    usedManagedFallback = false
                )
            } catch (_: IOException) {
                // Fall back to managed subtitle storage below
            } catch (_: SecurityException) {
                // Fall back to managed subtitle storage below
            }
        }

        val fallbackDir = managedSubtitlesDir
            ?: throw IOException("تعذّر حفظ الترجمة المعدّلة")
        if (!fallbackDir.exists()) fallbackDir.mkdirs()
        val mapped = SubtitleProcessor.mappedSubtitleFile(videoFile, fallbackDir)
        atomicWriter(mapped, serialized)
        return SubtitleShiftSaveResult(
            savedFile = mapped,
            cues = shifted,
            usedManagedFallback = true
        )
    }

    /**
     * Atomically saves pre-computed [transformedCues] (e.g. from 1-point or 2-point linear drift
     * sync) with the same safety guarantees as [saveShiftedCuesSafely].
     */
    fun saveTransformedCuesSafely(
        sourceFile: File,
        videoFile: File,
        transformedCues: List<SrtCue>,
        managedSubtitlesDir: File?,
        atomicWriter: (File, String) -> Unit = ::writeAtomicUtf8
    ): SubtitleShiftSaveResult {
        if (transformedCues.isEmpty()) {
            throw IllegalStateException("ملف الترجمة لا يحتوي على أسطر صالحة للحفظ")
        }
        val serialized = SrtParser.serializeSrt(transformedCues)
        if (serialized.isBlank()) {
            throw IllegalStateException("تعذّر تجهيز ملف الترجمة المعدّل")
        }

        val isSrtSource = FilenameSanitizer.extension(sourceFile.name) == "srt"
        if (isSrtSource) {
            try {
                atomicWriter(sourceFile, serialized)
                SubtitleProcessor.clearStaleMappedSubtitle(videoFile, sourceFile, managedSubtitlesDir)
                return SubtitleShiftSaveResult(
                    savedFile = sourceFile,
                    cues = transformedCues,
                    usedManagedFallback = false
                )
            } catch (_: IOException) {
            } catch (_: SecurityException) {
            }
        }

        val fallbackDir = managedSubtitlesDir
            ?: throw IOException("تعذّر حفظ الترجمة المعدّلة")
        if (!fallbackDir.exists()) fallbackDir.mkdirs()
        val mapped = SubtitleProcessor.mappedSubtitleFile(videoFile, fallbackDir)
        atomicWriter(mapped, serialized)
        return SubtitleShiftSaveResult(
            savedFile = mapped,
            cues = transformedCues,
            usedManagedFallback = true
        )
    }

    fun extractPreviewLines(srtFile: File, maxLines: Int = 5): List<String> {
        if (!srtFile.exists() || !srtFile.isFile) return emptyList()
        val cues = try {
            loadCuesFromFile(srtFile)
        } catch (_: Exception) {
            return emptyList()
        }
        return extractPreviewLinesFromCues(cues, maxLines)
    }

    fun extractPreviewLinesFromCues(cues: List<SrtCue>, maxLines: Int = 5): List<String> {
        val lines = mutableListOf<String>()
        for (cue in cues) {
            val clean = SrtParser.stripFormattingTags(cue.text)
                .replace(Regex("""<[^>]+>"""), "")
                .replace("\n", " • ")
                .trim()
            if (clean.isNotEmpty()) {
                lines.add(clean)
            }
            if (lines.size >= maxLines) break
        }
        return lines
    }

    fun extractPreviewLinesFromText(srtText: String, maxLines: Int = 5): List<String> {
        return extractPreviewLinesFromCues(parseToCues(srtText), maxLines)
    }

    /**
     * Writes [content] as UTF-8 to a temporary sibling file and atomically replaces [targetFile].
     * Never truncates or deletes [targetFile] prior to replacement, and ALWAYS deletes the
     * `.tmp` file in `finally` if anything fails.
     */
    fun writeAtomicUtf8(targetFile: File, content: String) {
        val parent = targetFile.parentFile ?: File(".")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, ".${targetFile.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: IOException) {
                    // Best-effort fsync on virtual/removable filesystems
                }
            }
            replaceAtomically(tmp, targetFile)
        } finally {
            if (tmp.exists()) {
                tmp.delete()
            }
        }
    }

    @SuppressLint("NewApi")
    private fun replaceAtomically(tmp: File, targetFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
            try {
                Files.move(
                    tmp.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } else {
            if (!tmp.renameTo(targetFile)) {
                throw IOException("Atomic replace failed for ${targetFile.absolutePath}")
            }
        }
    }
}
