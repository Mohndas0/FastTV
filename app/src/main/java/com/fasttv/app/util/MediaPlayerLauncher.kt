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
import androidx.core.content.FileProvider
import com.fasttv.app.fastlink.ValidatedPlayStreamRequest
import com.fasttv.app.subtitles.SubtitleProcessor
import java.io.File

object MediaPlayerLauncher {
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
        preferredPackage: String? = null
    ): LaunchResult {
        val authority = "${context.packageName}.fileprovider"

        val resolvedVideoUriStr = LocalVideoLaunchPlanner.resolveUriWithoutDoubleWrapping(
            existingContentUri = videoContentUri?.toString(),
            filePath = videoFile.takeIf { it.exists() }?.absolutePath,
            wrapFileWithProvider = { path ->
                try {
                    FileProvider.getUriForFile(context, authority, File(path)).toString()
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        ) ?: return LaunchResult(
            launched = false,
            subtitleBound = false,
            message = "ملف الفيديو غير موجود على الذاكرة"
        )

        // Resolve paired subtitle (preferring explicit MediaStore content:// URI, then explicit path, then filesystem discovery)
        val discoveredSubFile = if (subtitleContentUri == null && subtitlePath.isNullOrBlank()) {
            SubtitleProcessor.findMatchingSubtitle(videoFile, fallbackSubtitlesDir)
        } else {
            subtitlePath?.takeIf { !it.startsWith("content://", ignoreCase = true) }
                ?.let { File(it) }
                ?.takeIf { it.exists() && it.length() > 0L }
                ?: SubtitleProcessor.findMatchingSubtitle(videoFile, fallbackSubtitlesDir)
        }

        val resolvedSubUriStr = LocalVideoLaunchPlanner.resolveUriWithoutDoubleWrapping(
            existingContentUri = subtitleContentUri?.toString()
                ?: subtitlePath?.takeIf { it.startsWith("content://", ignoreCase = true) },
            filePath = discoveredSubFile?.absolutePath,
            wrapFileWithProvider = { path ->
                try {
                    FileProvider.getUriForFile(context, authority, File(path)).toString()
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        )

        val subtitleDisplayName = discoveredSubFile?.name
            ?: subtitlePath?.takeIf { !it.startsWith("content://", ignoreCase = true) }?.let { File(it).name }
            ?: "${FilenameSanitizer.baseName(videoFile.name)}.srt"

        val pm = context.packageManager
        val selfPackage = context.packageName
        val plan = LocalVideoLaunchPlanner.plan(
            videoUri = resolvedVideoUriStr,
            videoFileName = videoFile.name,
            subtitleUri = resolvedSubUriStr,
            subtitleDisplayName = subtitleDisplayName,
            preferredPackage = preferredPackage,
            canResolve = { mimeType, targetPkg ->
                canResolveContentVideoIntent(
                    pm = pm,
                    videoUri = Uri.parse(resolvedVideoUriStr),
                    mimeType = mimeType,
                    targetPackage = targetPkg,
                    selfPackage = selfPackage
                )
            },
            queryTargetPackages = { mimeType, targetPkg ->
                queryVideoTargetPackages(
                    pm = pm,
                    videoUri = Uri.parse(resolvedVideoUriStr),
                    mimeType = mimeType,
                    targetPackage = targetPkg,
                    selfPackage = selfPackage
                )
            }
        )

        return when (plan) {
            is LocalVideoLaunchPlan.NoPlayerInstalled -> LaunchResult(
                launched = false,
                subtitleBound = false,
                message = plan.message
            )
            is LocalVideoLaunchPlan.Ready -> {
                val primaryErr = tryStartLocalSpec(context, plan.primary)
                if (primaryErr == null) {
                    LaunchResult(
                        launched = true,
                        subtitleBound = plan.primary.hasSubtitleExtras,
                        message = if (plan.primary.hasSubtitleExtras) {
                            "تم التشغيل مع إرفاق الترجمة تلقائياً"
                        } else {
                            "تم إرسال الفيديو إلى المشغل"
                        }
                    )
                } else if (plan.fallback != null) {
                    val fallbackErr = tryStartLocalSpec(context, plan.fallback)
                    if (fallbackErr == null) {
                        LaunchResult(
                            launched = true,
                            subtitleBound = plan.fallback.hasSubtitleExtras,
                            message = if (plan.fallback.hasSubtitleExtras) {
                                "تم التشغيل مع إرفاق الترجمة تلقائياً"
                            } else {
                                "تم إرسال الفيديو إلى المشغل"
                            }
                        )
                    } else {
                        LaunchResult(
                            launched = false,
                            subtitleBound = false,
                            message = LocalVideoLaunchPlanner.MSG_NO_PLAYER_INSTALLED
                        )
                    }
                } else {
                    LaunchResult(
                        launched = false,
                        subtitleBound = false,
                        message = primaryErr
                    )
                }
            }
        }
    }

    private fun canResolveContentVideoIntent(
        pm: PackageManager,
        videoUri: Uri,
        mimeType: String,
        targetPackage: String?,
        selfPackage: String
    ): Boolean {
        val probe = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(videoUri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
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
        selfPackage: String
    ): List<String> {
        val probe = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(videoUri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (!targetPackage.isNullOrBlank()) {
                setPackage(targetPackage)
            }
        }
        return queryIntentActivitiesCompat(pm, probe)
            .mapNotNull { it.activityInfo?.packageName }
            .filter { it != selfPackage && it != "android" }
            .distinct()
    }

    private fun tryStartLocalSpec(context: Context, spec: LocalVideoIntentSpec): String? {
        val videoUri = Uri.parse(spec.videoUri)
        val subUri = spec.subtitlesLocation?.let { Uri.parse(it) }

        val intent = Intent(spec.action).apply {
            setDataAndType(videoUri, spec.mimeType)
            if (!spec.targetPackage.isNullOrBlank()) {
                setPackage(spec.targetPackage)
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("title", spec.title)

            // Attach ClipData containing BOTH videoUri and subtitleUri so Android propagates
            // read grants for the subtitle URI even through Intent.createChooser.
            val clip = ClipData.newUri(context.contentResolver, "video", videoUri)
            if (subUri != null) {
                clip.addItem(ClipData.Item(subUri))
                putExtra("subtitles_location", subUri.toString())
                putExtra("subs", arrayOf<Parcelable>(subUri))
                putExtra("subs.enable", arrayOf<Parcelable>(subUri))
                putExtra("subs.name", spec.subsNames.toTypedArray())
            }
            clipData = clip
        }

        // Explicitly grant READ permission on videoUri and subtitleUri to resolved/preferred player package(s)
        for (pkg in spec.grantTargetPackages) {
            try {
                context.grantUriPermission(pkg, videoUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
            if (subUri != null) {
                try {
                    context.grantUriPermission(pkg, subUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
            }
        }

        val intentToStart = if (spec.useChooser) {
            Intent.createChooser(intent, "تشغيل الفيديو باستخدام").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                clipData = intent.clipData
            }
        } else {
            intent
        }

        return try {
            context.startActivity(intentToStart)
            null
        } catch (_: ActivityNotFoundException) {
            LocalVideoLaunchPlanner.MSG_NO_PLAYER_INSTALLED
        } catch (_: SecurityException) {
            "تعذّر فتح مشغل الفيديو بسبب صلاحيات النظام"
        } catch (e: Exception) {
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
