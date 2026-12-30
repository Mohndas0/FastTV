package com.fasttv.app

import com.fasttv.app.subtitles.MediaFilenameParser
import com.fasttv.app.subtitles.SubtitleCandidate
import com.fasttv.app.subtitles.SubtitleProviderId
import com.fasttv.app.subtitles.SubtitleRanker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleRankerTest {
    @Test
    fun testHashMatchOutranksGroupAndSourceAndHiPenalty() {
        val query = MediaFilenameParser.parse("Dune.Part.Two.2024.1080p.WEB-DL.x265-FLUX.mkv")

        val candidates = listOf(
            SubtitleCandidate(
                id = "1",
                provider = SubtitleProviderId.SUBDL,
                releaseName = "Dune.Part.Two.2024.1080p.HDTV.HI",
                language = "ar",
                isHearingImpaired = true,
                downloadCount = 20
            ),
            SubtitleCandidate(
                id = "2",
                provider = SubtitleProviderId.SUBDL,
                releaseName = "Dune.Part.Two.2024.1080p.WEB-DL-FLUX",
                language = "ar",
                isHearingImpaired = false,
                downloadCount = 500
            ),
            SubtitleCandidate(
                id = "3",
                provider = SubtitleProviderId.OPENSUBTITLES_REST,
                releaseName = "Dune.Part.Two.2024.Generic",
                language = "ar",
                isHashMatch = true,
                downloadCount = 10
            ),
            // Duplicate of #2 with lower download count
            SubtitleCandidate(
                id = "4",
                provider = SubtitleProviderId.SUBDL,
                releaseName = "Dune Part Two 2024 1080p WEB-DL FLUX",
                language = "ar",
                isHearingImpaired = false,
                downloadCount = 50
            ),
            SubtitleCandidate(
                id = "5",
                provider = SubtitleProviderId.OPENSUBTITLES_REST,
                releaseName = "Dune.Part.Two.2024.1080p.WEB-DL-FLUX.ENG",
                language = "en",
                isHashMatch = true,
                downloadCount = 300
            )
        )

        val ranked = SubtitleRanker.rankAndGroup(candidates, query)
        // Deduplicated Arabic list should have 3 unique entries
        assertEquals(3, ranked.arabic.size)
        // Hash match must rank first
        assertEquals("3", ranked.arabic[0].id)
        assertTrue(ranked.arabic[0].matchTags.contains(SubtitleRanker.TAG_HASH_MATCH))

        // Group + Source + Arabic + Trust beats HI HDTV
        assertEquals("2", ranked.arabic[1].id)
        assertEquals(500, ranked.arabic[1].downloadCount)
        assertTrue(ranked.arabic[1].score > ranked.arabic[2].score)
        assertTrue(ranked.arabic[1].matchTags.contains(SubtitleRanker.TAG_GROUP_MATCH))
        assertTrue(ranked.arabic[1].matchTags.any { it.startsWith(SubtitleRanker.TAG_SOURCE_MATCH) })

        // HI entry penalized cleanly
        assertEquals("1", ranked.arabic[2].id)
        assertTrue(ranked.arabic[2].matchTags.contains(SubtitleRanker.TAG_HI))

        // English tab preserves hash match
        assertEquals(1, ranked.english.size)
        assertEquals("5", ranked.english[0].id)
    }

    @Test
    fun testReleaseSourceAndEpisodeMatchBeatHighDownloadMismatch() {
        val query = MediaFilenameParser.parse("Severance.S02E03.1080p.ATVP.WEB-DL.x265-FLUX.mkv")

        val candidates = listOf(
            // Very high downloads, wrong source (BluRay) and wrong episode (S02E04)
            SubtitleCandidate(
                id = "wrong_ep_high_dl",
                provider = SubtitleProviderId.SUBDL,
                releaseName = "Severance.S02E04.1080p.BluRay.x264-OTHER",
                language = "ar",
                downloadCount = 50_000
            ),
            // Very high downloads, matching episode but mismatched source (HDTV)
            SubtitleCandidate(
                id = "mismatch_src_high_dl",
                provider = SubtitleProviderId.SUBDL,
                releaseName = "Severance.S02E03.720p.HDTV.x264-OTHER",
                language = "ar",
                downloadCount = 25_000
            ),
            // Modest downloads, exact episode + streaming + source + res + codec + group
            SubtitleCandidate(
                id = "exact_release",
                provider = SubtitleProviderId.OPENSUBTITLES_V3_PUBLIC,
                releaseName = "Severance.S02E03.1080p.ATVP.WEB-DL.x265-FLUX",
                language = "ar",
                downloadCount = 12
            ),
            // Fewest downloads, exact OSDB hash match
            SubtitleCandidate(
                id = "hash_exact",
                provider = SubtitleProviderId.OPENSUBTITLES_REST,
                releaseName = "Severance.S02E03.Generic",
                language = "ar",
                isHashMatch = true,
                downloadCount = 1
            )
        )

        val ranked = SubtitleRanker.rankAndGroup(candidates, query).arabic
        assertEquals(
            listOf("hash_exact", "exact_release", "mismatch_src_high_dl", "wrong_ep_high_dl"),
            ranked.map { it.id }
        )
        assertTrue(ranked[1].matchTags.contains(SubtitleRanker.TAG_EPISODE_MATCH))
        assertTrue(ranked[1].score > ranked[2].score)
        assertTrue(ranked[2].score > ranked[3].score)
    }
}
