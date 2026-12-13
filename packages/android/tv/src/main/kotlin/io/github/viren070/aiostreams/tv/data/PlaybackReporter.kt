package io.github.viren070.aiostreams.tv.data

import android.content.Context
import android.content.SharedPreferences
import io.github.viren070.aiostreams.logs.AppLog
import io.github.viren070.aiostreams.tv.api.ApiException
import io.github.viren070.aiostreams.tv.api.ConnectionException
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.PlaybackReportBody
import io.github.viren070.aiostreams.tv.api.UserDataUpdateBody
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong

data class PlaybackPositionSnapshot(
    val positionMs: Double,
    val durationMs: Double,
    val paused: Boolean,
    val audioStreamIndex: Int? = null,
    val subtitleStreamIndex: Int? = null,
)

@Serializable
data class PendingStop(
    val base: String,
    val userId: String,
    val itemId: String,
    val positionTicks: Long,
    val runtimeTicks: Long? = null,
    val atMs: Long,
)

/**
 * Reports playback lifecycle (/Sessions/Playing, /Progress every 10s, /Stopped) to Jellyfin/AIOStreams,
 * and persists offline failed stops so resume state is never lost when Wi-Fi drops.
 */
class PlaybackReporter(
    private val client: JellyfinClient,
    private val userId: String,
    private val itemId: String,
    private val mediaSourceId: String,
    private val playSessionId: String?,
    private val live: Boolean,
    private val scope: CoroutineScope,
    /** Process-lifetime IO scope so /Stopped & offline queueing always finish even if Activity destroys. */
    private val stopScope: CoroutineScope,
    private val pendingStore: PendingStopStore?,
    private val positionProvider: () -> PlaybackPositionSnapshot,
) {
    private var timerJob: Job? = null
    private var started = false
    private var stopped = false
    private var finished = false

    fun start() {
        if (started || stopped) return
        started = true
        val initial = buildBody(eventName = null)
        scope.launch {
            suspendRunCatching { client.reportPlaybackStart(initial) }
                .onFailure { AppLog.w(TAG, "report start failed: ${it.message}") }
        }
        timerJob = scope.launch {
            while (isActive && !stopped) {
                delay(PROGRESS_EVERY_MS)
                if (!stopped) progress("TimeUpdate")
            }
        }
    }

    fun progress(eventName: String) {
        if (!started || stopped) return
        val payload = buildBody(eventName = eventName)
        scope.launch {
            suspendRunCatching { client.reportPlaybackProgress(payload) }
                .onFailure { AppLog.w(TAG, "report $eventName failed: ${it.message}") }
        }
    }

    fun markFinished() {
        finished = true
    }

    /** Delivers /Sessions/Playing/Stopped on app-lifetime IO scope so Activity destruction can't drop it. */
    fun stop() {
        if (stopped) return
        stopped = true
        timerJob?.cancel()
        timerJob = null
        if (!started) return
        val payload = buildBody(eventName = null)
        stopScope.launch {
            try {
                client.reportPlaybackStopped(payload)
            } catch (e: ConnectionException) {
                if (!live) {
                    pendingStore?.enqueue(
                        PendingStop(
                            base = client.base,
                            userId = userId,
                            itemId = itemId,
                            positionTicks = payload.positionTicks,
                            runtimeTicks = payload.runTimeTicks,
                            atMs = System.currentTimeMillis(),
                        ),
                    )
                }
                AppLog.w(TAG, "stop queued offline: ${e.message}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.w(TAG, "report stop failed: ${e.message}")
            }
        }
    }

    internal fun buildBody(eventName: String?): PlaybackReportBody {
        val snap = positionProvider()
        val safePos = if (snap.positionMs.isFinite()) snap.positionMs.coerceAtLeast(0.0) else 0.0
        val measured = !live && snap.durationMs.isFinite() && snap.durationMs > 0.0
        val posMs = if (finished && measured) snap.durationMs else safePos
        return PlaybackReportBody(
            itemId = itemId,
            mediaSourceId = mediaSourceId,
            playSessionId = playSessionId,
            positionTicks = posMs.roundToLong() * TICKS_PER_MS,
            runTimeTicks = if (measured) snap.durationMs.roundToLong() * TICKS_PER_MS else null,
            isPaused = snap.paused,
            audioStreamIndex = snap.audioStreamIndex,
            subtitleStreamIndex = snap.subtitleStreamIndex,
            canSeek = !live,
            playMethod = "DirectPlay",
            eventName = eventName,
        )
    }

    companion object {
        private const val TAG = "reporter"
        private const val PROGRESS_EVERY_MS = 10_000L
        const val TICKS_PER_MS = 10_000L

        fun formatUtcIso(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(epochMs))
        }
    }
}

class PendingStopStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val listSerializer = ListSerializer(PendingStop.serializer())
    private val flushing = AtomicBoolean(false)

    @Synchronized
    fun enqueue(stop: PendingStop) {
        val current = readAll().toMutableList()
        current.removeAll { it.base == stop.base && it.userId == stop.userId && it.itemId == stop.itemId }
        current += stop
        while (current.size > MAX_PENDING) current.removeAt(0)
        save(current)
    }

    suspend fun flush(client: JellyfinClient, userId: String): Boolean {
        if (!flushing.compareAndSet(false, true)) return false
        return try {
            withContext(Dispatchers.IO) {
                val mine = synchronized(this@PendingStopStore) {
                    readAll().filter { it.base == client.base && it.userId == userId }
                }
                if (mine.isEmpty()) return@withContext false
                val done = ArrayList<PendingStop>()
                for (stop in mine) {
                    try {
                        client.postUserData(
                            userId = userId,
                            itemId = stop.itemId,
                            body = UserDataUpdateBody(
                                playbackPositionTicks = stop.positionTicks,
                                runTimeTicks = stop.runtimeTicks,
                                lastPlayedDate = PlaybackReporter.formatUtcIso(stop.atMs),
                            ),
                        )
                        done += stop
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: ConnectionException) {
                        break
                    } catch (e: ApiException) {
                        // Drop permanent 4xx (e.g. 404 deleted item), keep 401/408/429/5xx to retry later.
                        val permanent = e.status in 400..499 &&
                            e.status != 401 && e.status != 408 && e.status != 429
                        if (permanent) done += stop else break
                    } catch (_: Throwable) {
                        break
                    }
                }
                if (done.isEmpty()) return@withContext false
                synchronized(this@PendingStopStore) {
                    val remaining = readAll().filterNot { p ->
                        done.any { d ->
                            d.base == p.base && d.userId == p.userId && d.itemId == p.itemId && d.atMs == p.atMs
                        }
                    }
                    save(remaining)
                }
                true
            }
        } finally {
            flushing.set(false)
        }
    }

    private fun readAll(): List<PendingStop> {
        val raw = prefs.getString(KEY_PENDING, null) ?: return emptyList()
        return runCatching {
            JellyfinClient.json.decodeFromString(listSerializer, raw)
        }.getOrDefault(emptyList())
    }

    private fun save(list: List<PendingStop>) {
        prefs.edit().putString(KEY_PENDING, JellyfinClient.json.encodeToString(listSerializer, list)).apply()
    }

    companion object {
        private const val PREFS_NAME = "aiostreams_tv_pending_stops"
        private const val KEY_PENDING = "pending_v1"
        private const val MAX_PENDING = 50
    }
}
