package io.github.viren070.aiostreams.tv

import io.github.viren070.aiostreams.tv.api.ArtworkUrls
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.ItemAiostreamsExt
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.UserItemDataDto
import io.github.viren070.aiostreams.tv.data.HomeRowLogic
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeLogicTest {

    @Test
    fun mergesResumeAndNextUpDeduplicatingSeriesAndSortingNewestFirst() {
        val resumeMovie = BaseItemDto(
            id = "m1",
            name = "Dune",
            type = "Movie",
            userData = UserItemDataDto(lastPlayedDate = "2026-12-10T10:00:00Z"),
        )
        val resumeEp = BaseItemDto(
            id = "e1",
            name = "Ep 1",
            type = "Episode",
            seriesId = "s1",
            userData = UserItemDataDto(lastPlayedDate = "2026-12-12T10:00:00Z"),
        )
        // Same series as resumeEp -> must be dropped so the series isn't shown twice.
        val dupNextUp = BaseItemDto(
            id = "e2",
            name = "Ep 2",
            type = "Episode",
            seriesId = "s1",
            aiostreams = ItemAiostreamsExt(showWatchedAt = "2026-12-12T11:00:00Z"),
        )
        val newerNextUp = BaseItemDto(
            id = "e3",
            name = "Ep 3",
            type = "Episode",
            seriesId = "s2",
            aiostreams = ItemAiostreamsExt(showWatchedAt = "2026-12-11T10:00:00Z"),
            premiereDate = "2026-12-12T12:00:00Z",
        )

        val merged = HomeRowLogic.mergeContinueAndNextUp(
            resume = listOf(resumeMovie, resumeEp),
            nextUp = listOf(dupNextUp, newerNextUp),
            nowMs = HomeRowLogic.parseIsoMs("2026-12-13T00:00:00Z"),
        )
        assertEquals(listOf("e3", "e1", "m1"), merged.map { it.id })
    }

    @Test
    fun filtersLibrariesAndMapsCollectionTypes() {
        val views = listOf(
            BaseItemDto(id = "1", name = "Movies", collectionType = "movies"),
            BaseItemDto(id = "2", name = "Live TV", collectionType = "livetv"),
            BaseItemDto(id = "3", name = "GenreOnly", collectionType = "tvshows", aiostreams = ItemAiostreamsExt(genreRequired = true)),
            BaseItemDto(id = "4", name = "Music", collectionType = "music"),
        )
        val shown = HomeRowLogic.shownLibraries(views, genreRequiredFeature = true)
        assertEquals(listOf("1"), shown.map { it.id })
        assertEquals("Movie", HomeRowLogic.libraryTypes(views[0]))
        assertEquals("Series", HomeRowLogic.libraryTypes(views[2]))
    }

    @Test
    fun parsesUtcOffsetAndDateOnlyIsoTimestamps() {
        val utc = HomeRowLogic.parseIsoMs("2026-12-12T10:00:00Z")
        val offset = HomeRowLogic.parseIsoMs("2026-12-12T12:00:00+02:00")
        val dateOnly = HomeRowLogic.parseIsoMs("2026-12-12")
        assertEquals(utc, offset)
        assertTrue(dateOnly > 0L && dateOnly < utc)
    }

    @Test
    fun buildsSizeCappedArtworkUrls() {
        val client = JellyfinClient(OkHttpClient(), "https://aio.example.com/jellyfin", "d", "FireTV", "1.0")
        val movie = BaseItemDto(
            id = "mov1",
            name = "Arrival",
            type = "Movie",
            imageTags = mapOf("Primary" to "p1", "Logo" to "l1"),
            backdropImageTags = listOf("b1"),
        )
        val poster = ArtworkUrls.poster(client, movie)!!
        assertTrue(poster.contains("/Items/mov1/Images/Primary"))
        assertTrue(poster.contains("maxWidth=280"))
        val backdrop = ArtworkUrls.backdrop(client, movie)!!
        assertTrue(backdrop.contains("/Items/mov1/Images/Backdrop/0"))
        assertTrue(backdrop.contains("maxWidth=800"))
        val episodeWithParentLogo = BaseItemDto(
            id = "ep1",
            type = "Episode",
            seriesId = "ser1",
            parentLogoItemId = "ser1",
            parentLogoImageTag = "pl1",
        )
        assertTrue(ArtworkUrls.logo(client, episodeWithParentLogo)!!.contains("/Items/ser1/Images/Logo"))
        assertNull(ArtworkUrls.logo(client, BaseItemDto(id = "x")))
    }
}
