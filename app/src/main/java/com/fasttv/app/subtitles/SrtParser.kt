package com.fasttv.app.subtitles

import java.util.Locale

data class SrtCue(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String
)

object SrtParser {
    const val RLM: Char = '\u200F'

    private val SRT_TIMECODE_REGEX = Regex(
        """(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})"""
    )
    private val VTT_TIMECODE_REGEX = Regex(
        """^(\d{1,2}:)?\d{2}:\d{2}\.\d{3}\s*-->\s*(\d{1,2}:)?\d{2}:\d{2}\.\d{3}.*$"""
    )
    private val ASS_OVERRIDE_TAGS = Regex("""\{\\[^}]*\}""")
    private val ASS_TIME_REGEX = Regex("""^(\d+):(\d{2}):(\d{2})\.(\d{1,3})$""")
    private val ARABIC_CHAR_REGEX = Regex("""[\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF]""")
    private val HI_FULL_LINE_REGEX = Regex("""^[\s♪♫]*(?:\[[^\]]*\]|\([^)]*\)|♪[^♪]*♪|♫[^♫]*♫)[\s♪♫]*$""")
    private val HI_INLINE_BRACKET_REGEX = Regex("""\[[^\]]*\]|\((?:music|sighs?|laughs?|groans?|screams?|gasps?|applause|cheering|whispering|snickers?|coughs?|sobs?|cries?|panting|chuckl\w*|inaudible|thunder|door\s+\w+|phone\s+\w+|bell\s+\w+)[^)]*\)""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""</?(?:font|span|b|u|s|c)[^>]*>""", RegexOption.IGNORE_CASE)
    private val FORMATTING_HTML_TAG_REGEX = Regex("""</?(?:i|b|u|font)[^>]*>""", RegexOption.IGNORE_CASE)

    /**
     * Strips ASS override blocks (e.g. `{\an8}`, `{\pos(1,2)}`) and stray HTML formatting
     * tags (`<i>`, `<b>`, `<u>`, `<font ...>`) while preserving normal curly-brace text
     * such as `{normal text}` and multi-line Arabic dialogue.
     */
    fun stripFormattingTags(text: String): String {
        if (text.isEmpty()) return text
        return text
            .replace(ASS_OVERRIDE_TAGS, "")
            .replace(FORMATTING_HTML_TAG_REGEX, "")
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    fun parseSrt(content: String): List<SrtCue> {
        val normalized = content
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")

        val lines = normalized.split('\n')
        val cues = mutableListOf<SrtCue>()
        var i = 0

        while (i < lines.size) {
            while (i < lines.size && lines[i].isBlank()) i++
            if (i >= lines.size) break

            val firstLine = lines[i].trim()
            val timeMatch: MatchResult?
            val parsedIndex: Int?

            val directMatch = SRT_TIMECODE_REGEX.find(firstLine)
            if (directMatch != null) {
                timeMatch = directMatch
                parsedIndex = null
            } else if (i + 1 < lines.size) {
                val nextMatch = SRT_TIMECODE_REGEX.find(lines[i + 1].trim())
                if (nextMatch != null) {
                    parsedIndex = firstLine.toIntOrNull()
                    timeMatch = nextMatch
                    i++
                } else {
                    i++
                    continue
                }
            } else {
                i++
                continue
            }

            val startMs = groupsToMs(
                timeMatch.groupValues[1],
                timeMatch.groupValues[2],
                timeMatch.groupValues[3],
                timeMatch.groupValues[4]
            )
            val endMs = groupsToMs(
                timeMatch.groupValues[5],
                timeMatch.groupValues[6],
                timeMatch.groupValues[7],
                timeMatch.groupValues[8]
            ).coerceAtLeast(startMs)

            i++
            val textLines = mutableListOf<String>()
            while (i < lines.size && lines[i].isNotBlank()) {
                textLines.add(lines[i])
                i++
            }
            val text = stripFormattingTags(textLines.joinToString("\n"))
            if (text.isNotEmpty()) {
                cues.add(
                    SrtCue(
                        index = parsedIndex ?: (cues.size + 1),
                        startMs = startMs,
                        endMs = endMs,
                        text = text
                    )
                )
            }
        }
        return cues.mapIndexed { idx, cue -> cue.copy(index = idx + 1) }
    }

    fun serializeSrt(cues: List<SrtCue>): String {
        if (cues.isEmpty()) return ""
        val sb = StringBuilder(cues.size * 64)
        cues.forEachIndexed { idx, cue ->
            val start = formatTimestamp(cue.startMs.coerceAtLeast(0L))
            val end = formatTimestamp(cue.endMs.coerceAtLeast(cue.startMs.coerceAtLeast(0L)))
            sb.append(idx + 1).append('\n')
            sb.append(start).append(" --> ").append(end).append('\n')
            sb.append(cue.text.trimEnd('\n')).append("\n\n")
        }
        return sb.toString()
    }

    fun formatTimestamp(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe % 3_600_000L) / 60_000L
        val seconds = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
    }

