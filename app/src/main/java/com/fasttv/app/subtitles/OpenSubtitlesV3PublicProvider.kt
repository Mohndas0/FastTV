package com.fasttv.app.subtitles

import com.fasttv.app.data.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

@Serializable
internal data class OsV3ResponseDto(
    val subtitles: List<OsV3SubtitleItemDto> = emptyList()
)

@Serializable
internal data class OsV3SubtitleItemDto(
    val id: String = "",
    val url: String = "",
    val lang: String = "",
    val name: String? = null,
    val title: String? = null,
    val moviehash: String? = null,
    val hearing_impaired: Boolean? = null
)

/**
 * Zero-key OpenSubtitles v3 public provider.
 * Works immediately out-of-the-box without requiring any API key.
 */
class OpenSubtitlesV3PublicProvider(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val bridgeUrlProvider: () -> String = { "" },
    private val json: Json = Json { ignoreUnknownKeys = true }
) : SubtitleProvider {
    override val id: SubtitleProviderId = SubtitleProviderId.OPENSUBTITLES_V3_PUBLIC
    override val isEnabled: Boolean = true

    override suspend fun search(
        query: ParsedMediaQuery,
        imdbMatch: ImdbMatch?,
        movieHash: String?
    ): List<SubtitleCandidate> {
        val imdbId = imdbMatch?.imdbId ?: return emptyList()
        val path = if (query.isSeries && query.season != null && query.episode != null) {
            "subtitles/series/${imdbId}:${query.season}:${query.episode}.json"
        } else {
            "subtitles/movie/${imdbId}.json"
        }
        val activeBridge = AppSettings.normalizeBridgeUrl(bridgeUrlProvider())
        val url = if (activeBridge.isNotEmpty()) {
            "$activeBridge/v3/$path"
        } else {
            "${baseUrl.trimEnd('/')}/$path"
        }

        return withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "FastTV/1.1")
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw SubtitleProviderException(
                        messageAr = "المزود العام أعاد خطأ HTTP ${resp.code}",
                        httpCode = resp.code
                    )
                }
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return@withContext emptyList()
                val parsed = json.decodeFromString<OsV3ResponseDto>(body)
                parsed.subtitles.mapNotNull { item ->
                    val normalizedLang = normalizeLang(item.lang) ?: return@mapNotNull null
                    if (item.url.isBlank()) return@mapNotNull null
                    val displayName = item.name?.takeIf { it.isNotBlank() }
                        ?: item.title?.takeIf { it.isNotBlank() }
                        ?: "${imdbMatch.title}.${normalizedLang.uppercase()}.srt"
                    val isHash = !movieHash.isNullOrBlank() &&
                        item.moviehash?.equals(movieHash, ignoreCase = true) == true
                    val isHi = item.hearing_impaired == true ||
                        displayName.contains(".hi.", ignoreCase = true) ||
                        displayName.contains("sdh", ignoreCase = true)

                    SubtitleCandidate(
                        id = "osv3_${item.id.ifBlank { item.url.hashCode().toString() }}",
                        provider = id,
                        releaseName = displayName,
                        language = normalizedLang,
                        downloadUrl = resolveDownloadUrl(item.url, activeBridge),
                        fileNameHint = if (displayName.endsWith(".srt", true)) displayName else "$displayName.srt",
                        isHashMatch = isHash,
                        isHearingImpaired = isHi,
                        downloadCount = 0
                    )
                }
            }
        }
    }

    override suspend fun download(candidate: SubtitleCandidate): DownloadedSubtitlePayload {
        val rawUrl = candidate.downloadUrl?.takeIf { it.isNotBlank() }
            ?: throw SubtitleProviderException("رابط تحميل الترجمة غير متاح")
        val url = resolveDownloadUrl(rawUrl, bridgeUrlProvider())

        return withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "FastTV/1.1")
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw SubtitleProviderException(
                        messageAr = "فشل تحميل الترجمة (HTTP ${resp.code})",
                        httpCode = resp.code
                    )
                }
                val bytes = resp.body?.bytes()
                    ?: throw SubtitleProviderException("ملف الترجمة المُستَلَم فارغ")
                val hint = candidate.fileNameHint ?: "subtitle.srt"
                DownloadedSubtitlePayload(bytes = bytes, fileName = hint)
            }
        }
    }

    private fun normalizeLang(raw: String): String? = when (raw.trim().lowercase()) {
        "ara", "ar", "arabic" -> "ar"
        "eng", "en", "english" -> "en"
        else -> null
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://opensubtitles-v3.strem.io"

        /**
         * Wraps a V3 subtitle download URL through the optional Cloudflare Worker bridge (`/dl?url=...`).
         * - Returns [rawUrl] unchanged when [bridgeUrl] is blank.
         * - Skips wrapping if [rawUrl] is already prefixed with the normalized bridge URL.
         * - Upgrades any leading `http://` to `https://` before URL-encoding so the Worker's HTTPS-only guard passes.
         */
        fun resolveDownloadUrl(rawUrl: String, bridgeUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            val bridge = AppSettings.normalizeBridgeUrl(bridgeUrl)
            if (bridge.isEmpty()) return trimmed

            if (trimmed.startsWith("$bridge/", ignoreCase = true) || trimmed.equals(bridge, ignoreCase = true)) {
                return trimmed
            }

            val httpsUrl = if (trimmed.startsWith("http://", ignoreCase = true)) {
                "https://" + trimmed.substring(7)
            } else {
                trimmed
            }
            if (httpsUrl.startsWith("$bridge/", ignoreCase = true) || httpsUrl.equals(bridge, ignoreCase = true)) {
                return httpsUrl
            }
            return "$bridge/dl?url=${URLEncoder.encode(httpsUrl, "UTF-8")}"
        }
    }
}
