package io.github.viren070.aiostreams.tv.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.TvContractCompat.WatchNextPrograms
import androidx.tvprovider.media.tv.WatchNextProgram
import io.github.viren070.aiostreams.logs.AppLog
import io.github.viren070.aiostreams.tv.TvMainActivity
import io.github.viren070.aiostreams.tv.api.ArtworkUrls
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import java.util.concurrent.Executors

/**
 * Syncs Continue Watching / Next Up items into the Android TV / Fire TV Home "Watch Next" row.
 * Runs off-main on a single worker thread and never touches UI.
 */
class TvWatchNext(context: Context) {
    private val appContext = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "tv-watch-next") }
    private val leanback = appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    private data class Entry(
        val id: String,
        val episode: Boolean,
        val title: String,
        val episodeTitle: String?,
        val season: Int?,
        val number: Int?,
        val description: String?,
        val image: String?,
        val positionMs: Int,
        val durationMs: Int?,
        val playedAt: Long?,
    )

    private class Row(val id: Long, val values: Map<String, String?>) {
        val key get() = values[WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID]
        val browsable get() = values[WatchNextPrograms.COLUMN_BROWSABLE] == "1"
        val engagedAt get() = values[WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS]?.toLongOrNull() ?: 0L
    }

    fun publish(client: JellyfinClient, items: List<BaseItemDto>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !leanback) return
        val entries = items.take(MAX_ITEMS).mapNotNull { item ->
            if (item.id.isBlank()) return@mapNotNull null
            val isEp = item.type == "Episode"
            val posMs = ((item.userData?.playbackPositionTicks ?: 0L) / 10_000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val durMs = item.runTimeTicks?.let { (it / 10_000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt() }?.takeIf { it > 0 }
            val playedAt = HomeRowLogic.watchedAtMs(item).takeIf { it > 0L }
            Entry(
                id = item.id,
                episode = isEp,
                title = item.displayTitle,
                episodeTitle = if (isEp) item.name.takeIf { it.isNotBlank() } else null,
                season = if (isEp) item.parentIndexNumber?.takeIf { it >= 0 } else null,
                number = if (isEp) item.indexNumber?.takeIf { it >= 0 } else null,
                description = item.overview?.takeIf { it.isNotBlank() }?.take(200),
                image = ArtworkUrls.landscape(client, item, ArtworkUrls.WIDE_CARD_MAX_WIDTH),
                positionMs = posMs,
                durationMs = durMs,
                playedAt = playedAt,
            )
        }
        if (worker.isShutdown) return
        runCatching {
            worker.execute {
                runCatching { sync(entries) }.onFailure { AppLog.w(TAG, "watch-next sync failed: ${it.message}") }
            }
        }
    }

    fun release() {
        worker.shutdown()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun sync(entries: List<Entry>) {
        val resolver = appContext.contentResolver
        val wanted = entries.associateBy { it.id }
        val placed = HashSet<String>()
        for (row in existingRows()) {
            val uri = TvContractCompat.buildWatchNextProgramUri(row.id)
            val entry = wanted[row.key]?.takeIf { it.id !in placed }
            if (entry == null || (!row.browsable && (entry.playedAt ?: 0L) > row.engagedAt)) {
                resolver.delete(uri, null, null)
                continue
            }
            placed += entry.id
            if (!row.browsable) continue
            val values = toContentValues(entry, row.engagedAt)
            if (values.keySet().any { values.getAsString(it) != row.values[it] }) {
                resolver.update(uri, values, null, null)
            }
        }
        val now = System.currentTimeMillis()
        val added = entries.withIndex()
            .filter { it.value.id !in placed }
            .map { (i, entry) -> toContentValues(entry, now - i) }
        if (added.isNotEmpty()) {
            resolver.bulkInsert(WatchNextPrograms.CONTENT_URI, added.toTypedArray())
        }
    }

    private fun existingRows(): List<Row> =
        appContext.contentResolver.query(WatchNextPrograms.CONTENT_URI, null, null, null, null)?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(WatchNextPrograms._ID)
            val cols = c.columnNames.withIndex().toList()
            buildList {
                while (c.moveToNext()) {
                    val values = cols.filter { c.getType(it.index) != Cursor.FIELD_TYPE_BLOB }
                        .associate { (i, name) -> name to c.getString(i) }
                    add(Row(c.getLong(idIdx), values))
                }
            }
        }.orEmpty()

    private fun toContentValues(entry: Entry, engagedAt: Long) =
        program(entry, engagedAt).toContentValues().apply {
            for (col in OPTIONAL) if (!containsKey(col)) putNull(col)
        }

    private fun program(entry: Entry, engagedAt: Long): WatchNextProgram {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("aiostreams-tv://item/${Uri.encode(entry.id)}"), appContext, TvMainActivity::class.java).apply {
            putExtra(EXTRA_OPEN_ITEM_ID, entry.id)
        }
        return WatchNextProgram.Builder()
            .setInternalProviderId(entry.id)
            .setWatchNextType(
                if (entry.positionMs > 0) WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE
                else WatchNextPrograms.WATCH_NEXT_TYPE_NEXT,
            )
            .setLastEngagementTimeUtcMillis(entry.playedAt ?: engagedAt)
            .setType(if (entry.episode) WatchNextPrograms.TYPE_TV_EPISODE else WatchNextPrograms.TYPE_MOVIE)
            .setTitle(entry.title)
            .setPosterArtAspectRatio(WatchNextPrograms.ASPECT_RATIO_16_9)
            .setIntent(intent)
            .apply {
                entry.episodeTitle?.let { setEpisodeTitle(it) }
                entry.season?.let { setSeasonNumber(it) }
                entry.number?.let { setEpisodeNumber(it) }
                entry.description?.let { setDescription(it) }
                entry.image?.let { setPosterArtUri(Uri.parse(it)) }
                entry.durationMs?.let { setDurationMillis(it) }
                if (entry.positionMs > 0) setLastPlaybackPositionMillis(entry.positionMs)
            }
            .build()
    }

    companion object {
        const val ACTION_OPEN_WATCH_NEXT = "io.github.viren070.aiostreams.tv.OPEN_WATCH_NEXT"
        const val EXTRA_OPEN_ITEM_ID = "open_item_id"
        private const val TAG = "tv-watch-next"
        private const val MAX_ITEMS = 12
        private val OPTIONAL = arrayOf(
            WatchNextPrograms.COLUMN_EPISODE_TITLE,
            WatchNextPrograms.COLUMN_SEASON_DISPLAY_NUMBER,
            WatchNextPrograms.COLUMN_EPISODE_DISPLAY_NUMBER,
            WatchNextPrograms.COLUMN_SHORT_DESCRIPTION,
            WatchNextPrograms.COLUMN_POSTER_ART_URI,
            WatchNextPrograms.COLUMN_DURATION_MILLIS,
            WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS,
        )
    }
}
