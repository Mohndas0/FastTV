package com.fasttv.app

import com.fasttv.app.subtitles.SrtParser
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.subtitles.SubtitleSyncTool
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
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

    @Test
    fun testFailedExternalWriteFallsBackToMappedWithZeroTmpAndUnchangedOriginal() {
        val externalDir = File(tempDir, "external").apply { mkdirs() }
        val managedDir = File(tempDir, "managed_subs").apply { mkdirs() }
        val videoFile = File(externalDir, "Film.2025.mp4").apply { writeBytes(ByteArray(64)) }
        val originalText = "1\n00:00:05,000 --> 00:00:08,000\nسطر أصلي لا يجب تغييره\n"
        val originalBytes = originalText.toByteArray(Charsets.UTF_8)
        val externalSrt = File(externalDir, "Film.2025.srt").apply { writeBytes(originalBytes) }
        val baseCues = SubtitleSyncTool.loadCuesFromFile(externalSrt)

        // Inject a failing writer that leaves a .tmp only if caller fails to clean up,
        // and throws IOException when targeting the external directory.
        val result = SubtitleSyncTool.saveShiftedCuesSafely(
            sourceFile = externalSrt,
            videoFile = videoFile,
            baseCues = baseCues,
            totalDeltaMs = 1500L,
            managedSubtitlesDir = managedDir,
            atomicWriter = { target, content ->
                if (target.parentFile?.canonicalPath == externalDir.canonicalPath) {
                    throw IOException("Scoped storage denied write")
                }
                SubtitleSyncTool.writeAtomicUtf8(target, content)
            }
        )

        assertTrue(result.usedManagedFallback)
        assertEquals(managedDir.canonicalPath, result.savedFile.parentFile?.canonicalPath)
        assertEquals(SubtitleProcessor.mappedSubtitleFile(videoFile, managedDir).canonicalPath, result.savedFile.canonicalPath)
        // Original external file byte-for-byte unchanged
        assertArrayEquals(originalBytes, externalSrt.readBytes())
        // Zero leftover .tmp files anywhere
        assertTrue(externalDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        assertTrue(managedDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

        // Verify direct writeAtomicUtf8 failure leaves zero .tmp files & unchanged target
        val dirAsTarget = File(externalDir, "cannot_replace_dir").apply { mkdirs() }
        var threw = false
        try {
            SubtitleSyncTool.writeAtomicUtf8(dirAsTarget, "data")
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue(externalDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun testWindows1256ArabicShiftPreservesArabic() {
        val raw = "1\n00:00:04,000 --> 00:00:07,500\nمرحباً يا صديقي!\n\n2\n00:00:10,000 --> 00:00:12,000\n- هل تسمعني؟\n"
        val cp1256File = File(tempDir, "arabic_1256.srt").apply {
            writeBytes(raw.toByteArray(Charset.forName("windows-1256")))
        }
        val cues = SubtitleSyncTool.loadCuesFromFile(cp1256File)
        assertEquals(2, cues.size)
        assertEquals("مرحباً يا صديقي!", cues[0].text)

        val shifted = SubtitleSyncTool.shiftSubtitleFile(cp1256File, 1000L)
        assertEquals(5000L, shifted[0].startMs)
        assertEquals(8500L, shifted[0].endMs)
        val savedText = cp1256File.readText(Charsets.UTF_8)
        assertTrue(savedText.contains("مرحباً يا صديقي!"))
        assertTrue(savedText.contains("هل تسمعني؟"))
        assertTrue(savedText.contains("00:00:05,000 --> 00:00:08,500"))
    }

    @Test
    fun testMultiLineArabicVttAndAssConversionAndZeroCueSafety() {
        val managedDir = File(tempDir, "managed_conv").apply { mkdirs() }
        val videoFile = File(tempDir, "Series.S01E01.mkv").apply { writeBytes(ByteArray(32)) }

        val vttContent = """
            WEBVTT

            1
            00:01.200 --> 00:04.500 align:start
            <i>مرحباً بك</i>
            في الحلقة الأولى
        """.trimIndent()
        val vttFile = File(tempDir, "Series.S01E01.vtt").apply { writeText(vttContent, Charsets.UTF_8) }
        val vttCues = SubtitleSyncTool.loadCuesFromFile(vttFile)
        assertEquals(1, vttCues.size)
        assertEquals(1200L, vttCues[0].startMs)
        assertEquals("مرحباً بك\nفي الحلقة الأولى", vttCues[0].text)

        val vttSave = SubtitleSyncTool.saveShiftedCuesSafely(
            sourceFile = vttFile,
            videoFile = videoFile,
            baseCues = vttCues,
            totalDeltaMs = 500L,
            managedSubtitlesDir = managedDir
        )
        assertTrue("VTT source must save converted SRT to mapped storage", vttSave.usedManagedFallback)
        val vttOut = vttSave.savedFile.readText(Charsets.UTF_8)
        assertTrue(vttOut.contains("00:00:01,700 --> 00:00:05,000"))
        assertTrue(vttOut.contains("مرحباً بك\nفي الحلقة الأولى"))
        assertTrue(vttFile.readText(Charsets.UTF_8).startsWith("WEBVTT"))

        val assContent = """
            [Script Info]
            Title: Arabic Test

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:03.25,0:00:06.75,Default,,0,0,0,,{\an8\pos(100,200)}السطر الأول\N<b>السطر الثاني</b>
        """.trimIndent()
        val assFile = File(tempDir, "Series.S01E01.ass").apply { writeText(assContent, Charsets.UTF_8) }
        val assCues = SubtitleSyncTool.loadCuesFromFile(assFile)
        assertEquals(1, assCues.size)
        assertEquals(3250L, assCues[0].startMs)
        assertEquals("السطر الأول\nالسطر الثاني", assCues[0].text)

        val assOut = SubtitleProcessor.processSubtitleBytes(
            bytes = assContent.toByteArray(Charsets.UTF_8),
            originalName = "Series.S01E01.ass",
            targetDir = tempDir,
            pairVideoName = "Series.S01E01.mkv",
            applyRtlFix = false
        ).readText(Charsets.UTF_8)
        assertTrue(assOut.contains("00:00:03,250 --> 00:00:06,750"))
        assertTrue(assOut.contains("السطر الأول\nالسطر الثاني"))
        assertFalse(assOut.contains("{\\an8"))

        // 0-cue file fails cleanly and writes nothing
        val emptyFile = File(tempDir, "empty.srt").apply { writeText("not a valid subtitle", Charsets.UTF_8) }
        val emptyBefore = emptyFile.readText(Charsets.UTF_8)
        var failed = false
        try {
            SubtitleSyncTool.shiftSubtitleFile(emptyFile, 500L)
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(emptyBefore, emptyFile.readText(Charsets.UTF_8))
    }

    @Test
    fun testZeroCumulativeDriftFromBaseCuesAndReset() {
        val sample = """
            1
            00:00:00,500 --> 00:00:02,000
            السطر الأول

            2
            00:00:05,000 --> 00:00:08,000
            السطر الثاني
        """.trimIndent()
        val srtFile = File(tempDir, "drift.srt").apply { writeText(sample, Charsets.UTF_8) }
        val videoFile = File(tempDir, "drift.mp4").apply { writeBytes(ByteArray(16)) }
        val baseCues = SubtitleSyncTool.loadCuesFromFile(srtFile)

        // First shift -2000ms (cue 1 clamps to 0ms in output, baseCues remains untouched)
        val afterMinus = SubtitleSyncTool.saveShiftedCuesSafely(srtFile, videoFile, baseCues, -2000L, null)
        assertEquals(0L, afterMinus.cues[0].startMs)
        assertEquals(0L, afterMinus.cues[0].endMs)
        assertEquals(3000L, afterMinus.cues[1].startMs)

        // Shift +2000ms back from baseCues (net 0ms): exact original timestamps restored!
        val afterPlus = SubtitleSyncTool.saveShiftedCuesSafely(srtFile, videoFile, baseCues, 0L, null)
        assertEquals(500L, afterPlus.cues[0].startMs)
        assertEquals(2000L, afterPlus.cues[0].endMs)
        assertEquals(5000L, afterPlus.cues[1].startMs)
        assertEquals(8000L, afterPlus.cues[1].endMs)

        // +2.0s then -2.0s (totalDeltaMs = +2000 then 0)
        val plus2 = SubtitleSyncTool.saveShiftedCuesSafely(srtFile, videoFile, baseCues, 2000L, null)
        assertEquals(2500L, plus2.cues[0].startMs)
        val reset = SubtitleSyncTool.saveShiftedCuesSafely(srtFile, videoFile, baseCues, 0L, null)
        assertEquals(500L, reset.cues[0].startMs)
        assertEquals(2000L, reset.cues[0].endMs)
    }

    @Test
    fun testTagStrippingPreservesNormalBracesAndArabicLines() {
        val raw = """
            1
            00:00:01,000 --> 00:00:04,000
            {\an8}{\pos(100,200)}<i>مرحباً</i> {normal text}
            <b>السطر</b> <u>الثاني</u> <font color="#FFFFFF">هنا</font>
        """.trimIndent()

        val parsed = SrtParser.parseSrt(raw)
        assertEquals(1, parsed.size)
        assertEquals("مرحباً {normal text}\nالسطر الثاني هنا", parsed[0].text)

        val outFile = SubtitleProcessor.processSubtitleBytes(
            bytes = raw.toByteArray(Charsets.UTF_8),
            originalName = "tags.srt",
            targetDir = tempDir,
            pairVideoName = "Tags.mkv",
            applyRtlFix = false
        )
        val outText = outFile.readText(Charsets.UTF_8)
        assertFalse(outText.contains("{\\an8}"))
        assertFalse(outText.contains("{\\pos(100,200)}"))
        assertFalse(outText.contains("<i>"))
        assertFalse(outText.contains("<b>"))
        assertFalse(outText.contains("<u>"))
        assertFalse(outText.contains("<font"))
        assertTrue(outText.contains("{normal text}"))
        assertTrue(outText.contains("مرحباً {normal text}\nالسطر الثاني هنا"))
    }
}
