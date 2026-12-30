package com.fasttv.app.subtitles

import java.io.File
import java.io.FileOutputStream

/**
 * Shifts subtitle timestamps safely (clamping cleanly at 0ms) and extracts TV preview lines.
 */
object SubtitleSyncTool {
    fun shiftCues(cues: List<SrtCue>, deltaMs: Long): List<SrtCue> {
        return cues.map { cue ->
            val newStart = (cue.startMs + deltaMs).coerceAtLeast(0L)
            val newEnd = (cue.endMs + deltaMs).coerceAtLeast(newStart)
            cue.copy(startMs = newStart, endMs = newEnd)
        }
    }

    fun shiftSubtitleFile(srtFile: File, deltaMs: Long): List<SrtCue> {
        val raw = srtFile.readText(Charsets.UTF_8)
        val parsed = SrtParser.parseSrt(raw)
        val shifted = shiftCues(parsed, deltaMs)
        val serialized = SrtParser.serializeSrt(shifted)
        writeAtomicUtf8(srtFile, serialized)
        return shifted
    }

    fun extractPreviewLines(srtFile: File, maxLines: Int = 5): List<String> {
        if (!srtFile.exists() || !srtFile.isFile) return emptyList()
        val raw = try {
            srtFile.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            return emptyList()
        }
        return extractPreviewLinesFromText(raw, maxLines)
    }

    fun extractPreviewLinesFromText(srtText: String, maxLines: Int = 5): List<String> {
        val cues = SrtParser.parseSrt(srtText)
        val lines = mutableListOf<String>()
        for (cue in cues) {
            val clean = cue.text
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

    fun writeAtomicUtf8(targetFile: File, content: String) {
        val parent = targetFile.parentFile ?: File(".")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, ".${targetFile.name}.${System.nanoTime()}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(content.toByteArray(Charsets.UTF_8))
            fos.flush()
        }
        if (!tmp.renameTo(targetFile)) {
            tmp.copyTo(targetFile, overwrite = true)
            tmp.delete()
        }
    }
}
