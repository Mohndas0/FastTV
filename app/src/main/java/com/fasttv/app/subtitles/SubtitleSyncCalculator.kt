package com.fasttv.app.subtitles

import com.fasttv.app.util.FilenameSanitizer
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

enum class SyncCalculatorMode {
    ONE_POINT,
    TWO_POINT,
    QUICK_SHIFT
}

data class SubtitleSyncTransform(
    val scale: Double = 1.0,
    val offsetMs: Double = 0.0
) {
    val roundedOffsetMs: Long
        get() = offsetMs.roundToLong()

    val isIdentity: Boolean
        get() = abs(scale - 1.0) < 1e-6 && roundedOffsetMs == 0L

    val hasLinearDrift: Boolean
        get() = abs(scale - 1.0) >= 1e-5

    fun mapTimestampMs(originalMs: Long): Long {
        return (scale * originalMs.toDouble() + offsetMs).roundToLong().coerceAtLeast(0L)
    }

    companion object {
        val IDENTITY = SubtitleSyncTransform(scale = 1.0, offsetMs = 0.0)
    }
}

data class OnePointSyncResult(
    val cueIndex: Int,
    val cueOriginalTimeMs: Long,
    val spokenVideoTimeMs: Long,
    val deltaMs: Long,
    val recommendationAr: String,
    val hintAr: String
) {
    val transform: SubtitleSyncTransform
        get() = SubtitleSyncTransform(scale = 1.0, offsetMs = deltaMs.toDouble())
}

data class TwoPointSyncResult(
    val sub1Ms: Long,
    val video1Ms: Long,
    val sub2Ms: Long,
    val video2Ms: Long,
    val scale: Double,
    val offsetMs: Double,
    val isValid: Boolean,
    val errorOrWarningAr: String? = null,
    val fpsMismatchHintAr: String? = null,
    val recommendationAr: String,
    val hintAr: String
) {
    val transform: SubtitleSyncTransform
        get() = if (isValid) {
            SubtitleSyncTransform(scale = scale, offsetMs = offsetMs)
        } else {
            SubtitleSyncTransform.IDENTITY
        }
}

data class LiveCuePreviewItem(
    val cueNumber: Int,
    val originalStartMs: Long,
    val shiftedStartMs: Long,
    val text: String
)

/**
 * Pure, JVM-testable high-precision subtitle sync calculator supporting:
 * - Mode A: 1-point exact delay (+) or advance (-) offset calculation
 * - Mode B: 2-point linear drift / FPS correction (with 23.976 <-> 25.000 fps detection & safety guards)
 * - Non-destructive transform application onto untouched original cues with 00:00:00,000 clamping (keeping endMs > startMs)
 * - Stable-key original backup & restore inside internal `filesDir/sub_originals/<hash>.orig`
 */
object SubtitleSyncCalculator {
    const val MIN_VALID_SCALE = 0.90
    const val MAX_VALID_SCALE = 1.10

    private const val RATIO_PAL_TO_FILM = 25.0 / 23.976      // ~1.04271 (stretch 25 fps sub to 23.976 video)
    private const val RATIO_FILM_TO_PAL = 23.976 / 25.0      // ~0.95904 (speed up 23.976 sub to 25 fps video)
    private const val RATIO_24_TO_23976 = 24.0 / 23.976      // ~1.00100
    private const val RATIO_23976_TO_24 = 23.976 / 24.0      // ~0.99900

    private val CREDIT_OR_WATERMARK_PATTERNS = listOf(
        "subtitles by",
        "subtitle by",
        "translated by",
        "synced by",
        "sync by",
        "encoded by",
        "ripped by",
        "opensubtitles",
        "subscene",
        "subdl",
        "addic7ed",
        "yify",
        "www.",
        "http://",
        "https://",
        ".com",
        ".net",
        ".org",
        "ترجمة",
        "تعديل",
        "مزامنة",
        "موقع",
        "تابعونا",
        "اشترك"
    )

