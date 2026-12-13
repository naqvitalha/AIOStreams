package io.github.viren070.aiostreams.tv

import android.app.Application
import android.content.ComponentCallbacks2
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowHardware
import coil3.request.allowRgb565
import io.github.viren070.aiostreams.logs.AppLog
import io.github.viren070.aiostreams.tv.data.ApiCache
import io.github.viren070.aiostreams.tv.data.LastVersionStore
import io.github.viren070.aiostreams.tv.data.PendingStopStore
import io.github.viren070.aiostreams.tv.data.RecentSearchesStore
import io.github.viren070.aiostreams.tv.data.TvSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import java.io.File
import java.util.concurrent.TimeUnit

object ImageBudget {
    const val MEMORY_CACHE_BYTES: Long = 18L * 1024L * 1024L
    const val DISK_CACHE_BYTES: Long = 50L * 1024L * 1024L
    const val MAX_HTTP_REQUESTS: Int = 32
    const val MAX_HTTP_REQUESTS_PER_HOST: Int = 16
}

class TvApp : Application(), SingletonImageLoader.Factory {

    @Volatile
    private var createdImageLoader: ImageLoader? = null

    /** Process-lifetime IO scope for final playback-stop reports and async preference writes. */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Single shared store across browse/details and playback (avoids split-brain cache). */
    val lastVersionStore: LastVersionStore by lazy { LastVersionStore(this, appScope) }
    val pendingStopStore: PendingStopStore by lazy { PendingStopStore(this) }
    val apiCache: ApiCache by lazy { ApiCache(cacheDir, appScope) }
    val recentSearchesStore: RecentSearchesStore by lazy { RecentSearchesStore(this) }
    val settingsStore: TvSettingsStore by lazy { TvSettingsStore(this) }

    /** Single shared HTTP client for API calls and artwork; created lazily on first use. */
    val httpClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = ImageBudget.MAX_HTTP_REQUESTS
            maxRequestsPerHost = ImageBudget.MAX_HTTP_REQUESTS_PER_HOST
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        AppLog.open(File(filesDir, "logs"))
    }

    override fun newImageLoader(context: android.content.Context): ImageLoader {
        val appContext = context.applicationContext
        val loader = ImageLoader.Builder(appContext)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { httpClient }))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(ImageBudget.MEMORY_CACHE_BYTES)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(appContext.cacheDir, "images").toOkioPath())
                    .maxSizeBytes(ImageBudget.DISK_CACHE_BYTES)
                    .build()
            }
            .allowRgb565(true)
            .allowHardware(true)
            .build()
        createdImageLoader = loader
        return loader
    }

    fun clearImageMemoryCache() {
        createdImageLoader?.memoryCache?.clear()
        apiCache.evictMemory()
    }

    /** Clears Coil's memory & disk cache safely through its open DiskLruCache journal. */
    fun clearImageDiskCacheBlocking() {
        val loader = createdImageLoader
        loader?.memoryCache?.clear()
        val disk = loader?.diskCache
        if (disk != null) {
            runCatching { disk.clear() }
        } else {
            runCatching { File(cacheDir, "images").deleteRecursively() }
        }
    }

    @Suppress("DEPRECATION") // API 30 Fire TV still dispatches TRIM_MEMORY_RUNNING_LOW under foreground memory pressure.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            clearImageMemoryCache()
        }
    }
}
