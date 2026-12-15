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

    /** Formats ExoPlayer / mpv `engine.stats()` JSON into clean label-value rows for the TV stats card. */
    fun formatPlaybackStats(stats: kotlinx.serialization.json.JsonObject): List<Pair<String, String>> {
        fun str(k: String): String? =
            (stats[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        fun dbl(k: String): Double? =
            (stats[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()
        fun lng(k: String): Long? = dbl(k)?.toLong()
        fun shortMime(mime: String?): String? = mime?.substringAfter('/')?.uppercase(Locale.US)?.let {
            when (it) {
                "HEVC" -> "HEVC"
                "AVC" -> "H.264"
                "AV01" -> "AV1"
                "DOLBY-VISION" -> "Dolby Vision"
                "EAC3" -> "E-AC3"
                "EAC3-JOC" -> "E-AC3 Atmos"
                "AC3" -> "AC3"
                "TRUE-HD" -> "TrueHD"
                "VND.DTS" -> "DTS"
                "VND.DTS.HD" -> "DTS-HD"
                "RAW" -> "PCM"
                else -> it
            }
        }

        val rows = ArrayList<Pair<String, String>>(9)
        str("engine")?.let { eng ->
            rows += "Engine" to if (eng.equals("mpv", ignoreCase = true)) "mpv" else "ExoPlayer"
        }

        val w = lng("width")
        val h = lng("height")
        val fps = dbl("frameRate")?.takeIf { it > 0.0 }
        val vCodec = shortMime(str("videoMime"))
        val vBitrate = lng("videoBitrate")?.takeIf { it > 0L }
        val videoParts = listOfNotNull(
            if (w != null && h != null && w > 0 && h > 0) "${w}×${h}" else null,
            fps?.let { String.format(Locale.US, "%.2f fps", it).replace(".00 fps", " fps") },
            vCodec,
            vBitrate?.let { String.format(Locale.US, "%.1f Mbps", it / 1_000_000.0) },
        )
        if (videoParts.isNotEmpty()) rows += "Video" to videoParts.joinToString(" · ")

        val dvRoute = str("dolbyVisionRoute")
        val dvCodecs = str("dolbyVisionCodecs")
        val transfer = lng("colorTransfer")?.toInt()
        val space = lng("colorSpace")?.toInt()
        val hdrText = when {
            dvRoute != null -> "Dolby Vision ($dvRoute)"
            dvCodecs != null -> "Dolby Vision ($dvCodecs)"
            transfer == 6 -> if (space == 6) "HDR10 · BT.2020" else "HDR10 (PQ)"
            transfer == 7 -> if (space == 6) "HLG · BT.2020" else "HLG"
            space == 6 -> "BT.2020"
            transfer != null && transfer > 0 -> "SDR"
            else -> null
        }
        if (hdrText != null) rows += "Color / HDR" to hdrText

        str("videoDecoder")?.let { dec -> rows += "Decoder" to dec }

        val aCodec = shortMime(str("audioMime"))
        val ch = lng("channels")?.takeIf { it > 0L }
        val sr = lng("sampleRate")?.takeIf { it > 0L }
        val audioParts = listOfNotNull(
            aCodec,
            ch?.let { "${it}ch" },
            sr?.let { "${it / 1000} kHz" },
        )
        if (audioParts.isNotEmpty()) rows += "Audio" to audioParts.joinToString(" · ")

        val outMime = shortMime(str("outputMime"))
        val outCh = lng("outputChannels")?.takeIf { it > 0L }
        if (outMime != null) {
            val mode = if (outMime == "PCM") "Decode" else "Passthrough"
            val chText = outCh?.let { " · ${it}ch" }.orEmpty()
            rows += "Output" to "$outMime ($mode)$chText"
        }

        val rendered = lng("renderedFrames")
        val dropped = lng("droppedFrames")
        if (rendered != null || dropped != null) {
            rows += "Frames" to "${rendered ?: 0} rendered · ${dropped ?: 0} dropped"
        }

        val bufMs = lng("bufferedMs")
        if (bufMs != null && bufMs >= 0L) {
            rows += "Buffer" to String.format(Locale.US, "%.1fs ahead", bufMs / 1000.0)
        }

        val linkSpeedBps = dbl("linkSpeed")
        if (linkSpeedBps != null && linkSpeedBps > 0.0) {
            val mbps = (linkSpeedBps * 8.0) / 1_000_000.0
            val mbs = linkSpeedBps / (1024.0 * 1024.0)
            rows += "Download" to String.format(Locale.US, "%.1f Mbps (%.1f MB/s)", mbps, mbs)
        }

        val javaMb = lng("javaHeap")?.let { it / (1024L * 1024L) }
        val nativeMb = lng("nativeHeap")?.let { it / (1024L * 1024L) }
        if (javaMb != null && nativeMb != null) {
            rows += "Memory" to "Java ${javaMb} MB · Native ${nativeMb} MB"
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
