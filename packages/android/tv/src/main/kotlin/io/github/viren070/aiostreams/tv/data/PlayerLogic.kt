package io.github.viren070.aiostreams.tv.data

import io.github.viren070.aiostreams.playback.Fit
import io.github.viren070.aiostreams.playback.PlayerChapter
import io.github.viren070.aiostreams.playback.PlayerTrack
import io.github.viren070.aiostreams.playback.Skip
import io.github.viren070.aiostreams.playback.Style
import io.github.viren070.aiostreams.playback.SubtitleLook
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.MediaSegmentDto
import io.github.viren070.aiostreams.tv.api.MediaStreamDto
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SkipPrompt(
    val type: String,
    val label: String,
    val startMs: Long,
    val endMs: Long,
    val autoSkip: Boolean,
)

object PlayerLogic {

    val PLAYBACK_SPEEDS = listOf(0.75, 1.0, 1.25, 1.5, 1.75, 2.0)
    val SUBTITLE_SCALES = listOf(
        0.75 to "Small",
        1.0 to "Normal",
        1.25 to "Large",
        1.5 to "Huge",
    )

    private val INTRO_CHAPTER = Regex("\\b(intro|opening|op)\\b", RegexOption.IGNORE_CASE)
    private val OUTRO_CHAPTER = Regex("\\b(outro|credits|ending|ed)\\b", RegexOption.IGNORE_CASE)
    private val RECAP_CHAPTER = Regex("\\brecap\\b", RegexOption.IGNORE_CASE)

