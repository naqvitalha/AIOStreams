package io.github.viren070.aiostreams.tv.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import io.github.viren070.aiostreams.logs.AppLog
import io.github.viren070.aiostreams.mpv.MpvEngine
import io.github.viren070.aiostreams.natives.Thumbnails
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-WebView, single-thumbnail seek preview powered directly by Rust `Thumbnails` JNI.
 * Decodes directly from disk cache as compact RGB_565 (~65-115 KB RAM), with instant stale-request
 * cancellation, reusable temp decode buffer, and bounded disk cache.
 */
class NativeSeekPreview(
    context: Context,
    private val onFrame: (bitmap: Bitmap, positionMs: Long) -> Unit,
) {
    private val appContext = context.applicationContext
    private val cacheDir = File(appContext.cacheDir, "tv_thumbnails")
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tv-seek-preview").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    private val openGen = AtomicLong(0L)
    private val wantSeq = AtomicLong(0L)

    // Accessed only on worker thread:
    private var handle: Long = 0L
    private val tempStorage = ByteArray(16 * 1024)
    private val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    private val decodeOpts = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.RGB_565
        inTempStorage = tempStorage
    }
    @Volatile private var lastShownMs: Long = -1L
    @Volatile private var released = false

    fun open(url: String, headers: Map<String, String>, playheadMs: Long, buffering: Boolean) {
        if (released || !url.startsWith("http", ignoreCase = true)) return
        val gen = openGen.incrementAndGet()
        lastShownMs = -1L
        val flatHeaders = headers.flatMap { listOf(it.key, it.value) }.toTypedArray()
        postWorker {
            if (released || openGen.get() != gen) return@postWorker
            closeHandleOnWorker()
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val roots = cachedCaPem ?: runCatching { MpvEngine.trustedRoots(appContext).toByteArray() }
                .getOrNull()?.also { cachedCaPem = it }
            val opened = runCatching {
                Thumbnails.open(url, flatHeaders, roots, cacheDir.path, buffering) { kind, _, posMs, src, err ->
                    if (err != null) {
                        AppLog.i(TAG, "seek preview unavailable: $err")
                        return@open
                    }
                    if (kind != Thumbnails.KIND_SEEK || src == null) return@open
                    if (released || openGen.get() != gen) return@open
                    decodeAndDeliver(gen, wantSeq.get(), src, posMs)
                }
            }.onFailure {
                AppLog.w(TAG, "failed to open seek preview: ${it.message}")
            }.getOrDefault(0L)

            if (opened != 0L) {
                if (released || openGen.get() != gen) {
                    runCatching { Thumbnails.close(opened) }
                } else {
                    handle = opened
                    runCatching { Thumbnails.prepare(opened, playheadMs.coerceAtLeast(0L)) }
                }
            }
        }
    }

    /** Requests a single keyframe preview for [positionMs]; older pending decodes are dropped instantly. */
    fun request(positionMs: Long) {
        if (released) return
        val gen = openGen.get()
        wantSeq.incrementAndGet()
        val target = positionMs.coerceAtLeast(0L)
        postWorker {
            if (released || openGen.get() != gen) return@postWorker
            val h = handle
            if (h != 0L) {
                runCatching { Thumbnails.want(h, target, lastShownMs) }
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
        wantSeq.incrementAndGet()
        lastShownMs = -1L
        main.removeCallbacksAndMessages(null)
        postWorker { closeHandleOnWorker() }
    }

    fun release() {
        if (released) return
        released = true
        openGen.incrementAndGet()
        wantSeq.incrementAndGet()
        main.removeCallbacksAndMessages(null)
        try {
            worker.execute {
                closeHandleOnWorker()
                pruneOldCacheDirs()
            }
        } catch (_: RejectedExecutionException) {
            // Already shut down.
        }
        worker.shutdown()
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

    private fun decodeAndDeliver(gen: Long, expectedSeq: Long, srcPath: String, positionMs: Long) {
        val file = resolveThumbFile(srcPath) ?: return
        postWorker {
            if (released || openGen.get() != gen || wantSeq.get() != expectedSeq) return@postWorker
            val bmp = decodeCompactRgb565(file) ?: return@postWorker
            if (released || openGen.get() != gen || wantSeq.get() != expectedSeq) {
                return@postWorker
            }
            lastShownMs = positionMs
            main.post {
                if (released || openGen.get() != gen || wantSeq.get() != expectedSeq) return@post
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
        val THUMBNAIL_PATH = Regex("^/thumbnail/([0-9a-f]{16})/([0-9]+)\\.jpg$")

        @Volatile
        var cachedCaPem: ByteArray? = null
    }
}
