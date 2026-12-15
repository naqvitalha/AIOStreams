package io.github.viren070.aiostreams.tv

import io.github.viren070.aiostreams.playback.PlayerChapter
import io.github.viren070.aiostreams.playback.PlayerTrack
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.MediaSegmentDto
import io.github.viren070.aiostreams.tv.api.MediaStreamDto
import io.github.viren070.aiostreams.tv.data.PlayerLogic
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerHudTest {

    private val client = JellyfinClient(
        http = OkHttpClient(),
        base = "https://stream.example.com",
        deviceId = "d1",
        deviceName = "FireTV",
        clientVersion = "1.0.0",
        token = "t1",
    )

    @Test
    fun skipPromptsRespectServerSegmentsChaptersFallbackAndSyncedPrefs() {
        val segs = listOf(
            MediaSegmentDto(id = "s1", type = "Intro", startTicks = 10_000L * 10_000L, endTicks = 90_000L * 10_000L),
            MediaSegmentDto(id = "s2", type = "Recap", startTicks = 0L, endTicks = 10_000L * 10_000L),
            MediaSegmentDto(id = "s3", type = "Outro", startTicks = 2_400_000L * 10_000L, endTicks = 2_520_000L * 10_000L),
        )
        val prefs = mapOf("segmentIntro" to "skip", "segmentRecap" to "none", "segmentOutro" to "ask")
        val prompts = PlayerLogic.buildSkipPrompts(segs, emptyList(), 2_520_000L, prefs)
        assertEquals(2, prompts.size)
        assertEquals("Skip Intro", prompts[0].label)
        assertTrue(prompts[0].autoSkip)
        assertEquals("Skip Credits", prompts[1].label)
        assertFalse(prompts[1].autoSkip)

        assertEquals("Intro", PlayerLogic.activeSkipAt(prompts, 45_000L)?.type)
        assertNull(PlayerLogic.activeSkipAt(prompts, 95_000L))

        // Chapter fallback when server sends no segments
        val chapters = listOf(
            PlayerChapter("Opening Credits", 0.0),
            PlayerChapter("Act 1", 85_000.0),
            PlayerChapter("End Credits", 2_400_000.0),
        )
        val fromCh = PlayerLogic.buildSkipPrompts(emptyList(), chapters, 2_520_000L, emptyMap())
        assertEquals(listOf("Intro", "Outro"), fromCh.map { it.type })
    }

    @Test
    fun seekAccelerationScalesWithRapidTaps() {
        assertEquals(10_000L, PlayerLogic.acceleratedSeekStepMs(1))
        assertEquals(10_000L, PlayerLogic.acceleratedSeekStepMs(3))
        assertEquals(30_000L, PlayerLogic.acceleratedSeekStepMs(4))
        assertEquals(60_000L, PlayerLogic.acceleratedSeekStepMs(8))
    }

    @Test
    fun upNextTriggersOnCreditsOrLeadWindowAndRespectsOff() {
        val credits = listOf(
            MediaSegmentDto(id = "o1", type = "Outro", startTicks = 2_400_000L * 10_000L, endTicks = 2_520_000L * 10_000L),
        )
        assertFalse(PlayerLogic.shouldShowUpNext(2_000_000L, 2_520_000L, credits, emptyMap()))
        assertTrue(PlayerLogic.shouldShowUpNext(2_410_000L, 2_520_000L, credits, emptyMap()))
        assertFalse(PlayerLogic.shouldShowUpNext(2_500_000L, 2_520_000L, credits, mapOf("nextPrompt" to "off")))
        // Without credits segment, triggers inside lead window (30s default)
        assertTrue(PlayerLogic.shouldShowUpNext(2_495_000L, 2_520_000L, emptyList(), emptyMap()))
        assertFalse(PlayerLogic.shouldShowUpNext(2_450_000L, 2_520_000L, emptyList(), emptyMap()))
    }

    @Test
    fun nextEpisodeAndExternalSubtitlesAndTrackFormatting() {
        val eps = listOf(
            BaseItemDto(id = "e1", name = "Pilot"),
            BaseItemDto(id = "e2", name = "Second"),
        )
        assertEquals("e2", PlayerLogic.nextEpisodeIn(eps, eps[0])?.id)
        assertNull(PlayerLogic.nextEpisodeIn(eps, eps[1]))

        val streams = listOf(
            MediaStreamDto(type = "Subtitle", deliveryMethod = "External", deliveryUrl = "/Videos/1/Subtitles/3/Stream.srt", language = "eng", displayTitle = "English", isHearingImpaired = true),
            MediaStreamDto(type = "Subtitle", deliveryMethod = "Embed", deliveryUrl = null, language = "eng"),
        )
        val ext = PlayerLogic.externalSubtitles(client, streams)
        assertEquals(1, ext.size)
        assertEquals("https://stream.example.com/Videos/1/Subtitles/3/Stream.srt", ext[0].first)
        assertTrue(ext[0].second.contains("SDH"))

        val trackLabel = PlayerLogic.formatTrackLabel(
            PlayerTrack(id = "1", type = "audio", title = "English", language = "eng", codec = "eac3"),
        )
        assertEquals("English · ENG · EAC3", trackLabel)
    }

    @Test
    fun endsAtFormatsNonEmptyOnlyWhenTimeRemainsAndScalesBySpeed() {
        val base = 1_700_000_000_000L
        val normal = PlayerLogic.formatEndsAt(base, 0L, 3_600_000L, 1.0, is24Hour = true)
        val fast = PlayerLogic.formatEndsAt(base, 0L, 3_600_000L, 2.0, is24Hour = true)
        assertTrue(normal.startsWith("Ends at "))
        assertTrue(fast.startsWith("Ends at "))
        assertFalse(normal == fast)
        assertEquals("", PlayerLogic.formatEndsAt(base, 600_000L, 600_000L, 1.0, is24Hour = true))
    }

    @Test
    fun chapterBoundsAndChapterDerivedUpNext() {
        val chapters = listOf(
            PlayerChapter("Intro", 0.0),
            PlayerChapter("Too Short", 1_000.0),
            PlayerChapter("Recap", 5_000.0),
            PlayerChapter("Main", 65_000.0),
            PlayerChapter("Outro", 2_400_000.0),
        )
        val prompts = PlayerLogic.buildSkipPrompts(emptyList(), chapters, 2_500_000L, emptyMap())
        assertEquals(listOf("Recap", "Outro"), prompts.map { it.type })
        assertTrue(PlayerLogic.shouldShowUpNext(2_410_000L, 2_500_000L, emptyList(), emptyMap(), prompts))
        assertFalse(PlayerLogic.shouldShowUpNext(30_000L, 50_000L, emptyList(), emptyMap(), prompts))
    }

    @Test
    fun formatPlaybackStatsFormatsVideoHdrAudioAndFrames() {
        val raw = kotlinx.serialization.json.buildJsonObject {
            put("engine", kotlinx.serialization.json.JsonPrimitive("exoplayer"))
            put("width", kotlinx.serialization.json.JsonPrimitive(3840))
            put("height", kotlinx.serialization.json.JsonPrimitive(2160))
            put("frameRate", kotlinx.serialization.json.JsonPrimitive(23.976))
            put("videoMime", kotlinx.serialization.json.JsonPrimitive("video/hevc"))
            put("dolbyVisionRoute", kotlinx.serialization.json.JsonPrimitive("P7 -> P8.1"))
            put("audioMime", kotlinx.serialization.json.JsonPrimitive("audio/eac3-joc"))
            put("channels", kotlinx.serialization.json.JsonPrimitive(6))
            put("sampleRate", kotlinx.serialization.json.JsonPrimitive(48000))
            put("outputMime", kotlinx.serialization.json.JsonPrimitive("audio/eac3-joc"))
            put("outputChannels", kotlinx.serialization.json.JsonPrimitive(6))
            put("renderedFrames", kotlinx.serialization.json.JsonPrimitive(1200))
            put("droppedFrames", kotlinx.serialization.json.JsonPrimitive(0))
            put("bufferedMs", kotlinx.serialization.json.JsonPrimitive(15_400))
        }
        val map = PlayerLogic.formatPlaybackStats(raw).toMap()
        assertEquals("ExoPlayer", map["Engine"])
        assertEquals("3840×2160 · 23.98 fps · HEVC", map["Video"])
        assertEquals("Dolby Vision (P7 -> P8.1)", map["Color / HDR"])
        assertEquals("E-AC3 Atmos · 6ch · 48 kHz", map["Audio"])
        assertEquals("E-AC3 Atmos (Passthrough) · 6ch", map["Output"])
        assertEquals("1200 rendered · 0 dropped", map["Frames"])
        assertEquals("15.4s ahead", map["Buffer"])
    }
}
