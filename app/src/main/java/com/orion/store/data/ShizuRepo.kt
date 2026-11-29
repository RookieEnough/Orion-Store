package com.orion.store.data

import android.content.Context
import androidx.annotation.StringRes
import androidx.core.util.AtomicFile
import com.orion.store.R
import com.orion.store.platform.PkgInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.net.URLEncoder

@Serializable
data class ShizuPagedApps(
    val items: List<ShizuAppSummary> = emptyList(),
    val total: Int = 0,
    val page: Int = 1,
    val pageSize: Int = 200,
)

@Serializable
data class ShizuAppSummary(
    val slug: String = "",
    val name: String = "",
    val description: String = "",
    val license: String? = null,
    val listing: String = "main",
    val type: String = "app",
    val isRecommended: Boolean = false,
    val hasPaid: Boolean = false,
    val hasIap: Boolean = false,
    val hasAds: Boolean = false,
    val trialDays: Int? = null,
    val requiresRoot: Boolean = false,
    val availability: String = "direct_apk",
    val packageName: String? = null,
    val versionCode: Long? = null,
    val versionName: String? = null,
    val minSdk: Int? = null,
    val targetSdk: Int? = null,
    val size: Long? = null,
    val abis: List<String> = emptyList(),
    val iconHash: String? = null,
    val categorySlug: String? = null,
    val url: String = "",
    val sourceUrl: String? = null,
    val sourceKind: String? = null,
    val sourceName: String? = null,
    val authorName: String? = null,
    val stars: Int? = null,
    val downloadTotal: Long = 0L,
    val installCount: Int = 0,
    val dhizukuDeclared: Boolean = false,
    val updatedAt: String? = null,
)

@Serializable
data class ShizuDownload(
    val id: String? = null,
    val apkUrl: String = "",
    val packageName: String? = null,
    val versionName: String? = null,
    val versionCode: Long? = null,
    val size: Long? = null,
    val abi: String? = null,
    val abis: List<String> = emptyList(),
    val minSdk: Int? = null,
    val targetSdk: Int? = null,
    val primary: Boolean = false,
)

@Serializable
data class ShizuTrackerTag(
    val id: String = "",
    val name: String = "",
    val category: String? = null,
    val description: String? = null,
)

@Serializable
data class ShizuAppDetail(
    val slug: String = "",
    val name: String = "",
    val description: String = "",
    val license: String? = null,
    val listing: String = "main",
    val type: String = "app",
    val isRecommended: Boolean = false,
    val hasPaid: Boolean = false,
    val hasIap: Boolean = false,
    val hasAds: Boolean = false,
    val trialDays: Int? = null,
    val requiresRoot: Boolean = false,
    val availability: String = "direct_apk",
    val packageName: String? = null,
    val versionCode: Long? = null,
    val versionName: String? = null,
    val minSdk: Int? = null,
    val iconHash: String? = null,
    val categorySlug: String? = null,
    val url: String = "",
    val sourceUrl: String? = null,
    val sourceKind: String? = null,
    val downloads: List<ShizuDownload> = emptyList(),
    val authorName: String? = null,
    val authorUrl: String? = null,
    val permissions: List<String> = emptyList(),
    val fullDescription: String? = null,
    val readmeUrl: String? = null,
    val changelog: String? = null,
    val changelogUrl: String? = null,
    val screenshots: List<String> = emptyList(),
    val usageShort: String? = null,
    val usageMarkdown: String? = null,
    val dhizukuDeclared: Boolean = false,
    val targetSdk: Int? = null,
    val size: Long? = null,
    val abis: List<String> = emptyList(),
    val locales: List<String> = emptyList(),
    val sourceName: String? = null,
    // The upstream API returns `trackers` as an array of tracker names and `trackerTags` with either string or array `tags`.
    val trackers: JsonElement? = null,
    val trackerTags: JsonElement? = null,
    val stars: Int? = null,
    val downloadTotal: Long = 0L,
    val installCount: Int = 0,
    val updatedAt: String? = null,
) {
    fun trackerNames(): List<String> = (trackers as? JsonArray).orEmpty().mapNotNull {
        (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() }
    }
}

@Serializable
data class ShizuCategoryNode(
    val slug: String = "",
    val name: String = "",
    val section: String = "apps",
    val appCount: Int = 0,
    val children: List<ShizuCategoryNode> = emptyList(),
)

@Serializable
data class ShizuTrendingItem(
    val slug: String = "",
    val installs: Int = 0,
    val delta: Int = 0,
)

@Serializable
data class ShizuTrendingDto(val items: List<ShizuTrendingItem> = emptyList())

