package io.github.viren070.aiostreams.tv.data

import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.PlaybackInfoResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import java.util.LinkedHashMap

object DetailsLogic {
    /** Opening season for a TV show: first unwatched regular season (skipping specials), else first regular, else first. */
    fun openingSeason(seasons: List<BaseItemDto>): BaseItemDto? {
        val regular = seasons.filter { (it.indexNumber ?: 1) > 0 }
        return regular.firstOrNull { it.userData?.played != true }
            ?: regular.firstOrNull()
            ?: seasons.firstOrNull()
    }
}

/**
 * Smart, bounded stream-list prefetch cache shared across Details, Stream Picker, and Up Next.
 * Deduplicates concurrent requests per itemId, caps speculative background prefetches to 2 so
 * artwork/API requests are never starved, and caches results for 3 minutes.
 */
class StreamPrefetchCache(
    private val fetcher: suspend (itemId: String, forceRefresh: Boolean) -> PlaybackInfoResponse,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val prefetchEnabled: Boolean = PREFETCH_ENABLED,
) {
    constructor(
        client: JellyfinClient,
        userId: String,
        scope: CoroutineScope,
        clockMs: () -> Long = System::currentTimeMillis,
    ) : this(
        fetcher = { itemId, forceRefresh ->
            client.playbackInfo(
                userId = userId,
                itemId = itemId,
                refresh = forceRefresh,
                skipSubtitles = true,
            )
        },
        scope = scope,
        clockMs = clockMs,
    )

    private data class Entry(val response: PlaybackInfoResponse, val fetchedAtMs: Long)
    private data class InFlight(val deferred: Deferred<PlaybackInfoResponse>, var speculative: Boolean)

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, Entry>(MAX_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>): Boolean =
            size > MAX_ENTRIES
    }
    private val inFlight = LinkedHashMap<String, InFlight>()

    /** Returns a fresh cached response immediately if available, without triggering network I/O. */
    fun peek(itemId: String): PlaybackInfoResponse? = synchronized(lock) {
        val entry = cache[itemId] ?: return null
        if (clockMs() - entry.fetchedAtMs <= TTL_MS) {
            entry.response
        } else {
            cache.remove(itemId)
            null
        }
    }

    /** Fire-and-forget speculative prefetch; capped at MAX_SPECULATIVE concurrent requests. */
    fun prefetch(itemId: String) {
        if (!prefetchEnabled || itemId.isBlank() || peek(itemId) != null) return
        val deferred = getOrCreateDeferred(itemId, forceRefresh = false, speculative = true)
        deferred.start()
    }

    /** Returns cached streams immediately, promotes/joins an in-flight prefetch, or fetches fresh. */
    suspend fun getOrFetch(itemId: String, forceRefresh: Boolean = false): PlaybackInfoResponse {
        if (!forceRefresh) {
            peek(itemId)?.let { return it }
        }
        val deferred = getOrCreateDeferred(itemId, forceRefresh = forceRefresh, speculative = false)
        deferred.start()
        return deferred.await()
    }

    fun clear() {
        val toCancel = synchronized(lock) {
            cache.clear()
            inFlight.values.map { it.deferred }.also { inFlight.clear() }
        }
        toCancel.forEach { it.cancel() }
    }

    private fun getOrCreateDeferred(
        itemId: String,
        forceRefresh: Boolean,
        speculative: Boolean,
    ): Deferred<PlaybackInfoResponse> {
        var evicted: Deferred<PlaybackInfoResponse>? = null
        val deferred = synchronized(lock) {
            if (!forceRefresh) {
                val existing = inFlight[itemId]
                if (existing != null && existing.deferred.isActive) {
                    if (!speculative) existing.speculative = false
                    return@synchronized existing.deferred
                }
            } else {
                cache.remove(itemId)
                evicted = inFlight.remove(itemId)?.deferred
            }

            if (speculative) {
                val activeSpeculative = inFlight.entries.filter { it.value.speculative && it.value.deferred.isActive }
                if (activeSpeculative.size >= MAX_SPECULATIVE) {
                    val oldestKey = activeSpeculative.first().key
                    evicted = inFlight.remove(oldestKey)?.deferred
                }
            }

            // LAZY ensures inFlight[itemId] is stored before the coroutine can execute or complete.
            val created = scope.async(start = CoroutineStart.LAZY) {
                val myJob: Job? = currentCoroutineContext()[Job]
                try {
                    val res = fetcher(itemId, forceRefresh)
                    synchronized(lock) {
                        if (inFlight[itemId]?.deferred === myJob) {
                            inFlight.remove(itemId)
                            cache[itemId] = Entry(res, clockMs())
                        }
                    }
                    res
                } catch (e: Throwable) {
                    synchronized(lock) {
                        if (inFlight[itemId]?.deferred === myJob) {
                            inFlight.remove(itemId)
                        }
                    }
                    throw e
                }
            }
            inFlight[itemId] = InFlight(created, speculative)
            created
        }
        evicted?.cancel()
        return deferred
    }

    companion object {
        /** Global kill-switch for targeted stream preloading (Movies, Continue/Next Up, and Next Episode). */
        const val PREFETCH_ENABLED: Boolean = true
        const val TTL_MS: Long = 3 * 60_000L
        private const val MAX_ENTRIES = 8
        const val MAX_SPECULATIVE = 2
    }
}
