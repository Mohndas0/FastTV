package com.fasttv.app.subtitles

import com.fasttv.app.data.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
internal data class OsRestSearchResponseDto(
    val data: List<OsRestItemDto> = emptyList()
)

@Serializable
internal data class OsRestItemDto(
    val id: String = "",
    val attributes: OsRestAttributesDto = OsRestAttributesDto()
)

@Serializable
internal data class OsRestAttributesDto(
    val language: String = "",
    val release: String? = null,
    @SerialName("download_count") val downloadCount: Int = 0,
    @SerialName("hearing_impaired") val hearingImpaired: Boolean = false,
    @SerialName("moviehash_match") val movieHashMatch: Boolean = false,
    val files: List<OsRestFileDto> = emptyList()
)

@Serializable
internal data class OsRestFileDto(
    @SerialName("file_id") val fileId: Long = 0L,
    @SerialName("file_name") val fileName: String? = null
)

@Serializable
internal data class OsRestDownloadRequestDto(
    @SerialName("file_id") val fileId: Long
)

@Serializable
internal data class OsRestDownloadResponseDto(
    val link: String? = null,
    @SerialName("file_name") val fileName: String? = null,
    val remaining: Int? = null,
    val message: String? = null
)

/**
 * OpenSubtitles REST API v1 provider (active when `openSubtitlesApiKey` is configured).
 * Always includes `Accept: application/json` and `Content-Type: application/json` to prevent HTTP 406.
 */
