package com.fasttv.app.util

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Parcelable
import androidx.core.content.FileProvider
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
        videoContentUri: Uri? = null
    ): LaunchResult {
        val authority = "${context.packageName}.fileprovider"
        val videoUri: Uri = if (videoFile.exists()) {
            try {
                FileProvider.getUriForFile(context, authority, videoFile)
            } catch (e: IllegalArgumentException) {
                videoContentUri ?: return LaunchResult(
                    launched = false,
                    subtitleBound = false,
                    message = "تعذّر إنشاء رابط آمن للفيديو: ${e.message}"
                )
            }
        } else {
            videoContentUri ?: return LaunchResult(
                launched = false,
                subtitleBound = false,
                message = "ملف الفيديو غير موجود على الذاكرة"
            )
        }

        val mimeType = resolveVideoMimeType(videoFile.name)
        val subtitleFile = SubtitleProcessor.findMatchingSubtitle(videoFile, fallbackSubtitlesDir)
        val boundSubtitle: Pair<File, Uri>? = subtitleFile?.let { sub ->
            try {
                sub to FileProvider.getUriForFile(context, authority, sub)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(videoUri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("title", FilenameSanitizer.baseName(videoFile.name))

            if (boundSubtitle != null) {
                val (subFile, subUri) = boundSubtitle
                // ClipData ensures FLAG_GRANT_READ_URI_PERMISSION covers both video & sidecar subtitle
                val clip = ClipData.newUri(context.contentResolver, "video", videoUri)
                clip.addItem(ClipData.Item(subUri))
                clipData = clip

                // Standard player extras: VLC, MX Player, Nova Video Player
                putExtra("subtitles_location", subUri)
                putExtra("subs", arrayOf<Parcelable>(subUri))
                putExtra("subs.enable", arrayOf<Parcelable>(subUri))
                putExtra("subs.name", arrayOf(subFile.name))
            }
        }

        return try {
            val chooser = Intent.createChooser(intent, "تشغيل الفيديو باستخدام").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            LaunchResult(
                launched = true,
                subtitleBound = boundSubtitle != null,
                message = if (boundSubtitle != null) {
                    "تم التشغيل مع إرفاق الترجمة تلقائياً"
                } else {
                    "تم إرسال الفيديو إلى المشغل"
                }
            )
        } catch (_: ActivityNotFoundException) {
            LaunchResult(
                launched = false,
                subtitleBound = false,
                message = "لا يوجد مشغل فيديو خارجي مثبت (مثل VLC أو MX Player أو Nova)"
            )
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