@Serializable
data class ShizuCache(
    val fetchedAt: Long = 0L,
    val apps: List<ShizuAppSummary> = emptyList(),
    val categories: List<ShizuCategoryNode> = emptyList(),
    val trending: List<ShizuTrendingItem> = emptyList(),
)

enum class ShizuSort(val label: String, @StringRes val labelRes: Int) {
    FEATURED("Featured", R.string.shizu_sort_featured),
    TRENDING("Trending", R.string.shizu_sort_trending),
    STARS("Most Starred", R.string.sort_most_starred),
    DOWNLOADS("Most Downloaded", R.string.sort_most_downloaded),
    RECENT("Recently Updated", R.string.sort_recently_updated),
    NAME("Name (A-Z)", R.string.sort_name_az),
}

data class RelayPrepared(
    val apps: List<ShizuAppSummary> = emptyList(),
    val summaryById: Map<String, ShizuAppSummary> = emptyMap(),
    val cats: List<ShizuCategoryNode> = emptyList(),
    val catMeta: List<ShizuCategoryNode> = emptyList(),
    val trendingRank: Map<String, Int> = emptyMap(),
    val itemsBySlug: Map<String, AppItem> = emptyMap(),
    val installedCount: Int = 0,
    val updateItems: List<AppItem> = emptyList(),
    val homeCols: List<StoreCollection> = emptyList(),
)

/** Backend client and disk cache for Relay. The catalog comes from timschneeb/awesome-shizuku. */
object ShizuRepo {
    const val BASE_URL = "https://shizustore.timschneeberger.me"
    const val CATALOG_REPO = "https://github.com/timschneeb/awesome-shizuku"
    private const val CACHE_FILE = "shizu_cache_v1.json"

    fun iconUrl(hash: String?): String =
        hash?.trim()?.takeIf { it.isNotEmpty() }?.let { "$BASE_URL/icons/$it.png" }.orEmpty()

    fun flattenCategories(nodes: List<ShizuCategoryNode>): List<ShizuCategoryNode> = buildList {
        nodes.forEach { node ->
            add(node)
            addAll(node.children)
        }
    }

    fun categoryLabel(slug: String?, categories: List<ShizuCategoryNode> = emptyList()): String {
        val raw = slug?.trim().orEmpty()
        if (raw.isEmpty()) return "Shizuku"
        flattenCategories(categories).firstOrNull { it.slug == raw }?.let { return it.name }
        return raw.substringAfter('/').split('-', '_').filter { it.isNotEmpty() }
            .joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
    }

    private val APP_STORE_SLUGS = setOf(
        "shizustore", "github-store", "orion-store", "aurorastore", "auroradroid",
        "droid-ify", "neo-store", "izzyondroid", "obtainium", "obtainx", "discoverium",
        "ffupdater", "florid", "multistore", "vyxel-apps", "localandroidstore",
        "bhub", "tern", "yuki", "omnify", "apkupdater", "instafel",
        "com-umutk-pulse-extrastore", "app-store", "fdroid",
    )
    private val STORE_NAME_WORD = Regex("""\b(store|f-droid|fdroid|app\s*market)\b""", RegexOption.IGNORE_CASE)
    private val STORE_DESC_HINT = Regex("""\b(app\s*store|f-droid|fdroid|app\s*repo|app\s*market|github\s*releases?\s*store|discover\s+and\s+install)\b""", RegexOption.IGNORE_CASE)

    /** Filters out third-party app stores and store aggregators (ShizuStore, Komi Store, Orion Store, Obtainium, Droid-ify, etc.). */
    fun isAppStoreApp(app: ShizuAppSummary): Boolean {
        val slug = app.slug.trim().lowercase()
        if (slug in APP_STORE_SLUGS) return true
        val pkg = app.packageName.orEmpty().lowercase()
        if (pkg in setOf("me.timschneeberger.shizustore", "zed.rainxch.githubstore", "com.orion.store", "com.aurora.store", "dev.imranr.obtainium", "com.looker.droidify", "com.machiav3lli.fdroid")) return true
        val cat = app.categorySlug.orEmpty().lowercase()
        val n = app.name.trim()
        val d = app.description.trim()
        if (STORE_NAME_WORD.containsMatchIn(n) || STORE_DESC_HINT.containsMatchIn(d)) return true
        if (cat.contains("app-stores") || cat.contains("store")) {
            val isPlainInstaller = ("package installer" in d.lowercase() || "split apk" in d.lowercase() || "install apk" in d.lowercase()) && !STORE_NAME_WORD.containsMatchIn(n)
            if (!isPlainInstaller) return true
        }
        return false
    }

