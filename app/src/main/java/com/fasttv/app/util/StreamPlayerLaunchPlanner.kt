package com.fasttv.app.util

import com.fasttv.app.fastlink.ValidatedPlayStreamRequest

data class ExternalVideoPlayerInfo(
    val packageName: String,
    val label: String
)

data class StreamPlayerIntentSpec(
    val action: String = ACTION_VIEW,
    val streamUrl: String,
    val mimeType: String,
    val title: String,
    val targetPackage: String?,
    val useChooser: Boolean,
    val addNewTaskFlag: Boolean,
    val subtitlesLocation: String?,
    val subsUris: List<String>,
    val subsEnableUris: List<String>,
    val subsNames: List<String>
) {
    val hasSubtitleExtras: Boolean
        get() = subtitlesLocation != null

    companion object {
        const val ACTION_VIEW = "android.intent.action.VIEW"
        const val FALLBACK_VIDEO_MIME = "video/*"
    }
}

sealed class StreamLaunchPlan {
    data class Ready(
        val primary: StreamPlayerIntentSpec,
        val fallback: StreamPlayerIntentSpec? = null
    ) : StreamLaunchPlan()

    data class BlockedByBackground(val message: String) : StreamLaunchPlan()
    data class NoPlayerInstalled(val message: String) : StreamLaunchPlan()
}

sealed class PlayStreamLaunchResult {
    data class Launched(val message: String = "Launched") : PlayStreamLaunchResult()
    data class ForegroundRequired(val message: String = MSG_OPEN_FAST_TV_FIRST) : PlayStreamLaunchResult()
    data class Failed(val message: String) : PlayStreamLaunchResult()

    companion object {
        const val MSG_OPEN_FAST_TV_FIRST = "افتح تطبيق Fast TV على التلفزيون أولاً"
        const val MSG_NO_PLAYER_INSTALLED =
            "لا يوجد مشغل فيديو خارجي مثبت على التلفزيون (مثل Just Player أو Nova أو VLC أو MPV أو MX Player)"
    }
}

/**
 * Pure-Kotlin planner for launching external Android TV video players from /api/v1/play-stream.
 *
 * Keeps BAL gating, exact-MIME to generic video wildcard fallback, preferred-package targeting/fallback,
 * and subtitle extra construction 100% unit-testable on the JVM without android.jar stubs.
 */
object StreamPlayerLaunchPlanner {

    fun plan(
        request: ValidatedPlayStreamRequest,
        preferredPackage: String?,
        hasForegroundActivity: Boolean,
        hasBalExemption: Boolean,
        canResolve: (mimeType: String, targetPackage: String?) -> Boolean
    ): StreamLaunchPlan {
        if (!hasForegroundActivity && !hasBalExemption) {
            return StreamLaunchPlan.BlockedByBackground(PlayStreamLaunchResult.MSG_OPEN_FAST_TV_FIRST)
        }

        val addNewTaskFlag = !hasForegroundActivity
        val exactMime = request.mimeType.trim().ifBlank { StreamPlayerIntentSpec.FALLBACK_VIDEO_MIME }
        val cleanPreferred = preferredPackage?.trim()?.takeIf { it.isNotEmpty() }

        val defaultMime = resolveEffectiveMime(exactMime, targetPackage = null, canResolve = canResolve)
        val defaultSpec = defaultMime?.let { mime ->
            buildSpec(
                request = request,
                mimeType = mime,
                targetPackage = null,
                useChooser = true,
                addNewTaskFlag = addNewTaskFlag
            )
        }

        if (cleanPreferred != null) {
            val preferredMime = resolveEffectiveMime(exactMime, targetPackage = cleanPreferred, canResolve = canResolve)
            if (preferredMime != null) {
                val preferredSpec = buildSpec(
                    request = request,
                    mimeType = preferredMime,
                    targetPackage = cleanPreferred,
                    useChooser = false,
                    addNewTaskFlag = addNewTaskFlag
                )
                return StreamLaunchPlan.Ready(primary = preferredSpec, fallback = defaultSpec)
            }
        }

        if (defaultSpec != null) {
            return StreamLaunchPlan.Ready(primary = defaultSpec, fallback = null)
        }

        return StreamLaunchPlan.NoPlayerInstalled(PlayStreamLaunchResult.MSG_NO_PLAYER_INSTALLED)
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
        request: ValidatedPlayStreamRequest,
        mimeType: String,
        targetPackage: String?,
        useChooser: Boolean,
        addNewTaskFlag: Boolean
    ): StreamPlayerIntentSpec {
        val subUrl = request.subtitleUrl
        return StreamPlayerIntentSpec(
            action = StreamPlayerIntentSpec.ACTION_VIEW,
            streamUrl = request.streamUrl,
            mimeType = mimeType,
            title = request.title,
            targetPackage = targetPackage,
            useChooser = useChooser,
            addNewTaskFlag = addNewTaskFlag,
            subtitlesLocation = subUrl,
            subsUris = if (subUrl != null) listOf(subUrl) else emptyList(),
            subsEnableUris = if (subUrl != null) listOf(subUrl) else emptyList(),
            subsNames = if (subUrl != null) listOf(request.title) else emptyList()
        )
    }
}
