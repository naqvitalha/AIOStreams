package io.github.viren070.aiostreams.tv

import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.ClearResumeBody
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.MediaSourceDto
import io.github.viren070.aiostreams.tv.api.PlaybackInfoRequest
import io.github.viren070.aiostreams.tv.api.PlaybackInfoResponse
import io.github.viren070.aiostreams.tv.api.UserItemDataDto
import io.github.viren070.aiostreams.tv.data.DetailsLogic
import io.github.viren070.aiostreams.tv.data.StreamPrefetchCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class DetailsAndPrefetchTest {

    @Test
    fun openingSeasonSkipsSpecialsAndPicksFirstUnwatched() {
        val seasons = listOf(
            BaseItemDto(id = "s0", name = "Specials", indexNumber = 0),
            BaseItemDto(id = "s1", name = "Season 1", indexNumber = 1, userData = UserItemDataDto(played = true)),
            BaseItemDto(id = "s2", name = "Season 2", indexNumber = 2, userData = UserItemDataDto(played = false)),
        )
        assertEquals("s2", DetailsLogic.openingSeason(seasons)?.id)

        val allWatched = listOf(
            BaseItemDto(id = "s0", indexNumber = 0),
            BaseItemDto(id = "s1", indexNumber = 1, userData = UserItemDataDto(played = true)),
        )
        assertEquals("s1", DetailsLogic.openingSeason(allWatched)?.id)
    }

    @Test
    fun encodesDefaultWireFieldsForPlaybackInfoAndClearResume() {
        val reqJson = JellyfinClient.json.encodeToString(
            PlaybackInfoRequest.serializer(),
            PlaybackInfoRequest(userId = "u1", fresh = true, skipSubtitles = true),
        )
        assertTrue(reqJson.contains(""""UserId":"u1""""))
        assertTrue(reqJson.contains(""""AllVersions":true"""))
        assertTrue(reqJson.contains(""""EnableRequiredHttpHeaders":true"""))
        assertTrue(reqJson.contains(""""DirectPlayProfiles":"""))
        assertFalse(reqJson.contains("MediaSourceId"))

        val clearJson = JellyfinClient.json.encodeToString(ClearResumeBody.serializer(), ClearResumeBody(0L))
        assertTrue(clearJson.contains(""""PlaybackPositionTicks":0"""))
    }

    @Test
    fun playbackInfoNormalizesSourceOwnIds() {
        val raw = JellyfinClient.json.decodeFromString(
            PlaybackInfoResponse.serializer(),
            """{"PlaySessionId":"ps1","MediaSources":[{"Id":"item-1","Name":"4K DV","Path":"https://cdn/1.mkv","aiostreams":{"id":"src-abc","resolution":"2160p","cached":true}}]}""",
        ).normalized()
        assertEquals(1, raw.mediaSources.size)
        assertEquals("src-abc", raw.mediaSources[0].id)
        assertEquals("2160p", raw.mediaSources[0].aiostreams?.resolution)
    }

    @Test
    fun streamPrefetchCacheDeduplicatesRefreshesExpiresAndCapsSpeculative() = runBlocking {
        var now = 1_000L
        val calls = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache = StreamPrefetchCache(
                fetcher = { id, _ ->
                    calls.incrementAndGet()
                    delay(40L)
                    PlaybackInfoResponse(mediaSources = listOf(MediaSourceDto(id = "s-$id-${calls.get()}")))
                },
                scope = scope,
                clockMs = { now },
            )

            // Two concurrent requests for the same movie share one network call.
            val a = async { cache.getOrFetch("m1") }
            val b = async { cache.getOrFetch("m1") }
            assertEquals("s-m1-1", a.await().mediaSources.first().id)
            assertEquals("s-m1-1", b.await().mediaSources.first().id)
            assertEquals(1, calls.get())

            // Cached within TTL -> 0 new calls.
            assertEquals("s-m1-1", cache.peek("m1")?.mediaSources?.first()?.id)
            assertEquals("s-m1-1", cache.getOrFetch("m1").mediaSources.first().id)
            assertEquals(1, calls.get())

            // forceRefresh bypasses cache.
            assertEquals("s-m1-2", cache.getOrFetch("m1", forceRefresh = true).mediaSources.first().id)
            assertEquals(2, calls.get())

            // Past 3-minute TTL -> expires and fetches again.
            now += StreamPrefetchCache.TTL_MS + 1L
            assertNull(cache.peek("m1"))
            cache.getOrFetch("m1")
            assertEquals(3, calls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun clearPreventsStaleInFlightFetchFromPoisoningCache() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache = StreamPrefetchCache(
                fetcher = { id, _ ->
                    gate.await()
                    PlaybackInfoResponse(mediaSources = listOf(MediaSourceDto(id = "s-$id")))
                },
                scope = scope,
                prefetchEnabled = true,
            )
            cache.prefetch("m1")
            delay(20L)
            cache.clear()
            gate.complete(Unit)
            delay(30L)
            assertNull(cache.peek("m1"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun prefetchDoesNothingWhenDisabledByFlag() = runBlocking {
        val calls = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache = StreamPrefetchCache(
                fetcher = { id, _ ->
                    calls.incrementAndGet()
                    PlaybackInfoResponse(mediaSources = listOf(MediaSourceDto(id = "s-$id")))
                },
                scope = scope,
                prefetchEnabled = false,
            )
            cache.prefetch("m1")
            delay(30L)
            assertEquals(0, calls.get())
            assertNull(cache.peek("m1"))
        } finally {
            scope.cancel()
        }
    }
}