    private val fmt24 = ThreadLocal.withInitial { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    private val fmt12 = ThreadLocal.withInitial { SimpleDateFormat("h:mm a", Locale.getDefault()) }

    /** Builds unified skip prompts from server MediaSegments, falling back to chapters if none exist. */
    fun buildSkipPrompts(
        segments: List<MediaSegmentDto>,
        chapters: List<PlayerChapter>,
        durationMs: Long,
        syncedPrefs: Map<String, String>,
    ): List<SkipPrompt> {
        val rawSegments = if (segments.isNotEmpty()) {
            segments.filter { it.endMs > it.startMs }
        } else {
            chaptersToSegments(chapters, durationMs)
        }
        return rawSegments.mapNotNull { seg ->
            val action = segmentAction(seg.type, syncedPrefs)
            if (action == "none") return@mapNotNull null
            SkipPrompt(
                type = seg.type,
                label = skipLabel(seg.type),
                startMs = seg.startMs,
                endMs = seg.endMs,
                autoSkip = action == "skip",
            )
        }
    }

    fun activeSkipAt(prompts: List<SkipPrompt>, positionMs: Long): SkipPrompt? =
        prompts.firstOrNull { positionMs in it.startMs until (it.endMs - 1000L).coerceAtLeast(it.startMs + 1L) }

    fun toEngineSkips(prompts: List<SkipPrompt>): List<Skip> =
        prompts.map { Skip(it.startMs.toDouble(), it.endMs.toDouble(), it.autoSkip) }

    fun chaptersToSegments(chapters: List<PlayerChapter>, durationMs: Long): List<MediaSegmentDto> {
        if (chapters.isEmpty()) return emptyList()
        val out = ArrayList<MediaSegmentDto>()
        for (i in chapters.indices) {
            val ch = chapters[i]
            val title = ch.title?.trim().orEmpty()
            if (title.isEmpty()) continue
            val type = when {
                INTRO_CHAPTER.containsMatchIn(title) -> "Intro"
                RECAP_CHAPTER.containsMatchIn(title) -> "Recap"
                OUTRO_CHAPTER.containsMatchIn(title) -> "Outro"
                else -> null
            } ?: continue
            val start = ch.startMs.toLong().coerceAtLeast(0L)
            val end = chapters.getOrNull(i + 1)?.startMs?.toLong() ?: durationMs
            if (end > start + 2_000L && (end - start) <= 8 * 60_000L) {
                out += MediaSegmentDto(id = "ch:$i", type = type, startTicks = start * 10_000L, endTicks = end * 10_000L)
            }
        }
        return out
    }

    /** Computes dynamic seek step: accelerates on rapid consecutive taps in the same direction. */
    fun acceleratedSeekStepMs(consecutiveTaps: Int, baseStepMs: Long = 10_000L): Long = when {
        consecutiveTaps >= 8 -> 60_000L
        consecutiveTaps >= 4 -> 30_000L
        else -> baseStepMs
    }

    /** Formats wall-clock "Ends at ..." time accounting for remaining duration and playback speed. */
    fun formatEndsAt(
        nowEpochMs: Long,
        positionMs: Long,
        durationMs: Long,
        speed: Double,
        is24Hour: Boolean,
    ): String {
        if (durationMs <= 0L || positionMs >= durationMs) return ""
        val safeSpeed = speed.coerceIn(0.25, 4.0)
        val remainingWallMs = ((durationMs - positionMs) / safeSpeed).toLong().coerceAtLeast(0L)
        val fmt = (if (is24Hour) fmt24 else fmt12).get()!!
        return "Ends at ${fmt.format(Date(nowEpochMs + remainingWallMs))}"
    }

    fun formatCurrentClock(nowEpochMs: Long, is24Hour: Boolean): String {
        val fmt = (if (is24Hour) fmt24 else fmt12).get()!!
        return fmt.format(Date(nowEpochMs))
    }

    /** Finds the previous episode before [current] in an ordered episode list. */
    fun previousEpisodeIn(episodes: List<BaseItemDto>, current: BaseItemDto): BaseItemDto? {
        val idx = episodes.indexOfFirst { it.id == current.id }
        return if (idx > 0) episodes[idx - 1] else null
    }

    /** Finds the next episode after [current] in an ordered episode list. */
    fun nextEpisodeIn(episodes: List<BaseItemDto>, current: BaseItemDto): BaseItemDto? {
        val idx = episodes.indexOfFirst { it.id == current.id }
        return if (idx >= 0 && idx + 1 < episodes.size) episodes[idx + 1] else null
    }

    /** True when Up Next should trigger (either inside Outro/Credits segment or within lead window of end). */
    fun shouldShowUpNext(
        positionMs: Long,
        durationMs: Long,
        segments: List<MediaSegmentDto>,
        syncedPrefs: Map<String, String>,
        skipPrompts: List<SkipPrompt> = emptyList(),
    ): Boolean {
        val mode = syncedPrefs["nextPrompt"] ?: "credits"
        if (mode == "off" || durationMs <= 60_000L) return false
        if (mode == "credits") {
            val creditsStart = segments.firstOrNull { it.type.equals("Outro", ignoreCase = true) }?.startMs
                ?: skipPrompts.firstOrNull { it.type.equals("Outro", ignoreCase = true) }?.startMs
            if (creditsStart != null && positionMs >= creditsStart) return true
        }
        val leadSec = syncedPrefs["nextLead"]?.toLongOrNull() ?: 30L
        val remainingMs = durationMs - positionMs
        return remainingMs in 1L..(leadSec * 1000L)
    }

    /** Extracts external text subtitles from a MediaSourceDto and resolves absolute URLs. */
    fun externalSubtitles(client: JellyfinClient, streams: List<MediaStreamDto>): List<Triple<String, String, String?>> =
        streams.filter {
            it.type.equals("Subtitle", ignoreCase = true) &&
                (it.isExternal || it.deliveryMethod.equals("External", ignoreCase = true)) &&
                !it.deliveryUrl.isNullOrBlank()
        }.map { s ->
            val rawUrl = s.deliveryUrl!!
            val absUrl = if (rawUrl.startsWith("http://", ignoreCase = true) || rawUrl.startsWith("https://", ignoreCase = true)) {
                rawUrl
            } else {
                client.url(rawUrl)
            }
            val label = listOfNotNull(
                s.displayTitle?.takeIf { it.isNotBlank() } ?: s.title?.takeIf { it.isNotBlank() },
                s.language?.takeIf { it.isNotBlank() }?.uppercase(Locale.US),
                if (s.isForced) "Forced" else null,
                if (s.isHearingImpaired) "SDH" else null,
            ).distinct().joinToString(" · ").ifBlank { "External Subtitle" }
            Triple(absUrl, label, s.language)
        }

    fun formatTrackLabel(track: PlayerTrack): String {
        val parts = ArrayList<String>(4)
        track.title?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
        track.language?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.US)?.let { lang ->
            if (parts.none { it.equals(lang, ignoreCase = true) }) parts += lang
        }
        track.codec?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.US)?.let { parts += it }
        if (track.forced) parts += "Forced"
        if (track.hearingImpaired) parts += "SDH"
        if (track.external) parts += "External"
        return parts.joinToString(" · ").ifBlank { "Track ${track.id}" }
    }

    fun defaultStyle(fit: Fit, subtitleScale: Double): Style = Style(
        fit = fit,
        subtitles = SubtitleLook(
            scale = subtitleScale,
            bold = false,
            color = "#FFFFFFFF",
            outlineColor = "#FF000000",
            outlineSize = 2.5,
            shadowSize = 1.0,
            font = null,
            fontFile = null,
            backColor = "#00000000",
            box = false,
            forceStyle = false,
            position = 97.0,
            hdrBrightness = 80,
        ),
    )

    private fun segmentAction(type: String, syncedPrefs: Map<String, String>): String {
        val key = "segment$type"
        return syncedPrefs[key]?.lowercase(Locale.US)?.takeIf { it in setOf("ask", "skip", "none") } ?: "ask"
    }

    /** Mirrors official AIOStreams `exo-stats.ts` formatting for ExoPlayer / mpv `engine.stats()` JSON. */
    fun formatPlaybackStats(stats: kotlinx.serialization.json.JsonObject): List<Pair<String, String>> {
        fun str(k: String): String? =
            (stats[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        fun dbl(k: String): Double? =
            (stats[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()
        fun lng(k: String): Long? = dbl(k)?.toLong()
        fun intList(k: String): List<Int> =
            (stats[k] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() }
                .orEmpty()

        fun formatBytes(bytes: Double): String = when {
            bytes >= 1_000_000_000.0 -> String.format(Locale.US, "%.1f GB", bytes / 1_000_000_000.0)
            bytes >= 1_000_000.0 -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
            bytes >= 1_000.0 -> String.format(Locale.US, "%.0f KB", bytes / 1_000.0)
            else -> "${bytes.toLong()} B"
        }

        fun codec(mime: String?): String = when (mime) {
            "video/avc" -> "H.264"
            "video/hevc" -> "HEVC"
            "video/av01" -> "AV1"
            "video/x-vnd.on2.vp9" -> "VP9"
            "audio/mp4a-latm" -> "AAC"
            "audio/ac3" -> "AC-3"
            "audio/eac3" -> "E-AC-3"
            "audio/eac3-joc" -> "E-AC-3 Atmos"
            "audio/true-hd" -> "TrueHD"
            "audio/vnd.dts" -> "DTS"
            "audio/vnd.dts.hd" -> "DTS-HD"
            "audio/vnd.dts.uhd;profile=p2" -> "DTS:X"
            "audio/ac4" -> "AC-4"
            "audio/opus" -> "Opus"
            "audio/flac" -> "FLAC"
            "audio/raw" -> "PCM"
            null -> "?"
            else -> mime.substringAfter('/')
        }

        fun profileOf(codecs: String?): String? {
            if (codecs.isNullOrBlank()) return null
            val parts = codecs.split('.')
            val kind = parts.getOrNull(0).orEmpty()
            val a = parts.getOrNull(1).orEmpty()
            val b = parts.getOrNull(2).orEmpty()
            return when {
                kind in setOf("dvhe", "dvh1", "dav1", "dva1", "dvav") ->
                    "Dolby Vision profile ${a.toIntOrNull() ?: a}, level ${b.toIntOrNull() ?: b}"
                kind == "hvc1" || kind == "hev1" -> when (a.replace(Regex("^[A-C]"), "")) {
                    "1" -> "Main"
                    "2" -> "Main 10"
                    "3" -> "Main Still"
                    else -> null
                }
                kind == "avc1" || kind == "avc3" -> when (a.take(2).uppercase(Locale.US)) {
                    "42" -> "Baseline"
                    "4D" -> "Main"
                    "64" -> "High"
                    "6E" -> "High 10"
                    else -> null
                }
                else -> null
            }
        }

        fun rateSuffix(bits: Double?): String =
            if (bits != null && bits > 0.0) String.format(Locale.US, " · %.1f Mbps", bits / 1_000_000.0) else ""

        val rows = ArrayList<Pair<String, String>>(12)
        str("engine")?.let { eng ->
            rows += "Engine" to if (eng.equals("mpv", ignoreCase = true)) "mpv" else "ExoPlayer"
        }

        val videoMime = str("videoMime")
        if (videoMime != null) {
            val fps = dbl("frameRate")
            val profile = profileOf(str("dolbyVisionCodecs") ?: str("videoCodecs"))
            val vision = profile?.startsWith("Dolby") == true
            val profTag = if (profile != null && !vision) " $profile" else ""
            val fpsTag = if (fps != null && fps > 0.0) String.format(Locale.US, " %.3f fps", fps) else ""
            rows += "Video" to "${codec(videoMime)}$profTag ${lng("width") ?: "?"}×${lng("height") ?: "?"}$fpsTag${rateSuffix(dbl("videoBitrate"))}"

            val transfer = when (lng("colorTransfer")?.toInt()) {
                6 -> "HDR10 (PQ)"
                7 -> "HLG"
                else -> if (vision) null else "SDR"
            }
            val colour = listOfNotNull(
                if (vision) profile else null,
                transfer,
                if (lng("colorSpace")?.toInt() == 6) "BT.2020" else null,
            ).joinToString(" · ")
            if (colour.isNotEmpty()) rows += "Colour" to colour
            rows += "Decoder" to (str("videoDecoder") ?: "none")
            str("dolbyVisionRoute")?.let { rows += "Plays as" to it }
            str("upscaling")?.let { rows += "Upscaling" to it }
        }

        val hdrNames = intList("hdrTypes").mapNotNull {
            when (it) {
                1 -> "Dolby Vision"
                2 -> "HDR10"
                3 -> "HLG"
                4 -> "HDR10+"
                else -> null
            }
        }
        if (stats.containsKey("hdrTypes")) {
            rows += "Display" to if (hdrNames.isNotEmpty()) hdrNames.joinToString(", ") else "SDR"
        }

        val audioMime = str("audioMime")
        if (audioMime != null) {
            val hz = dbl("sampleRate")
            val hzTag = if (hz != null && hz > 0.0) " ${hz / 1000.0} kHz".replace(".0 kHz", " kHz") else ""
            rows += "Audio" to "${codec(audioMime)} ${lng("channels") ?: "?"} ch$hzTag${rateSuffix(dbl("audioBitrate"))}"
            rows += "Audio dec" to (str("audioDecoder") ?: "passthrough")
            val output = str("outputMime")
            val outCh = lng("outputChannels") ?: 0L
            val inCh = lng("channels") ?: 0L
            when {
                output == "audio/raw" -> {
                    val mix = if (inCh > outCh) ", mixed from $inCh" else ""
                    rows += "Output" to "PCM $outCh ch$mix"
                }
                output == "audio/ac3" && audioMime != output -> rows += "Output" to "AC-3 $outCh ch, re-encoded"
                output != null -> rows += "Output" to "${codec(output)} passthrough"
            }
        }

        dbl("bufferedMs")?.let { buf ->
            rows += "Buffered" to String.format(Locale.US, "%.1f s", buf / 1000.0)
        }

        val ahead = dbl("cacheAhead")
        if (ahead != null) {
            val behindMs = dbl("cacheBehindMs")
            val aheadMs = dbl("cacheAheadMs")
            val cacheBytes = dbl("cacheBytes")
            val cacheBudget = dbl("cacheBudget")
            val speed = dbl("linkSpeed") ?: 0.0
            val ratio = dbl("linkRatio")
            val parts = ArrayList<String>(4)
            if (behindMs != null) parts += "${kotlin.math.round(behindMs / 1000.0).toLong()} s behind"
            parts += if (aheadMs != null) "${kotlin.math.round(aheadMs / 1000.0).toLong()} s ahead" else "${formatBytes(ahead)} ahead"
            if (cacheBytes != null && cacheBudget != null) {
                parts += "${formatBytes(cacheBytes)} of ${formatBytes(cacheBudget)}"
            }
            if (speed > 0.0) {
                val ratioText = if (ratio != null && ratio > 0.0) String.format(Locale.US, " (%.1f×)", ratio) else ""
                parts += "link ${formatBytes(speed)}/s$ratioText"
            }
            rows += "Cache" to parts.joinToString(" · ")
        }

        val shown = lng("renderedFrames")
        if (shown != null) {
            rows += "Frames" to "$shown shown · ${lng("droppedFrames") ?: 0} dropped"
        }

        val javaHeap = dbl("javaHeap")
        val nativeHeap = dbl("nativeHeap")
        if (javaHeap != null && nativeHeap != null) {
            rows += "Memory" to "Java ${formatBytes(javaHeap)} · native ${formatBytes(nativeHeap)}"
        }

        return rows
    }

    private fun skipLabel(type: String): String = when (type.lowercase(Locale.US)) {
        "intro" -> "Skip Intro"
        "recap" -> "Skip Recap"
        "outro" -> "Skip Credits"
        "preview" -> "Skip Preview"
        "commercial" -> "Skip Ad"
        else -> "Skip"
    }
}
