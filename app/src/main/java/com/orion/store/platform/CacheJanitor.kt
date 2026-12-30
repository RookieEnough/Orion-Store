package com.orion.store.platform

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Keeps the on-disk caches of an installed build within bounds, so an update never leaves the app feeding on data from the
 * previous one. Users were fixing post-update slowness by clearing Orion's cache by hand; that is exactly what this does,
 * automatically and only when it is needed.
 *
 * Three jobs, all off the main thread:
 *  1. A format stamp. When the stored format differs from [CACHE_FORMAT], the caches written by an older build are dropped
 *     once. This is the "clear the cache after updating" step, done for the user.
 *  2. Budgets. The HTTP and image caches are trimmed when they grow past [HTTP_BUDGET] / [IMAGE_BUDGET] bytes; a bloated
 *     cache slows every launch down and never shrinks by itself.
 *  3. Age. Parsed catalog and release-note copies older than [MAX_AGE_MS] are removed, since they are refetched anyway.
 */
object CacheJanitor {
    /** Bump when a release changes a cache's shape. Existing installs then drop it once instead of misreading it. */
    const val CACHE_FORMAT = 1

    private const val HTTP_BUDGET = 24L * 1024 * 1024
    private const val IMAGE_BUDGET = 128L * 1024 * 1024
    private const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000

    /** Cache files that are safe to drop: everything here is refetched from the network. */
    private val STAMPED_FILES = listOf(
        "catalog.json", "releases.json", "shizu_cache_v1.json", "magisk_cache_v2.json", "upstream_etags.json",
    )
    private val STAMPED_DIRS = listOf("http", "image_cache", "coil3_disk_cache", "orbit_icons")

    /**
     * Runs the maintenance pass and returns the number of bytes freed, so a caller can log or surface it.
     * [storedFormat] is the value persisted in settings; it is reported back through [onFormat] when the pass changes it.
     */
    suspend fun maintain(ctx: Context, storedFormat: Int, onFormat: (Int) -> Unit): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        val files = ctx.filesDir
        val cache = ctx.cacheDir

        // 1. Caches from an older build are not trusted: drop them once, then record the current format.
        if (storedFormat != CACHE_FORMAT) {
            STAMPED_FILES.forEach { name -> freed += deleteOrNull(File(files, name)) }
            STAMPED_DIRS.forEach { name -> freed += deleteOrNull(File(cache, name)) }
            onFormat(CACHE_FORMAT)
        }

        // 2. Budgets: the HTTP cache and Coil's disk cache only ever grow on their own.
        freed += trim(cache.resolve("http"), HTTP_BUDGET)
        listOf("image_cache", "coil3_disk_cache", "coil_cache", "coil_image_cache").forEach { freed += trim(cache.resolve(it), IMAGE_BUDGET) }

        // 3. Age: a parsed copy older than two weeks costs more to keep than to refetch.
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        listOf("catalog.json", "releases.json").forEach { name ->
            val f = File(files, name)
            if (f.isFile && f.lastModified() in 1 until cutoff) freed += deleteOrNull(f)
        }
        freed
    }

    /** Deletes [dir] entirely when it is over [budget]; returns the bytes freed. */
    private fun trim(dir: File, budget: Long): Long {
        if (!dir.isDirectory) return 0
        val used = sizeOf(dir)
        if (used <= budget) return 0
        return if (runCatching { dir.deleteRecursively() }.getOrDefault(false)) used else 0
    }

    private fun deleteOrNull(f: File): Long {
        val n = if (f.isDirectory) sizeOf(f) else f.length()
        return if (runCatching { f.deleteRecursively() }.getOrDefault(false)) n else 0
    }

    private fun sizeOf(f: File): Long = runCatching {
        if (f.isFile) f.length() else f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)
}
