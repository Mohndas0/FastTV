package com.fasttv.app.updater

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

@Serializable
data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val name: String = "",
    val body: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubAssetDto> = emptyList()
)

@Serializable
data class GitHubAssetDto(
    val name: String = "",
    val url: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val size: Long = 0L,
    @SerialName("content_type") val contentType: String = ""
)

data class UpdateCheckResult(
    val hasUpdate: Boolean,
    val currentVersion: String,
    val latestTag: String,
    val releaseName: String,
    val releaseNotes: String,
    val apkAsset: GitHubAssetDto? = null,
    val messageAr: String
)

sealed interface InstallLaunchResult {
    data object Launched : InstallLaunchResult
    data class NeedsInstallPermission(val messageAr: String) : InstallLaunchResult
    data class Failed(val messageAr: String) : InstallLaunchResult
}

/**
 * In-App OTA Self-Updater via GitHub Releases.
 * Supports both public repos (browser_download_url) and private repos via GitHub PAT
 * (asset API `url` + `Accept: application/octet-stream` + `Authorization: Bearer <token>`).
 */
class AppUpdater(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val repoSlug: String = DEFAULT_REPO_SLUG,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    suspend fun checkLatestRelease(
        currentVersion: String,
        githubToken: String = ""
    ): UpdateCheckResult {
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$repoSlug/releases/latest"
        return withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "FastTV-Updater/1.1")
                .apply {
                    if (githubToken.isNotBlank()) {
                        header("Authorization", "Bearer ${githubToken.trim()}")
                    }
                }
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val msg = when (resp.code) {
                        404 -> if (githubToken.isBlank()) {
                            "لم يتم العثور على إصدار منشور (إذا كان المستودع خاصاً أضف GitHub Token)"
                        } else {
                            "لا يوجد إصدار منشور حالياً"
                        }
                        401, 403 -> "GitHub Token غير صالح أو تم تجاوز حد الطلبات (${resp.code})"
                        else -> "تعذّر التحقق من التحديثات (HTTP ${resp.code})"
                    }
                    return@withContext UpdateCheckResult(
                        hasUpdate = false,
                        currentVersion = currentVersion,
                        latestTag = "",
                        releaseName = "",
                        releaseNotes = "",
                        messageAr = msg
                    )
                }

                val body = resp.body?.string().orEmpty()
                val release = json.decodeFromString<GitHubReleaseDto>(body)
                val apkAsset = selectApkAsset(release.assets)
                val newer = isNewerVersion(release.tagName, currentVersion)

                UpdateCheckResult(
                    hasUpdate = newer && apkAsset != null,
                    currentVersion = currentVersion,
                    latestTag = release.tagName,
                    releaseName = release.name.ifBlank { release.tagName },
                    releaseNotes = release.body.trim(),
                    apkAsset = apkAsset,
                    messageAr = when {
                        newer && apkAsset != null -> "يتوفر تحديث جديد: ${release.tagName}"
                        newer && apkAsset == null -> "يتوفر إصدار ${release.tagName} لكن بدون ملف APK مرفق"
                        else -> "التطبيق محدّث إلى أحدث إصدار ($currentVersion)"
                    }
                )
            }
        }
    }

    /**
     * Downloads the release APK with live progress.
     * When [githubToken] is configured, uses the GitHub API `asset.url` with
     * `Accept: application/octet-stream` and `Authorization: Bearer <token>`.
     */
    suspend fun downloadApk(
        asset: GitHubAssetDto,
        destinationDir: File,
        githubToken: String = "",
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File {
        val useApiAssetUrl = githubToken.isNotBlank() && asset.url.isNotBlank()
        val downloadUrl = if (useApiAssetUrl) {
            asset.url
        } else {
            asset.browserDownloadUrl.ifBlank { asset.url }
        }
        if (downloadUrl.isBlank()) {
            throw IllegalArgumentException("رابط تحميل التحديث غير متوفر")
        }

        return withContext(Dispatchers.IO) {
            if (!destinationDir.exists()) destinationDir.mkdirs()
            val safeName = asset.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "FastTV-update.apk" }
            val finalFile = File(destinationDir, safeName)
            val tmpFile = File(destinationDir, ".${safeName}.part")

            val req = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "FastTV-Updater/1.1")
                .apply {
                    if (useApiAssetUrl) {
                        header("Accept", "application/octet-stream")
                        header("Authorization", "Bearer ${githubToken.trim()}")
                    } else {
                        header("Accept", "*/*")
                    }
                }
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("فشل تنزيل التحديث (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw IllegalStateException("ملف التحديث فارغ")
                val total = if (body.contentLength() > 0L) body.contentLength() else asset.size

                try {
                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            val buffer = ByteArray(32 * 1024)
                            var downloaded = 0L
                            var lastReport = 0L
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastReport >= 120L || (total > 0L && downloaded >= total)) {
                                    lastReport = now
                                    onProgress(downloaded, total)
                                }
                            }
                            output.flush()
                        }
                    }
                    if (finalFile.exists()) finalFile.delete()
                    if (!tmpFile.renameTo(finalFile)) {
                        tmpFile.copyTo(finalFile, overwrite = true)
                        tmpFile.delete()
                    }
                    finalFile
                } catch (e: Exception) {
                    if (tmpFile.exists()) tmpFile.delete()
                    throw e
                }
            }
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): InstallLaunchResult {
        if (!apkFile.exists()) {
            return InstallLaunchResult.Failed("ملف التحديث غير موجود على الذاكرة")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            try {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(permIntent)
            } catch (_: ActivityNotFoundException) {
                return InstallLaunchResult.NeedsInstallPermission(
                    "يرجى السماح بتثبيت التطبيقات من مصادر غير معروفة لـ Fast TV من إعدادات النظام"
                )
            }
            return InstallLaunchResult.NeedsInstallPermission(
                "اسمح لـ Fast TV بتثبيت التطبيقات ثم اضغط \"تثبيت التحديث\" مجدداً"
            )
        }

        return try {
            val authority = "${context.packageName}.fileprovider"
            val apkUri = FileProvider.getUriForFile(context, authority, apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            InstallLaunchResult.Launched
        } catch (e: Exception) {
            InstallLaunchResult.Failed("تعذّر فتح مُثبّت التحديث: ${e.message}")
        }
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.github.com"
        const val DEFAULT_REPO_SLUG = "Mohndas0/FastTV"

        fun selectApkAsset(assets: List<GitHubAssetDto>): GitHubAssetDto? {
            val apks = assets.filter {
                it.name.endsWith(".apk", ignoreCase = true) ||
                    it.contentType.equals("application/vnd.android.package-archive", ignoreCase = true)
            }
            if (apks.isEmpty()) return null
            return apks.firstOrNull { it.name.contains("release", ignoreCase = true) }
                ?: apks.firstOrNull { !it.name.contains("debug", ignoreCase = true) }
                ?: apks.first()
        }

        /**
         * Compares semantic versions (`v1.2.0` vs `1.1.0-phase2`).
         * Strips leading `v`/`V` and pre-release suffixes when comparing core numeric parts.
         */
        fun compareVersions(candidate: String, current: String): Int {
            val cParts = parseCoreVersion(candidate)
            val curParts = parseCoreVersion(current)
            val maxLen = maxOf(cParts.size, curParts.size, 3)
            for (i in 0 until maxLen) {
                val a = cParts.getOrElse(i) { 0 }
                val b = curParts.getOrElse(i) { 0 }
                if (a != b) return a.compareTo(b)
            }
            return 0
        }

        fun isNewerVersion(candidate: String, current: String): Boolean {
            if (candidate.isBlank() || parseCoreVersion(candidate).isEmpty()) return false
            return compareVersions(candidate, current) > 0
        }

        private fun parseCoreVersion(raw: String): List<Int> {
            val stripped = raw.trim()
                .removePrefix("v")
                .removePrefix("V")
                .substringBefore('-')
                .substringBefore('+')
            return stripped.split('.')
                .mapNotNull { segment -> segment.filter(Char::isDigit).toIntOrNull() }
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
