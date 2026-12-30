package com.fasttv.app.subtitles

data class RankedSubtitleGroups(
    val arabic: List<SubtitleCandidate>,
    val english: List<SubtitleCandidate>
)

/**
 * Sync confidence scorer & ranker (`0..100`) prioritizing OSDB hash, exact season/episode,
 * and release/source token overlap. Download count is strictly a secondary tiebreaker.
 */
object SubtitleRanker {
    const val TAG_HASH_MATCH = "تطابق 100% بالبصمة"
    const val TAG_EPISODE_MATCH = "مطابق للحلقة"
    const val TAG_GROUP_MATCH = "مطابق للنسخة"
    const val TAG_SOURCE_MATCH = "مطابق للمصدر"
    const val TAG_HIGH_TRUST = "موثوق"
    const val TAG_HI = "HI/SDH"

    private val STREAMING_TOKENS = listOf("nf", "amzn", "dsnp", "atvp", "hmax")
    private val KNOWN_SOURCES = listOf("WEB-DL", "WEBRIP", "BLURAY", "BDRIP", "HDTV", "HDRIP", "REMUX", "DVDRIP")
    private val CODEC_X265_REGEX = Regex("""(?i)\b(?:x265|h\.?265|hevc)\b""")
    private val CODEC_X264_REGEX = Regex("""(?i)\b(?:x264|h\.?264|avc)\b""")

    fun rankAndGroup(
        candidates: List<SubtitleCandidate>,
        query: ParsedMediaQuery
    ): RankedSubtitleGroups {
        val deduplicated = deduplicate(candidates)
        val arabicRaw = deduplicated.filter { it.language == "ar" }
        val englishRaw = deduplicated.filter { it.language == "en" }

        val arabicRanked = scoreGroup(arabicRaw, query, isArabicTab = true)
        val englishRanked = scoreGroup(englishRaw, query, isArabicTab = false)
        return RankedSubtitleGroups(arabic = arabicRanked, english = englishRanked)
    }

    fun scoreGroup(
        candidates: List<SubtitleCandidate>,
        query: ParsedMediaQuery,
        isArabicTab: Boolean
    ): List<SubtitleCandidate> {
        val hasCleanNonHi = candidates.any { !it.isHearingImpaired }
        val queryRawLower = query.rawFileName.lowercase()
        val queryStreaming = STREAMING_TOKENS.filter { containsToken(queryRawLower, it) }
        val queryRes = normalizeResolution(query.resolution)
        val queryCodec = detectCodec(queryRawLower)

        return candidates.map { candidate ->
            var score = 0
            val tags = mutableListOf<String>()
            val releaseText = "${candidate.releaseName} ${candidate.fileNameHint.orEmpty()}"
            val releaseLower = releaseText.lowercase()

            // 1. OSDB Hash exact match (highest priority)
            if (candidate.isHashMatch) {
                score += 55
                tags.add(TAG_HASH_MATCH)
            }

            // 2. Exact Season/Episode match for series
            if (query.isSeries && query.episode != null) {
                val parsedCandidate = MediaFilenameParser.parse(candidate.releaseName)
                if (parsedCandidate.episode != null) {
                    val episodeMatches = parsedCandidate.episode == query.episode
                    val seasonConflicts = query.season != null &&
                        parsedCandidate.season != null &&
                        parsedCandidate.season != query.season
                    if (episodeMatches && !seasonConflicts) {
                        score += 25
                        tags.add(TAG_EPISODE_MATCH)
                    } else {
                        score -= 25
                    }
                }
            }

            // 3. Release group match
            if (!query.releaseGroup.isNullOrBlank()) {
                val grp = query.releaseGroup.lowercase()
                if (grp.length >= 2 && containsToken(releaseLower, grp)) {
                    score += 22
                    tags.add(TAG_GROUP_MATCH)
                }
            }

            // 4. Release source match (WEB-DL, WEBRip, BluRay, BDRip, HDTV, etc.)
            if (!query.sourceTag.isNullOrBlank()) {
                val sourceMatched = matchesSourceTag(releaseLower, query.sourceTag)
                if (sourceMatched) {
                    score += 18
                    tags.add("$TAG_SOURCE_MATCH (${query.sourceTag})")
                } else {
                    val candidateHasConflictingSource = KNOWN_SOURCES.any { other ->
                        !other.equals(query.sourceTag, ignoreCase = true) && matchesSourceTag(releaseLower, other)
                    }
                    if (candidateHasConflictingSource) {
                        score -= 10
                    }
                }
            }

            // 5. Streaming service token overlap (NF, AMZN, DSNP, ATVP, HMAX)
            if (queryStreaming.any { containsToken(releaseLower, it) }) {
                score += 8
            }

            // 6. Resolution overlap (1080p, 2160p, 720p)
            if (queryRes != null && matchesResolution(releaseLower, queryRes)) {
                score += 6
            }

            // 7. Codec overlap (x264/h264, x265/h265/hevc)
            if (queryCodec != null && detectCodec(releaseLower) == queryCodec) {
                score += 5
            }

            if (isArabicTab && candidate.language == "ar") {
                score += 5
            }

            // Download count is ONLY a secondary tiebreaker (badge only, no score boost)
            if (candidate.downloadCount >= 100) {
                tags.add(TAG_HIGH_TRUST)
            }

            if (candidate.isHearingImpaired && hasCleanNonHi) {
                score -= 8
            }
            if (candidate.isHearingImpaired) {
                tags.add(TAG_HI)
            }

            candidate.copy(
                score = score.coerceIn(0, 100),
                matchTags = tags
            )
        }.sortedWith(
            compareByDescending<SubtitleCandidate> { it.isHashMatch }
                .thenByDescending { it.score }
                .thenByDescending { it.downloadCount }
        )
    }

