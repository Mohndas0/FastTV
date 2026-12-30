package com.fasttv.app

import com.fasttv.app.subtitles.MediaFilenameParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaFilenameParserTest {
    @Test
    fun testStandardMovieWithYearSourceAndGroup() {
        val q = MediaFilenameParser.parse("Dune.Part.Two.2024.2160p.BluRay.x265-FLUX.mkv")
        assertEquals("Dune Part Two", q.cleanTitle)
        assertEquals(2024, q.year)
        assertFalse(q.isSeries)
        assertEquals("BLURAY", q.sourceTag)
        assertEquals("2160P", q.resolution)
        assertEquals("FLUX", q.releaseGroup)
    }

    @Test
    fun testSeriesSxxExx() {
        val q = MediaFilenameParser.parse("Breaking.Bad.S01E02.1080p.WEB-DL.DDP5.1-NTb.mkv")
        assertEquals("Breaking Bad", q.cleanTitle)
        assertTrue(q.isSeries)
        assertEquals(1, q.season)
        assertEquals(2, q.episode)
        assertEquals("WEB-DL", q.sourceTag)
        assertEquals("NTb", q.releaseGroup)
    }

    @Test
    fun testSeries1x02AndWordsFormat() {
        val q1 = MediaFilenameParser.parse("Dark.1x02.720p.HDTV.x264.mkv")
        assertEquals("Dark", q1.cleanTitle)
        assertTrue(q1.isSeries)
        assertEquals(1, q1.season)
        assertEquals(2, q1.episode)
        assertEquals("HDTV", q1.sourceTag)

        val q2 = MediaFilenameParser.parse("Lost Season 3 Episode 11 WEBRip.mp4")
        assertEquals("Lost", q2.cleanTitle)
        assertTrue(q2.isSeries)
        assertEquals(3, q2.season)
        assertEquals(11, q2.episode)
    }

    @Test
    fun testArabicRegionalPatterns() {
        val q1 = MediaFilenameParser.parse("Hannibal - الحلقة 1 - 1080p.mp4")
        assertEquals("Hannibal", q1.cleanTitle)
        assertTrue(q1.isSeries)
        assertEquals(1, q1.season)
        assertEquals(1, q1.episode)

        val q2 = MediaFilenameParser.parse("المسلسل الموسم 2 الحلقة 5 مترجم FaselHD 1080p.mp4")
        assertTrue(q2.isSeries)
        assertEquals(2, q2.season)
        assertEquals(5, q2.episode)
        assertFalse(q2.cleanTitle.contains("مترجم"))
        assertFalse(q2.cleanTitle.contains("FaselHD", ignoreCase = true))

        val q3 = MediaFilenameParser.parse("Severance ح 03 Cinemana EgyBest.mp4")
        assertEquals("Severance", q3.cleanTitle)
        assertTrue(q3.isSeries)
        assertEquals(3, q3.episode)
    }

    @Test
    fun testAnimePatterns() {
        val q1 = MediaFilenameParser.parse("[SubsPlease] Solo Leveling - 08 (1080p).mkv")
        assertEquals("Solo Leveling", q1.cleanTitle)
        assertTrue(q1.isSeries)
        assertEquals(8, q1.episode)
        assertEquals("SubsPlease", q1.releaseGroup)

        val q2 = MediaFilenameParser.parse("Attack.on.Titan.E05.mkv")
        assertEquals("Attack on Titan", q2.cleanTitle)
        assertTrue(q2.isSeries)
        assertEquals(5, q2.episode)
    }
}
