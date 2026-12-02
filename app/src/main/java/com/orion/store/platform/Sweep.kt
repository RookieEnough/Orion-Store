package com.orion.store.platform

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Orion Sweep: what is actually filling this phone, and what can safely go.
 *
 * Everything here is either a framework call or a directory walk, so the feature costs no dependency
 * and no native code. Three measurements, each with its own permission reality:
 *
 *  - the volume and Orion's own caches never need anything, so that part always works;
 *  - leftovers in `Android/data`, `Android/obb` and `Android/media` need all-files access, because
 *    Android hides those trees from apps without it. A refused listing is reported, never guessed at;
 *  - the per-app breakdown needs the usage-access app-op, which is why [usageAccess] is surfaced to
 *    the screen instead of being silently ignored.
 *
 * Nothing is deleted without the caller naming exactly what it wants removed, and [deleteOrphans]
 * re-checks that each target is a single, direct child of one of the three known roots.
 */
object Sweep {

    data class Volume(val total: Long, val free: Long) {
        val used get() = (total - free).coerceAtLeast(0L)
        val fraction get() = if (total <= 0L) 0f else used.toFloat() / total
    }

    /** One installed app's footprint. [cache] is the part Android may drop without asking anyone. */
    data class AppUse(val pkg: String, val label: String, val cache: Long, val data: Long, val apk: Long, val launchable: Boolean = true) {
        val total get() = cache + data + apk
    }

    /** A directory under one of the three roots whose package is no longer installed. */
    data class Orphan(val path: String, val pkg: String, val bytes: Long)

    data class Report(
        val volume: Volume,
        val ownCache: Long,
        val orphans: List<Orphan>,
        val apps: List<AppUse>,
        val usageAccess: Boolean,
        /** A root exists but would not list, which means all-files access is missing. */
        val blocked: Boolean,
    ) {
        val orphanBytes get() = orphans.sumOf { it.bytes }
        val reclaimable get() = ownCache + orphanBytes
        val appCache get() = apps.sumOf { it.cache }
        val tidy get() = reclaimable == 0L && appCache == 0L
    }

    /** Generous bound sorted user-apps-first so every user app's cache is measured without unbounded stalls. */
    private const val MAX_APPS = 500

    /** Android keeps small baseline ART/profile metadata reported as cache even after clearing. */
    const val MIN_CLEARABLE_CACHE_BYTES = 64L * 1024L

    private val labelCache = ConcurrentHashMap<String, String>()
    private val previewCache = object : LruCache<String, Preview>(120) {}
    @Volatile var lastVolume: Volume? = null
        private set
    @Volatile var lastReport: Report? = null
        private set
    @Volatile var lastScanAt: Long = 0L
        private set

    fun invalidateReportCache() {
        lastReport = null
        lastScanAt = 0L
    }

    /** The three places Android keeps per-package data outside the app's own sandbox. */
    private val ROOT_NAMES = listOf("Android/data", "Android/obb", "Android/media")

    /** Standard top-level shared storage folders that must never be flagged as empty junk directories. */
    private val PROTECTED_TOP_DIRS = setOf(
        "android", "alarms", "audiobooks", "dcim", "documents", "download",
        "movies", "music", "notifications", "pictures", "podcasts", "recordings", "ringtones",
    )

    @Suppress("DEPRECATION")
    private fun roots(ctx: Context? = null): List<File> {
        val bases = LinkedHashSet<String>()
        runCatching { Environment.getExternalStorageDirectory()?.absolutePath }.getOrNull()?.let { bases += it }
        ctx?.let { c ->
            runCatching {
                c.getExternalFilesDirs(null).forEach { dir ->
                    // dir is <volume>/Android/data/<pkg>/files -> climb to <volume>
                    val vol = dir?.parentFile?.parentFile?.parentFile?.parentFile?.absolutePath
                    if (!vol.isNullOrBlank()) bases += vol
                }
            }
        }
        return bases.flatMap { base -> ROOT_NAMES.map { File(base, it) } }
    }