    fun withoutAppStores(cache: ShizuCache): ShizuCache {
        val filteredApps = cache.apps.filterNot(::isAppStoreApp)
        val keptSlugs = filteredApps.mapTo(HashSet()) { it.slug }
        val filteredCats = cache.categories.mapNotNull { node ->
            if (node.slug == "installer-app-stores") return@mapNotNull null
            val children = node.children.filterNot { it.slug == "installer-app-stores" }
            node.copy(children = children)
        }
        return cache.copy(
            apps = filteredApps,
            categories = filteredCats,
            trending = cache.trending.filter { it.slug in keptSlugs },
        )
    }

    fun loadCached(ctx: Context): ShizuCache? = runCatching {
        val af = AtomicFile(File(ctx.filesDir, CACHE_FILE))
        withoutAppStores(json.decodeFromString(ShizuCache.serializer(), af.readFully().decodeToString()))
    }.getOrNull()

    private fun saveCache(ctx: Context, cache: ShizuCache) = runCatching {
        val af = AtomicFile(File(ctx.filesDir, CACHE_FILE))
        val out = af.startWrite()
        runCatching {
            out.write(json.encodeToString(ShizuCache.serializer(), cache).toByteArray())
            af.finishWrite(out)
        }.onFailure { af.failWrite(out) }
    }

    suspend fun syncAll(ctx: Context, noStore: Boolean = false): ShizuCache = withContext(Dispatchers.IO) {
        coroutineScope {
            val catsDeferred = async {
                runCatching {
                    val raw = Net.text("$BASE_URL/v1/categories?listing=main,closed_source", noStore = noStore, c = Net.catalog)
                    json.decodeFromString<List<ShizuCategoryNode>>(raw)
                }.getOrDefault(emptyList())
            }
            val trendDeferred = async {
                runCatching {
                    val raw = Net.text("$BASE_URL/v1/trending?days=7&limit=30&sort=installs", noStore = noStore, c = Net.catalog)
                    json.decodeFromString(ShizuTrendingDto.serializer(), raw).items
                }.getOrDefault(emptyList())
            }
            val allApps = mutableListOf<ShizuAppSummary>()
            var page = 1
            var total = Int.MAX_VALUE
            while (allApps.size < total && page <= 5) {
                val raw = Net.text("$BASE_URL/v1/apps?page=$page&pageSize=200&listing=main,closed_source", noStore = noStore, c = Net.catalog)
                val dto = json.decodeFromString(ShizuPagedApps.serializer(), raw)
                allApps += dto.items
                total = dto.total
                if (dto.items.isEmpty() || dto.items.size < 200) break
                page++
            }
            val rawCache = ShizuCache(
                fetchedAt = System.currentTimeMillis(),
                apps = allApps.distinctBy { it.slug },
                categories = catsDeferred.await(),
                trending = trendDeferred.await(),
            )
            val cache = withoutAppStores(rawCache)
            if (cache.apps.isNotEmpty()) saveCache(ctx, cache)
            cache
        }
    }

    suspend fun fetchDetail(slug: String): ShizuAppDetail = withContext(Dispatchers.IO) {
        val enc = URLEncoder.encode(slug, "UTF-8")
        val raw = Net.text("$BASE_URL/v1/apps/$enc", c = Net.catalog)
        json.decodeFromString(ShizuAppDetail.serializer(), raw)
    }

    suspend fun fetchMarkdown(url: String): String = withContext(Dispatchers.IO) {
        val rawUrl = toRawUrl(url)
        val body = Net.text(rawUrl, c = Net.browser)
        cleanMarkdown(body)
    }

    private fun toRawUrl(url: String): String {
        val u = url.trim()
        val gh = Regex("^https?://github\\.com/([^/]+/[^/]+)/blob/([^/]+)/(.*)$").find(u)
        if (gh != null) {
            return "https://raw.githubusercontent.com/${gh.groupValues[1]}/${gh.groupValues[2]}/${gh.groupValues[3]}"
        }
        return u
    }

