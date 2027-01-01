package com.fasttv.app.util

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.os.Parcelable
import android.util.Log
import androidx.core.content.FileProvider
import com.fasttv.app.fastlink.ValidatedPlayStreamRequest
import com.fasttv.app.subtitles.SubtitleProcessor
import java.io.File

object MediaPlayerLauncher {
    private const val TAG = "MediaPlayerLauncher"

    data class LaunchResult(
        val launched: Boolean,
        val subtitleBound: Boolean,
        val message: String
    )

    fun launchVideo(
        context: Context,
        videoFile: File,
        fallbackSubtitlesDir: File? = null,
        videoContentUri: Uri? = null,
        subtitlePath: String? = null,
        subtitleContentUri: Uri? = null,
        preferredPackage: String? = null,
        loopbackServerRunning: Boolean = false,
        loopbackVideoUrl: String? = null,
        loopbackSubtitleUrl: String? = null
    ): LaunchResult {
        val authority = "${context.packageName}.fileprovider"

        // Resolve paired local subtitle file if any (used for display name & stopped-server cache fallback)
        val discoveredSubFile = if (subtitleContentUri == null && subtitlePath.isNullOrBlank()) {
            SubtitleProcessor.findMatchingSubtitle(videoFile, fallbackSubtitlesDir)
        } else {
            subtitlePath?.takeIf { !it.startsWith("content://", ignoreCase = true) }
                ?.let { File(it) }
                ?.takeIf { it.exists() && it.length() > 0L }
                ?: SubtitleProcessor.findMatchingSubtitle(videoFile, fallbackSubtitlesDir)
        }

        val subtitleDisplayName = discoveredSubFile?.name
            ?: subtitlePath?.takeIf { !it.startsWith("content://", ignoreCase = true) }?.let { File(it).name }
            ?: "${FilenameSanitizer.baseName(videoFile.name)}.srt"

        // Subtitle delivery:
        // 1) When FastLinkServer is running, ALWAYS use the loopback HTTP URL (zero URI grant errors, Nova-friendly).
        // 2) Only if FastLinkServer is stopped, copy the subtitle into cacheDir/subs/ and grant ONLY that FileProvider URI.
        val resolvedSubUriStr = LocalVideoLaunchPlanner.resolveSubtitleDeliveryUri(
            serverRunning = loopbackServerRunning,
            loopbackSubtitleUrl = loopbackSubtitleUrl,
            stageSubtitleToCacheFileProvider = {
                stageSubtitleIntoCacheProvider(
                    context = context,
                    authority = authority,
                    subtitleContentUri = subtitleContentUri,
                    subtitleFile = discoveredSubFile,
                    subtitleDisplayName = subtitleDisplayName
                )
            }
        )

        // Video delivery zero-failure fallback chain:
        // 1) Real readable File wrapped in FastTV FileProvider (never double-wrapping a content:// URI)
        // 2) Loopback HTTP video URL (http://127.0.0.1:<port>/api/v1/local-video/{stableId}.{ext})
        // 3) Existing content:// URI as last resort if loopback is unavailable
        val readablePath = videoFile.takeIf {
            !it.path.startsWith("content://", ignoreCase = true) && it.exists() && it.isFile && it.canRead()
        }?.absolutePath

        val videoCandidates = LocalVideoLaunchPlanner.resolveVideoLaunchCandidates(
            readableFilePath = readablePath,
            loopbackVideoUrl = loopbackVideoUrl,
            existingContentUri = videoContentUri?.toString(),
            wrapFileWithProvider = { path ->
                try {
                    FileProvider.getUriForFile(context, authority, File(path)).toString()
                } catch (e: IllegalArgumentException) {
                    Log.e(TAG, "FileProvider could not wrap video file: $path", e)
                    null
                } catch (e: SecurityException) {
                    Log.e(TAG, "SecurityException wrapping video file with FileProvider: $path", e)
                    null
                }
            }
        )

        if (videoCandidates.isEmpty()) {
            return LaunchResult(
                launched = false,
                subtitleBound = false,
                message = "ملف الفيديو غير موجود على الذاكرة"
            )
        }

        val pm = context.packageManager
        val selfPackage = context.packageName
        var lastErrorMessage: String? = null

        for (candidateVideoUri in videoCandidates) {
            val parsedCandidateUri = Uri.parse(candidateVideoUri)
            val needsReadGrantFlag = LocalVideoLaunchPlanner.isOwnFileProviderUri(candidateVideoUri, authority)

            val plan = LocalVideoLaunchPlanner.plan(
                videoUri = candidateVideoUri,
                videoFileName = videoFile.name,
                subtitleUri = resolvedSubUriStr,
                subtitleDisplayName = subtitleDisplayName,
                preferredPackage = preferredPackage,
                canResolve = { mimeType, targetPkg ->
                    canResolveLocalVideoIntent(
                        pm = pm,
                        videoUri = parsedCandidateUri,
                        mimeType = mimeType,
                        targetPackage = targetPkg,
                        selfPackage = selfPackage,
                        includeGrantReadFlag = needsReadGrantFlag
                    )
                },
                queryTargetPackages = { mimeType, targetPkg ->
                    queryVideoTargetPackages(
                        pm = pm,
                        videoUri = parsedCandidateUri,
                        mimeType = mimeType,
                        targetPackage = targetPkg,
                        selfPackage = selfPackage,
                        includeGrantReadFlag = needsReadGrantFlag
                    )
                },
                fileProviderAuthority = authority
            )

            when (plan) {
                is LocalVideoLaunchPlan.NoPlayerInstalled -> {
                    lastErrorMessage = plan.message
                }

                is LocalVideoLaunchPlan.Ready -> {
                    val primaryErr = tryStartLocalSpec(context, plan.primary, authority)
                    if (primaryErr == null) {
                        return LaunchResult(
                            launched = true,
                            subtitleBound = plan.primary.hasSubtitleExtras,
                            message = if (plan.primary.hasSubtitleExtras) {
                                "تم التشغيل مع إرفاق الترجمة تلقائياً"
                            } else {
                                "تم إرسال الفيديو إلى المشغل"
                            }
                        )
                    }
                    lastErrorMessage = primaryErr

                    if (plan.fallback != null) {
                        val fallbackErr = tryStartLocalSpec(context, plan.fallback, authority)
                        if (fallbackErr == null) {
                            return LaunchResult(
                                launched = true,
                                subtitleBound = plan.fallback.hasSubtitleExtras,
                                message = if (plan.fallback.hasSubtitleExtras) {
                                    "تم التشغيل مع إرفاق الترجمة تلقائياً"
                                } else {
                                    "تم إرسال الفيديو إلى المشغل"
                                }
                            )
                        }
                        lastErrorMessage = fallbackErr
                    }
                    Log.w(TAG, "Local video launch candidate failed ($candidateVideoUri), trying next fallback if available")
                }
            }
        }

        return LaunchResult(
            launched = false,
            subtitleBound = false,
            message = lastErrorMessage ?: LocalVideoLaunchPlanner.MSG_NO_PLAYER_INSTALLED
        )
    }

