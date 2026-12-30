package com.fasttv.app.util

import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

object FilenameSanitizer {
    val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "ts", "avi", "webm", "mov", "m4v")
    val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa")
    val ARCHIVE_EXTENSIONS = setOf("zip", "rar", "gz", "7z")
    val SUPPORTED_SUB_ARCHIVE_EXTENSIONS = setOf("zip", "rar", "gz")
    val JUNK_EXTENSIONS = setOf("zip", "rar", "gz", "7z", "apk", "part", "tmp")

    private val ILLEGAL_CHARS = Regex("[<>:\"/\\\\|?*\\u0000-\\u001F]")
    private val RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    )

    fun decodeHeaderValue(raw: String): String {
        return try {
            URLDecoder.decode(raw, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            raw
        }
    }

    /**
     * Validates and sanitizes an untrusted filename.
     * Returns null if the input attempts path traversal or is empty/invalid.
     */
    fun sanitizeStrict(rawName: String?): String? {
        if (rawName.isNullOrBlank()) return null
        val trimmed = rawName.trim()
        if (trimmed.contains('\u0000')) return null
        if (trimmed.contains('/') || trimmed.contains('\\')) return null
        if (trimmed == "." || trimmed == ".." || trimmed.contains("..")) return null

        val cleaned = ILLEGAL_CHARS.replace(trimmed, "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.', ' ')

        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return null

        val base = cleaned.substringBeforeLast('.', cleaned).uppercase()
        val safeName = if (base in RESERVED_NAMES) "_$cleaned" else cleaned
        return truncatePreservingExtension(safeName, 180)
    }

    /**
     * Sanitizes a filename derived from a URL or best-effort display name, falling back safely.
     */
    fun sanitizeOrFallback(rawName: String?, fallback: String): String {
        val candidate = rawName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.substringBefore('?')
            ?.substringBefore('#')
        val cleaned = candidate
            ?.replace('\u0000', '_')
            ?.let { ILLEGAL_CHARS.replace(it, "_") }
            ?.replace("..", "_")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.trimEnd('.', ' ')
        return if (cleaned.isNullOrBlank() || cleaned == ".") {
            fallback
        } else {
            truncatePreservingExtension(cleaned, 180)
        }
    }

    fun truncatePreservingExtension(fileName: String, maxLength: Int): String {
        if (fileName.length <= maxLength) return fileName
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot < fileName.length - 12) {
            return fileName.take(maxLength)
        }
        val ext = fileName.substring(dot)
        val base = fileName.substring(0, dot).take((maxLength - ext.length).coerceAtLeast(1))
        return base + ext
    }

    fun baseName(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }

    fun extension(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0 && dot < fileName.length - 1) {
            fileName.substring(dot + 1).lowercase()
        } else {
            ""
        }
    }

    fun isVideo(fileName: String): Boolean = extension(fileName) in VIDEO_EXTENSIONS

    fun isSubtitle(fileName: String): Boolean = extension(fileName) in SUBTITLE_EXTENSIONS

    fun isArchive(fileName: String): Boolean = extension(fileName) in ARCHIVE_EXTENSIONS

    fun isSubtitleOrZip(fileName: String): Boolean {
        val ext = extension(fileName)
        return ext in SUBTITLE_EXTENSIONS || ext == "zip"
    }

    fun isSubtitleOrSupportedArchive(fileName: String): Boolean {
        val ext = extension(fileName)
        return ext in SUBTITLE_EXTENSIONS || ext in SUPPORTED_SUB_ARCHIVE_EXTENSIONS
    }

    /**
     * Generates a non-colliding file path like "Movie (1).mkv", "Movie (2).mkv", etc.
     */
    fun deduplicateFile(dir: File, fileName: String): File {
        val candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var index = 1
        while (true) {
            val next = File(dir, "$base ($index)$ext")
            if (!next.exists()) return next
            index++
        }
    }
}