    private val HI_ONLY_LINE_REGEX = Regex("""^[\s♪♫]*(?:\[[^\]]*\]|\([^)]*\)|♪[^♪]*♪|♫[^♫]*♫)[\s♪♫]*$""")

    /**
     * Parses raw subtitle bytes (auto-detecting BOM / UTF-8 / UTF-16 / Windows-1256 / ISO-8859-6)
     * into normalized millisecond-precision [SrtCue]s for `.srt`, `.vtt`, and `.ass`/`.ssa`.
     */
    fun parseBytes(rawBytes: ByteArray, fileName: String = "subtitle.srt"): List<SrtCue> {
        val decoded = SubtitleProcessor.decodeSubtitleBytes(rawBytes)
        return SubtitleSyncTool.parseToCues(decoded, fileName)
    }

    /**
     * Selects the first real spoken dialogue cue index, skipping blank lines, sound-effect-only
     * HI cues, and credit/watermark banners.
     */
    fun selectDefaultSampleCueIndex(cues: List<SrtCue>): Int {
        if (cues.isEmpty()) return 0
        for (i in cues.indices) {
            if (isLikelyRealDialogue(cues[i].text)) {
                return i
            }
        }
        return 0
    }

    /**
     * Selects a good later dialogue cue index (around ~80% through the file) for 2-point drift sync.
     */
    fun selectSecondAnchorCueIndex(cues: List<SrtCue>, firstIndex: Int): Int {
        if (cues.size <= 1) return 0
        val safeFirst = firstIndex.coerceIn(0, cues.lastIndex)
        val firstStart = cues[safeFirst].startMs
        val targetIdx = ((cues.size - 1) * 0.80).toInt().coerceIn(safeFirst + 1, cues.lastIndex)

        // Search outward from 80% for a clean dialogue cue strictly after firstIndex in time
        for (offset in 0 until cues.size) {
            val right = targetIdx + offset
            if (right in (safeFirst + 1)..cues.lastIndex &&
                cues[right].startMs > firstStart &&
                isLikelyRealDialogue(cues[right].text)
            ) {
                return right
            }
            val left = targetIdx - offset
            if (left in (safeFirst + 1)..cues.lastIndex &&
                cues[left].startMs > firstStart &&
                isLikelyRealDialogue(cues[left].text)
            ) {
                return left
            }
        }
        for (i in cues.lastIndex downTo (safeFirst + 1)) {
            if (cues[i].startMs > firstStart) return i
        }
        return cues.lastIndex
    }

    private fun isLikelyRealDialogue(rawText: String): Boolean {
        val clean = SrtParser.stripFormattingTags(rawText)
            .replace(Regex("""<[^>]+>"""), "")
            .trim()
        if (clean.length < 2) return false
        if (HI_ONLY_LINE_REGEX.matches(clean)) return false
        val lower = clean.lowercase(Locale.ROOT)
        if (CREDIT_OR_WATERMARK_PATTERNS.any { lower.contains(it) }) return false
        return clean.any { it.isLetter() }
    }

    /**
     * Formats an unambiguous Arabic recommendation banner for a constant offset [deltaMs].
     * - deltaMs > 0: "المطلوب: تأخير الترجمة +X.XX ثانية (+XXXX ms)" (hint: "الترجمة تظهر قبل الكلام")
     * - deltaMs < 0: "المطلوب: تقديم الترجمة -X.XX ثانية (-XXXX ms)" (hint: "الترجمة تظهر بعد الكلام")
     * - deltaMs == 0: "التوقيت مطابق تماماً (0.00 ثانية)"
     */
    fun formatOffsetRecommendationAr(deltaMs: Long): Pair<String, String> {
        return when {
            deltaMs > 0L -> {
                val secStr = formatSecondsTwoDecimals(deltaMs)
                "المطلوب: تأخير الترجمة +$secStr ثانية (+$deltaMs ms)" to "الترجمة تظهر قبل الكلام"
            }
            deltaMs < 0L -> {
                val absSecStr = formatSecondsTwoDecimals(-deltaMs)
                "المطلوب: تقديم الترجمة -$absSecStr ثانية ($deltaMs ms)" to "الترجمة تظهر بعد الكلام"
            }
            else -> {
                "التوقيت مطابق تماماً (0.00 ثانية)" to "لا يلزم تعديل التوقيت"
            }
        }
    }

