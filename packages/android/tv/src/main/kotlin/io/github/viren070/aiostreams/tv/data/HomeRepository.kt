package io.github.viren070.aiostreams.tv.data

import android.util.LruCache
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.ServerInfo
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.Calendar
import java.util.TimeZone

enum class HomeRowShape { WIDE, POSTER }

data class HomeRow(
    val id: String,
    val title: String,
    val shape: HomeRowShape,
    val parentId: String? = null,
    val includeTypes: String? = null,
    val items: List<BaseItemDto> = emptyList(),
    val totalCount: Int = 0,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val loadedOnce: Boolean = false,
) {
    val canLoadMore: Boolean
        get() = parentId != null && loadedOnce && !loadingMore && items.size < totalCount
}

object HomeRowLogic {
    private val SHOWN_LIBRARIES = setOf("movies", "tvshows", "boxsets", "mixed")
    private val UTC = TimeZone.getTimeZone("UTC")
    private val ISO_REGEX = Regex(
        """^(\d{4})-(\d{2})-(\d{2})(?:[T ](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:?\d{2})?)?$""",
    )

    fun shownLibraries(views: List<BaseItemDto>, genreRequiredFeature: Boolean): List<BaseItemDto> =
        views.filter { v ->
            val allowedType = v.collectionType == null || v.collectionType in SHOWN_LIBRARIES
            val okGenre = !genreRequiredFeature || v.aiostreams?.genreRequired != true
            allowedType && okGenre
        }

    fun libraryTypes(view: BaseItemDto): String = when (view.collectionType) {
        "movies" -> "Movie"
        "tvshows" -> "Series"
        "boxsets" -> "BoxSet"
        else -> "Movie,Series"
    }

    /** Parses ISO-8601 UTC, offset (+HH:MM), and date-only (YYYY-MM-DD) timestamps safely on API 24+. */
    fun parseIsoMs(iso: String?): Long {
        if (iso.isNullOrBlank()) return 0L
        val m = ISO_REGEX.matchEntire(iso.trim()) ?: return 0L
        val year = m.groupValues[1].toIntOrNull() ?: return 0L
        val month = m.groupValues[2].toIntOrNull() ?: return 0L
        val day = m.groupValues[3].toIntOrNull() ?: return 0L
        val hour = m.groupValues[4].toIntOrNull() ?: 0
        val min = m.groupValues[5].toIntOrNull() ?: 0
        val sec = m.groupValues[6].toIntOrNull() ?: 0
        val frac = m.groupValues[7]
        val millis = if (frac.isEmpty()) 0 else frac.padEnd(3, '0').take(3).toIntOrNull() ?: 0
        val cal = Calendar.getInstance(UTC).apply {
            clear()
            set(year, month - 1, day, hour, min, sec)
            set(Calendar.MILLISECOND, millis)
        }
        var epoch = cal.timeInMillis
        val tz = m.groupValues[8]
        if (tz.length >= 5 && (tz[0] == '+' || tz[0] == '-')) {
            val clean = tz.replace(":", "")
            val offH = clean.substring(1, 3).toIntOrNull() ?: 0
            val offM = clean.substring(3, 5).toIntOrNull() ?: 0
            val offMs = (offH * 60L + offM) * 60_000L
            epoch = if (tz[0] == '+') epoch - offMs else epoch + offMs
        }
        return epoch
    }

    fun watchedAtMs(item: BaseItemDto): Long {
        val raw = item.aiostreams?.showWatchedAt ?: item.userData?.lastPlayedDate
        return parseIsoMs(raw)
    }

    fun upNextAtMs(item: BaseItemDto, nowMs: Long = System.currentTimeMillis()): Long {
        val watched = watchedAtMs(item)
        if (watched <= 0L) return 0L
        val aired = parseIsoMs(item.premiereDate)
        return maxOf(watched, minOf(aired, nowMs))
    }

