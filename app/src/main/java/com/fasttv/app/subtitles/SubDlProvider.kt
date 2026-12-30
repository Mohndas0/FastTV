package com.fasttv.app.subtitles

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
internal data class SubDlResponseDto(
    val status: Boolean = false,
    val subtitles: List<SubDlSubtitleItemDto> = emptyList(),
    val error: String? = null
)

@Serializable
internal data class SubDlSubtitleItemDto(
    @SerialName("release_name") val releaseName: String = "",
    val name: String = "",
    val lang: String = "",
    val url: String = "",
    val hi: Boolean = false,
    val author: String? = null,
    val season: Int? = null,
    val episode: Int? = null
)

/**
 * SubDL API v1 provider (active when `subdlApiKey` is configured).
 */
class SubDlProvider(
    private val apiKeyProvider: () -> String,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val downloadBaseUrl: String = DEFAULT_DOWNLOAD_BASE_URL,
    private val json: Json = Json { ignoreUnknownKeys = true }
) : SubtitleProvider {
    constructor(
        apiKey: String,
        httpClient: OkHttpClient = OkHttpClient(),
        apiBaseUrl: String = DEFAULT_API_BASE_URL,
        downloadBaseUrl: String = DEFAULT_DOWNLOAD_BASE_URL,
        json: Json = Json { ignoreUnknownKeys = true }
    ) : this(
        apiKeyProvider = { apiKey },
        httpClient = httpClient,
        apiBaseUrl = apiBaseUrl,
        downloadBaseUrl = downloadBaseUrl,
        json = json
    )

    override val id: SubtitleProviderId = SubtitleProviderId.SUBDL
    override val isEnabled: Boolean get() = apiKeyProvider().trim().isNotEmpty()

    override suspend fun search(
        query: ParsedMediaQuery,
        imdbMatch: ImdbMatch?,
        movieHash: String?
    ): List<SubtitleCandidate> {
        val currentKey = apiKeyProvider().trim()
        if (currentKey.isEmpty()) return emptyList()

        val baseHttpUrl = "${apiBaseUrl.trimEnd('/')}/api/v1/subtitles".toHttpUrlOrNull()
            ?: throw SubtitleProviderException("عنوان SubDL غير صالح")

        val url = baseHttpUrl.newBuilder().apply {
            addQueryParameter("api_key", currentKey)
            addQueryParameter("type", if (query.isSeries) "tv" else "movie")
            if (imdbMatch != null && imdbMatch.imdbId.startsWith("tt")) {
                addQueryParameter("imdb_id", imdbMatch.imdbId)
            } else {
                addQueryParameter("film_name", query.cleanTitle)
                if (query.year != null) {
                    addQueryParameter("year", query.year.toString())
                }
            }
            if (query.season != null) {
                addQueryParameter("season_number", query.season.toString())
            }
            if (query.episode != null) {
                addQueryParameter("episode_number", query.episode.toString())
            }
            addQueryParameter("languages", "AR,EN")
            addQueryParameter("subs_per_page", "30")
        }.build()

        return withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "FastTV/1.1")
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val msg = when (resp.code) {
                        401, 403 -> "مفتاح SubDL غير صالح أو منتهي الصلاحية"
                        429 -> "تم تجاوز حد طلبات SubDL مؤقتاً"
                        else -> "SubDL أعاد خطأ HTTP ${resp.code}"
                    }
                    throw SubtitleProviderException(msg, httpCode = resp.code)
                }
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return@withContext emptyList()
                val parsed = json.decodeFromString<SubDlResponseDto>(body)
                if (!parsed.status && !parsed.error.isNullOrBlank()) {
                    throw SubtitleProviderException("SubDL: ${parsed.error}")
                }
                parsed.subtitles.mapNotNull { item ->
                    val normalizedLang = normalizeLang(item.lang) ?: return@mapNotNull null
                    if (item.url.isBlank()) return@mapNotNull null
                    val downloadUrl = joinDownloadUrl(downloadBaseUrl, item.url)
                    val title = item.releaseName.ifBlank { item.name }.ifBlank { "SubDL Subtitle" }
                    val fileNameHint = item.url.substringAfterLast('/').substringBefore('?').ifBlank {
                        if (item.url.endsWith(".zip", true)) "subtitle.zip" else "subtitle.srt"
                    }

                    SubtitleCandidate(
                        id = "subdl_${item.url.hashCode()}_${normalizedLang}",
                        provider = id,
                        releaseName = title,
                        language = normalizedLang,
                        downloadUrl = downloadUrl,
                        fileNameHint = fileNameHint,
                        isHashMatch = false,
                        isHearingImpaired = item.hi,
                        downloadCount = 0
                    )
                }
            }
        }
    }

    override suspend fun download(candidate: SubtitleCandidate): DownloadedSubtitlePayload {
        val url = candidate.downloadUrl?.takeIf { it.isNotBlank() }
            ?: throw SubtitleProviderException("رابط تحميل SubDL غير متاح")

        return withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "FastTV/1.1")
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw SubtitleProviderException(
                        messageAr = "فشل تحميل ملف الترجمة من SubDL (HTTP ${resp.code})",
                        httpCode = resp.code
                    )
                }
                val bytes = resp.body?.bytes()
                    ?: throw SubtitleProviderException("ملف SubDL فارغ")
                val hint = candidate.fileNameHint ?: inferFilenameFromUrl(url)
                DownloadedSubtitlePayload(bytes = bytes, fileName = hint)
            }
        }
    }

    private fun normalizeLang(raw: String): String? = when {
        raw.equals("AR", true) || raw.equals("ARA", true) || raw.equals("arabic", true) -> "ar"
        raw.equals("EN", true) || raw.equals("ENG", true) || raw.equals("english", true) -> "en"
        else -> null
    }

    private fun inferFilenameFromUrl(url: String): String {
        val leaf = url.substringAfterLast('/').substringBefore('?')
        return leaf.ifBlank { "subtitle.zip" }
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.subdl.com"
        const val DEFAULT_DOWNLOAD_BASE_URL = "https://dl.subdl.com"

        /**
         * Joins base URL and relative/absolute SubDL path safely regardless of leading `/`.
         */
        fun joinDownloadUrl(base: String, path: String): String {
            val trimmedPath = path.trim()
            if (trimmedPath.startsWith("http://", true) || trimmedPath.startsWith("https://", true)) {
                return trimmedPath
            }
            return "${base.trimEnd('/')}/${trimmedPath.trimStart('/')}"
        }
    }
}
