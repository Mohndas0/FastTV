package com.fasttv.app.data.model

import kotlinx.serialization.Serializable
import java.net.URI

@Serializable
enum class AppThemeId {
    NOIR,
    EMBER,
    COBALT,
    VELVET
}

@Serializable
data class AppSettings(
    val deviceName: String = "Fast TV",
    val serverPort: Int = 47655,
    val storagePath: String? = null,
    val themeId: AppThemeId = AppThemeId.NOIR,
    val ambientGlowEnabled: Boolean = true,
    val subdlApiKey: String = "",
    val openSubtitlesApiKey: String = "",
    val openSubtitlesBridgeUrl: String = "",
    val geminiApiKey: String = "",
    val geminiModel: String = "gemini-2.5-flash",
    val githubToken: String = "",
    val rtlPunctuationFix: Boolean = true,
    val stripHiBeforeAi: Boolean = true,
    val preferredStreamPlayerPackage: String? = null
) {
    companion object {
        fun normalizeBridgeUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""

            val (scheme, rest) = when {
                trimmed.startsWith("http://", ignoreCase = true) -> "http://" to trimmed.substring(7)
                trimmed.startsWith("https://", ignoreCase = true) -> "https://" to trimmed.substring(8)
                else -> "https://" to trimmed
            }

            var cleanedRest = rest.trim()
            while (cleanedRest.endsWith("/")) {
                cleanedRest = cleanedRest.dropLast(1).trimEnd()
            }
            cleanedRest = cleanedRest.trimStart('/').trimStart()
            if (cleanedRest.isEmpty() ||
                cleanedRest.equals("http:", ignoreCase = true) ||
                cleanedRest.equals("https:", ignoreCase = true)
            ) {
                return ""
            }
            return "$scheme$cleanedRest"
        }

        fun extractBridgeHost(rawUrl: String): String {
            val normalized = normalizeBridgeUrl(rawUrl)
            if (normalized.isEmpty()) return ""
            return try {
                val uri = URI(normalized)
                val host = uri.host
                if (!host.isNullOrBlank()) {
                    if (uri.port > 0) "$host:${uri.port}" else host
                } else {
                    normalized.removePrefix("https://").removePrefix("http://").substringBefore('/')
                }
            } catch (_: Exception) {
                normalized.removePrefix("https://").removePrefix("http://").substringBefore('/')
            }
        }
    }
}

@Serializable
enum class DownloadType {
    DIRECT,
    HLS
}

@Serializable
enum class DownloadStatus {
    QUEUED,
    DOWNLOADING,
    MERGING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED
}

@Serializable
data class ByteRangeSegment(
    val index: Int,
    val start: Long,
    val end: Long,
    val downloaded: Long = 0L,
    val completed: Boolean = false
)

@Serializable
data class DownloadTaskRecord(
    val id: String,
    val url: String,
    val fileName: String,
    val headers: Map<String, String> = emptyMap(),
    val subtitleUrl: String? = null,
    val targetDir: String,
    val type: DownloadType = DownloadType.DIRECT,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val totalBytes: Long = -1L,
    val bytesDownloaded: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val segments: List<ByteRangeSegment> = emptyList(),
    val savedPath: String? = null,
    val pairedSubtitlePath: String? = null,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Serializable
enum class TransferStatus {
    RECEIVING,
    COMPLETED,
    FAILED,
    CANCELLED
}

@Serializable
data class TransferRecord(
    val id: String,
    val fileName: String,
    val kind: String,
    val status: TransferStatus = TransferStatus.RECEIVING,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val savedPath: String? = null,
    val savedContentUri: String? = null,
    val pairedSubtitle: String? = null,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Serializable
data class MediaItem(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val extension: String,
    val lastModified: Long,
    val subtitlePath: String? = null,
    val subtitleContentUri: String? = null,
    val sourceTag: String? = null,
    val isExternal: Boolean = false,
    val contentUri: String? = null
) {
    val hasSubtitle: Boolean
        get() = !subtitlePath.isNullOrBlank() || !subtitleContentUri.isNullOrBlank()
}

data class StorageVolumeInfo(
    val id: String,
    val label: String,
    val path: String,
    val freeBytes: Long,
    val totalBytes: Long,
    val isRemovable: Boolean,
    val isPublic: Boolean = false
)

data class IncomingVideoBanner(
    val fileName: String,
    val filePath: String,
    val sizeBytes: Long,
    val contentUri: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

data class PendingSubtitlePairRequest(
    val subtitlePath: String,
    val subtitleName: String,
    val targetDir: String
)

enum class CleanerItemCategory {
    VIDEO,
    ARCHIVE,
    PARTIAL,
    TEMP_DIR,
    ORPHAN_SUBTITLE,
    APK,
    OTHER
}

data class CleanerFileItem(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val isDirectory: Boolean,
    val lastModified: Long,
    val category: CleanerItemCategory
)

data class FolderEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val childCount: Int = 0
)

data class DeleteResult(
    val deletedFiles: List<String>,
    val freedBytes: Long,
    val success: Boolean,
    val error: String? = null
)