    private fun stageSubtitleIntoCacheProvider(
        context: Context,
        authority: String,
        subtitleContentUri: Uri?,
        subtitleFile: File?,
        subtitleDisplayName: String
    ): String? {
        val rawBytes: ByteArray = try {
            when {
                subtitleContentUri != null ->
                    context.contentResolver.openInputStream(subtitleContentUri)?.use { it.readBytes() }
                subtitleFile != null && subtitleFile.exists() && subtitleFile.canRead() ->
                    subtitleFile.readBytes()
                else -> null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed reading subtitle bytes for cache staging", e)
            null
        } ?: return null

        if (rawBytes.isEmpty()) return null

        return try {
            val cacheSubsDir = File(context.cacheDir, "subs").apply { if (!exists()) mkdirs() }
            val ext = FilenameSanitizer.extension(subtitleDisplayName).ifBlank { "srt" }
            val safeBase = FilenameSanitizer.baseName(
                FilenameSanitizer.sanitizeOrFallback(subtitleDisplayName, "subtitle.$ext")
            ).ifBlank { "subtitle" }
            val stagedFile = File(cacheSubsDir, "${safeBase}.${ext}")
            val utf8Bytes = SubtitleProcessor.decodeSubtitleBytes(rawBytes).toByteArray(Charsets.UTF_8)
            stagedFile.writeBytes(utf8Bytes)
            FileProvider.getUriForFile(context, authority, stagedFile).toString()
        } catch (e: Exception) {
            Log.e(TAG, "Failed staging subtitle into cache FileProvider", e)
            null
        }
    }

    private fun canResolveLocalVideoIntent(
        pm: PackageManager,
        videoUri: Uri,
        mimeType: String,
        targetPackage: String?,
        selfPackage: String,
        includeGrantReadFlag: Boolean
    ): Boolean {
        val probe = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(videoUri, mimeType)
            if (includeGrantReadFlag) {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (!targetPackage.isNullOrBlank()) {
                setPackage(targetPackage)
            }
        }
        val resolved = resolveActivityCompat(pm, probe) ?: return false
        val pkg = resolved.activityInfo?.packageName
        if (pkg == selfPackage) {
            return queryIntentActivitiesCompat(pm, probe).any {
                val candidatePkg = it.activityInfo?.packageName
                candidatePkg != null && candidatePkg != selfPackage
            }
        }
        return true
    }

    private fun queryVideoTargetPackages(
        pm: PackageManager,
        videoUri: Uri,
        mimeType: String,
        targetPackage: String?,
        selfPackage: String,
        includeGrantReadFlag: Boolean
    ): List<String> {
        val probe = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(videoUri, mimeType)
            if (includeGrantReadFlag) {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (!targetPackage.isNullOrBlank()) {
                setPackage(targetPackage)
            }
        }
        return queryIntentActivitiesCompat(pm, probe)
            .mapNotNull { it.activityInfo?.packageName }
            .filter { it != selfPackage && it != "android" }
            .distinct()
    }

    private fun tryStartLocalSpec(
        context: Context,
        spec: LocalVideoIntentSpec,
        authority: String
    ): String? {
        val videoUri = Uri.parse(spec.videoUri)
        val subUri = spec.subtitlesLocation?.let { Uri.parse(it) }

        // Defense-in-depth HARD RULE: ONLY FastTV's own FileProvider URIs ever enter ClipData or grantUriPermission.
        // NEVER attach content://media/... (MediaStore) or http(s):// URLs to ClipData or grantUriPermission!
        val safeOwnProviderUris = spec.clipDataUris
            .filter { LocalVideoLaunchPlanner.isOwnFileProviderUri(it, authority) }
            .map { Uri.parse(it) }

        val shouldGrantRead = spec.grantReadUriPermission && safeOwnProviderUris.isNotEmpty()

        val intent = Intent(spec.action).apply {
            setDataAndType(videoUri, spec.mimeType)
            if (!spec.targetPackage.isNullOrBlank()) {
                setPackage(spec.targetPackage)
            }
            if (shouldGrantRead) {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("title", spec.title)

            if (subUri != null) {
                putExtra("subtitles_location", subUri.toString())
                putExtra("subs", arrayOf<Parcelable>(subUri))
                putExtra("subs.enable", arrayOf<Parcelable>(subUri))
                putExtra("subs.name", spec.subsNames.toTypedArray())
            }

            if (shouldGrantRead) {
                val clip = ClipData.newUri(context.contentResolver, "fasttv_media", safeOwnProviderUris.first())
                for (i in 1 until safeOwnProviderUris.size) {
                    clip.addItem(ClipData.Item(safeOwnProviderUris[i]))
                }
                clipData = clip
            }
        }

        if (shouldGrantRead) {
            for (pkg in spec.grantTargetPackages) {
                for (grantUri in safeOwnProviderUris) {
                    try {
                        context.grantUriPermission(pkg, grantUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (e: Exception) {
                        Log.e(TAG, "grantUriPermission failed for pkg=$pkg uri=$grantUri", e)
                    }
                }
            }
        }

        val intentToStart = if (spec.useChooser) {
            Intent.createChooser(intent, "تشغيل الفيديو باستخدام").apply {
                if (shouldGrantRead) {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = intent.clipData
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            intent
        }

        return try {
            context.startActivity(intentToStart)
            null
        } catch (e: ActivityNotFoundException) {
            Log.e(TAG, "No player activity found for videoUri=${spec.videoUri} pkg=${spec.targetPackage}", e)
            LocalVideoLaunchPlanner.MSG_NO_PLAYER_INSTALLED
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException starting player for videoUri=${spec.videoUri} subUri=${spec.subtitlesLocation}", e)
            "تعذّر فتح مشغل الفيديو بسبب صلاحيات النظام"
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "IllegalArgumentException starting player for videoUri=${spec.videoUri}", e)
            "تعذّر تشغيل الفيديو في المشغل الخارجي: ${e.message ?: "خطأ في رابط الملف"}"
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error starting player for videoUri=${spec.videoUri}", e)
            "تعذّر تشغيل الفيديو في المشغل الخارجي: ${e.message ?: "خطأ غير معروف"}"
        }
    }

    /**
     * Launches an external Android TV video player for a live LAN HTTP stream with optional subtitle URL.
     *
     * Must be invoked on the Main thread when a foreground [resumedActivity] is supplied so BAL checks
     * and Activity launch semantics are race-free.
     */
    fun launchStream(
        appContext: Context,
        resumedActivity: Activity?,
        hasBalExemption: Boolean,
        request: ValidatedPlayStreamRequest,
        preferredPackage: String?
    ): PlayStreamLaunchResult {
        val launchContext: Context = resumedActivity ?: appContext
        val pm = appContext.packageManager
        val selfPackage = appContext.packageName

        val plan = StreamPlayerLaunchPlanner.plan(
            request = request,
            preferredPackage = preferredPackage,
            hasForegroundActivity = resumedActivity != null,
            hasBalExemption = hasBalExemption,
            canResolve = { mimeType, targetPkg ->
                canResolveVideoStreamIntent(
                    pm = pm,
                    streamUrl = request.streamUrl,
                    mimeType = mimeType,
                    targetPackage = targetPkg,
                    selfPackage = selfPackage
                )
            }
        )

        return when (plan) {
            is StreamLaunchPlan.BlockedByBackground -> PlayStreamLaunchResult.ForegroundRequired(plan.message)
            is StreamLaunchPlan.NoPlayerInstalled -> PlayStreamLaunchResult.Failed(plan.message)
            is StreamLaunchPlan.Ready -> {
                val primaryError = tryStartStreamSpec(launchContext, plan.primary)
                if (primaryError == null) {
                    PlayStreamLaunchResult.Launched("Launched")
                } else if (plan.fallback != null) {
                    val fallbackError = tryStartStreamSpec(launchContext, plan.fallback)
                    if (fallbackError == null) {
                        PlayStreamLaunchResult.Launched("Launched")
                    } else {
                        PlayStreamLaunchResult.Failed(PlayStreamLaunchResult.MSG_NO_PLAYER_INSTALLED)
                    }
                } else {
                    PlayStreamLaunchResult.Failed(primaryError)
                }
            }
        }
    }

    /**
     * Queries installed external video players capable of handling HTTP LAN video streams,
     * excluding Fast TV itself.
     */
    fun discoverExternalVideoPlayers(context: Context): List<ExternalVideoPlayerInfo> {
        val pm = context.packageManager
        val selfPackage = context.packageName
        val probes = listOf(
            "http://192.168.1.1:8080/video.mkv" to "video/*",
            "http://192.168.1.1:8080/video.mkv" to "video/x-matroska",
            "http://192.168.1.1:8080/video.mp4" to "video/mp4"
        )
        val discovered = LinkedHashMap<String, ExternalVideoPlayerInfo>()
        for ((url, mime) in probes) {
            val probeIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(url), mime)
            }
            val matches = queryIntentActivitiesCompat(pm, probeIntent)
            for (info in matches) {
                val activityInfo = info.activityInfo ?: continue
                if (!activityInfo.exported) continue
                val pkg = activityInfo.packageName ?: continue
                if (pkg == selfPackage || pkg == "android") continue
                if (discovered.containsKey(pkg)) continue
                val label = try {
                    val appLabel = info.loadLabel(pm)?.toString()?.trim()
                    if (!appLabel.isNullOrBlank()) appLabel else pkg
                } catch (_: Exception) {
                    pkg
                }
                discovered[pkg] = ExternalVideoPlayerInfo(packageName = pkg, label = label)
            }
        }
        return discovered.values.sortedBy { it.label.lowercase() }
    }

    private fun canResolveVideoStreamIntent(
        pm: PackageManager,
        streamUrl: String,
        mimeType: String,
        targetPackage: String?,
        selfPackage: String
    ): Boolean {
        val probe = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(streamUrl), mimeType)
            if (!targetPackage.isNullOrBlank()) {
                setPackage(targetPackage)
            }
        }
        val resolved = resolveActivityCompat(pm, probe) ?: return false
        val pkg = resolved.activityInfo?.packageName
        if (pkg == selfPackage) {
            // Check if any non-self activity exists
            return queryIntentActivitiesCompat(pm, probe).any {
                val candidatePkg = it.activityInfo?.packageName
                candidatePkg != null && candidatePkg != selfPackage
            }
        }
        return true
    }

    private fun tryStartStreamSpec(launchContext: Context, spec: StreamPlayerIntentSpec): String? {
        val intent = buildStreamIntent(spec)
        val intentToStart = if (spec.useChooser) {
            Intent.createChooser(intent, "تشغيل البث باستخدام").apply {
                if (spec.addNewTaskFlag) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        } else {
            intent
        }

        return try {
            launchContext.startActivity(intentToStart)
            null
        } catch (_: ActivityNotFoundException) {
            PlayStreamLaunchResult.MSG_NO_PLAYER_INSTALLED
        } catch (_: SecurityException) {
            "تعذّر فتح مشغل الفيديو بسبب صلاحيات النظام"
        } catch (e: Exception) {
            "تعذّر تشغيل البث في المشغل الخارجي: ${e.message ?: "خطأ غير معروف"}"
        }
    }

    private fun buildStreamIntent(spec: StreamPlayerIntentSpec): Intent {
        return Intent(spec.action).apply {
            setDataAndType(Uri.parse(spec.streamUrl), spec.mimeType)
            if (!spec.targetPackage.isNullOrBlank()) {
                setPackage(spec.targetPackage)
            }
            if (spec.addNewTaskFlag) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            putExtra("title", spec.title)

            val subUrl = spec.subtitlesLocation
            if (subUrl != null) {
                val subUri = Uri.parse(subUrl)
                putExtra("subtitles_location", subUrl)
                putExtra("subs", arrayOf<Parcelable>(subUri))
                putExtra("subs.enable", arrayOf<Parcelable>(subUri))
                putExtra("subs.name", spec.subsNames.toTypedArray())
            }
        }
    }

    private fun resolveActivityCompat(pm: PackageManager, intent: Intent): ResolveInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryIntentActivitiesCompat(pm: PackageManager, intent: Intent): List<ResolveInfo> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun resolveVideoMimeType(fileName: String): String =
        when (FilenameSanitizer.extension(fileName)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "ts" -> "video/mp2t"
            else -> "video/*"
        }
}
