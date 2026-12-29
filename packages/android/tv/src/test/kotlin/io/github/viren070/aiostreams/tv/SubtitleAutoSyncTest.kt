package io.github.viren070.aiostreams.tv

import io.github.viren070.aiostreams.playback.PlayerTrack
import io.github.viren070.aiostreams.tv.data.SubtitleAutoSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SubtitleAutoSyncTest {

    private fun syntheticDialogue(count: Int, shiftMs: Double = 0.0, scale: Double = 1.0): List<SubtitleAutoSync.Span> {
        // Non-periodic speech cadence (seeded PRNG) so alignment has a unique peak.
        val rng = java.util.Random(42L)
        var t = 15_000.0
        return List(count) {
            val dur = 900.0 + rng.nextInt(3_200)
            val gap = 400.0 + rng.nextInt(6_500)
            val start = (t + shiftMs) * scale
            val end = (t + dur + shiftMs) * scale
            t += dur + gap
            SubtitleAutoSync.Span(start, end)
        }
    }

    @Test
    fun parsesSrtVttAndAssSpans() {
        val srt = """
            1
            00:00:01,500 --> 00:00:03,250
            Hello world

            2
            00:01:02,000 --> 00:01:05,000
            Second line
        """.trimIndent()
        val srtSpans = SubtitleAutoSync.parseSubtitleSpans(srt)
        assertEquals(2, srtSpans.size)
        assertEquals(1500.0, srtSpans[0].startMs, 0.1)
        assertEquals(65000.0, srtSpans[1].endMs, 0.1)

        val ass = """
            [Script Info]
            Title: Test
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:02.50,0:00:05.00,Default,,0,0,0,,{\i1}Line one{\i0}
        """.trimIndent()
        val assSpans = SubtitleAutoSync.parseSubtitleSpans(ass)
        assertEquals(1, assSpans.size)
        assertEquals(2500.0, assSpans[0].startMs, 0.1)
        assertEquals(5000.0, assSpans[0].endMs, 0.1)
    }

    @Test
    fun alignsConstantShiftAndLargeShift() {
        val ref = syntheticDialogue(60)
        val targetSmall = syntheticDialogue(80, shiftMs = -3_500.0)
        val small = SubtitleAutoSync.alignSubtitles(ref, targetSmall)
        assertNotNull(small)
        assertTrue(small!!.confident)
        assertEquals(1.0, small.ratio, 0.0001)
        assertTrue("expected ~+3500ms, got ${small.delayMs}", abs(small.delayMs - 3_500L) <= 40L)

        val targetLarge = syntheticDialogue(80, shiftMs = 42_000.0)
        val large = SubtitleAutoSync.alignSubtitles(ref, targetLarge)
        assertNotNull(large)
        assertTrue(large!!.confident)
        assertTrue("expected ~-42000ms, got ${large.delayMs}", abs(large.delayMs - (-42_000L)) <= 40L)
    }

    @Test
    fun detectsPalVsFilmRatioAndRetimesSrt() {
        val film = 24000.0 / 1001.0
        val palRatio = 25.0 / film
        val ref = syntheticDialogue(65)
        // Target was authored for 25fps (runs faster -> timestamps are smaller by film/25)
        val target = syntheticDialogue(80, scale = film / 25.0)
        val aligned = SubtitleAutoSync.alignSubtitles(ref, target)
        assertNotNull(aligned)
        assertTrue(aligned!!.confident)
        assertEquals(palRatio, aligned.ratio, 0.0001)

        val retimed = SubtitleAutoSync.retimeSubtitle("1\n00:01:00,000 --> 00:01:02,000\nHi", 1.0427)
        assertTrue(retimed.contains("00:01:02,562 --> 00:01:04,647"))
    }

    @Test
    fun picksBestEmbeddedReferenceTrack() {
        val tracks = listOf(
            PlayerTrack(id = "1", type = "subtitle", language = "eng", codec = "subrip", forced = true),
            PlayerTrack(id = "2", type = "subtitle", language = "spa", codec = "subrip"),
            PlayerTrack(id = "3", type = "subtitle", language = "eng", codec = "hdmv_pgs_subtitle"),
            PlayerTrack(id = "4", type = "subtitle", language = "eng", codec = "subrip", external = true),
            PlayerTrack(id = "5", type = "subtitle", language = "eng", codec = "subrip"),
        )
        assertEquals("5", SubtitleAutoSync.referenceTrack(tracks, "en")?.id)
        assertEquals("2", SubtitleAutoSync.referenceTrack(tracks.filterNot { it.id == "5" }, "es")?.id)

        // With an index, same-language PGS track beats other-language text track.
        val indexed = mapOf(
            "2" to syntheticDialogue(40),
            "3" to syntheticDialogue(40),
        )
        assertEquals("3", SubtitleAutoSync.referenceTrack(tracks.filterNot { it.id == "5" }, "en", indexed)?.id)
    }

    @Test
    fun parsesNativeSubtitleTimelineIndexJson() {
        val json = """{"tracks":[{"lines":[[1000,2500],[4000,6000]]},{"lines":[]}]}"""
        val parsed = SubtitleAutoSync.parseIndexLines(json)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.size)
        assertEquals(2, parsed[0].size)
        assertEquals(1000.0, parsed[0][0].startMs, 0.1)
        assertEquals(6000.0, parsed[0][1].endMs, 0.1)
        assertTrue(parsed[1].isEmpty())
    }
}
