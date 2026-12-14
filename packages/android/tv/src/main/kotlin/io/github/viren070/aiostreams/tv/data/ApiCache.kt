package io.github.viren070.aiostreams.tv.data

import io.github.viren070.aiostreams.tv.api.JellyfinClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import java.io.File
import java.security.MessageDigest
import java.util.LinkedHashMap

/**
 * Bounded stale-while-revalidate JSON cache for instant cold startup and instant repeat visits.
 * Keeps a tiny in-memory LRU (cleared on memory trim / playback) backed by disk files under cacheDir.
 */
class ApiCache(
    cacheRootDir: File,
    private val ioScope: CoroutineScope,
) {
    private val dir = File(cacheRootDir, DIR_NAME)
    private val json = JellyfinClient.json
    private val memLock = Any()
    private val mem = object : LinkedHashMap<String, String>(MEM_MAX_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean =
            size > MEM_MAX_ENTRIES
    }
    @Volatile private var writesSincePrune = 0

    suspend fun <T> read(
        scopeKey: String,
        key: String,
        deserializer: DeserializationStrategy<T>,
    ): T? {
        val fullKey = "$scopeKey|$key"
        val raw = synchronized(memLock) { mem[fullKey] } ?: withContext(Dispatchers.IO) {
            val file = fileFor(fullKey)
            if (!file.isFile) return@withContext null
            runCatching { file.readText() }.getOrNull()?.also { text ->
                file.setLastModified(System.currentTimeMillis())
                synchronized(memLock) { mem[fullKey] = text }
            }
        } ?: return null

        return withContext(Dispatchers.IO) {
            runCatching { json.decodeFromString(deserializer, raw) }.getOrNull()
        }
    }

    /** Serializes & writes asynchronously on ioScope; returns true if JSON changed from cached copy. */
    fun <T> write(
        scopeKey: String,
        key: String,
        serializer: SerializationStrategy<T>,
        value: T,
    ) {
        val fullKey = "$scopeKey|$key"
        ioScope.launch {
            val encoded = runCatching { json.encodeToString(serializer, value) }.getOrNull() ?: return@launch
            val unchanged = synchronized(memLock) {
                val prev = mem[fullKey]
                mem[fullKey] = encoded
                prev == encoded
            }
            if (unchanged && fileFor(fullKey).isFile) return@launch
            runCatching {
                if (!dir.exists()) dir.mkdirs()
                val target = fileFor(fullKey)
                val tmp = File(dir, "${target.name}.tmp")
                tmp.writeText(encoded)
                if (!tmp.renameTo(target)) {
                    target.writeText(encoded)
                    tmp.delete()
                }
            }
            if (++writesSincePrune >= PRUNE_EVERY_WRITES) {
                writesSincePrune = 0
                pruneDiskLocked()
            }
        }
    }

    fun remove(scopeKey: String, key: String) {
        val fullKey = "$scopeKey|$key"
        synchronized(memLock) { mem.remove(fullKey) }
        ioScope.launch {
            runCatching { fileFor(fullKey).delete() }
        }
    }

    fun evictMemory() {
        synchronized(memLock) { mem.clear() }
    }

    fun clearAll() {
        evictMemory()
        ioScope.launch {
            clearAllBlocking()
        }
    }

    fun clearAllBlocking() {
        evictMemory()
        runCatching { dir.deleteRecursively() }
    }

    private fun fileFor(fullKey: String): File = File(dir, "${sha256Hex(fullKey)}.json")

    private fun pruneDiskLocked() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
        var totalBytes = files.sumOf { it.length() }
        if (files.size <= MAX_DISK_FILES && totalBytes <= MAX_DISK_BYTES) return
        val sorted = files.sortedBy { it.lastModified() }
        var remaining = sorted.size
        for (f in sorted) {
            if (remaining <= MAX_DISK_FILES && totalBytes <= MAX_DISK_BYTES) break
            val len = f.length()
            if (f.delete()) {
                remaining--
                totalBytes -= len
            }
        }
    }

    companion object {
        private const val DIR_NAME = "api_cache"
        private const val MEM_MAX_ENTRIES = 24
        private const val MAX_DISK_FILES = 250
        private const val MAX_DISK_BYTES = 15L * 1024L * 1024L
        private const val PRUNE_EVERY_WRITES = 20

        internal fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            val out = CharArray(digest.size * 2)
            val hex = "0123456789abcdef"
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                out[i * 2] = hex[v ushr 4]
                out[i * 2 + 1] = hex[v and 0x0F]
            }
            return String(out)
        }
    }
}
