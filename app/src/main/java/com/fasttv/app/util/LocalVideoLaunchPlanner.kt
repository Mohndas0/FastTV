package com.fasttv.app.util

/**
 * Pure-Kotlin spec for launching a local video (FastTV FileProvider `content://` or loopback `http://127.0.0.1:...`)
 * in an external Android TV video player (Nova Player, Just Player, VLC, MX Player).
 */
data class LocalVideoIntentSpec(
    val action: String = StreamPlayerIntentSpec.ACTION_VIEW,
    val videoUri: String,
    val mimeType: String,
    val title: String,
    val targetPackage: String?,
    val useChooser: Boolean,
    val grantReadUriPermission: Boolean,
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
 * subtitle extras, safe ClipData/grantUriPermission filtering (ONLY FastTV FileProvider URIs —
 * NEVER `content://media/...` or `http://`/`https://`), preferred-player fallback, and
 * FileProvider -> loopback HTTP fallback ordering are 100% JVM unit-testable.
 */
object LocalVideoLaunchPlanner {
    const val DEFAULT_FILE_PROVIDER_AUTHORITY = "com.fasttv.app.fileprovider"

    const val MSG_NO_PLAYER_INSTALLED =
        "لا يوجد مشغل فيديو خارجي مثبت (مثل Nova أو Just Player أو VLC أو MX Player)"

    /**
     * Returns true ONLY for URIs owned by FastTV's own FileProvider (`content://<authority>/...`).
     * Strictly returns false for `content://media/...`, `http://`, `https://`, and third-party providers.
     */
    fun isOwnFileProviderUri(
        uri: String?,
        fileProviderAuthority: String = DEFAULT_FILE_PROVIDER_AUTHORITY
    ): Boolean {
        val clean = uri?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val expectedPrefix = "content://${fileProviderAuthority.trim()}/"
        return clean.startsWith(expectedPrefix, ignoreCase = true)
    }

    fun isMediaStoreUri(uri: String?): Boolean {
        val clean = uri?.trim() ?: return false
        return clean.startsWith("content://media/", ignoreCase = true)
    }

    fun isHttpUrl(uri: String?): Boolean {
        val clean = uri?.trim() ?: return false
        return clean.startsWith("http://", ignoreCase = true) ||
            clean.startsWith("https://", ignoreCase = true)
    }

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

    /**
     * Resolves ordered video launch URI candidates for local playback:
     * 1. Real readable File wrapped in FastTV's FileProvider (never wrapping a `content://` URI).
     * 2. Loopback HTTP video URL (`http://127.0.0.1:<port>/api/v1/local-video/{stableId}.{ext}`).
     * 3. Last-resort existing `content://` URI (only if loopback is unavailable).
     */
    fun resolveVideoLaunchCandidates(
        readableFilePath: String?,
        loopbackVideoUrl: String?,
        existingContentUri: String?,
        wrapFileWithProvider: (String) -> String?
    ): List<String> {
        val candidates = mutableListOf<String>()
        val cleanFilePath = readableFilePath?.trim()?.takeIf {
            it.isNotEmpty() && !it.startsWith("content://", ignoreCase = true)
        }
        if (cleanFilePath != null) {
            val wrapped = try {
                wrapFileWithProvider(cleanFilePath)?.trim()?.takeIf { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
            if (wrapped != null) {
                candidates.add(wrapped)
            }
        }
        val cleanLoopback = loopbackVideoUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanLoopback != null && cleanLoopback !in candidates) {
            candidates.add(cleanLoopback)
        }
        val cleanExisting = existingContentUri?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanExisting != null && cleanExisting !in candidates) {
            candidates.add(cleanExisting)
        }
        return candidates
    }

    /**
     * Subtitle delivery policy for local launch:
     * - When FastLinkServer is running, ALWAYS prefer the loopback HTTP subtitle URL so Nova / VLC /
     *   Just Player load it reliably without URI permission grants and always reflect the latest sync.
     * - Only when FastLinkServer is stopped, copy the subtitle into `cacheDir/subs/` and wrap ONLY
     *   that cache file in FastTV's FileProvider.
     */
    fun resolveSubtitleDeliveryUri(
        serverRunning: Boolean,
        loopbackSubtitleUrl: String?,
        stageSubtitleToCacheFileProvider: () -> String?
    ): String? {
        if (serverRunning) {
            val cleanLoopback = loopbackSubtitleUrl?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanLoopback != null) {
                return cleanLoopback
            }
        }
        return try {
            stageSubtitleToCacheFileProvider()?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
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
        queryTargetPackages: (mimeType: String, targetPackage: String?) -> List<String>,
        fileProviderAuthority: String = DEFAULT_FILE_PROVIDER_AUTHORITY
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
                subtitleDisplayName = cleanSubName,
                fileProviderAuthority = fileProviderAuthority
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
                    subtitleDisplayName = cleanSubName,
                    fileProviderAuthority = fileProviderAuthority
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
        subtitleDisplayName: String,
        fileProviderAuthority: String
    ): LocalVideoIntentSpec {
        // HARD RULE: NEVER attach ClipData or call grantUriPermission for content://media/... OR http(s)://!
        // Only FastTV's own FileProvider content:// URIs may be placed in clipDataUris / granted.
        val grantableClipUris = buildList {
            if (isOwnFileProviderUri(videoUri, fileProviderAuthority)) {
                add(videoUri)
            }
            if (subtitleUri != null && isOwnFileProviderUri(subtitleUri, fileProviderAuthority)) {
                add(subtitleUri)
            }
        }
        val needsGrant = grantableClipUris.isNotEmpty()
        val effectiveGrantPackages = if (needsGrant) grantTargetPackages else emptyList()

        return LocalVideoIntentSpec(
            action = StreamPlayerIntentSpec.ACTION_VIEW,
            videoUri = videoUri,
            mimeType = mimeType,
            title = displayTitle,
            targetPackage = targetPackage,
            useChooser = useChooser,
            grantReadUriPermission = needsGrant,
            clipDataUris = grantableClipUris,
            grantTargetPackages = effectiveGrantPackages,
            subtitlesLocation = subtitleUri,
            subsUris = if (subtitleUri != null) listOf(subtitleUri) else emptyList(),
            subsEnableUris = if (subtitleUri != null) listOf(subtitleUri) else emptyList(),
            subsNames = if (subtitleUri != null) listOf(subtitleDisplayName) else emptyList()
        )
    }
}
