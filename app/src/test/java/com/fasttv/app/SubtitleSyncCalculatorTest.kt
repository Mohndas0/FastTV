package com.fasttv.app

import com.fasttv.app.subtitles.SrtCue
import com.fasttv.app.subtitles.SrtParser
import com.fasttv.app.subtitles.SubtitleBackupStore
import com.fasttv.app.subtitles.SubtitleSyncCalculator
import com.fasttv.app.subtitles.SubtitleSyncTransform
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files

class SubtitleSyncCalculatorTest {
    private lateinit var tempDir: File

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("fasttv_sync_calc_test").toFile()
    }

    @After
    fun teardown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun testOnePointDelayAdvanceAndZeroArabicRecommendations() {
        // Delay (+2.35s): subtitle appears at 10.00s, spoken at 12.35s -> +2350ms
        val delay = SubtitleSyncCalculator.calculateOnePoint(
            cueIndex = 5,
            cueOriginalTimeMs = 10_000L,
            spokenVideoTimeMs = 12_350L
        )
        assertEquals(2_350L, delay.deltaMs)
        assertEquals("المطلوب: تأخير الترجمة +2.35 ثانية (+2350 ms)", delay.recommendationAr)
        assertEquals("الترجمة تظهر قبل الكلام", delay.hintAr)

        // Advance (-1.40s): subtitle appears at 15.40s, spoken at 14.00s -> -1400ms
        val advance = SubtitleSyncCalculator.calculateOnePoint(
            cueIndex = 5,
            cueOriginalTimeMs = 15_400L,
            spokenVideoTimeMs = 14_000L
        )
        assertEquals(-1_400L, advance.deltaMs)
        assertEquals("المطلوب: تقديم الترجمة -1.40 ثانية (-1400 ms)", advance.recommendationAr)
        assertEquals("الترجمة تظهر بعد الكلام", advance.hintAr)

        // Exact match (0ms)
        val exact = SubtitleSyncCalculator.calculateOnePoint(
            cueIndex = 5,
            cueOriginalTimeMs = 20_000L,
            spokenVideoTimeMs = 20_000L
        )
        assertEquals(0L, exact.deltaMs)
        assertEquals("التوقيت مطابق تماماً (0.00 ثانية)", exact.recommendationAr)
    }

    @Test
    fun testTwoPointLinearDriftFpsCorrectionAndSafetyGuards() {
        // 25.000 -> 23.976 fps mismatch (scale ~1.04271) + 500ms initial offset
        val trueScale = 25.0 / 23.976
        val trueOffset = 500.0
        val sub1 = 60_000L
        val sub2 = 3_600_000L // 1 hour later
        val video1 = Math.round(trueScale * sub1 + trueOffset)
        val video2 = Math.round(trueScale * sub2 + trueOffset)

        val result = SubtitleSyncCalculator.calculateTwoPoint(
            sub1Ms = sub1,
            video1Ms = video1,
            sub2Ms = sub2,
            video2Ms = video2
        )
        assertTrue("Expected valid 25->23.976 fps drift", result.isValid)
        assertEquals(trueScale, result.scale, 0.0005)
        assertEquals(trueOffset, result.offsetMs, 5.0)
        assertNotNull("Should detect 25.000 <-> 23.976 fps hint", result.fpsMismatchHintAr)
        assertTrue(result.fpsMismatchHintAr!!.contains("23.976"))
        assertTrue(result.fpsMismatchHintAr!!.contains("25.000"))

        // Apply to cues & verify midpoint precision
        val cues = listOf(
            SrtCue(1, sub1, sub1 + 2_000L, "بداية"),
            SrtCue(2, 1_800_000L, 1_802_000L, "منتصف"),
            SrtCue(3, sub2, sub2 + 2_000L, "نهاية")
        )
        val corrected = SubtitleSyncCalculator.applyTransform(cues, result.transform)
        assertEquals(video1, corrected[0].startMs)
        assertEquals(Math.round(trueScale * 1_800_000L + trueOffset), corrected[1].startMs)
        assertEquals(video2, corrected[2].startMs)

        // Reverse direction: 23.976 -> 25.000 fps
        val reverseScale = 23.976 / 25.0
        val revRes = SubtitleSyncCalculator.calculateTwoPoint(
            sub1Ms = 60_000L,
            video1Ms = Math.round(reverseScale * 60_000L),
            sub2Ms = 3_600_000L,
            video2Ms = Math.round(reverseScale * 3_600_000L)
        )
        assertTrue(revRes.isValid)
        assertNotNull(revRes.fpsMismatchHintAr)

        // Guard: sub2 <= sub1 rejected
        val invalidOrder = SubtitleSyncCalculator.calculateTwoPoint(
            sub1Ms = 100_000L,
            video1Ms = 100_000L,
            sub2Ms = 100_000L,
            video2Ms = 120_000L
        )
        assertFalse(invalidOrder.isValid)
        assertNotNull(invalidOrder.errorOrWarningAr)

        // Guard: nonsensical scale outside 0.90..1.10 rejected (e.g. 1.50x)
        val absurdScale = SubtitleSyncCalculator.calculateTwoPoint(
            sub1Ms = 60_000L,
            video1Ms = 60_000L,
            sub2Ms = 160_000L,
            video2Ms = 210_000L
        )
        assertFalse(absurdScale.isValid)
        assertTrue(absurdScale.errorOrWarningAr!!.contains("0.90"))
    }

    @Test
    fun testTimestampClampingKeepsEndStrictlyGreaterThanStartAndSkipsCredits() {
        val cues = listOf(
            SrtCue(1, 500L, 1_500L, "Subtitles by OpenSubtitles.org"),
            SrtCue(2, 2_000L, 3_500L, "[music playing]"),
            SrtCue(3, 5_000L, 7_500L, "مرحباً، هل بدأت الحلقة؟"),
            SrtCue(4, 10_000L, 12_000L, "نعم، لنشاهدها معاً.")
        )

        // Default sample cue must skip credit & HI lines and pick index 2
        assertEquals(2, SubtitleSyncCalculator.selectDefaultSampleCueIndex(cues))

        // Shifting by -5000ms clamps negative timestamps to 00:00:00,000 while keeping endMs > startMs
        val shifted = SubtitleSyncCalculator.applyTransform(
            cues,
            SubtitleSyncTransform(scale = 1.0, offsetMs = -5_000.0)
        )
        assertEquals(0L, shifted[0].startMs)
        assertTrue("endMs must remain strictly > startMs after clamping", shifted[0].endMs > shifted[0].startMs)
        assertEquals(0L, shifted[1].startMs)
        assertTrue(shifted[1].endMs > shifted[1].startMs)
        assertEquals(0L, shifted[2].startMs)
        assertEquals(2_500L, shifted[2].endMs)
        assertEquals(5_000L, shifted[3].startMs)
        assertEquals(7_000L, shifted[3].endMs)
    }

    @Test
    fun testStableKeyOriginalBackupNonDestructiveSyncAndResetToOriginal() {
        val backupDir = File(tempDir, "sub_originals")
        val videoName = "Episode.01.2160p.mkv"

        // Start from a Windows-1256 Arabic subtitle (verify encoding normalization on backup!)
        val originalSrt = """
            1
            00:00:01,000 --> 00:00:03,000
            أهلاً وسهلاً بك!

            2
            00:00:10,000 --> 00:00:12,500
            هذا اختبار المزامنة الدقيقة.
        """.trimIndent()
        val cp1256Bytes = originalSrt.toByteArray(Charset.forName("windows-1256"))

        // Save untouched backup before first sync modification
        SubtitleBackupStore.ensureOriginalBackup(backupDir, videoName, cp1256Bytes)
        assertTrue(SubtitleBackupStore.hasOriginalBackup(backupDir, videoName))

        // Calling ensureOriginalBackup again with modified bytes must NEVER overwrite untouched original
        SubtitleBackupStore.ensureOriginalBackup(backupDir, videoName, "MODIFIED".toByteArray())
        val origCues = SubtitleBackupStore.loadOriginalCues(backupDir, videoName)!!
        assertEquals(2, origCues.size)
        assertEquals(1_000L, origCues[0].startMs)
        assertEquals("أهلاً وسهلاً بك!", origCues[0].text)

        // Apply -5000ms (clamps cue 1 to 0ms in output), save transform meta
        val transformMinus = SubtitleSyncTransform(scale = 1.0, offsetMs = -5_000.0)
        SubtitleBackupStore.saveAppliedTransform(backupDir, videoName, transformMinus)
        val clampedOut = SubtitleSyncCalculator.applyTransform(origCues, transformMinus)
        assertEquals(0L, clampedOut[0].startMs)

        // Re-load stored transform & apply +2000ms onto UNTOUCHED original -> zero clamping loss!
        assertEquals(-5_000L, SubtitleBackupStore.loadAppliedTransform(backupDir, videoName).roundedOffsetMs)
        val transformPlus = SubtitleSyncTransform(scale = 1.0, offsetMs = 2_000.0)
        val recoveredOut = SubtitleSyncCalculator.applyTransform(origCues, transformPlus)
        assertEquals(3_000L, recoveredOut[0].startMs)
        assertEquals(5_000L, recoveredOut[0].endMs)

        // Reset to Original restores exact original UTF-8 text and resets meta to identity
        val restoredBytes = SubtitleBackupStore.restoreOriginal(backupDir, videoName)!!
        val restoredCues = SrtParser.parseSrt(String(restoredBytes, Charsets.UTF_8))
        assertEquals(1_000L, restoredCues[0].startMs)
        assertEquals(3_000L, restoredCues[0].endMs)
        assertEquals(10_000L, restoredCues[1].startMs)
        assertTrue(SubtitleBackupStore.loadAppliedTransform(backupDir, videoName).isIdentity)

        // Stable key must match regardless of extension (video vs subtitle name)
        assertEquals(
            SubtitleBackupStore.stableFileKeyHash("Episode.01.2160p.mkv"),
            SubtitleBackupStore.stableFileKeyHash("Episode.01.2160p.srt")
        )

        // Clearing backup when a brand-new subtitle is downloaded removes old backup cleanly
        SubtitleBackupStore.clearOrRefreshBackup(backupDir, videoName)
        assertFalse(SubtitleBackupStore.hasOriginalBackup(backupDir, videoName))
    }
}
