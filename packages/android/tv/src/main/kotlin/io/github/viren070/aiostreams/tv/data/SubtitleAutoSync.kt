package io.github.viren070.aiostreams.tv.data

import io.github.viren070.aiostreams.playback.PlayerTrack
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Faithful Kotlin port of official AIOStreams subtitle auto-sync
 * (`packages/web/src/lib/subtitles/align.ts`, `auto-sync.ts`, and `cues.ts`).
 *
 * Aligns external/addon subtitles against the video file's own embedded subtitle
 * timestamps (matching on speech timing alone, so languages can differ).
 */
object SubtitleAutoSync {

    const val SUBTITLE_DELAY_LIMIT_MS = 600_000L

    private const val LONGEST_MS = 12_000.0
    private const val UNREAD_GAP_MS = 60_000.0
    private const val STEP_MS = 10.0
    private const val NEAR_MS = 3_000.0
    private const val MIN_MATCH = 0.5
    private const val MIN_LEAD = 1.6
    private const val EDGE_MS = 150.0
    private const val MIN_EDGE_LEAD = 2.0
    private const val AGREE_MS = 300.0
    private const val FILM = 24000.0 / 1001.0
    private val RATIOS = doubleArrayOf(1.0, 25.0 / FILM, FILM / 25.0)

    private val TEXT_CODECS = setOf("subrip", "ass", "ssa", "webvtt", "mov_text")
    private val PICTURE_CODECS = setOf("hdmv_pgs_subtitle")

    private const val STAMP = """(?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3}"""
    private val TIMING_REGEX = Regex("""($STAMP)\s*-->\s*($STAMP)""")
    private val TIMING_REPLACE_REGEX = Regex("""($STAMP)(\s*-->\s*)($STAMP)""")
    private val ASS_HEADER_REGEX = Regex("""(?im)^\uFEFF?[ \t]*\[(?:script info|events)\][ \t]*\r?$""")
    private val TAGS_REGEX = Regex("""<[^>]*>|\{[^}]*\}""")
    private val ASS_DRAWING_REGEX = Regex("""\{[^}]*\\p[1-9]""")
    private val COMMENTARY_REGEX = Regex("""\bcommentary\b""")
    private val SIGNS_REGEX = Regex("""\b(signs?|songs?)\b""")
    private val FORCED_REGEX = Regex("""\bforced\b""")
    private val SDH_REGEX = Regex("""\b(sdh|cc|hearing[ -]impaired)\b""")

    data class Span(val startMs: Double, val endMs: Double)

    data class Alignment(
        val delayMs: Long,
        val ratio: Double,
        val confident: Boolean,
    )

    sealed interface SyncResult {
        data class Delay(val delayMs: Long) : SyncResult
        data class Ratio(val ratio: Double) : SyncResult
        data object Unmatched : SyncResult
    }

    private const val MIN_INDEX_LINES = 30

    /** Parses the JSON returned by native `SubtitleTimeline.read()` into per-track cue spans. */
    fun parseIndexLines(json: String): List<List<Span>>? {
        val tracks = (Json.parseToJsonElement(json) as? JsonObject)?.get("tracks") as? JsonArray ?: return null
        return tracks.map { track ->
            ((track as? JsonObject)?.get("lines") as? JsonArray).orEmpty().mapNotNull { line ->
                val pair = (line as? JsonArray)?.map { (it as? JsonPrimitive)?.doubleOrNull } ?: return@mapNotNull null
                val start = pair.getOrNull(0)
                val end = pair.getOrNull(1)
                if (start != null && end != null && end > start) Span(start, end) else null
            }
        }
    }

    /** Picks the best embedded full subtitle track to align an external subtitle against. */
    fun referenceTrack(
        tracks: List<PlayerTrack>,
        lang: String?,
        indexed: Map<String, List<Span>>? = null,
    ): PlayerTrack? {
        val full = tracks.filter(::isFullTrack)
        if (!indexed.isNullOrEmpty()) {
            val withIndex = full.filter { (indexed[it.id]?.size ?: 0) >= MIN_INDEX_LINES }
            if (withIndex.isNotEmpty()) {
                return withIndex.minByOrNull { rank(it, lang, byIndex = true) }
            }
        }
        return full.minByOrNull { rank(it, lang, byIndex = false) }
    }

    fun isPictureCodec(codec: String?): Boolean =
        codec.orEmpty().lowercase(Locale.US) in PICTURE_CODECS

