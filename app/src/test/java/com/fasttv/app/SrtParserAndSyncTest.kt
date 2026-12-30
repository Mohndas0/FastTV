package com.fasttv.app

import com.fasttv.app.subtitles.SrtParser
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.subtitles.SubtitleSyncTool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files

class SrtParserAndSyncTest {
    private lateinit var tempDir: File

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("srt_sync_test").toFile()
    }

    @After
    fun teardown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun testSrtParseSerializeAndTimingShiftWithClamp() {
        val sample = """
            1
            00:00:02,500 --> 00:00:05,000
            مرحباً بك

            2
            00:00:10,000 --> 00:00:12,500
            كيف حالك؟
        """.trimIndent()

        val cues = SrtParser.parseSrt(sample)
        assertEquals(2, cues.size)
        assertEquals(2500L, cues[0].startMs)
        assertEquals(5000L, cues[0].endMs)

        // +1500ms shift
        val plusShifted = SubtitleSyncTool.shiftCues(cues, 1500L)
        assertEquals(4000L, plusShifted[0].startMs)
        assertEquals(6500L, plusShifted[0].endMs)
        assertEquals(11500L, plusShifted[1].startMs)

        // -5000ms shift clamps at 0ms cleanly
        val srtFile = File(tempDir, "test.srt").apply { writeText(sample, Charsets.UTF_8) }
        val minusShifted = SubtitleSyncTool.shiftSubtitleFile(srtFile, -5000L)
        assertEquals(0L, minusShifted[0].startMs)
        assertEquals(0L, minusShifted[0].endMs)
        assertEquals(5000L, minusShifted[1].startMs)
        assertEquals(7500L, minusShifted[1].endMs)
        val serialized = srtFile.readText(Charsets.UTF_8)
        assertTrue(serialized.contains("00:00:00,000 --> 00:00:00,000"))
        assertTrue(serialized.contains("00:00:05,000 --> 00:00:07,500"))
        assertFalse(Regex("""-\d{2}:\d{2}:\d{2}""").containsMatchIn(serialized))
    }

    @Test
    fun testVttAndAssTagStripping() {
        val vtt = """
            WEBVTT

            00:01.000 --> 00:03.500 align:start
            Hello world
        """.trimIndent()
        val fromVtt = SrtParser.convertVttToSrt(vtt)
        assertTrue(fromVtt.contains("00:00:01,000 --> 00:00:03,500"))
        assertTrue(fromVtt.contains("Hello world"))

        val ass = """
            [Script Info]
            Title: Test

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:02.00,0:00:04.50,Default,,0,0,0,,{\an8\i1}First line\NSecond line
        """.trimIndent()
        val fromAss = SrtParser.convertAssToSrt(ass)
        assertTrue(fromAss.contains("00:00:02,000 --> 00:00:04,500"))
        assertTrue(fromAss.contains("First line\nSecond line"))
        assertFalse(fromAss.contains("{\\an8"))
    }

    @Test
    fun testWindows1256AutoDetectionAndRtlAnchoring() {
        val arabicLine = "1\n00:00:01,000 --> 00:00:03,000\n- هل أنت بخير؟\nلا بأس!\n"
        val cp1256Bytes = arabicLine.toByteArray(Charset.forName("windows-1256"))

        val outFile = SubtitleProcessor.processSubtitleBytes(
            bytes = cp1256Bytes,
            originalName = "movie.srt",
            targetDir = tempDir,
            pairVideoName = "Movie.mkv",
            applyRtlFix = true
        )

        val content = outFile.readText(Charsets.UTF_8)
        assertTrue("Decoded Arabic missing: $content", content.contains("هل أنت بخير؟"))
        assertTrue("Expected RLM before dash", content.contains("${SrtParser.RLM}- ${SrtParser.RLM}هل أنت بخير؟"))
        assertTrue("Expected RLM before plain Arabic line", content.contains("${SrtParser.RLM}لا بأس!"))
        assertFalse("Should not emit UTF-8 BOM", content.startsWith("\uFEFF"))

        // Idempotent check
        val fixedOnce = SrtParser.applyRtlPunctuationFix("- مرحباً؟")
        val fixedTwice = SrtParser.applyRtlPunctuationFix(fixedOnce)
        assertEquals(fixedOnce, fixedTwice)

        // Preview lines helper
        val preview = SubtitleSyncTool.extractPreviewLines(outFile, 5)
        assertTrue(preview.isNotEmpty())
    }
}
