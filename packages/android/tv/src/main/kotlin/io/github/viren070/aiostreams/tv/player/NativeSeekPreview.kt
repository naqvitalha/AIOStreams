package io.github.viren070.aiostreams.tv.player

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.viren070.aiostreams.logs.AppLog
import io.github.viren070.aiostreams.mpv.MpvEngine
import io.github.viren070.aiostreams.natives.Thumbnails
import java.io.File
import java.util.TreeMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-WebView, instant single-thumbnail seek preview powered directly by Rust `Thumbnails` JNI.
 * - Prefetches a coarse-to-fine storyboard (~48 frames across the video) in the background while playing.
 * - Indexes every cached JPEG in a sorted TreeMap so pressing & holding D-pad Left/Right flips
 *   through nearest cached frames in ~2ms while throttled live `want()` refines exact keyframes.
 * - Decodes compact RGB_565 (~65-115 KB RAM) with a reusable temp buffer and bounded disk cache.
 */
class NativeSeekPreview(
    context: Context,
    private val onFrame: (bitmap: Bitmap, positionMs: Long) -> Unit,
) {
    private val appContext = context.applicationContext
    private val isLowRamDevice: Boolean = run {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        mi.totalMem in 1L..2_300_000_000L
    }
    private val cacheDir = File(appContext.cacheDir, "tv_thumbnails")
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tv-seek-preview").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    private val openGen = AtomicLong(0L)
    private val latestTargetMs = AtomicLong(-1L)
    private val cacheLock = Any()
    private val cachedFrames = TreeMap<Long, File>()

    // Accessed only on worker thread:
    private var handle: Long = 0L
    private var openedUrl: String? = null
    private var openedHeaders: Array<String> = emptyArray()
    private var openedPlayheadMs: Long = 0L
    private var openedDurationMs: Long = 0L
    private var openedBuffering: Boolean = false
    private var openedChapters: LongArray = LongArray(0)
    private var decodedSinceOpen: Boolean = false
    private var lastShownFile: String? = null
    private var lastWantUptimeMs: Long = 0L
    private val tempStorage = ByteArray(16 * 1024)
    private val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    private val decodeOpts = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.RGB_565
        inTempStorage = tempStorage
    }
    @Volatile private var lastShownMs: Long = -1L
    @Volatile private var released = false

    private val idleCloseRunnable = Runnable {
        if (!isLowRamDevice) return@Runnable
        val gen = openGen.get()
        postWorker {
            if (released || openGen.get() != gen || !decodedSinceOpen) return@postWorker
            // Free Rust's FFmpeg 4K HEVC decoder (~60-80 MB native RAM) once user stops scrubbing;
            // cached JPEGs on disk and cachedFrames TreeMap remain intact.
            decodedSinceOpen = false
            closeHandleOnWorker()
        }
    }

    private val trailingWantRunnable = Runnable {
        val gen = openGen.get()
        val target = latestTargetMs.get()
        if (target < 0L) return@Runnable
        postWorker {
            if (released || openGen.get() != gen) return@postWorker
            val h = ensureHandleOnWorker(gen)
            if (h != 0L) {
                decodedSinceOpen = true
                lastWantUptimeMs = SystemClock.uptimeMillis()
                runCatching { Thumbnails.want(h, target, lastShownMs) }
            }
        }
        if (isLowRamDevice) {
            main.removeCallbacks(idleCloseRunnable)
            main.postDelayed(idleCloseRunnable, IDLE_CLOSE_MS)
        }
    }

    fun open(
        url: String,
        headers: Map<String, String>,
        playheadMs: Long,
        durationMs: Long = 0L,
        buffering: Boolean,
        chapterTimesMs: LongArray = LongArray(0),
    ) {
        if (released || !url.startsWith("http", ignoreCase = true)) return
        val gen = openGen.incrementAndGet()
        lastShownMs = -1L
        latestTargetMs.set(-1L)
        main.removeCallbacksAndMessages(null)
        synchronized(cacheLock) { cachedFrames.clear() }
        val flatHeaders = headers.flatMap { listOf(it.key, it.value) }.toTypedArray()
        postWorker {
            if (released || openGen.get() != gen) return@postWorker
            closeHandleOnWorker()
            lastShownFile = null
            openedUrl = url
            openedHeaders = flatHeaders
            openedPlayheadMs = playheadMs.coerceAtLeast(0L)
            openedDurationMs = durationMs
            openedBuffering = buffering
            openedChapters = chapterTimesMs
            decodedSinceOpen = false
            // Always open + prepare the lightweight MKV/MP4 Cues index (~200 KB, zero FFmpeg decoding)
            // so the first seek thumbnail appears immediately without waiting for HTTP/index setup.
            ensureHandleOnWorker(gen)
        }
    }

    private fun ensureHandleOnWorker(gen: Long): Long {
        if (handle != 0L) return handle
        val url = openedUrl ?: return 0L
        if (released || openGen.get() != gen) return 0L
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val roots = cachedCaPem ?: runCatching { MpvEngine.trustedRoots(appContext).toByteArray() }
            .getOrNull()?.also { cachedCaPem = it }
        val opened = runCatching {
            Thumbnails.open(url, openedHeaders, roots, cacheDir.path, openedBuffering) { kind, _, posMs, src, err ->
                if (err != null) {
                    AppLog.i(TAG, "seek preview unavailable: $err")
                    return@open
                }
                if (src == null || released || openGen.get() != gen) return@open
                val file = resolveThumbFile(src) ?: return@open
                synchronized(cacheLock) { cachedFrames[posMs] = file }
                if (kind == Thumbnails.KIND_SEEK) {
                    decodeAndDeliver(gen, file, posMs)
                } else {
                    val want = latestTargetMs.get()
                    if (want >= 0L && kotlin.math.abs(posMs - want) <= 90_000L && lastShownFile == null) {
                        decodeAndDeliver(gen, file, posMs)
                    }
                }
            }
        }.onFailure {
            AppLog.w(TAG, "failed to open seek preview: ${it.message}")
        }.getOrDefault(0L)

        if (opened != 0L) {
            if (released || openGen.get() != gen) {
                runCatching { Thumbnails.close(opened) }
                return 0L
            }
            handle = opened
            runCatching { Thumbnails.prepare(opened, openedPlayheadMs) }
            val schedule = buildPrefetchSchedule(openedDurationMs, openedPlayheadMs, openedChapters)
            if (schedule.isNotEmpty()) {
                runCatching { Thumbnails.wantRow(opened, schedule, !isLowRamDevice) }
            }
        }
        return handle
    }

    /**
     * Instantly displays the nearest cached frame (if any) and throttles live Rust keyframe
     * fetches so pressing & holding D-pad Right/Left updates continuously without cancelling itself.
     */
    fun request(positionMs: Long) {
        if (released) return
        val gen = openGen.get()
        val target = positionMs.coerceAtLeast(0L)
        latestTargetMs.set(target)

        // 1. Instant local cache hit (~2ms) while holding D-pad.
        val nearest = findNearestCached(target)
        if (nearest != null) {
            decodeAndDeliver(gen, nearest.second, nearest.first)
        }

        // 2. Throttled live keyframe fetch so in-flight decodes complete while holding, plus trailing final fetch.
        main.removeCallbacks(idleCloseRunnable)
        main.removeCallbacks(trailingWantRunnable)
        main.postDelayed(trailingWantRunnable, TRAILING_WANT_MS)
        postWorker {
            if (released || openGen.get() != gen) return@postWorker
            val h = ensureHandleOnWorker(gen)
            if (h == 0L) return@postWorker
            val now = SystemClock.uptimeMillis()
            if (now - lastWantUptimeMs >= LIVE_WANT_THROTTLE_MS) {
                decodedSinceOpen = true
                lastWantUptimeMs = now
                runCatching { Thumbnails.want(h, latestTargetMs.get().coerceAtLeast(0L), lastShownMs) }
            }
        }
    }

    fun setBuffering(buffering: Boolean) {
        if (released) return
        val gen = openGen.get()
        postWorker {
            if (released || openGen.get() != gen) return@postWorker
            val h = handle
            if (h != 0L) runCatching { Thumbnails.setBuffering(h, buffering) }
        }
    }

    fun close() {
        openGen.incrementAndGet()
        latestTargetMs.set(-1L)
        lastShownMs = -1L
        main.removeCallbacksAndMessages(null)
        synchronized(cacheLock) { cachedFrames.clear() }
        postWorker {
            lastShownFile = null
            closeHandleOnWorker()
        }
    }

    fun release() {
        if (released) return
        released = true
        openGen.incrementAndGet()
        latestTargetMs.set(-1L)
        main.removeCallbacksAndMessages(null)
        synchronized(cacheLock) { cachedFrames.clear() }
        try {
            worker.execute {
                lastShownFile = null
                closeHandleOnWorker()
                pruneOldCacheDirs()
            }
        } catch (_: RejectedExecutionException) {
            // Already shut down.
        }
        worker.shutdown()
    }

    /** Decodes a tiny (~10 KB) RGB_565 thumbnail for a chapter if already cached nearby on disk. */
    fun cachedChapterThumbnail(positionMs: Long): Bitmap? {
        val nearest = findNearestCached(positionMs, maxGapMs = 60_000L) ?: return null
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(nearest.second.path, opts)
            var sample = 1
            while (opts.outWidth / sample > 160) sample *= 2
            BitmapFactory.decodeFile(
                nearest.second.path,
                BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                    inSampleSize = sample
                },
            )
        }.getOrNull()
    }

    private fun findNearestCached(targetMs: Long, maxGapMs: Long = MAX_NEAREST_GAP_MS): Pair<Long, File>? = synchronized(cacheLock) {
        if (cachedFrames.isEmpty()) return null
        val floor = cachedFrames.floorEntry(targetMs)
        val ceil = cachedFrames.ceilingEntry(targetMs)
        val best = when {
            floor == null -> ceil
            ceil == null -> floor
            (targetMs - floor.key) <= (ceil.key - targetMs) -> floor
            else -> ceil
        } ?: return null
        if (kotlin.math.abs(best.key - targetMs) > maxGapMs) return null
        best.key to best.value
    }

    private inline fun postWorker(crossinline block: () -> Unit) {
        if (released || worker.isShutdown) return
        try {
            worker.execute {
                if (!released) block()
            }
        } catch (_: RejectedExecutionException) {
            // Benign race during teardown.
        }
    }

    private fun decodeAndDeliver(gen: Long, file: File, positionMs: Long) {
        postWorker {
            if (released || openGen.get() != gen) return@postWorker
            if (file.path == lastShownFile) return@postWorker
            val bmp = decodeCompactRgb565(file) ?: return@postWorker
            if (released || openGen.get() != gen) return@postWorker
            lastShownFile = file.path
            lastShownMs = positionMs
            main.post {
                if (released || openGen.get() != gen) return@post
                onFrame(bmp, positionMs)
            }
        }
    }

    private fun resolveThumbFile(srcPath: String): File? {
        val m = THUMBNAIL_PATH.matchEntire(srcPath) ?: return null
        val dir = File(cacheDir, m.groupValues[1])
        return File(dir, "${m.groupValues[2]}.jpg").takeIf { it.isFile }?.also {
            dir.setLastModified(System.currentTimeMillis())
        }
    }

    private fun decodeCompactRgb565(file: File): Bitmap? = runCatching {
        BitmapFactory.decodeFile(file.path, boundsOpts)
        var sample = 1
        while (boundsOpts.outWidth / sample > TARGET_WIDTH_PX) {
            sample *= 2
        }
        decodeOpts.inSampleSize = sample
        BitmapFactory.decodeFile(file.path, decodeOpts)
    }.getOrNull()

    private fun closeHandleOnWorker() {
        val h = handle
        handle = 0L
        if (h != 0L) {
            runCatching { Thumbnails.close(h) }
        }
    }

    private fun pruneOldCacheDirs() {
        val dirs = cacheDir.listFiles { f -> f.isDirectory } ?: return
        val sorted = dirs.sortedBy { it.lastModified() }
        val sizes = sorted.associateWith { dirSize(it) }
        var remainingDirs = sorted.size
        var totalBytes = sizes.values.sum()
        for (d in sorted) {
            if (remainingDirs <= MAX_CACHED_VIDEOS && totalBytes <= MAX_CACHE_BYTES) break
            val bytes = sizes[d] ?: 0L
            if (runCatching { d.deleteRecursively() }.getOrDefault(false)) {
                remainingDirs--
                totalBytes -= bytes
            }
        }
    }

    private fun dirSize(dir: File): Long =
        dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    private companion object {
        const val TAG = "tv-thumbs"
        const val TARGET_WIDTH_PX = 320
        const val MAX_CACHED_VIDEOS = 4
        const val MAX_CACHE_BYTES = 25L * 1024L * 1024L
        const val LIVE_WANT_THROTTLE_MS = 180L
        const val TRAILING_WANT_MS = 140L
        const val IDLE_CLOSE_MS = 8_000L
        const val MAX_NEAREST_GAP_MS = 180_000L
        val THUMBNAIL_PATH = Regex("^/thumbnail/([0-9a-f]{16})/([0-9]+)\\.jpg$")

        @Volatile
        var cachedCaPem: ByteArray? = null

        /** Low-RAM coarse storyboard (<=16 frames) + chapter points so Firestick lmkd never SIGKILLs 4K playback. */
        fun buildPrefetchSchedule(durationMs: Long, playheadMs: Long, chapterTimesMs: LongArray = LongArray(0)): LongArray {
            if (durationMs < 60_000L) return LongArray(0)
            val seen = LinkedHashSet<Long>(20)
            fun addClamped(ms: Long) {
                if (seen.size >= 16) return
                val clamped = ms.coerceIn(5_000L, (durationMs - 5_000L).coerceAtLeast(5_000L))
                val bucket = (clamped / 10_000L) * 10_000L
                seen.add(bucket)
            }
            // Pass 1: 8 coarse points across the entire video for instant fast-seek coverage.
            val coarseStep = (durationMs / 8L).coerceAtLeast(45_000L)
            var t = coarseStep / 2
            while (t < durationMs && seen.size < 8) {
                addClamped(t)
                t += coarseStep
            }
            // Pass 2: Preload chapter thumbnails (up to 6 chapters) so Chapters menu shows previews.
            for (chMs in chapterTimesMs) {
                if (seen.size >= 14) break
                addClamped(chMs + 3_000L)
            }
            // Pass 3: Fill remaining slots ahead of current playhead.
            var ahead = 1
            while (seen.size < 16 && ahead <= 4) {
                addClamped(playheadMs + ahead * 45_000L)
                ahead++
            }
            return seen.toLongArray()
        }
    }
}
