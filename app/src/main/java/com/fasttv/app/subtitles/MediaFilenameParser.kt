package com.fasttv.app.subtitles

data class ParsedMediaQuery(
    val rawFileName: String,
    val cleanTitle: String,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val isSeries: Boolean = false,
    val sourceTag: String? = null,
    val resolution: String? = null,
    val releaseGroup: String? = null
) {
    val episodeCode: String?
        get() = if (season != null && episode != null) {
            "S%02dE%02d".format(season, episode)
        } else if (episode != null) {
            "E%02d".format(episode)
        } else {
            null
        }
}

/**
 * Smart multilingual parser for movies, series, Arabic regional releases (Cinemana, FaselHD, EgyBest),
 * and anime filenames.
 */
object MediaFilenameParser {
    private val EXTENSION_REGEX = Regex("""\.[a-zA-Z0-9]{2,4}$""")
    private val LEADING_BRACKET_GROUP = Regex("""^\[([^\]]{1,30})\]\s*""")
    private val TRAILING_PAREN_HASH = Regex("""\s*\[[0-9A-Fa-f]{6,10}\]\s*$""")
    private val TRAILING_GROUP_REGEX = Regex("""-([A-Za-z][A-Za-z0-9._]{1,18})$""")

    private val RESOLUTION_REGEX = Regex("""(?i)\b(2160p|1080p|720p|480p|360p|4k|uhd)\b""")
    private val SOURCE_REGEX = Regex(
        """(?i)\b(WEB[-._ ]?DL|WEBRip|Blu[-._ ]?Ray|BDRip|BRRip|HDRip|HDTV|DVDRip|DVDScr|CAMRip|REMUX|AMZN|NF|DSNP|ATVP|HMAX)\b"""
    )

    // Series patterns
    private val SXX_EXX_REGEX = Regex("""(?i)\bS(\d{1,2})\s*[-._ ]?\s*E(\d{1,3})\b""")
    private val X_SERIES_REGEX = Regex("""(?i)\b(\d{1,2})x(\d{1,3})\b""")
    private val SEASON_EP_WORDS_REGEX = Regex("""(?i)\bSeason\s*(\d{1,2})\s*[-._ ]?\s*(?:Episode|Ep)\s*(\d{1,3})\b""")
    private val ARABIC_SEASON_EP_REGEX = Regex("""الموسم\s*(\d{1,2})\s*[-._،,\s]*الحلقة\s*(\d{1,3})""")
    private val ARABIC_EP_REGEX = Regex("""(?:الحلقة|حلقة|ح)\s*[-._:\s]*(\d{1,3})(?!\d)""")
    private val ENGLISH_EP_ONLY_REGEX = Regex("""(?i)(?:\bE|\bEp\.?\s*|\bEpisode\s*)(\d{1,3})\b""")
    private val ANIME_DASH_EP_REGEX = Regex("""\s-\s(\d{1,3})(?:\s|\(|\[|v\d|$)""")

    private val YEAR_REGEX = Regex("""(?<!\d)((?:19|20)\d{2})(?!\d)""")

    private val ARABIC_NOISE_REGEX = Regex(
        """(مترجمة|مترجم|مدبلجة|مدبلج|كاملة|كامل|بجودة عالية|اون لاين|أون لاين|سينمانا|فاصل إعلاني|فاصل اعلاني|ايجي بست|إيجي بست|ماي سيما|أكوام|اكوام|عرب سيد)"""
    )

    private val NOISE_TOKEN_REGEX = Regex(
        """(?i)(?:\b(?:2160p|1080p|720p|480p|360p|4k|uhd|hdr10\+?|hdr|dv|dovi|dolby|vision|sdr|x264|x265|h\.?264|h\.?265|hevc|av1|xvid|divx|10bit|8bit|aac\d*(?:\.\d)?|ac3|eac3|ddp\d*(?:\.\d)?|dd\d*(?:\.\d)?|dts(?:-hd)?|truehd|atmos|flac|mp3|dual[-._ ]?audio|multi|repack|proper|extended|unrated|directors?\.?cut|internal|web[-._ ]?dl|webrip|web|blu[-._ ]?ray|bdrip|brrip|hdrip|hdtv|dvdrip|remux|nf|amzn|dsnp|atvp|hmax|hulu|yts|yify|rarbg|cinemana|vudu|faselhd|egybest|mycima|akwam|arabseed|cima4u|shahed4u|shabakaty|subbed|dubbed|hc|eng|ara|ar|arabic|en|english|v\d)\b)"""
    )