class OpenSubtitlesRestProvider(
    private val apiKeyProvider: () -> String,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val bridgeUrlProvider: () -> String = { "" },
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
) : SubtitleProvider {
    constructor(
        apiKey: String,
        httpClient: OkHttpClient = OkHttpClient(),
        baseUrl: String = DEFAULT_BASE_URL,
        bridgeUrl: String = "",
        json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    ) : this(
        apiKeyProvider = { apiKey },
        httpClient = httpClient,
        baseUrl = baseUrl,
        bridgeUrlProvider = { bridgeUrl },
        json = json
    )

    override val id: SubtitleProviderId = SubtitleProviderId.OPENSUBTITLES_REST
    override val isEnabled: Boolean get() = apiKeyProvider().trim().isNotEmpty()

    private fun resolveEffectiveBaseUrl(): String {
        val bridge = AppSettings.normalizeBridgeUrl(bridgeUrlProvider())
        return if (bridge.isNotEmpty()) bridge else baseUrl.trimEnd('/')
    }

    override suspend fun search(
        query: ParsedMediaQuery,
        imdbMatch: ImdbMatch?,
        movieHash: String?
    ): List<SubtitleCandidate> {
        val currentKey = apiKeyProvider().trim()
        if (currentKey.isEmpty()) return emptyList()

        val httpUrl = "${resolveEffectiveBaseUrl()}/api/v1/subtitles".toHttpUrlOrNull()
            ?: throw SubtitleProviderException("عنوان OpenSubtitles غير صالح")

        val url = httpUrl.newBuilder().apply {
            if (!movieHash.isNullOrBlank()) {
                addQueryParameter("moviehash", movieHash)
            }
            val numericImdb = imdbMatch?.imdbId?.removePrefix("tt")?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
            if (numericImdb != null) {
                addQueryParameter("imdb_id", numericImdb)
            } else {
                addQueryParameter("query", query.cleanTitle)
            }
            if (query.season != null) {
                addQueryParameter("season_number", query.season.toString())
            }
            if (query.episode != null) {
                addQueryParameter("episode_number", query.episode.toString())
            }
            addQueryParameter("languages", "ar,en")
        }.build()

        return withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(url)
                .header("Api-Key", currentKey)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val msg = when (resp.code) {
                        401, 403 -> "مفتاح OpenSubtitles غير صالح"
                        406 -> "OpenSubtitles رفض الطلب (406)"
                        429 -> "تم تجاوز الحد اليومي لـ OpenSubtitles"
                        else -> "OpenSubtitles أعاد خطأ HTTP ${resp.code}"
                    }
                    throw SubtitleProviderException(msg, httpCode = resp.code)
                }
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return@withContext emptyList()
                val parsed = json.decodeFromString<OsRestSearchResponseDto>(body)
                parsed.data.mapNotNull { item ->
                    val attrs = item.attributes
                    val normalizedLang = normalizeLang(attrs.language) ?: return@mapNotNull null
                    val file = attrs.files.firstOrNull { it.fileId > 0L } ?: return@mapNotNull null
                    val release = attrs.release?.takeIf { it.isNotBlank() }
                        ?: file.fileName?.takeIf { it.isNotBlank() }
                        ?: "OpenSubtitles #${file.fileId}"

                    SubtitleCandidate(
                        id = "osrest_${file.fileId}",
                        provider = id,
                        releaseName = release,
                        language = normalizedLang,
                        fileId = file.fileId,
                        fileNameHint = file.fileName?.takeIf { it.isNotBlank() } ?: "$release.srt",
                        isHashMatch = attrs.movieHashMatch,
                        isHearingImpaired = attrs.hearingImpaired,
                        downloadCount = attrs.downloadCount
                    )
                }
            }
        }
    }

    override suspend fun download(candidate: SubtitleCandidate): DownloadedSubtitlePayload {
        val currentKey = apiKeyProvider().trim()
        if (currentKey.isEmpty()) {
            throw SubtitleProviderException("مفتاح OpenSubtitles غير مُعدّ")
        }
        val fileId = candidate.fileId
            ?: throw SubtitleProviderException("معرّف ملف OpenSubtitles غير متاح")

        return withContext(Dispatchers.IO) {
            val payloadJson = json.encodeToString(OsRestDownloadRequestDto(fileId = fileId))
            val req = Request.Builder()
                .url("${resolveEffectiveBaseUrl()}/api/v1/download")
                .header("Api-Key", currentKey)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val downloadInfo = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val msg = when (resp.code) {
                        406 -> "تم بلوغ الحد اليومي للتحميل في OpenSubtitles (406)"
                        429 -> "تم بلوغ الحد اليومي للتحميل في OpenSubtitles (429)"
                        401, 403 -> "مفتاح OpenSubtitles غير صالح للتحميل"
                        else -> "فشل طلب رابط التحميل من OpenSubtitles (HTTP ${resp.code})"
                    }
                    throw SubtitleProviderException(msg, httpCode = resp.code)
                }
                val body = resp.body?.string().orEmpty()
                json.decodeFromString<OsRestDownloadResponseDto>(body)
            }

            val link = downloadInfo.link?.takeIf { it.isNotBlank() }
                ?: throw SubtitleProviderException(
                    downloadInfo.message ?: "لم يُرجع OpenSubtitles رابط تحميل صالحاً"
                )

            val fileReq = Request.Builder()
                .url(link)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()

            httpClient.newCall(fileReq).execute().use { fileResp ->
                if (!fileResp.isSuccessful) {
                    throw SubtitleProviderException(
                        messageAr = "فشل تنزيل الترجمة المؤقتة (HTTP ${fileResp.code})",
                        httpCode = fileResp.code
                    )
                }
                val bytes = fileResp.body?.bytes()
                    ?: throw SubtitleProviderException("ملف الترجمة المُنزّل فارغ")
                val name = downloadInfo.fileName?.takeIf { it.isNotBlank() }
                    ?: candidate.fileNameHint
                    ?: "subtitle.srt"
                DownloadedSubtitlePayload(bytes = bytes, fileName = name)
            }
        }
    }

    private fun normalizeLang(raw: String): String? = when {
        raw.startsWith("ar", true) -> "ar"
        raw.startsWith("en", true) -> "en"
        else -> null
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.opensubtitles.com"
        const val USER_AGENT = "FastTV v1.1"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