    private fun isFullTrack(track: PlayerTrack): Boolean {
        if (track.type != "subtitle" || track.external) return false
        val codec = track.codec.orEmpty().lowercase(Locale.US)
        if (codec !in TEXT_CODECS && codec !in PICTURE_CODECS) return false
        val kind = subtitleKind(track)
        return kind == "normal" || kind == "sdh"
    }

    private fun subtitleKind(track: PlayerTrack): String {
        val title = track.title.orEmpty().lowercase(Locale.US)
        if (COMMENTARY_REGEX.containsMatchIn(title)) return "commentary"
        if (SIGNS_REGEX.containsMatchIn(title)) return "signs"
        if (track.forced || FORCED_REGEX.containsMatchIn(title)) return "forced"
        if (track.hearingImpaired || SDH_REGEX.containsMatchIn(title)) return "sdh"
        return "normal"
    }

    private fun rank(track: PlayerTrack, lang: String?, byIndex: Boolean): Int {
        val codec = track.codec.orEmpty().lowercase(Locale.US)
        val picture = codec in PICTURE_CODECS
        val sameLang = !lang.isNullOrBlank() && !track.language.isNullOrBlank() &&
            TvSettingsStore.matchesPreferredLanguage(track.language, track.title, listOf(lang))
        val primary = if (byIndex) {
            (if (sameLang) 0 else 4) + (if (picture) 2 else 0)
        } else {
            (if (picture) 4 else 0) + (if (sameLang) 0 else 2)
        }
        return primary + (if (subtitleKind(track) == "normal") 0 else 1)
    }

    /** Parses cue timing spans from SRT, WebVTT, ASS, or SSA subtitle text. */
    fun parseSubtitleSpans(body: String): List<Span> =
        if (ASS_HEADER_REGEX.containsMatchIn(body)) parseAssSpans(body) else parseCueSpans(body)

    fun subtitleExtension(body: String): String = when {
        ASS_HEADER_REGEX.containsMatchIn(body) -> "ass"
        body.trimStart('\uFEFF').startsWith("WEBVTT") -> "vtt"
        else -> "srt"
    }

    /** Rescales all cue timestamps in SRT/WebVTT/ASS by [ratio] (e.g. PAL 25 fps <-> Film 23.976 fps). */
    fun retimeSubtitle(body: String, ratio: Double): String {
        if (!ASS_HEADER_REGEX.containsMatchIn(body)) {
            return TIMING_REPLACE_REGEX.replace(body) { m ->
                restamp(m.groupValues[1], ratio) + m.groupValues[2] + restamp(m.groupValues[3], ratio)
            }
        }
        var inEvents = false
        var startIdx = -1
        var endIdx = -1
        return body.split('\n').joinToString("\n") { raw ->
            val cr = raw.endsWith('\r')
            val line = if (cr) raw.dropLast(1) else raw
            val trimmed = line.trim()
            if (trimmed.startsWith('[')) {
                inEvents = trimmed.equals("[events]", ignoreCase = true)
                return@joinToString raw
            }
            val colon = line.indexOf(':')
            if (!inEvents || colon < 0) return@joinToString raw
            val key = line.substring(0, colon).trim().lowercase(Locale.US)
            if (key == "format") {
                val fields = line.substring(colon + 1).split(',').map { it.trim().lowercase(Locale.US) }
                startIdx = fields.indexOf("start")
                endIdx = fields.indexOf("end")
                return@joinToString raw
            }
            if (key != "dialogue" || startIdx < 0 || endIdx < 0) return@joinToString raw
            val values = line.substring(colon + 1).split(',').toMutableList()
            if (startIdx >= values.size || endIdx >= values.size) return@joinToString raw
            values[startIdx] = restampPreservingSpaces(values[startIdx], ratio)
            values[endIdx] = restampPreservingSpaces(values[endIdx], ratio)
            "${line.substring(0, colon + 1)}${values.joinToString(",")}${if (cr) "\r" else ""}"
        }
    }

    private fun restampPreservingSpaces(field: String, ratio: Double): String {
        val trimmed = field.trim()
        val leading = field.substringBefore(trimmed)
        val trailing = field.substringAfter(trimmed)
        return leading + restamp(trimmed, ratio) + trailing
    }

    private fun parseCueSpans(body: String): List<Span> {
        val spans = ArrayList<Span>()
        val blocks = body.replace("\r", "").split(Regex("\n{2,}"))
        for (block in blocks) {
            val rows = block.split('\n')
            val at = rows.indexOfFirst { TIMING_REGEX.containsMatchIn(it) }
            if (at < 0) continue
            val text = rows.drop(at + 1).joinToString("\n").trim()
            if (text.isEmpty()) continue
            val m = TIMING_REGEX.find(rows[at]) ?: continue
            val start = toMs(m.groupValues[1])
            val end = toMs(m.groupValues[2])
            if (end > start) spans += Span(start, end)
        }
        return spans
    }