    /**
     * Mode A — 1-Point Exact Offset Calculator.
     * `deltaMs = spokenVideoTimeMs - cueOriginalTimeMs`.
     */
    fun calculateOnePoint(
        cueIndex: Int,
        cueOriginalTimeMs: Long,
        spokenVideoTimeMs: Long
    ): OnePointSyncResult {
        val safeCueMs = cueOriginalTimeMs.coerceAtLeast(0L)
        val safeSpokenMs = spokenVideoTimeMs.coerceAtLeast(0L)
        val deltaMs = safeSpokenMs - safeCueMs
        val (rec, hint) = formatOffsetRecommendationAr(deltaMs)
        return OnePointSyncResult(
            cueIndex = cueIndex,
            cueOriginalTimeMs = safeCueMs,
            spokenVideoTimeMs = safeSpokenMs,
            deltaMs = deltaMs,
            recommendationAr = rec,
            hintAr = hint
        )
    }

    /**
     * Mode B — 2-Point Linear Drift / FPS Correction.
     * Computes `scale = (video2 - video1) / (sub2 - sub1)` and `offset = video1 - scale * sub1`.
     * Guards against `sub2 <= sub1`, `video2 <= video1`, and nonsensical scales outside `0.90..1.10`.
     */
    fun calculateTwoPoint(
        sub1Ms: Long,
        video1Ms: Long,
        sub2Ms: Long,
        video2Ms: Long
    ): TwoPointSyncResult {
        if (sub2Ms <= sub1Ms) {
            return TwoPointSyncResult(
                sub1Ms = sub1Ms,
                video1Ms = video1Ms,
                sub2Ms = sub2Ms,
                video2Ms = video2Ms,
                scale = 1.0,
                offsetMs = 0.0,
                isValid = false,
                errorOrWarningAr = "يجب أن يكون السطر الثاني بعد السطر الأول زمنياً",
                recommendationAr = "اختر سطراً ثانياً لاحقاً لحساب الانحراف",
                hintAr = "تأكد أن السطر الثاني يأتي بعد السطر الأول في الفيلم"
            )
        }
        if (video2Ms <= video1Ms) {
            return TwoPointSyncResult(
                sub1Ms = sub1Ms,
                video1Ms = video1Ms,
                sub2Ms = sub2Ms,
                video2Ms = video2Ms,
                scale = 1.0,
                offsetMs = 0.0,
                isValid = false,
                errorOrWarningAr = "يجب أن يكون وقت الكلام الثاني أكبر من وقت الكلام الأول",
                recommendationAr = "راجع وقت الكلام للنقطة الثانية",
                hintAr = "النقطة الثانية يجب أن تكون لاحقة للنقطة الأولى"
            )
        }

        val scale = (video2Ms - video1Ms).toDouble() / (sub2Ms - sub1Ms).toDouble()
        val offset = video1Ms.toDouble() - scale * sub1Ms.toDouble()

        if (!scale.isFinite() || scale < MIN_VALID_SCALE || scale > MAX_VALID_SCALE) {
            val scaleFmt = String.format(Locale.US, "%.4f", scale)
            return TwoPointSyncResult(
                sub1Ms = sub1Ms,
                video1Ms = video1Ms,
                sub2Ms = sub2Ms,
                video2Ms = video2Ms,
                scale = scale,
                offsetMs = offset,
                isValid = false,
                errorOrWarningAr = "نسبة الانحراف ($scaleFmt) خارج النطاق المنطقي (0.90 – 1.10) — راجع النقطتين",
                recommendationAr = "تحذير: القيم غير منطقية (المعامل $scaleFmt)",
                hintAr = "تأكد من مطابقة نفس الحوار في النقطتين الأولى والثانية"
            )
        }

        val fpsHint = detectFramerateMismatchAr(scale)
        val roundedOffset = offset.roundToLong()
        val scaleFmt = String.format(Locale.US, "%.5f", scale)
        val isConstant = abs(scale - 1.0) < 1e-4

        val (rec, hint) = if (isConstant) {
            formatOffsetRecommendationAr(roundedOffset)
        } else {
            val offsetSign = if (roundedOffset > 0L) "+" else if (roundedOffset < 0L) "-" else ""
            val absSec = formatSecondsTwoDecimals(abs(roundedOffset))
            val directionAr = if (scale > 1.0) "تمديد التوقيت" else "تسريع التوقيت"
            val recText = "المطلوب: $directionAr (×$scaleFmt) مع إزاحة $offsetSign$absSec ثانية ($roundedOffset ms)"
            val hintText = fpsHint ?: if (scale > 1.0) {
                "الترجمة تتقدم تدريجياً مع مرور الوقت"
            } else {
                "الترجمة تتأخر تدريجياً مع مرور الوقت"
            }
            recText to hintText
        }

        return TwoPointSyncResult(
            sub1Ms = sub1Ms,
            video1Ms = video1Ms,
            sub2Ms = sub2Ms,
            video2Ms = video2Ms,
            scale = scale,
            offsetMs = offset,
            isValid = true,
            errorOrWarningAr = null,
            fpsMismatchHintAr = fpsHint,
            recommendationAr = rec,
            hintAr = hint
        )
    }