    fun cleanMarkdown(raw: String): String = raw
        .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("!\\[[^\\]]*]\\([^)]*\\)"), "")
        .replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
        .replace(Regex("<[^>]+>"), " ")
        .replace(Regex("^#{1,6}\\s*", RegexOption.MULTILINE), "")
        .replace(Regex("\\*\\*([^*]+)\\*\\*"), "$1")
        .replace(Regex("`([^`]+)`"), "$1")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    fun filterApps(
        apps: List<ShizuAppSummary>,
        query: String,
        categorySlug: String,
        sort: ShizuSort,
        includeClosedSource: Boolean,
        trendingOrder: Map<String, Int> = emptyMap(),
    ): List<ShizuAppSummary> {
        val q = query.trim().lowercase()
        val cat = categorySlug.trim().lowercase()
        val filtered = apps.filter { app ->
            if (isAppStoreApp(app)) return@filter false
            if (!includeClosedSource && app.listing == "closed_source") return@filter false
            if (cat.isNotEmpty() && cat != "all") {
                val ac = app.categorySlug.orEmpty().lowercase()
                if (ac != cat && !ac.startsWith("$cat/") && !ac.endsWith("/$cat")) return@filter false
            }
            if (q.isEmpty()) return@filter true
            app.name.contains(q, true) ||
                app.description.contains(q, true) ||
                app.authorName.orEmpty().contains(q, true) ||
                app.packageName.orEmpty().contains(q, true) ||
                app.categorySlug.orEmpty().contains(q, true)
        }
        return when (sort) {
            ShizuSort.FEATURED -> filtered.sortedWith(
                compareByDescending<ShizuAppSummary> { it.isRecommended }
                    .thenByDescending { it.installCount }
                    .thenByDescending { it.stars ?: 0 }
                    .thenBy { it.name.lowercase() }
            )
            ShizuSort.TRENDING -> filtered.sortedWith(
                compareBy<ShizuAppSummary> { trendingOrder[it.slug] ?: Int.MAX_VALUE }
                    .thenByDescending { it.installCount }
                    .thenByDescending { it.downloadTotal }
            )
            ShizuSort.STARS -> filtered.sortedWith(compareByDescending<ShizuAppSummary> { it.stars ?: -1 }.thenBy { it.name.lowercase() })
            ShizuSort.DOWNLOADS -> filtered.sortedWith(compareByDescending<ShizuAppSummary> { it.downloadTotal }.thenByDescending { it.installCount })
            ShizuSort.RECENT -> filtered.sortedWith(compareByDescending<ShizuAppSummary> { it.updatedAt.orEmpty() }.thenBy { it.name.lowercase() })
            ShizuSort.NAME -> filtered.sortedBy { it.name.lowercase() }
        }
    }

    private val GH_HOST = Regex("""github\.com/([^/\s#?]+/[^/\s#?]+)""", RegexOption.IGNORE_CASE)
    private val GL_HOST = Regex("""gitlab\.com/([^/\s#?]+/[^/\s#?]+)""", RegexOption.IGNORE_CASE)
    private val CB_HOST = Regex("""codeberg\.org/([^/\s#?]+/[^/\s#?]+)""", RegexOption.IGNORE_CASE)

    fun toAppItem(summary: ShizuAppSummary, detail: ShizuAppDetail? = null, categories: List<ShizuCategoryNode> = emptyList()): AppItem {
        val dls = detail?.downloads.orEmpty()
        val variants = dls.sortedByDescending { it.primary }.mapNotNull { dl ->
            val u = dl.apkUrl.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val rawName = u.substringAfterLast('/').substringBefore('?')
            val archHint = dl.abi?.takeIf { it.isNotBlank() } ?: dl.abis.firstOrNull().orEmpty()
            AppVariant(arch = CatalogProcessor.determineArch("$rawName $archHint"), url = u, size = dl.size, name = rawName)
        }
        val primaryUrl = dls.firstOrNull { it.primary }?.apkUrl ?: variants.firstOrNull()?.url ?: "#"
        val primarySize = dls.firstOrNull { it.primary }?.size ?: variants.firstOrNull()?.size ?: detail?.size ?: summary.size
        val ver = (detail?.versionName ?: summary.versionName)?.takeIf { it.isNotBlank() } ?: "Latest"
        val bestRepo = trackUrl(summary, detail)
        val gh = bestRepo?.let { GH_HOST.find(it)?.groupValues?.get(1)?.removeSuffix(".git") }
        val gl = bestRepo?.let { GL_HOST.find(it)?.groupValues?.get(1)?.removeSuffix(".git") }
        val cb = bestRepo?.let { CB_HOST.find(it)?.groupValues?.get(1)?.removeSuffix(".git") }
        val versions = if (variants.isEmpty()) emptyList() else listOf(
            VersionOption(type = "Stable", version = ver, date = (detail?.updatedAt ?: summary.updatedAt).orEmpty().take(10), variants = variants, tag = ver)
        )
        val baseDesc = cleanMarkdown(detail?.fullDescription ?: detail?.description ?: summary.description)
        val usage = (detail?.usageMarkdown?.let(::cleanMarkdown) ?: detail?.usageShort)?.trim()?.ifBlank { null }
        val notes = detail?.changelog?.takeIf { it.isNotBlank() }?.let(::cleanMarkdown)?.ifBlank { null }
        return AppItem(
            id = "shizu:${summary.slug}",
            name = (detail?.name ?: summary.name).ifBlank { summary.slug },
            description = baseDesc,
            icon = iconUrl(detail?.iconHash ?: summary.iconHash),
            version = ver,
            latestVersion = ver,
            downloadUrl = primaryUrl,
            variants = variants,
            availableVersions = versions,
            repoUrl = bestRepo,
            githubRepo = gh,
            gitlabRepo = gl,
            codebergRepo = cb,
            packageName = detail?.packageName ?: summary.packageName ?: dls.firstOrNull { !it.packageName.isNullOrBlank() }?.packageName,
            platform = Platform.ANDROID,
            category = categoryLabel(detail?.categorySlug ?: summary.categorySlug, categories),
            size = primarySize?.let(CatalogProcessor::formatSize) ?: "",
            author = detail?.authorName ?: summary.authorName.orEmpty(),
            screenshots = detail?.screenshots.orEmpty(),
            stars = detail?.stars ?: summary.stars,
            downloadCount = (detail?.downloadTotal ?: summary.downloadTotal).takeIf { it > 0L },
            shizukuUsage = usage,
            releaseNotes = notes,
            tags = buildList {
                if (detail?.isRecommended == true || summary.isRecommended) add("Recommended")
                if (detail?.dhizukuDeclared == true || summary.dhizukuDeclared) add("Dhizuku")
                if (detail?.requiresRoot == true || summary.requiresRoot) add("Root")
            },
        )
    }

    /** Resolves detail metadata + final AppItem with direct downloads (falling back via Orbit upstream releases when downloads are absent). */
    suspend fun resolveDetailAndItem(
        summary: ShizuAppSummary,
        existingDetail: ShizuAppDetail? = null,
        categories: List<ShizuCategoryNode> = emptyList(),
        tokens: HostTokens = HostTokens(),
    ): Pair<ShizuAppDetail?, AppItem> = withContext(Dispatchers.IO) {
        val detail = existingDetail ?: runCatching { withTimeoutOrNull(7000L) { fetchDetail(summary.slug) } }.getOrNull()
        val base = toAppItem(summary, detail, categories)
        if (base.variants.isNotEmpty()) return@withContext detail to base

        val pkg = base.packageName?.takeIf { it.isNotBlank() }
        val candidates = buildList {
            listOfNotNull(trackUrl(summary, detail), detail?.url, summary.url).forEach { raw ->
                val u = raw.trim()
                if (u.startsWith("http") && "shizustore." !in u.lowercase() && "play.google.com" !in u.lowercase()) add(u)
            }
            if (pkg != null) {
                add("https://apt.izzysoft.de/fdroid/index/apk/$pkg")
                add("https://f-droid.org/packages/$pkg")
                add("https://apkpure.com/app/$pkg")
            }
        }.distinct()

        for (srcUrl in candidates) {
            val probe = OrbitApp(id = Orbit.idFor(srcUrl), url = srcUrl, name = base.name, packageName = pkg)
            val rels = runCatching { withTimeoutOrNull(5000L) { Orbit.fetchRawReleases(probe, tokens) } }.getOrNull().orEmpty()
            val opts = Orbit.versionsOf(probe, rels)
            if (opts.isNotEmpty()) {
                val def = opts.firstOrNull { it.type == "Stable" } ?: opts.first()
                val v0 = def.variants.firstOrNull()
                return@withContext detail to base.copy(
                    version = def.version,
                    latestVersion = def.version,
                    downloadUrl = v0?.url ?: base.downloadUrl,
                    variants = def.variants,
                    availableVersions = opts,
                    size = v0?.size?.let(CatalogProcessor::formatSize) ?: base.size,
                )
            }
        }
        detail to base
    }

    suspend fun resolveAppItem(
        summary: ShizuAppSummary,
        categories: List<ShizuCategoryNode> = emptyList(),
        tokens: HostTokens = HostTokens(),
    ): AppItem = resolveDetailAndItem(summary, null, categories, tokens).second

    fun trackUrl(summary: ShizuAppSummary, detail: ShizuAppDetail?): String? {
        val rawDownloads = detail?.downloads.orEmpty()
        val dlRepo = rawDownloads.firstNotNullOfOrNull { dl ->
            Regex("^https?://github\\.com/([^/]+/[^/]+)/releases/", RegexOption.IGNORE_CASE).find(dl.apkUrl.trim())?.let {
                "https://github.com/${it.groupValues[1]}"
            }
        }
        val candidates = listOfNotNull(
            detail?.sourceUrl,
            summary.sourceUrl,
            detail?.url,
            summary.url,
            dlRepo,
            rawDownloads.firstOrNull { it.primary }?.apkUrl,
            rawDownloads.firstOrNull()?.apkUrl,
        ).map { it.trim() }.filter { it.isNotEmpty() && it != "#" }
        return candidates.firstOrNull { u ->
            Orbit.sourceOf(u) != OrbitSource.WEB || u.endsWith(".apk", true)
        } ?: candidates.firstOrNull()
    }

    private fun categoryMeta(slug: String, name: String): Pair<String, String> {
        val k = "$slug $name".lowercase()
        return when {
            "autom" in k || "script" in k || "macro" in k -> "fa-robot" to "#06b6d4"
            "custom" in k || "theme" in k || "ui" in k || "launcher" in k -> "fa-palette" to "#a78bfa"
            "dev" in k || "debug" in k || "code" in k || "terminal" in k -> "fa-code" to "#f59e0b"
            "priv" in k || "sec" in k || "shield" in k || "ad" in k -> "fa-user-shield" to "#2dd4bf"
            "media" in k || "audio" in k || "music" in k || "video" in k -> "fa-photo-film" to "#f472b6"
            "file" in k || "stor" in k || "backup" in k -> "fa-folder" to "#34d399"
            "net" in k || "wifi" in k || "proxy" in k || "vpn" in k -> "fa-wifi" to "#60a5fa"
            "pack" in k || "manage" in k || "app" in k -> "fa-toolbox" to "#94a3b8"
            "system" in k || "root" in k || "tweak" in k -> "fa-bolt" to "#fb923c"
            else -> "fa-layer-group" to "#60a5fa"
        }
    }

    fun installedUpdates(
        apps: List<ShizuAppSummary>,
        cats: List<ShizuCategoryNode>,
        installedPkgs: Map<String, PkgInfo>,
        detailCache: Map<String, ShizuAppDetail>,
        precomputedItems: Map<String, AppItem>? = null,
    ): List<AppItem> = apps.asSequence()
        .filter { !isAppStoreApp(it) && !it.packageName.isNullOrBlank() }
        .mapNotNull { s ->
            val pkg = installedPkgs[normalizePackageName(s.packageName!!)]?.takeIf { it.installed } ?: return@mapNotNull null
            val hasUpd = when {
                s.versionCode != null && pkg.versionCode > 0L -> s.versionCode > pkg.versionCode
                !s.versionName.isNullOrBlank() && s.versionName != "Latest" &&
                    isComparableVersion(s.versionName) && isComparableVersion(pkg.version) ->
                    compareVersions(s.versionName, pkg.version) > 0
                else -> false
            }
            if (!hasUpd) null else precomputedItems?.get(s.slug) ?: toAppItem(s, detailCache[s.slug], cats)
        }
        .distinctBy { it.id }
        .toList()

    fun storefront(
        ctx: Context,
        apps: List<ShizuAppSummary>,
        cats: List<ShizuCategoryNode>,
        trendingOrder: Map<String, Int>,
        detailCache: Map<String, ShizuAppDetail>,
        customBundles: List<CustomBundle> = emptyList(),
        seed: Int = CatalogProcessor.dailySeed(),
        precomputedItems: Map<String, AppItem>? = null,
    ): List<StoreCollection> {
        val clean = apps.filterNot(::isAppStoreApp)
        if (clean.isEmpty()) return emptyList()

        val itemsBySlug = precomputedItems ?: clean.associate { it.slug to toAppItem(it, detailCache[it.slug], cats) }
        val itemsById = itemsBySlug.values.associateBy { it.id }
        fun itemOf(s: ShizuAppSummary) = itemsBySlug[s.slug] ?: toAppItem(s, detailCache[s.slug], cats)

        val featuredPool = clean.sortedWith(
            compareByDescending<ShizuAppSummary> { it.isRecommended }
                .thenBy { trendingOrder[it.slug] ?: Int.MAX_VALUE }
                .thenByDescending { it.installCount }
                .thenByDescending { it.stars ?: 0 }
        )
        val heroApps = CatalogProcessor.shuffle(featuredPool.take(15), seed).take(5).map(::itemOf)

        val recBase = (clean.filter { it.isRecommended } + featuredPool.filterNot { it.isRecommended }.take(8))
            .distinctBy { it.slug }
        val recApps = CatalogProcessor.shuffle(recBase.take(14), seed + 1).take(10).map(::itemOf)

        val newest = clean.sortedWith(
            compareByDescending<ShizuAppSummary> { it.updatedAt.orEmpty() }.thenByDescending { it.stars ?: 0 }
        )
        val newApps = newest.take(12).map(::itemOf)

        val byCat = LinkedHashMap<String, Pair<String, MutableList<ShizuAppSummary>>>()
        val catMetaMap = cats.associateBy { it.slug }
        clean.forEach { s ->
            val slug = s.categorySlug?.trim().orEmpty()
            if (slug.isBlank() || slug == "installer-app-stores") return@forEach
            val name = catMetaMap[slug]?.name ?: categoryLabel(slug, cats)
            byCat.getOrPut(slug) { name to mutableListOf() }.second += s
        }
        val catCards = cats.filter { it.slug != "installer-app-stores" && (byCat[it.slug]?.second?.size ?: it.appCount) > 0 }
            .sortedByDescending { byCat[it.slug]?.second?.size ?: it.appCount }
            .take(10)
            .map { node ->
                val count = byCat[node.slug]?.second?.size ?: node.appCount
                val (icon, accent) = categoryMeta(node.slug, node.name)
                CategoryCard(node.slug, localizedCategory(ctx, node.name), icon, count, accent, listOf(accent, accent))
            }

        val catRows = byCat.entries
            .sortedByDescending { it.value.second.size }
            .filter { it.value.second.size >= 2 }
            .map { (slug, pair) ->
                val (label, list) = pair
                val sorted = list.sortedWith(compareByDescending<ShizuAppSummary> { it.isRecommended }.thenByDescending { it.stars ?: 0 })
                StoreCollection(
                    id = "cat_$slug",
                    title = ctx.getString(R.string.relay_top_in_category, localizedCategory(ctx, label)),
                    type = CollectionType.SWIMLANE,
                    filter = slug,
                    apps = sorted.take(12).map(::itemOf),
                )
            }

        val heroIds = heroApps.mapTo(HashSet()) { it.id }
        val spotlightPool = (featuredPool.filter { "shizu:${it.slug}" !in heroIds } + featuredPool).distinctBy { it.slug }
        val spotlightApps = CatalogProcessor.shuffle(spotlightPool.take(18), seed + 41).take(6).map(::itemOf)

        val autoBundles = buildList {
            val topPools = byCat.entries.filter { it.value.second.size >= 3 }.sortedByDescending { it.value.second.size }.take(3)
            topPools.forEachIndexed { idx, (slug, pair) ->
                val (label, pool) = pair
                val (icon, accent) = categoryMeta(slug, label)
                val ap = pool.sortedByDescending { it.stars ?: it.installCount }.take(4).map(::itemOf)
                if (ap.size >= 2) {
                    add(
                        BundleItem(
                            id = "shizu-pack-$slug",
                            title = "$label Pack",
                            description = ctx.getString(R.string.vm_curated_picks_for_your_platform),
                            appIds = ap.map { it.id },
                            apps = ap,
                            color = accent,
                            badge = listOf("Shizuku", "Popular", "Essential").getOrNull(idx),
                            icon = icon,
                            monogram = CatalogProcessor.monogram(label),
                        )
                    )
                }
            }
        }
        val localBundles = customBundles.mapNotNull { cb ->
            val ap = cb.appIds.mapNotNull { itemsById[it] }
            if (ap.isEmpty()) null else BundleItem(cb.id, cb.title, cb.description, cb.appIds, ap, badge = ctx.getString(R.string.vm_local), icon = cb.icon)
        }
        val allBundles = (autoBundles + localBundles).distinctBy { it.id }

        val starred = clean.filter { (it.stars ?: 0) > 0 }.sortedByDescending { it.stars }
        val mostPopular = starred.take(12).map(::itemOf)
        val topIds = mostPopular.mapTo(HashSet()) { it.id }
        val hiddenGems = starred.asReversed().filter { "shizu:${it.slug}" !in topIds }.take(12).map(::itemOf)

        val out = mutableListOf<StoreCollection>()
        if (heroApps.isNotEmpty()) out += StoreCollection("hero_daily", ctx.getString(R.string.relay_featured_today), CollectionType.HERO, apps = heroApps)
        if (recApps.isNotEmpty()) out += StoreCollection("recommended_daily", ctx.getString(R.string.relay_recommended_for_you), CollectionType.SWIMLANE, apps = recApps)
        if (newApps.isNotEmpty()) out += StoreCollection("new_updated", ctx.getString(R.string.store_new_updated), CollectionType.SWIMLANE, apps = newApps, totalAppCount = minOf(clean.size, 18))
        if (catCards.isNotEmpty()) out += StoreCollection("shizu_category_cards", ctx.getString(R.string.relay_browse_by_category), CollectionType.CATEGORY_CARDS, ctx.getString(R.string.relay_browse_by_category_sub), categoryCards = catCards)
        catRows.take(2).forEach { out += it }
        if (spotlightApps.isNotEmpty()) out += StoreCollection("default_curved_showcase", ctx.getString(R.string.relay_curated_spotlight), CollectionType.BUNDLE, ctx.getString(R.string.relay_curated_spotlight_sub), apps = spotlightApps)
        if (allBundles.isNotEmpty()) out += StoreCollection("shizu_recommended_bundles", ctx.getString(R.string.vm_recommended_app_bundles), CollectionType.RECOMMENDATION_BUNDLES, ctx.getString(R.string.vm_curated_picks_for_your_platform), bundles = allBundles)
        catRows.drop(2).forEach { out += it }
        if (mostPopular.size >= 6) out += StoreCollection("most_popular", ctx.getString(R.string.relay_most_popular), CollectionType.RANKED, ctx.getString(R.string.relay_most_starred_github), apps = mostPopular)
        if (hiddenGems.size >= 6) out += StoreCollection("hidden_gems", ctx.getString(R.string.relay_hidden_gems), CollectionType.RANKED, ctx.getString(R.string.relay_hidden_gems_sub), apps = hiddenGems)
        val exploreAll = featuredPool.map(::itemOf)
        if (exploreAll.isNotEmpty()) {
            out += StoreCollection(
                id = "shizu_explore",
                title = ctx.getString(R.string.relay_all_apps),
                type = CollectionType.SORTED_GRID,
                subtitle = ctx.getString(R.string.relay_explore_all_sub),
                apps = exploreAll.take(12),
                totalAppCount = exploreAll.size,
            )
        }
        return out
    }

    /** Precomputes clean summaries, category metadata, AppItem mappings, updates, and storefront lanes off the main thread. */
    fun prepareRelay(
        ctx: Context,
        cache: ShizuCache,
        installedPkgs: Map<String, PkgInfo>,
        detailCache: Map<String, ShizuAppDetail>,
        customBundles: List<CustomBundle> = emptyList(),
        seed: Int = CatalogProcessor.dailySeed(),
    ): RelayPrepared {
        val apps = cache.apps.filterNot(::isAppStoreApp)
        if (apps.isEmpty()) return RelayPrepared()
        val summaryById = apps.associateBy { "shizu:${it.slug}" }
        val known = flattenCategories(cache.categories).associateBy { it.slug }
        val counts = apps.groupingBy { it.categorySlug.orEmpty() }.eachCount()
        val cats = counts.entries
            .filter { (slug, cnt) -> slug.isNotBlank() && slug != "installer-app-stores" && cnt > 0 }
            .map { (slug, cnt) ->
                ShizuCategoryNode(slug = slug, name = known[slug]?.name ?: categoryLabel(slug), appCount = cnt)
            }
            .sortedByDescending { it.appCount }
        val catMeta = (cache.categories + cats).distinctBy { it.slug }
        val trendingRank = cache.trending.mapIndexed { i, it -> it.slug to i }.toMap()
        val installedCount = apps.count { !it.packageName.isNullOrBlank() && installedPkgs[normalizePackageName(it.packageName)]?.installed == true }
        val itemsBySlug = apps.associate { it.slug to toAppItem(it, detailCache[it.slug], catMeta) }
        val updateItems = installedUpdates(apps, catMeta, installedPkgs, detailCache, itemsBySlug)
        val base = storefront(
            ctx = ctx,
            apps = apps,
            cats = catMeta,
            trendingOrder = trendingRank,
            detailCache = detailCache,
            customBundles = customBundles,
            seed = seed,
            precomputedItems = itemsBySlug,
        )
        val updCol = if (updateItems.isEmpty()) null else StoreCollection(
            id = "updates-available",
            title = ctx.getString(if (updateItems.size == 1) R.string.store_1_update_ready else R.string.store_updates_ready, updateItems.size),
            type = CollectionType.SWIMLANE,
            apps = updateItems.take(12),
            totalAppCount = updateItems.size,
        )
        val homeCols = injectAfterHero(base, updCol)
        return RelayPrepared(
            apps = apps,
            summaryById = summaryById,
            cats = cats,
            catMeta = catMeta,
            trendingRank = trendingRank,
            itemsBySlug = itemsBySlug,
            installedCount = installedCount,
            updateItems = updateItems,
            homeCols = homeCols,
        )
    }

    fun sortedModernCollections(title: String, apps: List<AppItem>, key: String, showAll: Boolean = false): List<StoreCollection> {
        if (apps.isEmpty()) return emptyList()
        val sfx = if (showAll) "-all" else ""
        return listOf(
            StoreCollection("shizu-sorted-hero-$key$sfx", title, CollectionType.HERO, apps = apps.take(5)),
            StoreCollection("shizu-sorted-grid-$key$sfx", title, CollectionType.SORTED_GRID, apps = if (showAll) apps else apps.take(12), totalAppCount = apps.size),
        )
    }
}
