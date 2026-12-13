package io.github.viren070.aiostreams.tv

import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.MediaSourceDto
import io.github.viren070.aiostreams.tv.api.PlaybackInfoResponse
import io.github.viren070.aiostreams.tv.api.PlaybackReportBody
import io.github.viren070.aiostreams.tv.api.SourceAiostreamsExt
import io.github.viren070.aiostreams.tv.data.ApiCache
import io.github.viren070.aiostreams.tv.data.LastVersion
import io.github.viren070.aiostreams.tv.data.PlaybackPositionSnapshot
import io.github.viren070.aiostreams.tv.data.PlaybackReporter
import io.github.viren070.aiostreams.tv.data.StreamListRow
import io.github.viren070.aiostreams.tv.data.StreamSelection
import io.github.viren070.aiostreams.tv.ui.picker.StreamPickerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StreamAndPlaybackTest {

    private val client = JellyfinClient(
        http = OkHttpClient(),
        base = "https://stream.example.com",
        deviceId = "dev1",
        deviceName = "FireTV",
        clientVersion = "1.0.0",
        token = "tok123",
    )

    @Test
    fun directUrlUsesHttpPathUnlessServerStreamsItselfAndEncodesItemId() {
        val direct = MediaSourceDto(id = "src1", path = "https://cdn.example.net/movie.mkv")
        assertEquals(
            "https://cdn.example.net/movie.mkv",
            StreamSelection.directUrl(client, "tt12345", direct, streamsItself = false),
        )

        val viaServer = StreamSelection.directUrl(client, "tt 123/45", direct, streamsItself = true)
        assertTrue(viaServer.startsWith("https://stream.example.com/Videos/tt%20123%2F45/stream?"))
        assertTrue(viaServer.contains("static=true"))
        assertTrue(viaServer.contains("MediaSourceId=src1"))
        assertTrue(viaServer.contains("ApiKey=tok123"))

        val localFile = MediaSourceDto(id = "src2", path = "/media/movies/dune.mkv")
        val localResolved = StreamSelection.directUrl(client, "item42", localFile, streamsItself = false)
        assertTrue(localResolved.contains("/Videos/item42/stream?"))
        assertTrue(localResolved.contains("MediaSourceId=src2"))
    }

    @Test
    fun mediaSourceWithOwnIdNormalizesFirstSource() {
        val raw = PlaybackInfoResponse(
            mediaSources = listOf(
                MediaSourceDto(id = "item-id", aiostreams = SourceAiostreamsExt(id = "real-src-1")),
                MediaSourceDto(id = "src-2"),
            ),
        )
        val norm = raw.normalized()
        assertEquals(listOf("real-src-1", "src-2"), norm.mediaSources.map { it.id })
    }

    @Test
    fun requiredHeadersDropsUnsafeTrailingBackslash() {
        val src = MediaSourceDto(
            id = "s1",
            requiredHttpHeaders = mapOf(
                "Referer" to "https://ok.example.com/",
                "Bad" to "ends-with-slash\\",
                "" to "empty-name",
            ),
        )
        assertEquals(mapOf("Referer" to "https://ok.example.com/"), StreamSelection.requiredHeaders(src))
    }

    @Test
    fun findVersionMatchesIdFirstThenReleaseAndService() {
        val a = MediaSourceDto(id = "v1", aiostreams = SourceAiostreamsExt(release = "Movie.2025.2160p", service = "RD"))
        val b = MediaSourceDto(id = "v2", aiostreams = SourceAiostreamsExt(release = "Movie.2025.1080p", service = "RD"))
        val c = MediaSourceDto(id = "v3", aiostreams = SourceAiostreamsExt(release = "Movie.2025.2160p", service = "AD"))

        assertEquals("v2", StreamSelection.findVersion(listOf(a, b, c), LastVersion("v2"))?.id)
        assertEquals("v1", StreamSelection.findVersion(listOf(a, b, c), LastVersion("expired-id", "Movie.2025.2160p", "RD"))?.id)
        assertEquals("v3", StreamSelection.findVersion(listOf(a, b, c), LastVersion("expired-id", "Movie.2025.2160p", "AD"))?.id)
        assertNull(StreamSelection.findVersion(listOf(a, b, c), LastVersion("", "Other", "RD")))
    }

    @Test
    fun failoverWalksSubsequentUnfailedSources() {
        val sources = listOf(
            MediaSourceDto(id = "s1"),
            MediaSourceDto(id = "s2"),
            MediaSourceDto(id = "s3"),
        )
        assertEquals("s2", StreamSelection.nextFailoverVersion(sources, sources[0], setOf("s1"))?.id)
        assertEquals("s3", StreamSelection.nextFailoverVersion(sources, sources[0], setOf("s1", "s2"))?.id)
        assertNull(StreamSelection.nextFailoverVersion(sources, sources[2], setOf("s3")))
    }

    @Test
    fun buildDisplayRowsInterleavesNoticesWhenUnfilteredAndHidesWhenFiltered() {
        val nBefore = MediaSourceDto(id = "n0", type = "Placeholder", aiostreams = SourceAiostreamsExt(name = "Top Notice", index = 0))
        val s1 = MediaSourceDto(id = "s1", aiostreams = SourceAiostreamsExt(name = "4K Remux", index = 1))
        val nMid = MediaSourceDto(id = "n1", type = "Placeholder", aiostreams = SourceAiostreamsExt(name = "Addon Err", type = "error", index = 2))
        val s2 = MediaSourceDto(id = "s2", aiostreams = SourceAiostreamsExt(name = "1080p WEB-DL", index = 3))
        val info = PlaybackInfoResponse(mediaSources = listOf(nBefore, s1, nMid, s2))

        val playable = StreamSelection.playableSources(info)
        assertEquals(listOf("s1", "s2"), playable.map { it.id })

        val unfiltered = StreamSelection.buildDisplayRows(info, playable, filtered = false, playingSourceId = "s2")
        assertEquals(4, unfiltered.size)
        assertTrue(unfiltered[0] is StreamListRow.Notice)
        assertEquals("s1", (unfiltered[1] as StreamListRow.Playable).source.id)
        assertTrue((unfiltered[2] as StreamListRow.Notice).isError)
        assertTrue((unfiltered[3] as StreamListRow.Playable).isPlaying)

        val filtered = StreamSelection.buildDisplayRows(info, listOf(s1), filtered = true, playingSourceId = null)
        assertEquals(1, filtered.size)
        assertEquals("s1", (filtered[0] as StreamListRow.Playable).source.id)
    }

    @Test
    fun quickFiltersSupportSyncedJsonWordsRegexEdgeCasesAndFields() {
        val raw = """
            {"links":[],"filters":[
              {"name":"4K DV","query":"/^(?i)2160p$/","fields":["resolution"]},
              {"name":"Atmos","query":"atmos cached"}
            ]}
        """.trimIndent()
        val parsed = StreamSelection.parseSyncedQuickFilters(raw)
        assertEquals(2, parsed.size)

        val bareArray = """[{"name":"1080","query":"1080p"}]"""
        assertEquals(1, StreamSelection.parseSyncedQuickFilters(bareArray).size)
        assertEquals(0, StreamSelection.parseSyncedQuickFilters("{not-json").size)
        assertNull(StreamSelection.compileQuery("/[bad/"))
        assertNull(StreamSelection.compileQuery("/(?i)/"))

        val s1 = MediaSourceDto(
            id = "s1",
            aiostreams = SourceAiostreamsExt(
                name = "Dune",
                resolution = "2160p",
                cached = true,
                audioTags = listOf("Atmos"),
            ),
        )
        val s2 = MediaSourceDto(
            id = "s2",
            aiostreams = SourceAiostreamsExt(
                name = "Dune 2160p fake in title",
                resolution = "1080p",
                cached = false,
            ),
        )
        val texts = listOf(s1, s2).associate { it.id to StreamSelection.versionSearchText(it) }
        val compiled = StreamSelection.compileQuickFilters(raw, listOf(s1, s2), texts)
        assertEquals(1, compiled[0].matchCount)
        assertTrue(compiled[0].matcher(texts["s1"]!!))
        assertFalse(compiled[0].matcher(texts["s2"]!!))
        assertEquals(1, compiled[1].matchCount)
    }

    @Test
    fun badgesAndByteAndClockFormatting() {
        val src = MediaSourceDto(
            id = "s1",
            size = 10L * 1024L * 1024L * 1024L,
            aiostreams = SourceAiostreamsExt(
                resolution = "2160p",
                quality = "REMUX",
                cached = true,
                visualTags = listOf("DV", "HDR10"),
                audioTags = listOf("Atmos", "atmos"),
                addon = "Torrentio",
            ),
        )
        val badges = StreamSelection.buildBadges(src)
        assertEquals(listOf("2160p", "REMUX", "Cached", "DV", "HDR10", "Atmos", "10.0 GB", "Torrentio"), badges)
        assertEquals("", StreamSelection.formatBytes(0L))
        assertEquals("512 MB", StreamSelection.formatBytes(512L * 1024L * 1024L))
        assertEquals("1:05:09", StreamPickerView.formatClock(3_909_000L))
        assertEquals("4:05", StreamPickerView.formatClock(245_000L))
    }

    @Test
    fun shouldAutoPlayRespectsForcePickerAndRememberedResume() {
        val last = LastVersion("v1")
        assertFalse(StreamSelection.shouldAutoPlay(autoPlayFirst = true, startMs = 60_000L, remembered = last, forcePicker = true))
        assertTrue(StreamSelection.shouldAutoPlay(autoPlayFirst = true, startMs = 0L, remembered = null, forcePicker = false))
        assertTrue(StreamSelection.shouldAutoPlay(autoPlayFirst = false, startMs = 60_000L, remembered = last, forcePicker = false))
        assertFalse(StreamSelection.shouldAutoPlay(autoPlayFirst = false, startMs = 0L, remembered = last, forcePicker = false))
    }

    @Test
    fun playbackReporterFormatsTicksGuardsNaNAndSupportsLive() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var snapshot = PlaybackPositionSnapshot(positionMs = 12_500.0, durationMs = 120_000.0, paused = false)
        val reporter = PlaybackReporter(
            client = client,
            userId = "u1",
            itemId = "m1",
            mediaSourceId = "src1",
            playSessionId = "ps1",
            live = false,
            scope = scope,
            stopScope = scope,
            pendingStore = null,
            positionProvider = { snapshot },
        )

        val mid = reporter.buildBody("TimeUpdate")
        assertEquals(125_000_000L, mid.positionTicks)
        assertEquals(1_200_000_000L, mid.runTimeTicks)
        assertEquals("DirectPlay", mid.playMethod)
        assertEquals("TimeUpdate", mid.eventName)

        val encoded = JellyfinClient.json.encodeToString(PlaybackReportBody.serializer(), mid)
        assertTrue(encoded.contains("\"PlayMethod\":\"DirectPlay\""))
        assertTrue(encoded.contains("\"CanSeek\":true"))

        snapshot = PlaybackPositionSnapshot(positionMs = Double.NaN, durationMs = 120_000.0, paused = true)
        assertEquals(0L, reporter.buildBody(null).positionTicks)

        reporter.markFinished()
        val end = reporter.buildBody(null)
        assertEquals(1_200_000_000L, end.positionTicks)

        assertTrue(PlaybackReporter.formatUtcIso(0L).startsWith("1970-01-01T00:00:00"))
    }

    @Test
    fun apiCachePersistsToDiskAndReloadsAfterMemoryEviction() = runBlocking {
        val tempDir: File = Files.createTempDirectory("tv_api_cache_test").toFile()
        try {
            val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val cache = ApiCache(tempDir, ioScope)
            val sample = BaseItemDto(id = "tt1", name = "Dune: Part Two", type = "Movie", productionYear = 2024)
            cache.write("https://srv|u1", "item:tt1", BaseItemDto.serializer(), sample)
            delay(30L)
            cache.evictMemory()
            val reloaded = cache.read("https://srv|u1", "item:tt1", BaseItemDto.serializer())
            assertEquals(sample, reloaded)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun playbackInfoDeserializesStringSeMatchedAndRegexMatched() {
        val raw = """
            {
              "PlaySessionId": "ps-1",
              "MediaSources": [
                {
                  "Id": "item-1",
                  "Name": "4K Remux",
                  "Path": "https://cdn.example/video.mkv",
                  "aiostreams": {
                    "id": "ms-own-1",
                    "name": "RD ⚡ 4K",
                    "description": "HDR10+",
                    "addon": "Torrentio",
                    "seMatched": "4K HDR",
                    "rseMatched": ["tier1"],
                    "regexMatched": "Remux",
                    "rankedRegexMatched": ["r1"],
                    "seadex": "best",
                    "visualTags": ["DV", "HDR10"],
                    "audioTags": ["Atmos"],
                    "audioChannels": ["7.1"],
                    "languages": ["English"]
                  }
                }
              ]
            }
        """.trimIndent()
        val parsed = JellyfinClient.json.decodeFromString(PlaybackInfoResponse.serializer(), raw).normalized()
        assertEquals(1, parsed.mediaSources.size)
        val src = parsed.mediaSources[0]
        assertEquals("ms-own-1", src.id)
        assertEquals("4K HDR", src.aiostreams?.seMatched)
        assertEquals("Remux", src.aiostreams?.regexMatched)
        val text = StreamSelection.versionSearchText(src)
        assertTrue(text.fields["seMatched"]?.contains("4K HDR") == true)
        assertTrue(text.fields["regexMatched"]?.contains("Remux") == true)
    }
}