    fun detectFramerateMismatchAr(scale: Double): String? {
        return when {
            abs(scale - RATIO_PAL_TO_FILM) <= 0.004 ->
                "تم اكتشاف فرق إطارات محتمل: 25.000 ← 23.976 fps"
            abs(scale - RATIO_FILM_TO_PAL) <= 0.004 ->
                "تم اكتشاف فرق إطارات محتمل: 23.976 ← 25.000 fps"
            abs(scale - RATIO_24_TO_23976) <= 0.0004 && abs(scale - 1.0) >= 0.0005 ->
                "تم اكتشاف فرق إطارات محتمل: 24.000 ← 23.976 fps"
            abs(scale - RATIO_23976_TO_24) <= 0.0004 && abs(scale - 1.0) >= 0.0005 ->
                "تم اكتشاف فرق إطارات محتمل: 23.976 ← 24.000 fps"
            else -> null
        }
    }

    /**
     * Applies [transform] (`newMs = round(scale * oldMs + offsetMs)`) onto untouched [originalCues].
     * Clamps any shifted timestamp < 0 to `00:00:00,000` while strictly keeping `endMs > startMs`.
     */
    fun applyTransform(
        originalCues: List<SrtCue>,
        transform: SubtitleSyncTransform
    ): List<SrtCue> {
        return originalCues.map { cue ->
            val rawStart = (transform.scale * cue.startMs.toDouble() + transform.offsetMs).roundToLong()
            val rawEnd = (transform.scale * cue.endMs.toDouble() + transform.offsetMs).roundToLong()
            val clampedStart = rawStart.coerceAtLeast(0L)
            val clampedEnd = maxOf(rawEnd, clampedStart + 1L)
            cue.copy(startMs = clampedStart, endMs = clampedEnd)
        }
    }

