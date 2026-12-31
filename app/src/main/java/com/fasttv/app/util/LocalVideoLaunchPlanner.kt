package com.fasttv.app.util

/**
 * Pure-Kotlin spec for launching a local video (MediaStore `content://` or FileProvider `content://`)
 * in an external Android TV video player (Nova Player, Just Player, VLC, MX Player).
 */
data class LocalVideoIntentSpec(
    val action: String = StreamPlayerIntentSpec.ACTION_VIEW,
    val videoUri: String,
    val mimeType: String,
    val title: String,
    val targetPackage: String?,
    val useChooser: Boolean,
    val grantReadUriPermission: Boolean = true,
    val clipDataUris: List<String>,
    val grantTargetPackages: List<String>,
    val subtitlesLocation: String?,
    val subsUris: List<String>,
    val subsEnableUris: List<String>,
    val subsNames: List<String>
) {
    val hasSubtitleExtras: Boolean
        get() = subtitlesLocation != null
}

sealed class LocalVideoLaunchPlan {
    data class Ready(
        val primary: LocalVideoIntentSpec,
        val fallback: LocalVideoIntentSpec? = null
    ) : LocalVideoLaunchPlan()

    data class NoPlayerInstalled(val message: String) : LocalVideoLaunchPlan()
}

/**
 * Pure-Kotlin planner for local video launch so exact MIME to generic video wildcard fallback,
 * subtitle extras, ClipData URI propagation, `grantUriPermission` package targets,
 * preferred-player fallback, and non-double-wrapping of `content://` URIs are 100% JVM unit-testable.
 */
object LocalVideoLaunchPlanner {
    const val MSG_NO_PLAYER_INSTALLED =
        "لا يوجد مشغل فيديو خارجي مثبت (مثل Nova أو Just Player أو VLC أو MX Player)"

    /**
     * Resolves a URI string without ever double-wrapping an existing `content://` URI in FileProvider.
     */
    fun resolveUriWithoutDoubleWrapping(
        existingContentUri: String?,
        filePath: String?,
        wrapFileWithProvider: (String) -> String?
    ): String? {
        val cleanContent = existingContentUri?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanContent != null && cleanContent.startsWith("content://", ignoreCase = true)) {
            return cleanContent
        }
        val cleanPath = filePath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (cleanPath.startsWith("content://", ignoreCase = true)) {
            return cleanPath
        }
        return wrapFileWithProvider(cleanPath)
    }

    fun resolveVideoMimeType(fileName: String): String =
        when (FilenameSanitizer.extension(fileName)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "ts" -> "video/mp2t"
            else -> StreamPlayerIntentSpec.FALLBACK_VIDEO_MIME
        }

    fun plan(
        videoUri: String,
        videoFileName: String,
        subtitleUri: String?,
        subtitleDisplayName: String?,
        preferredPackage: String?,
        canResolve: (mimeType: String, targetPackage: String?) -> Boolean,
        queryTargetPackages: (mimeType: String, targetPackage: String?) -> List<String>
    ): LocalVideoLaunchPlan {
        val exactMime = resolveVideoMimeType(videoFileName)
        val displayTitle = FilenameSanitizer.baseName(videoFileName).ifBlank { videoFileName }
        val cleanSubUri = subtitleUri?.trim()?.takeIf { it.isNotEmpty() }
        val cleanSubName = subtitleDisplayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "${displayTitle}.srt"
        val cleanPreferred = preferredPackage?.trim()?.takeIf { it.isNotEmpty() }

        val defaultMime = resolveEffectiveMime(exactMime, targetPackage = null, canResolve = canResolve)
        val defaultSpec = defaultMime?.let { mime ->
            val resolvedPkgs = queryTargetPackages(mime, null).distinct()
            buildSpec(
                videoUri = videoUri,
                mimeType = mime,
                displayTitle = displayTitle,
                targetPackage = null,
                useChooser = true,
                grantTargetPackages = resolvedPkgs,
                subtitleUri = cleanSubUri,
                subtitleDisplayName = cleanSubName
            )
        }

        if (cleanPreferred != null) {
            val preferredMime = resolveEffectiveMime(exactMime, targetPackage = cleanPreferred, canResolve = canResolve)
            if (preferredMime != null) {
                val resolvedPkgs = (listOf(cleanPreferred) + queryTargetPackages(preferredMime, cleanPreferred)).distinct()
                val preferredSpec = buildSpec(
                    videoUri = videoUri,
                    mimeType = preferredMime,
                    displayTitle = displayTitle,
                    targetPackage = cleanPreferred,
                    useChooser = false,
                    grantTargetPackages = resolvedPkgs,
                    subtitleUri = cleanSubUri,
                    subtitleDisplayName = cleanSubName
                )
                return LocalVideoLaunchPlan.Ready(primary = preferredSpec, fallback = defaultSpec)
            }
        }

        if (defaultSpec != null) {
            return LocalVideoLaunchPlan.Ready(primary = defaultSpec, fallback = null)
        }

        return LocalVideoLaunchPlan.NoPlayerInstalled(MSG_NO_PLAYER_INSTALLED)
    }

    private fun resolveEffectiveMime(
        exactMime: String,
        targetPackage: String?,
        canResolve: (mimeType: String, targetPackage: String?) -> Boolean
    ): String? {
        if (canResolve(exactMime, targetPackage)) {
            return exactMime
        }
        if (!exactMime.equals(StreamPlayerIntentSpec.FALLBACK_VIDEO_MIME, ignoreCase = true) &&
            canResolve(StreamPlayerIntentSpec.FALLBACK_VIDEO_MIME, targetPackage)
        ) {
            return StreamPlayerIntentSpec.FALLBACK_VIDEO_MIME
        }
        return null
    }

    private fun buildSpec(
        videoUri: String,
        mimeType: String,
        displayTitle: String,
        targetPackage: String?,
        useChooser: Boolean,
        grantTargetPackages: List<String>,
        subtitleUri: String?,
        subtitleDisplayName: String
    ): LocalVideoIntentSpec {
        val clipUris = if (subtitleUri != null) {
            listOf(videoUri, subtitleUri)
        } else {
            listOf(videoUri)
        }
        return LocalVideoIntentSpec(
            action = StreamPlayerIntentSpec.ACTION_VIEW,
            videoUri = videoUri,
            mimeType = mimeType,
            title = displayTitle,
            targetPackage = targetPackage,
            useChooser = useChooser,
            grantReadUriPermission = true,
            clipDataUris = clipUris,
            grantTargetPackages = grantTargetPackages,
            subtitlesLocation = subtitleUri,
            subsUris = if (subtitleUri != null) listOf(subtitleUri) else emptyList(),
            subsEnableUris = if (subtitleUri != null) listOf(subtitleUri) else emptyList(),
            subsNames = if (subtitleUri != null) listOf(subtitleDisplayName) else emptyList()
        )
    }
}