    /** Android only reveals per-app storage to apps the user granted usage access. */
    @Suppress("DEPRECATION")
    fun usageAccess(ctx: Context): Boolean = runCatching {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName) == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    /** Before Android 11 every app could read the shared storage trees, so all-files access is implied. */
    fun allFiles(ctx: Context): Boolean = Build.VERSION.SDK_INT < 30 || runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)

    fun volume(): Volume = runCatching {
        val st = StatFs(Environment.getDataDirectory().absolutePath)
        Volume(st.totalBytes, st.availableBytes).also { lastVolume = it }
    }.getOrDefault(lastVolume ?: Volume(0L, 0L))

    /** Bounded so one pathological folder cannot stall the scan. */
    private fun size(f: File): Long = runCatching {
        if (f.isFile) f.length() else f.walkTopDown().maxDepth(8).filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    fun cacheBytes(ctx: Context): Long = listOfNotNull(ctx.cacheDir, ctx.externalCacheDir, ctx.codeCacheDir).sumOf { size(it) }

    @Suppress("DEPRECATION")
    suspend fun scan(ctx: Context): Report = withContext(Dispatchers.IO) {
        coroutineScope {
            val installedDeferred = async {
                runCatching {
                    val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES
                    ctx.packageManager.getInstalledPackages(flags).mapTo(HashSet()) { it.packageName }
                }.getOrDefault(HashSet())
            }
            val ownCacheDeferred = async { cacheBytes(ctx) }
            val volumeDeferred = async { volume() }
            val access = usageAccess(ctx)
            val appsDeferred = async { if (access) appUses(ctx) else emptyList() }
            val installed = installedDeferred.await()

            val rootResults = roots(ctx).map { root ->
                async {
                    val list = ArrayList<Orphan>()
                    var rootBlocked = false
                    val kids = runCatching { root.listFiles() }.getOrNull()
                    if (kids == null) {
                        if (runCatching { root.exists() }.getOrDefault(false)) rootBlocked = true
                    } else {
                        for (k in kids) {
                            if (!runCatching { k.isDirectory }.getOrDefault(false)) continue
                            val name = k.name
                            // Package-shaped names only: a dot rules out media folders people created themselves.
                            if (name.isEmpty() || name.startsWith(".") || !name.contains('.')) continue
                            if (name in installed) continue
                            list += Orphan(k.absolutePath, name, size(k))
                        }
                    }
                    list to rootBlocked
                }
            }.awaitAll()

            val orphans = rootResults.flatMap { it.first }.sortedByDescending { it.bytes }
            val blocked = rootResults.any { it.second }

            Report(
                volume = volumeDeferred.await(),
                ownCache = ownCacheDeferred.await(),
                orphans = orphans,
                apps = appsDeferred.await(),
                usageAccess = access,
                blocked = blocked,
            ).also {
                lastReport = it
                lastScanAt = System.currentTimeMillis()
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun appUses(ctx: Context): List<AppUse> {
        if (Build.VERSION.SDK_INT < 26) return emptyList()
        return runCatching {
            val stats = ctx.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
            val storage = ctx.getSystemService(Context.STORAGE_SERVICE) as StorageManager
            val uuid = storage.getUuidForPath(Environment.getDataDirectory())
            val user = Process.myUserHandle()
            val pm = ctx.packageManager
            val launchablePkgs = HashSet<String>().apply {
                runCatching {
                    val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    pm.queryIntentActivities(mainIntent, 0).forEach { ri ->
                        ri.activityInfo?.packageName?.let(::add)
                    }
                }
                runCatching {
                    val tvIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                    pm.queryIntentActivities(tvIntent, 0).forEach { ri ->
                        ri.activityInfo?.packageName?.let(::add)
                    }
                }
            }
            val sortedApps = pm.getInstalledApplications(0).sortedBy { info ->
                (info.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
            }.take(MAX_APPS)
            val gate = Semaphore(8)
            coroutineScope {
                sortedApps.map { info ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val pkg = info.packageName
                            val hasLauncher = pkg in launchablePkgs
                            val s = runCatching { stats.queryStatsForPackage(uuid, pkg, user) }.getOrNull()
                                ?: return@withPermit null
                            val cacheBytes = s.cacheBytes
                            // Only decode APK resource labels when useful (cached, launchable, or notable cache).
                            val label = labelCache[pkg] ?: if (hasLauncher || cacheBytes >= MIN_CLEARABLE_CACHE_BYTES) {
                                runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(pkg).also { labelCache[pkg] = it }
                            } else pkg
                            AppUse(pkg, label, cacheBytes, s.dataBytes, s.appBytes, hasLauncher)
                        }
                    }
                }.awaitAll().filterNotNull()
            }.sortedWith(compareByDescending<AppUse> { it.cache }.thenByDescending { it.total })
        }.getOrDefault(emptyList())
    }

    /** Frees Orion's own caches. These directories belong to us, so no permission is involved. */
    suspend fun cleanCache(ctx: Context): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        for (dir in listOfNotNull(ctx.cacheDir, ctx.externalCacheDir, ctx.codeCacheDir)) {
            val kids = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (k in kids) {
                val n = size(k)
                if (runCatching { k.deleteRecursively() }.getOrDefault(false)) freed += n
            }
        }
        freed
    }

    /**
     * Deletes exactly the children that were reported. The parent must be one of the known
     * roots, so a path that was tampered with between the scan and the tap cannot escape them.
     */
    suspend fun deleteOrphans(orphans: List<Orphan>, ctx: Context? = null): Long = withContext(Dispatchers.IO) {
        val allowed = roots(ctx).map { it.absolutePath.trimEnd('/') }.toSet()
        var freed = 0L
        for (o in orphans) {
            val f = File(o.path)
            val parent = f.parent ?: continue
            if (parent.trimEnd('/') !in allowed) continue
            if (runCatching { f.deleteRecursively() }.getOrDefault(false)) freed += o.bytes
        }
        freed
    }

    // ----------------------------------------------------------------- SystemCleaner
    // SD Maid's SystemCleaner, scoped to what Orion can delete without risking anyone's data:
    // leftovers in Download, thumbnail caches, and the diagnostic directories under /data.

    /** One filter bucket. Every file in a bucket shares a fate, so the user picks buckets, not files. */
    enum class JunkKind { INSTALLERS, TEMP, THUMBS, EMPTY_DIRS, TRACES }

    data class JunkItem(val path: String, val bytes: Long, val dir: Boolean = false)

    data class Junk(val kind: JunkKind, val items: List<JunkItem>) {
        val bytes get() = items.sumOf { it.bytes }
    }

    data class JunkReport(val buckets: List<Junk>, val blocked: Boolean) {
        val bytes get() = buckets.sumOf { it.bytes }
        val count get() = buckets.sumOf { it.items.size }
    }

    private val INSTALLER_EXT = listOf(".apk", ".apks", ".xapk", ".apkm")
    private val TEMP_EXT = listOf(".tmp", ".temp", ".log", ".bak", ".crdownload", ".part", ".tombstone", ".crash", ".dmp")

    /** Fixed literals only. Nothing here is ever assembled from user input, so no shell quoting is involved. */
    private val TRACE_PATHS = listOf("/data/anr", "/data/tombstones", "/data/log", "/data/system/dropbox")

    @Suppress("DEPRECATION")
    private fun shared(): File = Environment.getExternalStorageDirectory()

    private fun isEmptyDir(f: File): Boolean = runCatching { f.listFiles()?.isEmpty() == true }.getOrDefault(false)

    /** The only place a Sweep deletion may point: somewhere below the shared storage root, never the root itself. */
    @Suppress("DEPRECATION")
    private fun insideShared(f: File): Boolean {
        val root = shared().absolutePath.trimEnd('/')
        val p = f.absolutePath
        return p.startsWith("$root/") && p != root
    }

    /**
     * Download and thumbnail caches only. Personal media is never walked, which keeps the scan fast and
     * means a mis-tap cannot reach a photo. A refused listing is reported as [JunkReport.blocked].
     */
    suspend fun scanJunk(ctx: Context): JunkReport = withContext(Dispatchers.IO) {
        val buckets = LinkedHashMap<JunkKind, MutableList<JunkItem>>()
        for (k in JunkKind.entries) buckets[k] = ArrayList()
        val seenThumbs = HashSet<String>()
        var blocked = false

        val download = File(shared(), "Download")
        val kids = runCatching { download.listFiles() }.getOrNull()
        if (kids == null && runCatching { download.exists() }.getOrDefault(false)) blocked = true
        if (kids != null) {
            runCatching {
                download.walkTopDown().maxDepth(5).forEach { f ->
                    if (f == download) return@forEach
                    if (runCatching { f.isDirectory }.getOrDefault(false)) {
                        when {
                            f.name == ".thumbnails" -> if (seenThumbs.add(f.absolutePath)) {
                                buckets[JunkKind.THUMBS]!! += JunkItem(f.absolutePath, size(f), true)
                            }
                            isEmptyDir(f) -> buckets[JunkKind.EMPTY_DIRS]!! += JunkItem(f.absolutePath, 0L, true)
                        }
                    } else {
                        val n = f.name.lowercase()
                        val s = runCatching { f.length() }.getOrDefault(0L)
                        when {
                            INSTALLER_EXT.any { n.endsWith(it) } -> buckets[JunkKind.INSTALLERS]!! += JunkItem(f.absolutePath, s)
                            TEMP_EXT.any { n.endsWith(it) } -> buckets[JunkKind.TEMP]!! += JunkItem(f.absolutePath, s)
                        }
                    }
                }
            }
        }

        // Thumbnail caches sit inside media roots (DCIM/.thumbnails, Pictures/.thumbnails, etc.) and unused top-level folders.
        runCatching {
            shared().listFiles()?.forEach { top ->
                if (!runCatching { top.isDirectory }.getOrDefault(false)) return@forEach
                val lowerTop = top.name.lowercase()
                if (lowerTop == "android" || lowerTop == "download") return@forEach
                if (lowerTop !in PROTECTED_TOP_DIRS && !top.name.startsWith(".") && isEmptyDir(top)) {
                    buckets[JunkKind.EMPTY_DIRS]!! += JunkItem(top.absolutePath, 0L, true)
                }
                top.walkTopDown().maxDepth(3).forEach { sub ->
                    if (runCatching { sub.isDirectory }.getOrDefault(false) && sub.name == ".thumbnails") {
                        if (seenThumbs.add(sub.absolutePath)) {
                            buckets[JunkKind.THUMBS]!! += JunkItem(sub.absolutePath, size(sub), true)
                        }
                    }
                }
            }
        }

        JunkReport(buckets.map { (k, v) -> Junk(k, v) }.filter { it.items.isNotEmpty() }, blocked)
    }

    /** Diagnostic directories are unreadable to the app process, so their size comes from the elevated shell. */
    suspend fun scanTraces(tracker: AppTracker): List<JunkItem> {
        val out = ArrayList<JunkItem>()
        for (p in TRACE_PATHS) {
            val kb = runCatching { tracker.runPrivileged("du -sk $p 2>/dev/null | cut -f1").trim().toLongOrNull() }.getOrNull() ?: continue
            if (kb > 0L) out += JunkItem(p, kb * 1024L, true)
        }
        return out
    }

    /** Deepest path first, so removing an empty parent can never strand a child that is also queued. */
    suspend fun cleanJunk(selected: List<Junk>): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        for (j in selected) {
            if (j.kind == JunkKind.TRACES) continue
            for (item in j.items.sortedByDescending { it.path.length }) {
                val f = File(item.path)
                if (!insideShared(f)) continue
                if (runCatching { f.deleteRecursively() }.getOrDefault(false)) freed += item.bytes
            }
        }
        freed
    }

    /** Traces live under /data, so they are removed through the elevated shell rather than by this process. */
    suspend fun cleanTraces(tracker: AppTracker): Long {
        var freed = 0L
        for (p in TRACE_PATHS) {
            val before = runCatching { tracker.runPrivileged("du -sk $p 2>/dev/null | cut -f1").trim().toLongOrNull() }.getOrNull() ?: continue
            if (before <= 0L) continue
            if (runCatching { tracker.runPrivileged("rm -rf $p/*") }.isSuccess) freed += before * 1024L
        }
        return freed
    }

    // ----------------------------------------------------------------- previews

    /**
     * What an item actually is, so the review list can show the thing rather than its filename.
     *
     *  - an APK gets its real app icon, label and version, read straight from the archive;
     *  - an image gets a decoded thumbnail;
     *  - anything else returns nothing and the caller falls back to a file-type glyph.
     */
    data class Preview(val label: String?, val detail: String?, val art: Bitmap?)

    private val IMAGE_EXT = listOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp")

    private fun drawableToBitmap(d: Drawable, size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, size, size)
        d.draw(Canvas(bmp))
        return bmp
    }

    /** Scaled down while decoding, so a 4000px thumbnail cannot cost 60 MB to preview. */
    private fun decodeThumb(path: String, size: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (bounds.outWidth / sample > size * 2 || bounds.outHeight / sample > size * 2) sample *= 2
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    @Suppress("DEPRECATION")
    suspend fun previewOf(ctx: Context, path: String, sizePx: Int = 128): Preview = withContext(Dispatchers.IO) {
        val mtime = runCatching { File(path).lastModified() }.getOrDefault(0L)
        val cacheKey = "$path:$mtime:$sizePx"
        previewCache.get(cacheKey)?.let { return@withContext it }
        val name = path.substringAfterLast('/')
        val lower = name.lowercase()
        val result = runCatching {
            if (INSTALLER_EXT.any { lower.endsWith(it) }) {
                val pm = ctx.packageManager
                val info = pm.getPackageArchiveInfo(path, 0)
                if (info != null) {
                    info.applicationInfo?.apply {
                        // Without these two the icon loader has no archive to read from.
                        sourceDir = path
                        publicSourceDir = path
                    }
                    val label = runCatching { info.applicationInfo?.loadLabel(pm)?.toString() }.getOrNull()
                    val art = runCatching { info.applicationInfo?.loadIcon(pm)?.let { drawableToBitmap(it, sizePx) } }.getOrNull()
                    return@runCatching Preview(label, info.versionName, art)
                }
            }
            if (IMAGE_EXT.any { lower.endsWith(it) }) {
                return@runCatching Preview(null, null, decodeThumb(path, sizePx))
            }
            Preview(null, null, null)
        }.getOrDefault(Preview(null, null, null))
        previewCache.put(cacheKey, result)
        result
    }

    /** Last-modified, shown next to the size so an old leftover is obvious at a glance. */
    fun modified(path: String): Long? = runCatching { File(path).lastModified() }.getOrNull()?.takeIf { it > 0L }

    fun formatSize(bytes: Long): String {
        val units = listOf("B", "KB", "MB", "GB", "TB")
        var v = bytes.coerceAtLeast(0L).toDouble()
        var i = 0
        while (v >= 1024.0 && i < units.lastIndex) { v /= 1024.0; i++ }
        val text = if (i == 0) v.toLong().toString() else String.format(java.util.Locale.US, "%.1f", v)
        return "$text ${units[i]}"
    }
}