    /**
     * Converts WebVTT content into clean SubRip (.srt) format.
     */
    fun convertVttToSrt(vttText: String): String {
        val normalized = vttText
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        val lines = normalized.split("\n")
        val out = StringBuilder()
        var cueIndex = 1
        var i = 0

        if (i < lines.size && lines[i].trim().startsWith("WEBVTT", ignoreCase = true)) {
            i++
            while (i < lines.size && lines[i].isNotBlank()) i++
        }

        while (i < lines.size) {
            while (i < lines.size && lines[i].isBlank()) i++
            if (i >= lines.size) break

            val line = lines[i].trim()
            if (line.startsWith("NOTE", ignoreCase = true) ||
                line.startsWith("STYLE", ignoreCase = true) ||
                line.startsWith("REGION", ignoreCase = true)
            ) {
                while (i < lines.size && lines[i].isNotBlank()) i++
                continue
            }

            val timeLine = if (VTT_TIMECODE_REGEX.matches(line)) {
                line
            } else if (i + 1 < lines.size && VTT_TIMECODE_REGEX.matches(lines[i + 1].trim())) {
                i++
                lines[i].trim()
            } else {
                while (i < lines.size && lines[i].isNotBlank()) i++
                continue
            }

            val srtTimeLine = convertVttTimeLine(timeLine)
            i++
            val cueLines = mutableListOf<String>()
            while (i < lines.size && lines[i].isNotBlank()) {
                val cleaned = stripFormattingTags(lines[i])
                if (cleaned.isNotEmpty()) {
                    cueLines.add(cleaned)
                }
                i++
            }
            if (cueLines.isNotEmpty()) {
                out.append(cueIndex++).append('\n')
                out.append(srtTimeLine).append('\n')
                cueLines.forEach { out.append(it).append('\n') }
                out.append('\n')
            }
        }
        return out.toString()
    }

    /**
     * Converts SubStation Alpha (.ass / .ssa) dialogue events to clean SubRip (.srt),
     * stripping override tags such as `{\an8}` and `{\i1}`.
     */
    fun convertAssToSrt(assText: String): String {
        val normalized = assText
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")

        val cues = mutableListOf<SrtCue>()
        var inEvents = false
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9
        var columnCount = 10

        for (rawLine in normalized.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("[") && line.endsWith("]")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue

            if (line.startsWith("Format:", ignoreCase = true)) {
                val cols = line.substringAfter(":").split(",").map { it.trim().lowercase() }
                if (cols.isNotEmpty()) {
                    columnCount = cols.size
                    val s = cols.indexOf("start")
                    val e = cols.indexOf("end")
                    val t = cols.indexOf("text")
                    if (s >= 0) startIdx = s
                    if (e >= 0) endIdx = e
                    if (t >= 0) textIdx = t
                }
                continue
            }

            if (line.startsWith("Dialogue:", ignoreCase = true)) {
                val payload = line.substringAfter(":").trimStart()
                val parts = payload.split(",", limit = columnCount)
                if (parts.size <= maxOf(startIdx, endIdx, textIdx)) continue

                val startMs = parseAssTimestamp(parts[startIdx].trim()) ?: continue
                val endMs = (parseAssTimestamp(parts[endIdx].trim()) ?: continue).coerceAtLeast(startMs)
                val rawText = parts[textIdx]
                val cleanText = stripFormattingTags(
                    rawText
                        .replace(ASS_OVERRIDE_TAGS, "")
                        .replace("\\N", "\n")
                        .replace("\\n", "\n")
                        .replace("\\h", " ")
                )

                if (cleanText.isNotEmpty()) {
                    cues.add(SrtCue(index = cues.size + 1, startMs = startMs, endMs = endMs, text = cleanText))
                }
            }
        }

        val sorted = cues.sortedWith(compareBy<SrtCue> { it.startMs }.thenBy { it.endMs })
            .mapIndexed { idx, cue -> cue.copy(index = idx + 1) }
        return serializeSrt(sorted)
    }

