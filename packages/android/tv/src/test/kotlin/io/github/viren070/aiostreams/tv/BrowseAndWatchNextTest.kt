package io.github.viren070.aiostreams.tv

import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.ItemAiostreamsExt
import io.github.viren070.aiostreams.tv.api.UserItemDataDto
import io.github.viren070.aiostreams.tv.data.BrowseLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BrowseAndWatchNextTest {

    @Test
    fun pickRandomPrefersUnwatchedAndFallsBackToWatched() {
        assertNull(BrowseLogic.pickRandom(emptyList()))

        val watched = BaseItemDto(id = "w1", name = "Watched", userData = UserItemDataDto(played = true))
        val unwatched = BaseItemDto(id = "u1", name = "Unwatched", userData = UserItemDataDto(played = false))
        assertEquals("u1", BrowseLogic.pickRandom(listOf(watched, unwatched), Random(0))?.id)
        assertEquals("w1", BrowseLogic.pickRandom(listOf(watched), Random(0))?.id)
    }

    @Test
    fun genreRequiredGateChecksServerFeatureAndCatalogFlag() {
        val reqCatalog = BaseItemDto(id = "c1", aiostreams = ItemAiostreamsExt(genreRequired = true))
        val normalCatalog = BaseItemDto(id = "c2", aiostreams = ItemAiostreamsExt(genreRequired = false))

        assertTrue(BrowseLogic.needsGenreSelection(reqCatalog, null, genreRequiredFeature = true))
        assertFalse(BrowseLogic.needsGenreSelection(reqCatalog, "Action", genreRequiredFeature = true))
        assertFalse(BrowseLogic.needsGenreSelection(reqCatalog, null, genreRequiredFeature = false))
        assertFalse(BrowseLogic.needsGenreSelection(normalCatalog, null, genreRequiredFeature = true))
    }

    @Test
    fun watchedFilterMapsToJellyfinFiltersParam() {
        assertNull(io.github.viren070.aiostreams.tv.data.WatchedFilter.ALL.filterParam)
        assertEquals("IsUnplayed", io.github.viren070.aiostreams.tv.data.WatchedFilter.UNWATCHED.filterParam)
        assertEquals("IsPlayed", io.github.viren070.aiostreams.tv.data.WatchedFilter.WATCHED.filterParam)
    }
}