    fun parse(fileName: String): ParsedMediaQuery {
        val withoutExt = fileName.trim().replace(EXTENSION_REGEX, "")
        var working = withoutExt

        var resolution: String? = null
        var sourceTag: String? = null
        var releaseGroup: String? = null
        var season: Int? = null
        var episode: Int? = null
        var year: Int? = null

        // 1. Anime fansub leading bracket group, e.g., "[SubsPlease] Solo Leveling - 08 (1080p)"
        var animeGroupDetected = false
        val leadingGroupMatch = LEADING_BRACKET_GROUP.find(working)
        if (leadingGroupMatch != null) {
            releaseGroup = leadingGroupMatch.groupValues[1].trim()
            working = working.removeRange(leadingGroupMatch.range).trim()
            animeGroupDetected = true
        }

        // Remove trailing CRC hash like [ABCD1234]
        working = working.replace(TRAILING_PAREN_HASH, " ").trim()

        // 2. Capture resolution and source tag before stripping
        RESOLUTION_REGEX.find(working)?.let {
            resolution = it.groupValues[1].uppercase().replace("4K", "2160P")
        }
        SOURCE_REGEX.find(working)?.let {
            sourceTag = normalizeSourceTag(it.groupValues[1])
        }

        // 3. Capture trailing release group like "...x265-FLUX"
        if (releaseGroup == null) {
            val cleanedForGroup = working.trimEnd()
            val groupMatch = TRAILING_GROUP_REGEX.find(cleanedForGroup)
            if (groupMatch != null) {
                val candidate = groupMatch.groupValues[1].trim()
                val lower = candidate.lowercase()
                if (lower !in setOf("dl", "ray", "hd", "rip", "bit", "ac3", "aac", "x264", "x265", "h264", "h265")) {
                    releaseGroup = candidate
                    working = cleanedForGroup.removeRange(groupMatch.range).trim()
                }
            }
        }

        // 4. Detect series / season / episode (ordered from most specific to least)
        var episodeCutIndex = -1
        when {
            ARABIC_SEASON_EP_REGEX.find(working) != null -> {
                val m = ARABIC_SEASON_EP_REGEX.find(working)!!
                season = m.groupValues[1].toIntOrNull()
                episode = m.groupValues[2].toIntOrNull()
                episodeCutIndex = m.range.first
            }
            SXX_EXX_REGEX.find(working) != null -> {
                val m = SXX_EXX_REGEX.find(working)!!
                season = m.groupValues[1].toIntOrNull()
                episode = m.groupValues[2].toIntOrNull()
                episodeCutIndex = m.range.first
            }
            SEASON_EP_WORDS_REGEX.find(working) != null -> {
                val m = SEASON_EP_WORDS_REGEX.find(working)!!
                season = m.groupValues[1].toIntOrNull()
                episode = m.groupValues[2].toIntOrNull()
                episodeCutIndex = m.range.first
            }
            X_SERIES_REGEX.find(working) != null -> {
                val m = X_SERIES_REGEX.find(working)!!
                season = m.groupValues[1].toIntOrNull()
                episode = m.groupValues[2].toIntOrNull()
                episodeCutIndex = m.range.first
            }
            ARABIC_EP_REGEX.find(working) != null -> {
                val m = ARABIC_EP_REGEX.find(working)!!
                season = 1
                episode = m.groupValues[1].toIntOrNull()
                episodeCutIndex = m.range.first
            }
            ENGLISH_EP_ONLY_REGEX.find(working) != null -> {
                val m = ENGLISH_EP_ONLY_REGEX.find(working)!!
                season = 1
                episode = m.groupValues[1].toIntOrNull()
                episodeCutIndex = m.range.first
            }
            animeGroupDetected && ANIME_DASH_EP_REGEX.find(working) != null -> {
                val m = ANIME_DASH_EP_REGEX.find(working)!!
                season = 1
                episode = m.groupValues[1].toIntOrNull()
                episodeCutIndex = m.range.first
            }
        }

        // Convert separators to spaces for clean title & year scanning
        val beforeCut = if (episodeCutIndex > 0) working.substring(0, episodeCutIndex) else working
        var titleWork = beforeCut
            .replace('.', ' ')
            .replace('_', ' ')

        // 5. Extract year (preferring last valid year not at index 0 so titles like "2001 A Space Odyssey" survive)
        val yearMatches = YEAR_REGEX.findAll(titleWork).toList()
        val chosenYearMatch = if (yearMatches.size > 1) {
            yearMatches.last()
        } else {
            yearMatches.firstOrNull()?.takeIf { it.range.first > 0 }
        }
        if (chosenYearMatch != null) {
            val y = chosenYearMatch.groupValues[1].toIntOrNull()
            if (y != null && y in 1920..2035) {
                year = y
                // If there is a release noise token after the year, truncate at year
                if (episodeCutIndex < 0) {
                    titleWork = titleWork.substring(0, chosenYearMatch.range.first)
                } else {
                    titleWork = titleWork.removeRange(chosenYearMatch.range)
                }
            }
        }

        // 6. Strip brackets, Arabic noise, technical tags, and dangling punctuation
        titleWork = titleWork
            .replace(Regex("""\([^)]*\)"""), " ")
            .replace(Regex("""\[[^\]]*\]"""), " ")
            .replace(ARABIC_NOISE_REGEX, " ")
            .replace(NOISE_TOKEN_REGEX, " ")
            .replace(Regex("""[\-–—|:]+$"""), " ")
            .replace(Regex("""^[\-–—|:]+"""), " ")
            .replace(Regex("""\s+[-–—]\s*$"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

        val fallbackTitle = withoutExt
            .replace('.', ' ')
            .replace('_', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()

        val cleanTitle = titleWork.ifBlank { fallbackTitle }
        val isSeries = season != null || episode != null

        return ParsedMediaQuery(
            rawFileName = fileName,
            cleanTitle = cleanTitle,
            year = year,
            season = season,
            episode = episode,
            isSeries = isSeries,
            sourceTag = sourceTag,
            resolution = resolution,
            releaseGroup = releaseGroup
        )
    }

    private fun normalizeSourceTag(raw: String): String {
        val upper = raw.uppercase().replace('_', ' ').replace('.', ' ').replace('-', ' ')
            .replace(Regex("\\s+"), " ").trim()
        return when {
            upper.contains("WEB DL") -> "WEB-DL"
            upper.contains("WEBRIP") -> "WEBRIP"
            upper.contains("BLU RAY") || upper.contains("BLURAY") -> "BLURAY"
            upper.contains("BDRIP") || upper.contains("BRRIP") -> "BDRIP"
            upper.contains("HDTV") -> "HDTV"
            upper.contains("HDRIP") -> "HDRIP"
            upper.contains("REMUX") -> "REMUX"
            upper.contains("DVDRIP") -> "DVDRIP"
            upper in setOf("AMZN", "NF", "DSNP", "ATVP", "HMAX") -> "WEB-DL"
            else -> upper
        }
    }
}
