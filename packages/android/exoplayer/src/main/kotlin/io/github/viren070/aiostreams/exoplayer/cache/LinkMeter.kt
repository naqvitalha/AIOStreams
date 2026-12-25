package io.github.viren070.aiostreams.exoplayer.cache

import android.os.SystemClock

/** Bytes a second the link delivers while it's read without pause, averaged over the last few seconds. */
internal class LinkMeter {
    var speed = 0.0
        private set
    private var bytes = 0L
    private var ns = 0L
    private var lastNs = 0L

    /** The next read follows a wait, which isn't the link's time. */
    fun pause() {
        lastNs = 0
    }

    fun add(count: Int) {
        val now = SystemClock.elapsedRealtimeNanos()
        if (lastNs != 0L) {
            bytes += count
            ns += now - lastNs
            if (ns >= SAMPLE_NS) {
                val sample = bytes * 1e9 / ns
                speed = if (speed == 0.0) sample else speed * 0.7 + sample * 0.3
                bytes = 0
                ns = 0
            }
        }
        lastNs = now
    }

    private companion object {
        const val SAMPLE_NS = 500_000_000L
    }
}

/** Live 1-second sliding-window download speedometer in bytes/sec (drops to 0 when idle). */
internal class DownloadSpeedometer(
    private val clockNs: () -> Long = SystemClock::elapsedRealtimeNanos,
) {
    private val bucketIds = LongArray(BUCKETS) { Long.MIN_VALUE }
    private val bucketBytes = LongArray(BUCKETS)

    @Synchronized
    fun add(count: Int) {
        if (count <= 0) return
        val bucket = clockNs() / BUCKET_NS
        val slot = Math.floorMod(bucket, BUCKETS)
        if (bucketIds[slot] != bucket) {
            bucketIds[slot] = bucket
            bucketBytes[slot] = 0L
        }
        bucketBytes[slot] += count.toLong()
    }

    @Synchronized
    fun bytesPerSecond(): Long {
        val nowBucket = clockNs() / BUCKET_NS
        var total = 0L
        for (i in 0 until BUCKETS) {
            val age = nowBucket - bucketIds[i]
            if (age in 0 until BUCKETS) total += bucketBytes[i]
        }
        return total
    }

    @Synchronized
    fun reset() {
        bucketIds.fill(Long.MIN_VALUE)
        bucketBytes.fill(0L)
    }

    private companion object {
        const val BUCKETS = 10
        const val BUCKET_NS = 100_000_000L
    }
}