    private fun deduplicate(candidates: List<SubtitleCandidate>): List<SubtitleCandidate> {
        val seen = LinkedHashMap<String, SubtitleCandidate>()
        for (c in candidates) {
            val normalizedRelease = c.releaseName.lowercase()
                .replace(Regex("""[^a-z0-9\u0600-\u06FF]+"""), "")
            val key = "${c.provider.name}|${c.language}|$normalizedRelease|${c.isHearingImpaired}"
            val existing = seen[key]
            if (existing == null ||
                (c.isHashMatch && !existing.isHashMatch) ||
                c.downloadCount > existing.downloadCount
            ) {
                seen[key] = c
            }
        }
        return seen.values.toList()
    }

    private fun containsToken(haystack: String, token: String): Boolean {
        val escaped = Regex.escape(token)
        return Regex("""(^|[^a-z0-9])$escaped([^a-z0-9]|$)""").containsMatchIn(haystack)
    }

    private fun normalizeResolution(res: String?): String? =
        res?.uppercase()?.replace("4K", "2160P")?.replace("UHD", "2160P")

    private fun matchesResolution(releaseLower: String, targetRes: String): Boolean {
        return when (targetRes) {
            "2160P" -> containsToken(releaseLower, "2160p") || containsToken(releaseLower, "4k") || containsToken(releaseLower, "uhd")
            else -> containsToken(releaseLower, targetRes.lowercase())
        }
    }

    private fun detectCodec(textLower: String): String? = when {
        CODEC_X265_REGEX.containsMatchIn(textLower) -> "x265"
        CODEC_X264_REGEX.containsMatchIn(textLower) -> "x264"
        else -> null
    }

    private fun matchesSourceTag(releaseLower: String, sourceTag: String): Boolean {
        val normalized = releaseLower.replace('-', ' ').replace('.', ' ').replace('_', ' ')
        return when (sourceTag.uppercase()) {
            "WEB-DL" -> normalized.contains("web dl") || normalized.contains("webdl")
            "WEBRIP" -> normalized.contains("webrip")
            "BLURAY" -> normalized.contains("bluray") || normalized.contains("blu ray")
            "BDRIP" -> normalized.contains("bdrip") || normalized.contains("brrip")
            "HDTV" -> normalized.contains("hdtv")
            "HDRIP" -> normalized.contains("hdrip")
            "REMUX" -> normalized.contains("remux")
            "DVDRIP" -> normalized.contains("dvdrip")
            else -> normalized.contains(sourceTag.lowercase())
        }
    }
}
