package io.github.viren070.aiostreams.natives

/** Seek-bar thumbnails decoded from keyframes outside the players and cached on disk. */
object Thumbnails {
    const val KIND_SEEK = 0
    const val KIND_ROW = 1
    const val KIND_KEPT = 2
    const val KIND_CACHE = 3

    init {
        System.loadLibrary("aiostreams_native")
    }

    fun interface Listener {
        /**
         * A cached JPEG at `path` for `requestMs` (decoded from keyframe `positionMs`),
         * or with `error`, none for the file. Runs on a background thread.
         */
        fun onThumbnail(kind: Int, requestMs: Long, positionMs: Long, path: String?, error: String?)
    }

    @JvmStatic
    external fun open(
        url: String,
        headers: Array<String>,
        caPem: ByteArray?,
        cacheDir: String,
        buffering: Boolean,
        listener: Listener,
    ): Long

    @JvmStatic
    external fun prepare(handle: Long, playheadMs: Long)

    @JvmStatic
    external fun want(handle: Long, positionMs: Long, showingMs: Long)

    @JvmStatic
    external fun wantRow(handle: Long, positionsMs: LongArray, fetch: Boolean)

    @JvmStatic
    external fun keep(handle: Long, positionsMs: LongArray)

    @JvmStatic
    external fun setBuffering(handle: Long, buffering: Boolean)

    @JvmStatic
    external fun close(handle: Long)
}