    private fun parseAssSpans(body: String): List<Span> {
        val spans = ArrayList<Span>()
        var inEvents = false
        var fields: List<String> = emptyList()
        var startIdx = -1
        var endIdx = -1
        var textIdx = -1
        for (row in body.replace("\r", "").split('\n')) {
            val line = row.trim()
            if (line.startsWith('[')) {
                inEvents = line.equals("[events]", ignoreCase = true)
                continue
            }
            val colon = line.indexOf(':')
            if (!inEvents || colon < 0) continue
            val key = line.substring(0, colon).lowercase(Locale.US)
            val values = line.substring(colon + 1).split(',')
            if (key == "format") {
                fields = values.map { it.trim().lowercase(Locale.US) }
                startIdx = fields.indexOf("start")
                endIdx = fields.indexOf("end")
                textIdx = fields.indexOf("text")
                continue
            }
            if (key != "dialogue" || startIdx < 0 || endIdx < 0 || textIdx < 0) continue
            if (values.size <= textIdx || values.size <= startIdx || values.size <= endIdx) continue
            val rawText = values.subList(textIdx, values.size).joinToString(",")
            if (ASS_DRAWING_REGEX.containsMatchIn(rawText)) continue
            val plain = rawText.replace(TAGS_REGEX, "").replace("\\N", "\n", ignoreCase = true).replace("\\h", " ").trim()
            if (plain.isEmpty()) continue
            val start = toMs(values[startIdx].trim())
            val end = toMs(values[endIdx].trim())
            if (end > start) spans += Span(start, end)
        }
        spans.sortBy { it.startMs }
        return spans
    }

    private fun toMs(stamp: String): Double {
        val normalized = stamp.replace(',', '.')
        val dot = normalized.indexOf('.')
        val clock = if (dot >= 0) normalized.substring(0, dot) else normalized
        val frac = if (dot >= 0) normalized.substring(dot + 1) else "0"
        var seconds = 0L
        for (part in clock.split(':')) {
            seconds = seconds * 60L + (part.toLongOrNull() ?: 0L)
        }
        val ms = frac.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        return (seconds * 1000L + ms).toDouble()
    }

    private fun restamp(stamp: String, ratio: Double): String {
        val sepIdx = stamp.indexOfFirst { it == '.' || it == ',' }
        if (sepIdx < 0) return stamp
        val sep = stamp[sepIdx]
        val clock = stamp.substring(0, sepIdx)
        val frac = stamp.substring(sepIdx + 1)
        val perSecond = 10.0.pow(frac.length).roundToLong()
        val total = max(0L, (toMs(stamp) * ratio * perSecond / 1000.0).roundToLong())
        val seconds = total / perSecond
        val hours = seconds / 3600L
        val clockParts = clock.split(':')
        val hoursWidth = if (clockParts.size == 3) clock.indexOf(':') else if (hours > 0L) 2 else 0
        val hStr = if (hoursWidth > 0) "${hours.toString().padStart(hoursWidth, '0')}:" else ""
        val mStr = ((seconds / 60L) % 60L).toString().padStart(2, '0')
        val sStr = (seconds % 60L).toString().padStart(2, '0')
        val fStr = (total % perSecond).toString().padStart(frac.length, '0')
        return "$hStr$mStr:$sStr$sep$fStr"
    }

    /** Finds the delay (and optional PAL/Film ratio) within ±[limitMs] that aligns [target] to [reference]. */
    fun alignSubtitles(
        reference: List<Span>,
        target: List<Span>,
        limitMs: Long = SUBTITLE_DELAY_LIMIT_MS,
    ): Alignment? {
        val heard = speech(reference, 1.0)
        if (heard.isEmpty()) return null
        val read = join(heard, UNREAD_GAP_MS)
        val fromMs = heard.first().startMs - limitMs
        val toMs = heard.last().endMs + limitMs
        val curveA = Curve(limitMs.toDouble())
        val curveB = Curve(limitMs.toDouble())

        var found: Match? = null
        for (ratio in RATIOS) {
            val lines = speech(target, ratio).filter { it.endMs > fromMs && it.startMs < toMs }
            if (lines.isEmpty()) continue
            val m = match(heard, read, lines, ratio, curveA, curveB)
            if (found == null || m.match > found.match) found = m
        }
        val best = found ?: return null
        val confident = best.match >= MIN_MATCH &&
            (best.lead >= MIN_LEAD || edgesAgree(reference, target, best, fromMs, toMs, curveA, curveB))
        return Alignment(
            delayMs = best.delayMs.roundToLong(),
            ratio = best.ratio,
            confident = confident,
        )
    }