    /**
     * Builds live before -> after previews for up to [maxCount] real cues (default 3)
     * as the user adjusts values in the calculator.
     */
    fun buildLivePreview(
        originalCues: List<SrtCue>,
        transform: SubtitleSyncTransform,
        anchorIndex: Int,
        secondAnchorIndex: Int? = null,
        maxCount: Int = 3
    ): List<LiveCuePreviewItem> {
        if (originalCues.isEmpty()) return emptyList()
        val chosenIndices = LinkedHashSet<Int>()
        val safeFirst = anchorIndex.coerceIn(0, originalCues.lastIndex)
        chosenIndices.add(safeFirst)

        if (secondAnchorIndex != null && secondAnchorIndex in originalCues.indices && secondAnchorIndex != safeFirst) {
            val mid = ((safeFirst + secondAnchorIndex) / 2).coerceIn(0, originalCues.lastIndex)
            if (mid != safeFirst && mid != secondAnchorIndex) {
                chosenIndices.add(mid)
            }
            chosenIndices.add(secondAnchorIndex)
        }

        var cursor = safeFirst + 1
        while (chosenIndices.size < maxCount && cursor <= originalCues.lastIndex) {
            chosenIndices.add(cursor++)
        }
        cursor = safeFirst - 1
        while (chosenIndices.size < maxCount && cursor >= 0) {
            chosenIndices.add(cursor--)
        }

        return chosenIndices.sorted().take(maxCount).map { idx ->
            val cue = originalCues[idx]
            val cleanText = SrtParser.stripFormattingTags(cue.text)
                .replace(Regex("""<[^>]+>"""), "")
                .replace("\n", " • ")
                .trim()
            LiveCuePreviewItem(
                cueNumber = cue.index,
                originalStartMs = cue.startMs,
                shiftedStartMs = transform.mapTimestampMs(cue.startMs),
                text = cleanText
            )
        }
    }

    /**
     * Formats milliseconds as `HH:MM:SS.d` for crisp TV display.
     */
    fun formatTimestampTenths(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe % 3_600_000L) / 60_000L
        val seconds = (safe % 60_000L) / 1_000L
        val tenths = (safe % 1_000L) / 100L
        return String.format(Locale.US, "%02d:%02d:%02d.%d", hours, minutes, seconds, tenths)
    }

    fun formatSecondsTwoDecimals(absMs: Long): String {
        val safe = absMs.coerceAtLeast(0L)
        return String.format(Locale.US, "%.2f", safe.toDouble() / 1000.0)
    }

    fun formatCumulativeStatusAr(transform: SubtitleSyncTransform): String {
        if (transform.isIdentity) {
            return "التوقيت الأصلي (0.00 ثانية)"
        }
        val offsetMs = transform.roundedOffsetMs
        val sign = if (offsetMs > 0L) "+" else if (offsetMs < 0L) "-" else ""
        val secStr = formatSecondsTwoDecimals(abs(offsetMs))
        return if (transform.hasLinearDrift) {
            val scaleFmt = String.format(Locale.US, "%.4f", transform.scale)
            "الإزاحة الكلية: $sign$secStr ث • ×$scaleFmt"
        } else {
            "الإزاحة الكلية: $sign$secStr ثانية (${if (offsetMs > 0L) "+$offsetMs" else "$offsetMs"} ms)"
        }
    }
}

/**
 * Manages untouched original subtitle backups inside internal `filesDir/sub_originals/<hash>.orig`
 * and their current cumulative transform metadata (`<hash>.meta`).
 *
 * Keyed strictly by the STABLE normalized video/subtitle base filename — NEVER by a transient
 * MediaStore `content://` URI (which changes on every 4-step atomic replacement).
 */
object SubtitleBackupStore {
    const val BACKUP_DIR_NAME = "sub_originals"

