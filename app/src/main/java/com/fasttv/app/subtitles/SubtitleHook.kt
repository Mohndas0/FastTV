package com.fasttv.app.subtitles

import java.io.File

/**
 * Clean extension seam for Phase 2 (FastSub Engine v1: SubDL, OpenSubtitles, AI translation, RAR).
 * Phase 1 provides [LocalSubtitleHook] handling local `.srt`, `.vtt`, `.ass`, and `.zip` files only.
 */
interface SubtitleHook {
    val engineName: String
    val supportsOnlineSearch: Boolean

    suspend fun attachLocalSubtitle(
        videoFile: File,
        subtitleFile: File
    ): SubtitleHookResult

    suspend fun findExistingSidecar(videoFile: File): File?
}

data class SubtitleHookResult(
    val success: Boolean,
    val subtitleFile: File? = null,
    val message: String
)

class LocalSubtitleHook : SubtitleHook {
    override val engineName: String = "LocalSubtitleHook (Phase 1)"
    override val supportsOnlineSearch: Boolean = false

    override suspend fun attachLocalSubtitle(
        videoFile: File,
        subtitleFile: File
    ): SubtitleHookResult {
        val targetDir = videoFile.parentFile ?: return SubtitleHookResult(
            success = false,
            message = "تعذّر الوصول إلى مجلد الفيديو"
        )
        val processed = SubtitleProcessor.processIncomingSubtitle(
            rawFile = subtitleFile,
            targetDir = targetDir,
            pairVideoName = videoFile.name,
            deleteSource = false
        )
        return if (processed != null && processed.exists()) {
            SubtitleHookResult(
                success = true,
                subtitleFile = processed,
                message = "تم ربط الترجمة بنجاح: ${processed.name}"
            )
        } else {
            SubtitleHookResult(
                success = false,
                message = "لم يتم العثور على ملف ترجمة صالح (.srt / .vtt / .ass / .zip)"
            )
        }
    }

    override suspend fun findExistingSidecar(videoFile: File): File? {
        return SubtitleProcessor.findMatchingSubtitle(videoFile)
    }
}