    private fun speech(lines: List<Span>, ratio: Double): List<Span> {
        val sorted = lines
            .filter { it.endMs > it.startMs && it.endMs - it.startMs <= LONGEST_MS }
            .map { Span(it.startMs * ratio, it.endMs * ratio) }
            .sortedBy { it.startMs }
        return join(sorted, 0.0)
    }

    private fun join(spans: List<Span>, gapMs: Double): List<Span> {
        val joined = ArrayList<Span>(spans.size)
        for (span in spans) {
            val last = joined.lastOrNull()
            if (last != null && span.startMs - last.endMs <= gapMs) {
                joined[joined.lastIndex] = Span(last.startMs, max(last.endMs, span.endMs))
            } else {
                joined += span
            }
        }
        return joined
    }

    private fun edges(lines: List<Span>, ratio: Double): Pair<DoubleArray, DoubleArray> {
        val kept = lines.filter { it.endMs > it.startMs && it.endMs - it.startMs <= LONGEST_MS }
        val starts = DoubleArray(kept.size) { kept[it].startMs * ratio }.also { it.sort() }
        val ends = DoubleArray(kept.size) { kept[it].endMs * ratio }.also { it.sort() }
        return starts to ends
    }

    private class Curve(val limitMs: Double) {
        val values = DoubleArray((2.0 * limitMs / STEP_MS).roundToInt() + 1)
        private var slope = 0.0
        private var value = 0.0

        fun clear() {
            values.fill(0.0)
            slope = 0.0
            value = 0.0
        }

        fun add(delayMs: Double, change: Double) {
            val i = ((delayMs + limitMs) / STEP_MS).roundToInt()
            if (i >= values.size) return
            if (i >= 0) {
                values[i] += change
            } else {
                slope += change
                value -= change * i * STEP_MS
            }
        }

        fun sum(): DoubleArray {
            var s = slope
            var v = value
            for (i in values.indices) {
                val change = values[i]
                values[i] = v
                s += change
                v += s * STEP_MS
            }
            return values
        }
    }

    private fun overlaps(fixed: List<Span>, target: List<Span>, curve: Curve): DoubleArray {
        curve.clear()
        val limit = curve.limitMs
        var lo = 0
        var hi = 0
        for (t in target) {
            while (lo < fixed.size && fixed[lo].endMs - t.startMs <= -limit) lo++
            while (hi < fixed.size && fixed[hi].startMs - t.endMs < limit) hi++
            for (i in lo until hi) {
                val f = fixed[i]
                val first = f.startMs - t.endMs
                val last = f.endMs - t.startMs
                val full = min(f.endMs - f.startMs, t.endMs - t.startMs)
                curve.add(first, 1.0)
                curve.add(first + full, -1.0)
                curve.add(last - full, -1.0)
                curve.add(last, 1.0)
            }
        }
        return curve.sum()
    }

    private fun meetings(fixed: DoubleArray, target: DoubleArray, curve: Curve): DoubleArray {
        curve.clear()
        val limit = curve.limitMs
        var lo = 0
        var hi = 0
        for (t in target) {
            while (lo < fixed.size && fixed[lo] - t < -limit - EDGE_MS) lo++
            while (hi < fixed.size && fixed[hi] - t <= limit + EDGE_MS) hi++
            for (i in lo until hi) {
                val delay = fixed[i] - t
                curve.add(delay - EDGE_MS, 1.0 / EDGE_MS)
                curve.add(delay, -2.0 / EDGE_MS)
                curve.add(delay + EDGE_MS, 1.0 / EDGE_MS)
            }
        }
        return curve.sum()
    }

    private data class Peak(val delayMs: Double, val value: Double, val lead: Double)

    private fun peak(curve: DoubleArray, limitMs: Double): Peak {
        var best = 0
        var sum = 0.0
        for (i in curve.indices) {
            sum += curve[i]
            if (curve[i] > curve[best]) best = i
        }
        val top = curve[best]
        var left = best
        var right = best
        while (left > 0 && curve[left - 1] >= top * 0.99) left--
        while (right < curve.lastIndex && curve[right + 1] >= top * 0.99) right++
        var next = 0.0
        for (i in curve.indices) {
            if (abs(i - best) * STEP_MS > NEAR_MS) next = max(next, curve[i])
        }
        val chance = sum / curve.size
        val lead = if (next > chance) (top - chance) / (next - chance) else Double.POSITIVE_INFINITY
        return Peak(
            delayMs = ((left + right) / 2.0) * STEP_MS - limitMs,
            value = top,
            lead = lead,
        )
    }

