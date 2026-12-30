package com.fasttv.app.subtitles

data class RankedSubtitleGroups(
    val arabic: List<SubtitleCandidate>,
    val english: List<SubtitleCandidate>
)

/**
 * Sync confidence scorer & ranker (`0..100`) with Arabic match tags and near-duplicate removal.
 */
object SubtitleRanker {
    const val TAG_HASH_MATCH = "تطابق 100% بالبصمة"
    const val TAG_GROUP_MATCH = "مطابق للنسخة"
    const val TAG_SOURCE_MATCH = "مطابق للمصدر"
    const val TAG_HIGH_TRUST = "موثوق"
    const val TAG_HI = "HI/SDH"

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
        return candidates.map { candidate ->
            var score = 0
            val tags = mutableListOf<String>()
            val releaseLower = "${candidate.releaseName} ${candidate.fileNameHint.orEmpty()}".lowercase()

            if (candidate.isHashMatch) {
                score += 50
                tags.add(TAG_HASH_MATCH)
            }

            if (!query.releaseGroup.isNullOrBlank()) {
                val grp = query.releaseGroup.lowercase()
                if (grp.length >= 2 && containsToken(releaseLower, grp)) {
                    score += 25
                    tags.add(TAG_GROUP_MATCH)
                }
            }

            if (!query.sourceTag.isNullOrBlank()) {
                val sourceMatched = matchesSourceTag(releaseLower, query.sourceTag)
                if (sourceMatched) {
                    score += 15
                    tags.add("${TAG_SOURCE_MATCH} (${query.sourceTag})")
                }
            }

            if (isArabicTab && candidate.language == "ar") {
                score += 10
            }

            if (candidate.downloadCount >= 100) {
                score += 5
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
