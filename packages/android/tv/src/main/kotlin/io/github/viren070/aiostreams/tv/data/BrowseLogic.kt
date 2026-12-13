package io.github.viren070.aiostreams.tv.data

import android.content.Context
import android.content.SharedPreferences
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.random.Random

data class DiscoverSortOption(
    val id: String,
    val label: String,
    val sortBy: String?,
    val descending: Boolean,
)

enum class WatchedFilter(val label: String, val filterParam: String?) {
    ALL("All", null),
    UNWATCHED("Unwatched", "IsUnplayed"),
    WATCHED("Watched", "IsPlayed"),
}

enum class MediaTypeFilter(val label: String, val apiParam: String) {
    ALL("All", "Movie,Series"),
    MOVIES("Movies", "Movie"),
    SHOWS("Shows", "Series"),
}

object BrowseLogic {
    val SORT_OPTIONS: List<DiscoverSortOption> = listOf(
        DiscoverSortOption("default", "Default", null, false),
        DiscoverSortOption("title", "Title A–Z", "SortName", false),
        DiscoverSortOption("rating", "Top Rated", "CommunityRating,SortName", true),
        DiscoverSortOption("release", "Newest Release", "PremiereDate,ProductionYear,SortName", true),
        DiscoverSortOption("added", "Recently Added", "DateCreated,SortName", true),
    )

    /** Picks a random item from [items] (preferring unwatched when available), or null if empty. */
    fun pickRandom(items: List<BaseItemDto>, random: Random = Random.Default): BaseItemDto? {
        if (items.isEmpty()) return null
        val unwatched = items.filter { it.userData?.played != true }
        val pool = if (unwatched.isNotEmpty()) unwatched else items
        return pool[random.nextInt(pool.size)]
    }

    /** Returns true if a Discover catalog requires picking a genre before loading items. */
    fun needsGenreSelection(
        catalog: BaseItemDto?,
        selectedGenre: String?,
        genreRequiredFeature: Boolean,
    ): Boolean =
        genreRequiredFeature && catalog?.aiostreams?.genreRequired == true && selectedGenre.isNullOrBlank()
}

/** Bounded SharedPreferences store for the user's recent search queries (max 10, newest first). */
class RecentSearchesStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val serializer = ListSerializer(String.serializer())
    private var cached: List<String>? = null

    @Synchronized
    fun list(): List<String> {
        cached?.let { return it }
        val raw = prefs.getString(KEY_RECENT, null) ?: return emptyList<String>().also { cached = it }
        return runCatching { JellyfinClient.json.decodeFromString(serializer, raw) }
            .getOrDefault(emptyList())
            .also { cached = it }
    }

    @Synchronized
    fun add(query: String): List<String> {
        val clean = query.trim()
        if (clean.length < 2) return list()
        val updated = (listOf(clean) + list().filterNot { it.equals(clean, ignoreCase = true) }).take(MAX_RECENT)
        cached = updated
        prefs.edit().putString(KEY_RECENT, JellyfinClient.json.encodeToString(serializer, updated)).apply()
        return updated
    }

    @Synchronized
    fun clear(): List<String> {
        cached = emptyList()
        prefs.edit().remove(KEY_RECENT).apply()
        return emptyList()
    }

    companion object {
        private const val PREFS_NAME = "aiostreams_tv_recent_searches"
        private const val KEY_RECENT = "queries_v1"
        private const val MAX_RECENT = 10
    }
}
