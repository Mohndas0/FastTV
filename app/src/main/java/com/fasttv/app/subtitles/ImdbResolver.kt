package com.fasttv.app.subtitles

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

@Serializable
internal data class ImdbSuggestionResponseDto(
    @SerialName("d") val items: List<ImdbSuggestionItemDto> = emptyList()
)

@Serializable
internal data class ImdbSuggestionItemDto(
    val id: String = "",
    @SerialName("l") val title: String = "",
    @SerialName("y") val year: Int? = null,
    @SerialName("qid") val qid: String? = null
)

/**
 * Zero-key IMDb metadata resolver using the public suggestion endpoint.
 * Results are cached in memory per session.
 */
class ImdbResolver(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    private val cache = ConcurrentHashMap<String, ImdbMatch>()
    private val negativeCache = ConcurrentHashMap.newKeySet<String>()

    suspend fun resolve(query: ParsedMediaQuery): ImdbMatch? {
        val rawTitle = query.cleanTitle.trim()
        if (rawTitle.isEmpty()) return null
        val cacheKey = "${rawTitle.lowercase()}|${query.year ?: ""}|${query.isSeries}"
        cache[cacheKey]?.let { return it }
        if (negativeCache.contains(cacheKey)) return null

        val firstBucket = rawTitle.firstOrNull { it.isLetterOrDigit() && it.code < 128 }
            ?.lowercaseChar()
            ?: return null

        val encoded = try {
            URLEncoder.encode(rawTitle, "UTF-8").replace("+", "%20")
        } catch (_: Exception) {
            return null
        }

        val url = "${baseUrl.trimEnd('/')}/suggestion/$firstBucket/$encoded.json"

        return withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .header("User-Agent", "FastTV/1.1")
                    .get()
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        negativeCache.add(cacheKey)
                        return@withContext null
                    }
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) return@withContext null
                    val parsed = json.decodeFromString<ImdbSuggestionResponseDto>(body)
                    val best = pickBestMatch(parsed.items, query)
                    if (best != null) {
                        cache[cacheKey] = best
                    } else {
                        negativeCache.add(cacheKey)
                    }
                    best
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun pickBestMatch(items: List<ImdbSuggestionItemDto>, query: ParsedMediaQuery): ImdbMatch? {
        val valid = items.filter { it.id.startsWith("tt") && it.title.isNotBlank() }
        if (valid.isEmpty()) return null

        val queryLower = query.cleanTitle.lowercase()
        val best = valid.maxByOrNull { item ->
            var score = 0
            val titleLower = item.title.lowercase()
            when {
                titleLower == queryLower -> score += 50
                titleLower.contains(queryLower) || queryLower.contains(titleLower) -> score += 25
            }
            if (query.year != null && item.year != null) {
                val diff = kotlin.math.abs(query.year - item.year)
                when {
                    diff == 0 -> score += 30
                    diff == 1 -> score += 15
                    else -> score -= 10
                }
            }
            val itemIsSeries = item.qid?.contains("tv", ignoreCase = true) == true
            if (query.isSeries == itemIsSeries) {
                score += 20
            }
            if (item.qid in setOf("movie", "tvSeries", "tvMiniSeries", "tvMovie")) {
                score += 10
            }
            score
        } ?: return null

        return ImdbMatch(
            imdbId = best.id,
            title = best.title,
            year = best.year,
            isSeries = best.qid?.contains("tv", ignoreCase = true) == true
        )
    }

    fun clearCache() {
        cache.clear()
        negativeCache.clear()
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://v3.sg.media-imdb.com"
    }
}
