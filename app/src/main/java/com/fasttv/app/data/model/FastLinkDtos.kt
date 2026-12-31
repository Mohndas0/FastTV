package com.fasttv.app.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class RootServiceDto(
    val service: String = "fastlink-v1",
    val app: String = "FastTV"
)

@Serializable
data class DeviceInfoDto(
    val protocol: String = "fastlink-v1",
    val app: String = "FastTV",
    val appVersion: String,
    val deviceName: String,
    val ip: String,
    val port: Int,
    val freeBytes: Long,
    val totalBytes: Long,
    val storagePath: String,
    val activeTransfers: Int,
    val activeDownloads: Int
)

@Serializable
data class LinkRequestDto(
    val url: String,
    val fileName: String? = null,
    val headers: Map<String, String>? = null,
    val subtitleUrl: String? = null
)

@Serializable
data class LinkAcceptedDto(
    val id: String,
    val status: String = "queued"
)

@Serializable
data class UploadCheckRequestDto(
    val fileName: String,
    val sizeBytes: Long,
    val kind: String = "video"
)

@Serializable
data class UploadCheckResponseDto(
    val accepted: Boolean,
    val reason: String? = null,
    val freeBytes: Long,
    val requiredBytes: Long
)

@Serializable
data class UploadSuccessDto(
    val status: String = "ok",
    val savedFileName: String,
    val savedPath: String,
    val bytes: Long,
    val pairedSubtitle: String? = null
)

@Serializable
data class ErrorResponseDto(
    val status: String = "error",
    val message: String
)

@Serializable
data class TransferSummaryDto(
    val id: String,
    val fileName: String,
    val kind: String,
    val status: String,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val savedPath: String? = null,
    val error: String? = null
)

@Serializable
data class DownloadSummaryDto(
    val id: String,
    val fileName: String,
    val url: String,
    val type: String,
    val status: String,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val savedPath: String? = null,
    val error: String? = null
)

@Serializable
data class ServerStatusDto(
    val protocol: String = "fastlink-v1",
    val activeTransfers: Int,
    val activeDownloads: Int,
    val transfers: List<TransferSummaryDto>,
    val downloads: List<DownloadSummaryDto>
)

@Serializable
data class ConfigKeysRequestDto(
    val pin: String,
    val subdlApiKey: String? = null,
    val openSubtitlesApiKey: String? = null,
    val openSubtitlesBridgeUrl: String? = null,
    val geminiApiKey: String? = null,
    val geminiModel: String? = null,
    val githubToken: String? = null
)

@Serializable
data class ConfigKeysResponseDto(
    val status: String = "ok",
    val updatedFields: List<String> = emptyList()
)

@Serializable
data class PlayStreamRequestDto(
    @SerialName("protocol_version") val protocolVersion: Int = 1,
    @SerialName("stream_url") val streamUrl: String,
    @SerialName("subtitle_url") val subtitleUrl: String? = null,
    @SerialName("title") val title: String? = null,
    @SerialName("mime_type") val mimeType: String? = null,
    @SerialName("file_size") val fileSize: Long = 0L
)

@Serializable
data class PlayStreamResponseDto(
    val status: String = "ok",
    val message: String = "Launched"
)