    /**
     * Prepends Unicode Right-to-Left Mark (`\u200F`) to Arabic dialogue lines (and immediately after
     * leading `- ` dialogue dashes) so `?`, `!`, `.`, `...` render on the correct side in VLC/MX/Nova.
     * Idempotent: running twice produces identical output.
     */
    fun applyRtlPunctuationFix(text: String): String {
        if (text.isEmpty()) return text
        return text.split('\n').joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.isEmpty()) return@joinToString line

            val alreadyStartsWithRlm = trimmed.startsWith(RLM)
            val core = if (alreadyStartsWithRlm) trimmed.substring(1) else trimmed

            if (!ARABIC_CHAR_REGEX.containsMatchIn(core)) {
                return@joinToString line
            }

            // Preserve leading dialogue dash like "- مرحباً؟" -> "\u200F- \u200Fمرحباً؟"
            val dashMatch = Regex("""^([-–—])\s*(.*)$""").find(core)
            if (dashMatch != null) {
                val dash = dashMatch.groupValues[1]
                val afterDash = dashMatch.groupValues[2].trimStart(RLM)
                if (afterDash.isEmpty()) {
                    "$RLM$dash"
                } else {
                    "$RLM$dash $RLM$afterDash"
                }
            } else {
                "$RLM$core"
            }
        }
    }

    fun applyRtlFixToSrtCues(cues: List<SrtCue>): List<SrtCue> =
        cues.map { it.copy(text = applyRtlPunctuationFix(it.text)) }

    /**
     * Removes pure sound-effect / Hearing-Impaired cues (`[music playing]`, `(sighs)`, `♪ ... ♪`)
     * to save AI translation tokens and keep subtitles clean.
     */
    fun stripHearingImpairedCues(cues: List<SrtCue>): List<SrtCue> {
        val cleaned = mutableListOf<SrtCue>()
        for (cue in cues) {
            val remainingLines = cue.text.lines()
                .map { line ->
                    var s = line.replace(HTML_TAG_REGEX, "").trim()
                    if (HI_FULL_LINE_REGEX.matches(s) || s.startsWith("♪") && s.endsWith("♪")) {
                        return@map ""
                    }
                    s = s.replace(HI_INLINE_BRACKET_REGEX, "").replace(Regex("""\s+"""), " ").trim()
                    if (s == "-" || s == "–" || s == "—") "" else s
                }
                .filter { it.isNotBlank() }

            if (remainingLines.isNotEmpty()) {
                cleaned.add(cue.copy(text = remainingLines.joinToString("\n")))
            }
        }
        return cleaned.mapIndexed { idx, cue -> cue.copy(index = idx + 1) }
    }

    private fun groupsToMs(h: String, m: String, s: String, msRaw: String): Long {
        val msPadded = msRaw.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        val hours = h.toLongOrNull() ?: 0L
        val mins = m.toLongOrNull() ?: 0L
        val secs = s.toLongOrNull() ?: 0L
        return hours * 3_600_000L + mins * 60_000L + secs * 1_000L + msPadded
    }

    private fun parseAssTimestamp(raw: String): Long? {
        val match = ASS_TIME_REGEX.find(raw.trim()) ?: return null
        val h = match.groupValues[1].toLongOrNull() ?: return null
        val m = match.groupValues[2].toLongOrNull() ?: return null
        val s = match.groupValues[3].toLongOrNull() ?: return null
        val frac = match.groupValues[4]
        val ms = when (frac.length) {
            1 -> (frac.toLongOrNull() ?: 0L) * 100L
            2 -> (frac.toLongOrNull() ?: 0L) * 10L
            else -> frac.take(3).toLongOrNull() ?: 0L
        }
        return h * 3_600_000L + m * 60_000L + s * 1_000L + ms
    }

    private fun convertVttTimeLine(line: String): String {
        val parts = line.split("-->")
        if (parts.size < 2) return line
        val start = normalizeVttTimestamp(parts[0].trim())
        val endRaw = parts[1].trim().substringBefore(' ').substringBefore('\t')
        val end = normalizeVttTimestamp(endRaw)
        return "$start --> $end"
    }

    private fun normalizeVttTimestamp(ts: String): String {
        val withComma = ts.replace('.', ',')
        val colonCount = withComma.count { it == ':' }
        return when {
            colonCount == 1 -> "00:$withComma"
            colonCount == 2 && withComma.substringBefore(':').length == 1 -> "0$withComma"
            else -> withComma
        }
    }
}