    fun stableFileKeyHash(stableVideoOrSubtitleName: String): String {
        val base = FilenameSanitizer.baseName(stableVideoOrSubtitleName.trim())
            .ifBlank { stableVideoOrSubtitleName.trim() }
            .lowercase(Locale.ROOT)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(base.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun backupFileFor(backupDir: File, stableName: String): File =
        File(backupDir, "${stableFileKeyHash(stableName)}.orig")

    private fun metaFileFor(backupDir: File, stableName: String): File =
        File(backupDir, "${stableFileKeyHash(stableName)}.meta")

    fun hasOriginalBackup(backupDir: File, stableName: String): Boolean {
        val file = backupFileFor(backupDir, stableName)
        return file.exists() && file.isFile && file.length() > 0L
    }

    /**
     * Ensures an untouched normalized UTF-8 backup exists BEFORE the first sync modification.
     * If a backup already exists, returns it untouched without overwriting.
     */
    fun ensureOriginalBackup(
        backupDir: File,
        stableName: String,
        currentSubtitleBytes: ByteArray
    ): File {
        if (!backupDir.exists()) backupDir.mkdirs()
        val orig = backupFileFor(backupDir, stableName)
        if (!orig.exists() || orig.length() == 0L) {
            val normalizedUtf8 = SubtitleProcessor.decodeSubtitleBytes(currentSubtitleBytes)
            SubtitleSyncTool.writeAtomicUtf8(orig, normalizedUtf8)
            saveAppliedTransform(backupDir, stableName, SubtitleSyncTransform.IDENTITY)
        }
        return orig
    }

    fun loadOriginalCues(
        backupDir: File,
        stableName: String,
        fallbackFileName: String = "subtitle.srt"
    ): List<SrtCue>? {
        val orig = backupFileFor(backupDir, stableName)
        if (!orig.exists() || !orig.isFile || orig.length() == 0L) return null
        return SubtitleSyncCalculator.parseBytes(orig.readBytes(), fallbackFileName)
    }

    fun readOriginalUtf8Bytes(backupDir: File, stableName: String): ByteArray? {
        val orig = backupFileFor(backupDir, stableName)
        if (!orig.exists() || !orig.isFile || orig.length() == 0L) return null
        return SubtitleProcessor.decodeSubtitleBytes(orig.readBytes()).toByteArray(Charsets.UTF_8)
    }

    fun saveAppliedTransform(
        backupDir: File,
        stableName: String,
        transform: SubtitleSyncTransform
    ) {
        if (!backupDir.exists()) backupDir.mkdirs()
        val meta = metaFileFor(backupDir, stableName)
        val content = "scale=${transform.scale}\noffsetMs=${transform.offsetMs}\n"
        SubtitleSyncTool.writeAtomicUtf8(meta, content)
    }

    fun loadAppliedTransform(backupDir: File, stableName: String): SubtitleSyncTransform {
        val meta = metaFileFor(backupDir, stableName)
        if (!meta.exists() || !meta.isFile) return SubtitleSyncTransform.IDENTITY
        return try {
            var scale = 1.0
            var offsetMs = 0.0
            for (line in meta.readLines(Charsets.UTF_8)) {
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                when (key) {
                    "scale" -> value.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { scale = it }
                    "offsetMs" -> value.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { offsetMs = it }
                }
            }
            SubtitleSyncTransform(scale = scale, offsetMs = offsetMs)
        } catch (_: Exception) {
            SubtitleSyncTransform.IDENTITY
        }
    }

    /**
     * Clears (or refreshes with new untouched bytes) the backup when a brand-new subtitle
     * is downloaded, AI-translated, locally attached, or uploaded/paired for [stableName].
     */
    fun clearOrRefreshBackup(
        backupDir: File,
        stableName: String,
        newOriginalBytes: ByteArray? = null
    ) {
        val orig = backupFileFor(backupDir, stableName)
        val meta = metaFileFor(backupDir, stableName)
        try {
            if (orig.exists()) orig.delete()
        } catch (_: Exception) {
        }
        try {
            if (meta.exists()) meta.delete()
        } catch (_: Exception) {
        }
        if (newOriginalBytes != null && newOriginalBytes.isNotEmpty()) {
            ensureOriginalBackup(backupDir, stableName, newOriginalBytes)
        }
    }

    /**
     * Restores the untouched original subtitle bytes and resets the stored cumulative transform to identity.
     */
    fun restoreOriginal(backupDir: File, stableName: String): ByteArray? {
        val bytes = readOriginalUtf8Bytes(backupDir, stableName) ?: return null
        saveAppliedTransform(backupDir, stableName, SubtitleSyncTransform.IDENTITY)
        return bytes
    }
}