    /** Exact reference Continue Watching + Next Up merge: dedupe by Id & SeriesId, precompute sort key once. */
    fun mergeContinueAndNextUp(
        resume: List<BaseItemDto>,
        nextUp: List<BaseItemDto>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<BaseItemDto> {
        val seen = HashSet<String>()
        val keyed = ArrayList<Pair<Long, BaseItemDto>>(resume.size + nextUp.size)
        for (item in resume) {
            if (addUnique(item, seen)) keyed.add(upNextAtMs(item, nowMs) to item)
        }
        for (item in nextUp) {
            if (addUnique(item, seen)) keyed.add(upNextAtMs(item, nowMs) to item)
        }
        keyed.sortByDescending { it.first }
        return keyed.map { it.second }
    }

    private fun addUnique(item: BaseItemDto, seen: MutableSet<String>): Boolean {
        val id = item.id.takeIf { it.isNotBlank() }
        val seriesId = item.seriesId?.takeIf { it.isNotBlank() }
        if ((id != null && id in seen) || (seriesId != null && seriesId in seen)) return false
        if (id != null) seen.add(id)
        if (seriesId != null) seen.add(seriesId)
        return true
    }
}

class HomeRepository(
    val client: JellyfinClient,
    val info: ServerInfo,
    val userId: String,
    val mergeNextUp: Boolean,
) {
    private val detailsCache = LruCache<String, BaseItemDto>(64)

    @Volatile
    var nextUpIds: Set<String> = emptySet()
        private set

    suspend fun loadInitialRows(): List<HomeRow> = coroutineScope {
        val resumeDeferred = async { suspendRunCatching { client.resumeItems(userId).items }.getOrDefault(emptyList()) }
        val nextUpDeferred = async { suspendRunCatching { client.nextUpItems(userId).items }.getOrDefault(emptyList()) }
        val upcomingDeferred = async { suspendRunCatching { client.upcomingItems(userId).items }.getOrDefault(emptyList()) }
        val viewsDeferred = async { suspendRunCatching { client.userViews(userId).items }.getOrDefault(emptyList()) }

        val resume = resumeDeferred.await()
        val nextUp = nextUpDeferred.await()
        nextUpIds = nextUp.mapTo(HashSet()) { it.id }
        val upcoming = upcomingDeferred.await()
        val libraries = HomeRowLogic.shownLibraries(viewsDeferred.await(), info.hasFeature("genreRequired"))

        val rows = ArrayList<HomeRow>(libraries.size + 3)
        val continueItems = HomeRowLogic.mergeContinueAndNextUp(
            resume = resume,
            nextUp = if (mergeNextUp) nextUp else emptyList(),
        )
        if (continueItems.isNotEmpty()) {
            rows += HomeRow(
                id = "resume",
                title = "Continue Watching",
                shape = HomeRowShape.WIDE,
                items = continueItems,
                totalCount = continueItems.size,
                loadedOnce = true,
            )
        }
        if (!mergeNextUp && nextUp.isNotEmpty()) {
            rows += HomeRow(
                id = "next-up",
                title = "Next Up",
                shape = HomeRowShape.WIDE,
                items = nextUp,
                totalCount = nextUp.size,
                loadedOnce = true,
            )
        }
        if (upcoming.isNotEmpty()) {
            rows += HomeRow(
                id = "upcoming",
                title = "Upcoming",
                shape = HomeRowShape.WIDE,
                items = upcoming,
                totalCount = upcoming.size,
                loadedOnce = true,
            )
        }
        for (lib in libraries) {
            val libId = lib.id
            if (libId.isBlank()) continue
            rows += HomeRow(
                id = "view:$libId",
                title = lib.name.ifBlank { "Catalog" },
                shape = HomeRowShape.POSTER,
                parentId = libId,
                includeTypes = HomeRowLogic.libraryTypes(lib),
                loading = true,
            )
        }
        rows
    }

    suspend fun loadCatalogPage(row: HomeRow, startIndex: Int, limit: Int = 20): Pair<List<BaseItemDto>, Int> {
        val parentId = row.parentId ?: return emptyList<BaseItemDto>() to 0
        val sortBy = if (info.stock) "DateCreated,SortName" else null
        val res = client.catalogItems(
            userId = userId,
            parentId = parentId,
            includeItemTypes = row.includeTypes,
            startIndex = startIndex,
            limit = limit,
            sortBy = sortBy,
            descending = info.stock,
        )
        return res.items to res.totalRecordCount
    }

    suspend fun getItemDetails(itemId: String): BaseItemDto? {
        detailsCache.get(itemId)?.let { return it }
        val fetched = suspendRunCatching { client.itemDetails(userId, itemId) }.getOrNull()
        if (fetched != null) detailsCache.put(itemId, fetched)
        return fetched
    }

    fun invalidateDetails(itemId: String) {
        detailsCache.remove(itemId)
    }

    /** Returns null on network failure so existing Continue Watching rows are never wiped transiently. */
    suspend fun refreshContinueRows(): Pair<List<BaseItemDto>, List<BaseItemDto>>? = coroutineScope {
        val resumeRes = async { suspendRunCatching { client.resumeItems(userId).items } }
        val nextUpRes = async { suspendRunCatching { client.nextUpItems(userId).items } }
        val r = resumeRes.await().getOrNull() ?: return@coroutineScope null
        val n = nextUpRes.await().getOrNull() ?: return@coroutineScope null
        nextUpIds = n.mapTo(HashSet()) { it.id }
        val merged = HomeRowLogic.mergeContinueAndNextUp(r, if (mergeNextUp) n else emptyList())
        merged to if (mergeNextUp) emptyList() else n
    }
}