    private data class Match(val delayMs: Double, val ratio: Double, val match: Double, val lead: Double)

    private fun match(
        heard: List<Span>,
        read: List<Span>,
        target: List<Span>,
        ratio: Double,
        curveA: Curve,
        curveB: Curve,
    ): Match {
        val both = overlaps(heard, target, curveA)
        val shown = overlaps(read, target, curveB)
        var spoken = 0.0
        for (s in heard) spoken += s.endMs - s.startMs
        for (i in both.indices) {
            val denom = spoken + shown[i] - both[i]
            both[i] = both[i] / (if (denom != 0.0) denom else 1.0)
        }
        val best = peak(both, curveA.limitMs)
        return Match(best.delayMs, ratio, best.value, best.lead)
    }

    private fun edgesAgree(
        reference: List<Span>,
        target: List<Span>,
        found: Match,
        fromMs: Double,
        toMs: Double,
        curveA: Curve,
        curveB: Curve,
    ): Boolean {
        val (fixedStarts, fixedEnds) = edges(reference, 1.0)
        val (movedStarts, movedEnds) = edges(target, found.ratio)
        val starts = meetings(fixedStarts, movedStarts.filter { it > fromMs && it < toMs }.toDoubleArray(), curveA)
        val ends = meetings(fixedEnds, movedEnds.filter { it > fromMs && it < toMs }.toDoubleArray(), curveB)
        for (i in starts.indices) starts[i] += ends[i]
        val best = peak(starts, curveA.limitMs)
        return best.lead >= MIN_EDGE_LEAD && abs(best.delayMs - found.delayMs) <= AGREE_MS
    }

    /** Incrementally aligns [target] against incoming reference subtitle lines around [positionMs]. */
    class Session(
        private val target: List<Span>,
        private val limitMs: Long = SUBTITLE_DELAY_LIMIT_MS,
        private val positionMs: () -> Double,
    ) {
        private val heard = LinkedHashMap<String, Span>()
        private var received = 0
        private var triedAt = 0
        private var last: Alignment? = null
        private var applied: Long? = null
        var done = false
            private set

        fun add(lines: List<Span>): SyncResult? {
            if (done) return null
            for (line in lines) {
                val key = "${(line.startMs / 10.0).toLong()}:${(line.endMs / 10.0).toLong()}"
                heard[key] = line
            }
            received += lines.size
            val count = heard.size
            if (count < MIN_LINES || received - triedAt < EVERY_LINES) return null
            val reference = around(positionMs())
            if (reference.isEmpty() || reference.last().endMs - reference.first().startMs < MIN_SPAN_MS) return null
            triedAt = received
            val found = alignSubtitles(reference, target, limitMs)
            val prev = last
            last = found
            if (found == null || !found.confident) {
                if (applied != null || count < GIVE_UP_LINES) return null
                done = true
                return SyncResult.Unmatched
            }
            val agrees = prev != null && prev.confident &&
                prev.ratio == found.ratio &&
                abs(prev.delayMs - found.delayMs) <= AGREE_MS
            if (!agrees && (applied != null || reference.size < SURE_LINES)) return null
            if (found.ratio != 1.0) {
                if (applied != null) return null
                done = true
                return SyncResult.Ratio(found.ratio)
            }
            if (applied != null && abs(found.delayMs - applied!!) < NUDGE_MS) return null
            applied = found.delayMs
            return SyncResult.Delay(found.delayMs)
        }

        private fun around(atMs: Double): List<Span> {
            val lines = heard.values.sortedBy { it.startMs }
            val next = lines.indexOfFirst { it.startMs >= atMs }
            val anchor = if (next < 0) lines.size else next
            val from = max(0, min(anchor - WINDOW_LINES / 2, lines.size - WINDOW_LINES))
            val to = min(lines.size, from + WINDOW_LINES)
            return lines.subList(from, to)
        }

        private companion object {
            const val MIN_LINES = 30
            const val MIN_SPAN_MS = 60_000.0
            const val WINDOW_LINES = 100
            const val GIVE_UP_LINES = 150
            const val EVERY_LINES = 10
            const val SURE_LINES = 60
            const val NUDGE_MS = 150L
        }
    }
}
