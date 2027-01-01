package com.orion.store.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** An app the user keeps in Orbit: tracked straight from its source (a repo, F-Droid, IzzyOnDroid, a web page or an APK link),
 *  installed and updated like any catalog app, on this phone only until they share it with the Orion library. */
@Serializable data class OrbitApp(
    val id: String,
    val url: String,
    val name: String = "", val author: String = "", val icon: String = "", val about: String = "",
    val packageName: String? = null,
    /** Obtainium's apkFilterRegEx: only APK files whose names match. */
    val apkFilter: String = "",
    /** Obtainium's invertAPKFilter: the APK filter drops the files that match instead of keeping them. */
    val apkFilterInvert: Boolean = false,
    /** Obtainium's customLinkFilterRegex: on a web page, only links that match are read as downloads. */
    val linkFilter: String = "",
    val includePre: Boolean = false,
    /** Obtainium's versionExtractionRegEx: the version is read from the release tag with it (first group, or the whole match). */
    val versionRegex: String = "",
    /** Obtainium's filterReleaseTitlesByRegEx: only releases whose titles match. */
    val releaseFilter: String = "",
    /** Obtainium's verifyLatestTag: strictly follow the release carrying GitHub's Latest badge. */
    val verifyLatestTag: Boolean = false,
    val screenshots: List<String> = emptyList(),
    val category: String = "Utility",
    /** Labels the user adds, the same idea as Obtainium's categories. */
    val tags: List<String> = emptyList(),
    val addedAt: Long = 0, val checkedAt: Long = 0, val error: String? = null,
    /** Newest first, every channel: the version picker can install any of them, not just the latest. */
    val versions: List<VersionOption> = emptyList(),
    val paused: Boolean = false,
    /** Follow new versions, but never offer Install or Update. Obtainium's trackOnly. */
    val trackOnly: Boolean = false,
    /** Days to wait before a release is offered. -1 uses the global Orbit wait. */
    val minAgeDays: Int = -1,
    val published: Boolean = false,
    /** Times the release files were downloaded, summed from the host when it reports a count. */
    val downloads: Long = 0,
    /** Asset type to track from upstream releases: "apk" (default) or "zip" (e.g. Magisk modules). */
    val assetMode: String = "apk",
    /** Optional per-repository auth token overriding global host tokens for this entry only. */
    val token: String = "",
)

/** Tokens Orbit sends to GitHub, GitLab and Codeberg, plus per-repository/owner overrides. */
data class HostTokens(
    val github: String = "",
    val gitlab: String = "",
    val codeberg: String = "",
    val repoTokens: Map<String, String> = emptyMap(),
)

fun Settings.orbitTokens() = HostTokens(githubToken, gitlabToken, codebergToken, repoTokens)

enum class OrbitSource(val label: String) {
    GITHUB("GitHub"), GITLAB("GitLab"), CODEBERG("Codeberg"), FORGEJO("Forgejo"), FDROID("F-Droid"), IZZY("IzzyOnDroid"),
    UPTODOWN("Uptodown"), APKMIRROR("APKMirror"), APKPURE("APKPure"), APTOIDE("Aptoide"), SOURCEFORGE("SourceForge"),
    ITCH("itch.io"), FARSROID("Farsroid"), LITEAPKS("LiteAPKs"), APK4FREE("APK4Free"), COOLAPK("CoolApk"), SOURCEHUT("SourceHut"),
    JENKINS("Jenkins"), TELEGRAM("Telegram"), DISCORD("Discord"), APPGALLERY("AppGallery"), APK("APK link"), WEB("Web page")
}

/** A ready-made config from the Obtainium apps directory. */
data class DirectoryApp(val name: String, val author: String, val icon: String, val about: String, val categories: List<String>, val configs: List<OrbitApp>)

@Serializable
private data class CachedAssetDto(val name: String, val url: String, val size: Long? = null, val date: String = "", val id: Long? = null)

@Serializable
private data class CachedReleaseDto(
    val tag: String,
    val name: String,
    val prerelease: Boolean,
    val date: String,
    val assets: List<CachedAssetDto>,
    val downloads: Long = 0L,
    val channel: String? = null,
    val notes: String? = null,
    val id: Long? = null,
)

@Serializable
private data class CachedFeedEntry(
    val etag: String? = null,
    val lastModified: String? = null,
    val updatedAt: Long = 0L,
    val releases: List<CachedReleaseDto> = emptyList(),
)

object Orbit {
    const val PREFIX = "orbit:"
    fun owns(id: String?) = id?.startsWith(PREFIX) == true
    private val FDROID = Regex("""f-droid\.org/(?:[a-z_-]+/)?packages/([A-Za-z0-9._]+)""")
    private val IZZY = Regex("""apt\.izzysoft\.de/fdroid/index/apk/([A-Za-z0-9._]+)""")
    private val ANY_PKG = Regex("""/packages/([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+)/?""")
    private val PKG = Regex("""\.(?:apks|xapk|apkm|apk)$""")
    private val ZIP = Regex("""\.zip$""", RegexOption.IGNORE_CASE)
    private val JOB = Regex("""https?://[^/\s]+(?:/[^/\s]+)*/job/[^/\s]+""", RegexOption.IGNORE_CASE)

    /** Every card, filter and store item asks for the source of the same few links. */
    private val sources = java.util.concurrent.ConcurrentHashMap<String, OrbitSource>()

    fun sourceOf(url: String): OrbitSource = sources[url] ?: readSource(url).also {
        if (sources.size > 1024) sources.clear()
        sources[url] = it
    }

    private fun readSource(url: String): OrbitSource {
        val u = url.trim().lowercase(); val host = runCatching { URI(url.trim()).host.orEmpty().lowercase() }.getOrDefault("")
        return when {
            FDROID.containsMatchIn(u) -> OrbitSource.FDROID
            IZZY.containsMatchIn(u) -> OrbitSource.IZZY
            host.endsWith("uptodown.com") -> OrbitSource.UPTODOWN
            host.endsWith("apkmirror.com") -> OrbitSource.APKMIRROR
            host.endsWith("apkpure.com") || host.endsWith("apkpure.net") -> OrbitSource.APKPURE
            host.endsWith("aptoide.com") -> OrbitSource.APTOIDE
            host.endsWith("sourceforge.net") -> OrbitSource.SOURCEFORGE
            host.endsWith("itch.io") -> OrbitSource.ITCH
            host.endsWith("farsroid.com") -> OrbitSource.FARSROID
            host.endsWith("liteapks.com") -> OrbitSource.LITEAPKS
            host.endsWith("apk4free.net") || host.endsWith("apk4free.com") || host.endsWith("ap4free.com") -> OrbitSource.APK4FREE
            host.endsWith("coolapk.com") -> OrbitSource.COOLAPK
            host == "sr.ht" || host.endsWith(".sr.ht") -> OrbitSource.SOURCEHUT
            host == "telegram.org" || host == "www.telegram.org" || host == "t.me" || host == "telegram.me" -> OrbitSource.TELEGRAM
            host == "discord.com" || host == "www.discord.com" || host == "discordapp.com" || host.endsWith("discordapp.com") || host.endsWith("discordapp.net") -> OrbitSource.DISCORD
            appGalleryId(url) != null -> OrbitSource.APPGALLERY
            JOB.containsMatchIn(url) -> OrbitSource.JENKINS
            PKG.containsMatchIn(u.substringBefore('?').substringBefore('#')) -> OrbitSource.APK
            (host == "github.com" || host.endsWith(".github.com")) && repoPath(url) != null -> OrbitSource.GITHUB
            "gitlab" in host && repoPath(url) != null -> OrbitSource.GITLAB
            host == "codeberg.org" && repoPath(url) != null -> OrbitSource.CODEBERG
            ("forgejo" in host || "gitea" in host || host.startsWith("git.")) && repoPath(url) != null -> OrbitSource.FORGEJO
            ANY_PKG.containsMatchIn(u) -> OrbitSource.FDROID
            else -> OrbitSource.WEB
        }
    }

    private fun repoPath(url: String) = parseRepoSource(url)

    /** Stable id for a source, so adding the same link twice finds the existing entry. */
    private val GALLERY_ID = Regex("""(?:(?:app|appdl)/|\b)(C\d{6,14})\b""", RegexOption.IGNORE_CASE)

    /** Huawei's public app id, from either the store page or the direct download link. */
    fun appGalleryId(url: String): String? {
        val target = if (url.trim().startsWith("http", true)) url.trim() else "https://${url.trim()}"
        val host = runCatching { URI(target).host.orEmpty().lowercase() }.getOrDefault("")
        if (host != "appgallery.huawei.com" && host != "appgallery.cloud.huawei.com" && !host.endsWith(".cloud.huawei.com") && host != "appgallery.huawei.com.cloud") return null
        return GALLERY_ID.find(url)?.groupValues?.filter { it.isNotEmpty() }?.lastOrNull()?.uppercase()
    }

    /** The store page opens the AppGallery app. */
    fun appGalleryDownload(url: String) = appGalleryId(url)?.let { "https://appgallery.huawei.com/app/$it" }

    fun idFor(url: String, key: String = ""): String {
        appGalleryId(url)?.let { return PREFIX + "appgallery/" + it.lowercase() }
        val base = PREFIX + url.trim().lowercase().removePrefix("https://").removePrefix("http://").removePrefix("www.").trimEnd('/').removeSuffix(".git")
            .replace(Regex("[^a-z0-9._/-]"), "").take(120)
        // One repo can hold several Obtainium apps: the key tells them apart while the same key always gives the same id.
        return if (key.isBlank()) base else "$base~" + Integer.toHexString(key.lowercase().trim().hashCode())
    }

    /** Whether two entries describe the same app. Entries created before one repo could hold several apps keep the URL-only
     *  id, so matching by id alone would let a re-import add a duplicate or overwrite an existing app instead. */
    fun sameEntry(a: OrbitApp, b: OrbitApp): Boolean {
        if (a.id == b.id) return true
        if (a.url.trim().trimEnd('/') != b.url.trim().trimEnd('/')) return false
        if (normalizePackageName(a.packageName) != normalizePackageName(b.packageName)) return false
        if (a.apkFilter != b.apkFilter || a.apkFilterInvert != b.apkFilterInvert || a.linkFilter != b.linkFilter || a.versionRegex != b.versionRegex || a.releaseFilter != b.releaseFilter) return false
        return a.name.isBlank() || b.name.isBlank() || a.name.equals(b.name, ignoreCase = true)
    }

    private fun bearer(token: String) = token.trim().takeIf { it.isNotEmpty() }?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty()
    private fun codebergAuth(token: String) = token.trim().takeIf { it.isNotEmpty() }?.let { mapOf("Authorization" to "token $it") }.orEmpty()
    private fun gitlabAuth(token: String) = token.trim().takeIf { it.isNotEmpty() }?.let { mapOf("PRIVATE-TOKEN" to it) }.orEmpty()

    /** Normalizes a repository/owner URL or API endpoint into a canonical `host/owner/repo` scope key. */
    internal fun normalizeTokenScope(raw: String): String {
        var s = raw.trim().substringBefore('#').substringBefore('?').trimEnd('/')
        if (s.endsWith(".git", ignoreCase = true)) s = s.dropLast(4)
        s = s.removePrefix("https://").removePrefix("http://").removePrefix("www.").lowercase().trimEnd('/')
        if (s.startsWith("api.github.com/repos/")) {
            val segs = s.removePrefix("api.github.com/repos/").split('/').filter { it.isNotEmpty() }
            if (segs.size >= 2) return "github.com/${segs[0]}/${segs[1]}"
        }
        val gitlabApiIdx = s.indexOf("/api/v4/projects/")
        if (gitlabApiIdx > 0) {
            val host = s.substring(0, gitlabApiIdx)
            val encodedProj = s.substring(gitlabApiIdx + "/api/v4/projects/".length).substringBefore('/')
            val decoded = runCatching { java.net.URLDecoder.decode(encodedProj, "UTF-8") }.getOrDefault(encodedProj).lowercase().trim('/')
            if (decoded.isNotEmpty()) return "$host/$decoded"
        }
        val codebergApiIdx = s.indexOf("/api/v1/repos/")
        if (codebergApiIdx > 0) {
            val host = s.substring(0, codebergApiIdx)
            val segs = s.substring(codebergApiIdx + "/api/v1/repos/".length).split('/').filter { it.isNotEmpty() }
            if (segs.size >= 2) return "$host/${segs[0]}/${segs[1]}"
        }
        return parseRepoSource("https://$s")?.let { src ->
            val dom = src.domain ?: when (src.provider) {
                "github" -> "github.com"
                "codeberg" -> "codeberg.org"
                else -> "gitlab.com"
            }
            "$dom/${src.repoPath}".lowercase()
        } ?: s
    }

    /** Resolves the auth token for [url]: explicit [appToken] first, then most specific rule in [tokens.repoTokens], then host default. */
    fun resolveTokenForUrl(url: String, tokens: HostTokens, appToken: String = ""): String {
        appToken.trim().takeIf { it.isNotEmpty() }?.let { return it }
        val normUrl = normalizeTokenScope(url)
        val repoPath = parseRepoSource(url)?.repoPath?.lowercase()
        val bestRule = tokens.repoTokens.entries
            .mapNotNull { (rawScope, tok) ->
                val cleanTok = tok.trim()
                val scope = normalizeTokenScope(rawScope)
                if (cleanTok.isEmpty() || scope.isEmpty()) null
                else {
                    val matched = normUrl == scope || normUrl.startsWith("$scope/") || (repoPath != null && scope == repoPath)
                    if (matched) scope.length to cleanTok else null
                }
            }
            .maxByOrNull { it.first }
            ?.second
        if (bestRule != null) return bestRule
        val host = runCatching { URI(url.trim()).host.orEmpty().lowercase().removePrefix("www.") }.getOrDefault("")
        // Send global host tokens only to the official hosts; self-hosted servers require their own repo/host rule.
        return when (host) {
            "github.com", "api.github.com" -> tokens.github.trim()
            "gitlab.com" -> tokens.gitlab.trim()
            "codeberg.org" -> tokens.codeberg.trim()
            else -> ""
        }
    }

    private suspend inline fun <T> withPublicFallback(auth: Map<String, String>, block: (Map<String, String>) -> T): T =
        try { block(auth) } catch (e: HttpError) {
            if (e.code == 401 && auth.isNotEmpty()) block(emptyMap()) else throw e
        }

    private fun releases(o: OrbitApp): Boolean = o.assetMode == "zip" || ".zip" in o.apkFilter.lowercase()

    private val feedCache = java.util.concurrent.ConcurrentHashMap<String, CachedFeedEntry>()
    private val feedCacheInitLock = Any()
    @Volatile private var feedCacheFile: java.io.File? = null
    @Volatile private var feedSaveDirty = false
    private val feedIoScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private var feedSaveJob: kotlinx.coroutines.Job? = null
    private const val CHECK_PREFIX = "chk:"

    /** Loads persisted ETag + parsed release snapshots off disk so restart update checks short-circuit on HTTP 304. */
    fun initUpstreamCache(filesDir: java.io.File) {
        val target = java.io.File(filesDir, "upstream_etags.json")
        if (feedCacheFile == target) return
        synchronized(feedCacheInitLock) {
            if (feedCacheFile == target) return
            feedCacheFile = target
            runCatching {
                if (!target.exists()) return@runCatching
                val text = androidx.core.util.AtomicFile(target).readFully().decodeToString()
                val decoded = json.decodeFromString(
                    MapSerializer(String.serializer(), CachedFeedEntry.serializer()),
                    text,
                )
                decoded.forEach { (k, v) -> feedCache.putIfAbsent(k, v) }
            }
        }
    }

    /** Returns the persisted timestamp of the last upstream check recorded for [key], or 0 if never checked. */
    fun lastUpstreamCheckAt(key: String): Long = feedCache["$CHECK_PREFIX$key"]?.updatedAt ?: 0L

    /** Records that upstream checks ran for [key] at [at] (persisted alongside ETags to throttle rapid restarts). */
    fun markUpstreamChecked(key: String, at: Long = System.currentTimeMillis()) {
        putFeedCache("$CHECK_PREFIX$key", CachedFeedEntry(updatedAt = at))
    }

    private fun CachedReleaseDto.toRelease(): CatalogProcessor.Release {
        val triples = assets.map { Triple(it.name, it.url, it.size) }
        val dates = assets.filter { it.date.isNotEmpty() }.associate { it.url to it.date }
        val ids = assets.mapNotNull { a -> a.id?.let { a.url to it } }.toMap()
        return CatalogProcessor.Release(tag, name, prerelease, date, triples, downloads, channel, notes, id, dates, ids)
    }

    private fun CatalogProcessor.Release.toDto(): CachedReleaseDto = CachedReleaseDto(
        tag = tag,
        name = name,
        prerelease = prerelease,
        date = date,
        assets = assets.map { (n, u, s) -> CachedAssetDto(n, u, s, assetDates[u].orEmpty(), assetIds[u]) },
        downloads = downloads,
        channel = channel,
        notes = notes?.let(::clipNotes),
        id = id,
    )

    private fun putFeedCache(key: String, entry: CachedFeedEntry) {
        feedCache[key] = entry
        if (feedCache.size > 380) {
            feedCache.entries.sortedBy { it.value.updatedAt }.take(feedCache.size - 300).forEach { feedCache.remove(it.key) }
        }
        val file = feedCacheFile ?: return
        feedSaveDirty = true
        feedSaveJob?.cancel()
        feedSaveJob = feedIoScope.launch {
            kotlinx.coroutines.delay(2500)
            if (!feedSaveDirty) return@launch
            feedSaveDirty = false
            val snap = feedCache.toMap()
            val encoded = json.encodeToString(
                MapSerializer(String.serializer(), CachedFeedEntry.serializer()),
                snap,
            )
            val atomic = androidx.core.util.AtomicFile(file)
            val out = atomic.startWrite()
            runCatching { out.write(encoded.toByteArray()); atomic.finishWrite(out) }.onFailure { atomic.failWrite(out) }
        }
    }

    // region releases, per source
    suspend fun fetchRawReleases(
        o: OrbitApp,
        tokens: HostTokens,
        enrichGeneric: Boolean = true,
    ): List<CatalogProcessor.Release> = releases(o, tokens, includePre = true, enrichGeneric = enrichGeneric)

    private suspend fun releases(
        o: OrbitApp,
        tokens: HostTokens,
        includePre: Boolean = o.includePre,
        enrichGeneric: Boolean = true,
    ): List<CatalogProcessor.Release> = when (sourceOf(o.url)) {
        OrbitSource.GITHUB -> repoPath(o.url)!!.let { p ->
            val auth = bearer(resolveTokenForUrl(o.url, tokens, o.token))
            val allowZip = releases(o)
            val cacheKey = "api:${p.repoPath.lowercase()}:$allowZip:${o.trackOnly}:${o.verifyLatestTag}"
            val cached = feedCache[cacheKey]
            try {
                withPublicFallback(auth) { h ->
                    // 15 is what [versionsOf] keeps, and /releases/latest below guarantees the newest stable even when it
                    // sits past this page. Asking for 30 parsed twice the JSON for a refresh of every tracked entry, and
                    // that allocation spike is what stuttered the screen while the pull-to-refresh spinner was up.
                    val cond = Net.textConditional(
                        "https://api.github.com/repos/${p.repoPath}/releases?per_page=15",
                        etag = cached?.etag,
                        lastModified = cached?.lastModified,
                        headers = h,
                    )
                    if (cond.notModified && cached != null) {
                        return@withPublicFallback cached.releases.map { it.toRelease() }
                    }
                    val list = gitReleases(json.parseToJsonElement(cond.body), allowZip, o.trackOnly)
                    // Fetch /releases/latest when multiple stable candidates, verifyLatestTag, or 30+ prereleases hide the latest stable tag
                    val stableCount = list.count { !it.prerelease }
                    val finalList = if (stableCount == 1 && !o.verifyLatestTag) list
                    else {
                        val latestObj = runCatching { json.parseToJsonElement(Net.text("https://api.github.com/repos/${p.repoPath}/releases/latest", h, noStore = true)) as? JsonObject }.getOrNull()
                        val latest = latestObj?.str("tag_name").orEmpty()
                        if (latest.isEmpty()) list else {
                            val marked = list.map { it.pastLatest(latest) }
                            if (marked.any { it.tag == latest }) marked
                            else marked + gitReleases(JsonArray(listOf(latestObj!!)), allowZip, o.trackOnly)
                        }
                    }
                    if (!cond.etag.isNullOrBlank() || !cond.lastModified.isNullOrBlank()) {
                        putFeedCache(cacheKey, CachedFeedEntry(cond.etag, cond.lastModified, System.currentTimeMillis(), finalList.map { it.toDto() }))
                    }
                    finalList
                }
            } catch (e: HttpError) {
                if (e.code != 403 && e.code != 429) throw e
                githubWebReleases(p.repoPath, allowZip, o.trackOnly, includePre).ifEmpty { throw e }
            }
        }
        OrbitSource.CODEBERG, OrbitSource.FORGEJO -> repoPath(o.url)!!.let { p ->
            withPublicFallback(codebergAuth(resolveTokenForUrl(o.url, tokens, o.token))) { h ->
                gitReleases(json.parseToJsonElement(Net.text("https://${p.domain}/api/v1/repos/${p.repoPath}/releases?limit=30", h, noStore = true)), releases(o), o.trackOnly)
            }
        }
        OrbitSource.GITLAB -> repoPath(o.url)!!.let { r ->
            withPublicFallback(gitlabAuth(resolveTokenForUrl(o.url, tokens, o.token))) { h ->
                gitlabReleases(r.domain.orEmpty().ifBlank { "gitlab.com" }, r.repoPath, h, releases(o), o.trackOnly, enrichGeneric = enrichGeneric)
            }
        }
        OrbitSource.FDROID -> {
            val official = FDROID.find(o.url)
            if (official != null) fdroid("https://f-droid.org", official.groupValues[1])
            else { val uri = URI(o.url.trim()); fdroid(uri.scheme + "://" + uri.host, ANY_PKG.find(uri.path.orEmpty())!!.groupValues[1]) }
        }
        OrbitSource.IZZY -> fdroid("https://apt.izzysoft.de/fdroid", IZZY.find(o.url)!!.groupValues[1])
        OrbitSource.UPTODOWN -> uptodown(o.url)
        OrbitSource.APKMIRROR -> apkmirror(o.url)
        OrbitSource.APKPURE -> apkpure(o.url)
        OrbitSource.APTOIDE -> aptoide(o.url)
        OrbitSource.SOURCEFORGE -> sourceforge(o.url)
        OrbitSource.ITCH -> itch(o.url)
        OrbitSource.LITEAPKS -> liteapks(o.url)
        OrbitSource.FARSROID, OrbitSource.APK4FREE, OrbitSource.COOLAPK -> page(o.url)
        OrbitSource.SOURCEHUT -> sourcehut(o.url)
        OrbitSource.JENKINS -> jenkins(o.url)
        OrbitSource.TELEGRAM -> telegram(o.url)
        OrbitSource.DISCORD -> discord(o.url)
        OrbitSource.APPGALLERY -> appGallery(o.url)
        OrbitSource.APK -> listOf(direct(o.url))
        OrbitSource.WEB -> page(o.url, o.linkFilter)
    }

    private fun JsonObject.str(k: String) = (get(k) as? JsonPrimitive)?.contentOrNull.orEmpty()

    private val GITLAB_GENERIC_PACKAGE_RE = Regex("""/packages/generic/([^/]+)/([^/]+)/([^/?#]+)""")
    private val gitlabPkgIdCache = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val gitlabPkgFilesCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String?, Map<String, Pair<Long?, String>>>>()

    /** Fetches GitLab releases and enriches generic-package APK links with real per-file `created_at` dates and byte sizes. */
    private suspend fun gitlabReleases(
        domain: String,
        repoPath: String,
        headers: Map<String, String>,
        allowZip: Boolean,
        allowEmptyAssets: Boolean,
        enrichGeneric: Boolean = true,
    ): List<CatalogProcessor.Release> {
        val base = "https://$domain/api/v4/projects/${enc(repoPath)}"
        val relUrl = "$base/releases?per_page=10"
        val cacheKey = "gl:$domain:${repoPath.lowercase()}:$allowZip:$allowEmptyAssets"
        val cached = feedCache[cacheKey]
        val cond = GitlabPace.textConditional(relUrl, etag = cached?.etag, lastModified = cached?.lastModified, extra = headers)
        val baseReleases = if (cond.notModified && cached != null) {
            val cachedParsed = cached.releases.map { it.toRelease() }
            if (!enrichGeneric) return cachedParsed
            val hasGeneric = cachedParsed.any { r -> r.assets.any { (_, u, _) -> GITLAB_GENERIC_PACKAGE_RE.containsMatchIn(u) } }
            if (!hasGeneric) return cachedParsed
            cachedParsed
        } else {
            val parsed = gitlab(json.parseToJsonElement(cond.body), allowZip, allowEmptyAssets)
            if (!cond.etag.isNullOrBlank() || !cond.lastModified.isNullOrBlank()) {
                putFeedCache(cacheKey, CachedFeedEntry(cond.etag, cond.lastModified, System.currentTimeMillis(), parsed.map { it.toDto() }))
            }
            parsed
        }
        // Fast path for opening an app page: return APK links from /releases immediately instead of blocking on paginated package_files calls.
        if (!enrichGeneric) return baseReleases
        val genericCoords = LinkedHashSet<Pair<String, String>>()
        for (r in baseReleases) {
            for ((_, u, _) in r.assets) {
                val m = GITLAB_GENERIC_PACKAGE_RE.find(u) ?: continue
                val pkgName = runCatching { java.net.URLDecoder.decode(m.groupValues[1], "UTF-8") }.getOrDefault(m.groupValues[1])
                val pkgVer = runCatching { java.net.URLDecoder.decode(m.groupValues[2], "UTF-8") }.getOrDefault(m.groupValues[2])
                if (pkgName.isNotEmpty() && pkgVer.isNotEmpty()) genericCoords += pkgName to pkgVer
            }
        }
        if (genericCoords.isEmpty()) return baseReleases

        val fileMetaByName = HashMap<String, Pair<Long?, String>>()
        for ((pkgName, pkgVer) in genericCoords.take(4)) {
            val idKey = "$domain|${repoPath.lowercase()}|$pkgName|$pkgVer"
            val pkgId = gitlabPkgIdCache[idKey] ?: runCatching {
                val pkgsJson = GitlabPace.text(
                    "$base/packages?package_type=generic&package_name=${enc(pkgName)}&package_version=${enc(pkgVer)}&per_page=20",
                    headers,
                )
                (json.parseToJsonElement(pkgsJson) as? JsonArray)
                    ?.firstOrNull()
                    ?.let { (it as? JsonObject)?.get("id") as? JsonPrimitive }
                    ?.longOrNull
                    ?.also { gitlabPkgIdCache[idKey] = it }
            }.getOrNull() ?: continue

            for (page in 1..6) {
                val filesUrl = "$base/packages/$pkgId/package_files?per_page=100&page=$page"
                val pageKey = "$idKey|$page"
                val cachedPage = gitlabPkgFilesCache[pageKey]
                val pageCond = runCatching {
                    GitlabPace.textConditional(filesUrl, etag = cachedPage?.first, extra = headers)
                }.getOrNull() ?: break
                val pageInfo = if (pageCond.notModified && cachedPage != null) {
                    cachedPage.second.size to cachedPage.second
                } else {
                    val arr = runCatching { json.parseToJsonElement(pageCond.body) as? JsonArray }.getOrNull() ?: break
                    val decoded = LinkedHashMap<String, Pair<Long?, String>>(arr.size)
                    for (e in arr) {
                        val fo = e as? JsonObject ?: continue
                        val fn = fo.str("file_name")
                        if (fn.isEmpty()) continue
                        val sz = (fo["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
                        val created = fo.str("created_at")
                        val prev = decoded[fn]
                        if (prev == null || CatalogProcessor.maxIsoDate(prev.second, created) == created) {
                            decoded[fn] = (sz ?: prev?.first) to created
                        }
                    }
                    gitlabPkgFilesCache[pageKey] = pageCond.etag to decoded
                    arr.size to decoded
                }
                pageInfo.second.forEach { (fn, meta) ->
                    val prev = fileMetaByName[fn]
                    val bestDate = CatalogProcessor.maxIsoDate(prev?.second, meta.second)
                    if (prev == null || bestDate == meta.second) {
                        val best = (meta.first ?: prev?.first) to bestDate
                        fileMetaByName[fn] = best
                        fileMetaByName[fn.lowercase()] = best
                    }
                }
                if (pageInfo.first < 100) break
            }
        }
        if (fileMetaByName.isEmpty()) return baseReleases

        return baseReleases.flatMap { r ->
            val assetDates = HashMap<String, String>(r.assetDates)
            var updatedAny = false
            val enrichedAssets = r.assets.map { (n, u, s) ->
                val urlName = GITLAB_GENERIC_PACKAGE_RE.find(u)?.groupValues?.getOrNull(3)?.let {
                    runCatching { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it)
                }.orEmpty()
                val meta = fileMetaByName[urlName]
                    ?: fileMetaByName[urlName.lowercase()]
                    ?: fileMetaByName[n]
                    ?: fileMetaByName[n.lowercase()]
                if (meta != null) {
                    updatedAny = true
                    val (sz, created) = meta
                    if (created.isNotEmpty()) {
                        if (u.isNotEmpty()) assetDates[u] = created
                        if (n.isNotEmpty()) assetDates[n] = created
                    }
                    Triple(n, u, s ?: sz)
                } else {
                    Triple(n, u, s)
                }
            }
            if (!updatedAny) listOf(r)
            else {
                val enriched = CatalogProcessor.Release(
                    tag = r.tag,
                    name = r.name,
                    prerelease = r.prerelease,
                    date = r.date,
                    assets = enrichedAssets,
                    downloads = r.downloads,
                    channel = r.channel,
                    notes = r.notes,
                    id = r.id,
                    assetDates = assetDates,
                    assetIds = r.assetIds,
                )
                CatalogProcessor.splitMonorepoRelease(enriched, alwaysSplitWhenMultiGroup = true)
            }
        }
    }

    /** GitLab keeps release files as links, often pointing at the package registry or job artifacts. */
    internal fun gitlab(root: JsonElement, allowZip: Boolean = false, allowEmptyAssets: Boolean = false) = (root as? JsonArray).orEmpty().mapNotNull { r ->
        val o = r as? JsonObject ?: return@mapNotNull null
        val links = ((o["assets"] as? JsonObject)?.get("links") as? JsonArray).orEmpty().mapNotNull { l ->
            val lo = l as? JsonObject ?: return@mapNotNull null
            val u = lo.str("direct_asset_url").ifEmpty { lo.str("url") }
            Triple(lo.str("name"), u, null as Long?).takeIf { assetFile(it.first, allowZip) || assetFile(u, allowZip) }
        }.ifEmpty { bodyFiles(o.str("description")) }
        if (links.isEmpty() && !allowEmptyAssets) null else CatalogProcessor.Release(o.str("tag_name"), o.str("name"), (o["upcoming_release"] as? JsonPrimitive)?.booleanOrNull == true, o.str("released_at"), links, notes = o.str("description").ifBlank { null })
    }

    /** F-Droid style repos (F-Droid, IzzyOnDroid): every published build, newest first, straight from the repo's package API.
     *  The public list often omits the file name and size, so the APK is `{package}_{versionCode}.apk` and the size of the build Orion shows is read from the file. */
    private suspend fun fdroid(base: String, pkg: String): List<CatalogProcessor.Release> {
        val o = json.parseToJsonElement(Net.text("$base/api/v1/packages/$pkg", mapOf("Accept" to "application/json"), c = Net.browser)) as JsonObject
        val suggested = (o["suggestedVersionCode"] as? JsonPrimitive)?.longOrNull
        val built = (o["packages"] as? JsonArray).orEmpty().mapNotNull { p ->
            val po = p as? JsonObject ?: return@mapNotNull null
            val vc = (po["versionCode"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val apk = po.str("apkName").ifEmpty { "${pkg}_$vc.apk" }
            val bytes = (po["size"] as? JsonPrimitive)?.content?.toLongOrNull()?.takeIf { it > 0 }
            // Builds above the suggested one are F-Droid's unstable channel
            CatalogProcessor.Release(po.str("versionName"), po.str("versionName"), suggested != null && vc > suggested, "", listOf(Triple(apk, "$base/repo/$apk", bytes)))
        }
        val show = built.indexOfFirst { !it.prerelease }.let { if (it >= 0) it else 0 }
        val asset = built.getOrNull(show)?.assets?.firstOrNull()
        if (asset == null || asset.third != null) return built
        val len = runCatching { Net.length(asset.second) }.getOrNull() ?: return built
        return built.mapIndexed { i, r ->
            if (i != show) r else CatalogProcessor.Release(r.tag, r.name, r.prerelease, r.date, listOf(Triple(asset.first, asset.second, len)) + r.assets.drop(1))
        }
    }

    /** A plain APK link: the file is the release, versioned by its name or by when the server last changed it. */
    private suspend fun direct(url: String) = withContext(Dispatchers.IO) {
        val (mod, headLen) = runCatching {
            Net.browser.newCall(Request.Builder().url(url).head().build()).execute().use { (it.header("Last-Modified") ?: it.header("ETag").orEmpty()) to it.header("Content-Length")?.toLongOrNull()?.takeIf { n -> n > 0 } }
        }.getOrDefault("" to null)
        val len = headLen ?: runCatching { Net.length(url) }.getOrNull()
        val file = url.substringBefore('?').substringAfterLast('/')
        val ver = CatalogProcessor.extractVersion(file) ?: IsoTime.rfc1123Dotted(mod)
            ?: mod.filter(Char::isLetterOrDigit).take(10).ifEmpty { "latest" }
        CatalogProcessor.Release(ver, file, false, "", listOf(Triple(file, url, len)))
    }

    private val HREF = Regex("""href\s*=\s*["']([^"']+?\.(?:apks|xapk|apkm|apk)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE)
    private val ANY_HREF = Regex("""href\s*=\s*["']([^"'#]+)["']""", RegexOption.IGNORE_CASE)
    private val FILE_URL = Regex("""https?://[^\s"'<>]+?\.(?:apks|xapk|apkm|apk)(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE)
    private val HOP = Regex("""download|apk|release|artifact|files""", RegexOption.IGNORE_CASE)

    /** Package links written in a release note, when the release has no uploaded file. */
    private fun bodyFiles(text: String) = FILE_URL.findAll(text).map { it.value.trimEnd('.', ',', ')') }.distinct().take(8).map { u ->
        Triple(u.substringBefore('?').substringAfterLast('/'), u, null as Long?)
    }.toList()

    /** A release newer than GitHub's Latest tag is not Stable. Nightly and Beta builds published ahead of that tag were wearing the Stable badge. */
    private fun CatalogProcessor.Release.pastLatest(latest: String): CatalogProcessor.Release {
        if (tag == latest) return this
        val file = assets.firstOrNull()?.first.orEmpty()
        if (CatalogProcessor.detectStream(file, tag, prerelease, name) != "Stable") return this
        val newer = compareVersions(CatalogProcessor.extractVersion(tag) ?: tag, CatalogProcessor.extractVersion(latest) ?: latest) > 0
        return if (newer) CatalogProcessor.Release(tag, name, true, date, assets, downloads, "Nightly", notes, id, assetDates, assetIds) else this
    }

    /** Extracts cleaned release notes from a GitHub Atom release entry (`<content>` or `<summary>`). */
    internal fun parseAtomEntryNotes(entryXml: String): String? {
        val raw = Regex("""<(?:content|summary)\b[^>]*>([\s\S]*?)</(?:content|summary)>""", RegexOption.IGNORE_CASE)
            .find(entryXml)?.groupValues?.get(1) ?: return null
        val unwrapped = raw.trim().removePrefix("<![CDATA[").removeSuffix("]]>")
        val html = decodeHtmlEntities(unwrapped)
        return cleanNotes(html).takeIf { it.isNotEmpty() }
    }

    /** Extracts tags marked with GitHub's `Pre-release` warning label from the HTML `/releases` listing page. */
    internal fun parseGithubReleasesPreTags(html: String): Set<String> {
        if (html.isBlank()) return emptySet()
        val labelRe = Regex("""Label--(?:warning|attention)[^>]*>\s*Pre-release\s*</span>""", RegexOption.IGNORE_CASE)
        val tagRe = Regex("""/releases/tag/([^"'\s<>?#]+)""")
        val tags = HashSet<String>()
        labelRe.findAll(html).forEach { m ->
            val secStart = html.lastIndexOf("<section", m.range.first).takeIf { it >= 0 } ?: 0
            val start = maxOf(secStart, (m.range.first - 2600).coerceAtLeast(0))
            val end = (m.range.last + 600).coerceAtMost(html.length)
            val window = html.substring(start, end)
            val before = window.substring(0, m.range.first - start)
            val rawTag = tagRe.findAll(before).lastOrNull()?.groupValues?.get(1)
                ?: tagRe.find(window.substring(m.range.last - start))?.groupValues?.get(1)
                ?: return@forEach
            val decoded = runCatching { java.net.URLDecoder.decode(rawTag, "UTF-8") }.getOrDefault(rawTag)
            if (decoded.isNotBlank()) tags += decoded
        }
        return tags
    }

    internal data class AtomEntry(val tag: String, val title: String, val updated: String, val notes: String?)

    /** Parses GitHub `releases.atom` entries once for shared tag, title, timestamp, and changelog reuse. */
    internal fun parseAtomEntries(atomXml: String, limit: Int = 12): List<AtomEntry> {
        if (atomXml.isBlank()) return emptyList()
        val entryRegex = Regex("""<entry>([\s\S]*?)</entry>""")
        val tagHrefRegex = Regex("""/releases/tag/([^"'\s<]+)""")
        val titleRegex = Regex("""<title[^>]*>([\s\S]*?)</title>""")
        val updatedRegex = Regex("""<updated[^>]*>([^<]+)</updated>""")
        return entryRegex.findAll(atomXml).take(limit).mapNotNull { m ->
            val block = m.groupValues[1]
            val rawTag = tagHrefRegex.find(block)?.groupValues?.get(1) ?: return@mapNotNull null
            val tag = runCatching { java.net.URLDecoder.decode(rawTag, "UTF-8") }.getOrDefault(rawTag).trim()
            if (tag.isEmpty()) return@mapNotNull null
            val title = decodeHtmlEntities(titleRegex.find(block)?.groupValues?.get(1)?.trim().orEmpty()).ifEmpty { tag }
            val updated = updatedRegex.find(block)?.groupValues?.get(1)?.trim().orEmpty()
            AtomEntry(tag, title, updated, parseAtomEntryNotes(block))
        }.toList()
    }

    /** Extracts release tag names from a GitHub Atom feed (`releases.atom`). Zero API quota cost. */
    internal fun parseAtomReleaseTags(atomXml: String): List<String> =
        parseAtomEntries(atomXml, limit = 12).map { it.tag }

    private val LI_BLOCK_RE = Regex("""<li\b[^>]*>([\s\S]*?)</li>""", RegexOption.IGNORE_CASE)
    private val EXPANDED_DOWNLOAD_HREF_RE = Regex("""<a[^>]+href="(/[^"]+/releases/download/[^"]+)"""", RegexOption.IGNORE_CASE)
    private val SHA256_CLIP_RE = Regex("""<clipboard-copy\b[\s\S]*?</clipboard-copy>|sha256:[0-9a-f]+""", RegexOption.IGNORE_CASE)
    private val SAFE_GH_SEGMENT = Regex("""^[A-Za-z0-9._-]+$""")
    private val githubWebGate = Semaphore(4)

    /** Extracts installable APK/ZIP assets from a GitHub `/releases/expanded_assets/<tag>` HTML fragment (digest-safe, no fixed length limit). */
    internal fun parseExpandedAssets(html: String, allowZip: Boolean): List<Triple<String, String, Long?>> {
        if (html.isBlank()) return emptyList()
        val blocks = LI_BLOCK_RE.findAll(html).map { it.value }.toList().ifEmpty { listOf(html) }
        val out = ArrayList<Triple<String, String, Long?>>()
        val seen = HashSet<String>()
        for (block in blocks) {
            EXPANDED_DOWNLOAD_HREF_RE.findAll(block).forEach { am ->
                val href = am.groupValues[1]
                val fileName = runCatching { java.net.URLDecoder.decode(href.substringAfterLast('/'), "UTF-8") }.getOrDefault(href.substringAfterLast('/'))
                if (!assetFile(fileName, allowZip) && !assetFile(href, allowZip)) return@forEach
                val url = "https://github.com$href"
                if (!seen.add(url)) return@forEach
                val sizeHtml = SHA256_CLIP_RE.replace(block.substring(am.range.last + 1).substringAfter("</a>", block), " ")
                out += Triple(fileName, url, humanBytes(sizeHtml))
            }
        }
        return out
    }

    /** Batches upstream checks across up to 20 GitHub repositories in a single GraphQL request whenever a shared GitHub token is set. */
    suspend fun fetchMissingGithubBatch(
        repoPaths: List<String>,
        allowZip: Boolean = false,
        knownTagsByRepo: Map<String, Set<String>> = emptyMap(),
        tokens: HostTokens = HostTokens(),
        concurrency: Int = 3,
    ): Map<String, Pair<Boolean, List<CatalogProcessor.Release>>> = withContext(Dispatchers.IO) {
        val uniqueRepos = repoPaths.map { it.trim().trim('/') }.filter { '/' in it }.distinctBy { it.lowercase() }
        if (uniqueRepos.isEmpty()) return@withContext emptyMap()
        val out = java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, List<CatalogProcessor.Release>>>()
        val sharedTok = tokens.github.trim()
        val gqlCandidates = if (sharedTok.isNotEmpty()) {
            uniqueRepos.filter { repo ->
                val url = "https://github.com/$repo"
                resolveTokenForUrl(url, tokens) == sharedTok &&
                    repo.split('/').let { it.size == 2 && SAFE_GH_SEGMENT.matches(it[0]) && SAFE_GH_SEGMENT.matches(it[1]) }
            }
        } else emptyList()

        if (gqlCandidates.size >= 2) {
            for (chunk in gqlCandidates.chunked(20)) {
                val query = buildString {
                    append("query { ")
                    chunk.forEachIndexed { i, repo ->
                        val parts = repo.split('/')
                        append("r").append(i).append(": repository(owner: \"").append(parts[0])
                            .append("\", name: \"").append(parts[1]).append("\") { ")
                            .append("releases(first: 6, orderBy: {field: CREATED_AT, direction: DESC}) { nodes { ")
                            .append("tagName name isPrerelease isDraft publishedAt createdAt ")
                            .append("releaseAssets(first: 50) { nodes { name downloadUrl size updatedAt } } } } } ")
                    }
                    append("}")
                }
                val payload = json.encodeToString(JsonObject.serializer(), buildJsonObject { put("query", query) })
                val resp = runCatching {
                    Net.postJson("https://api.github.com/graphql", payload, bearer(sharedTok) + ("Accept" to "application/vnd.github+json"))
                }.getOrNull()
                if (resp != null && resp.first in 200..299) {
                    val data = runCatching { (json.parseToJsonElement(resp.second) as? JsonObject)?.get("data") as? JsonObject }.getOrNull()
                    if (data != null) {
                        chunk.forEachIndexed { i, repo ->
                            val relNodes = ((data["r$i"] as? JsonObject)?.get("releases") as? JsonObject)?.get("nodes") as? JsonArray ?: return@forEachIndexed
                            val parsed = relNodes.mapNotNull { n ->
                                val ro = n as? JsonObject ?: return@mapNotNull null
                                if ((ro["isDraft"] as? JsonPrimitive)?.booleanOrNull == true) return@mapNotNull null
                                val tag = ro.str("tagName")
                                val title = ro.str("name").ifEmpty { tag }
                                val relDate = ro.str("publishedAt").ifEmpty { ro.str("createdAt") }
                                val pre = (ro["isPrerelease"] as? JsonPrimitive)?.booleanOrNull == true
                                val assetDates = HashMap<String, String>()
                                val assets = ((ro["releaseAssets"] as? JsonObject)?.get("nodes") as? JsonArray).orEmpty().mapNotNull { ae ->
                                    val ao = ae as? JsonObject ?: return@mapNotNull null
                                    val nStr = ao.str("name"); val uStr = ao.str("downloadUrl")
                                    if (!assetFile(nStr, allowZip) && !assetFile(uStr, allowZip)) return@mapNotNull null
                                    val upd = ao.str("updatedAt")
                                    val eff = CatalogProcessor.maxIsoDate(relDate, upd)
                                    if (eff.isNotEmpty() && uStr.isNotEmpty()) assetDates[uStr] = eff
                                    Triple(nStr, uStr, (ao["size"] as? JsonPrimitive)?.longOrNull)
                                }
                                if (assets.isEmpty()) null else CatalogProcessor.Release(tag, title, pre, relDate, assets, assetDates = assetDates)
                            }
                            out[repo.lowercase()] = true to parsed
                        }
                    }
                }
            }
        }

        val remaining = uniqueRepos.filter { !out.containsKey(it.lowercase()) }
        if (remaining.isNotEmpty()) {
            val gate = Semaphore(concurrency.coerceIn(1, 4))
            coroutineScope {
                remaining.map { repo ->
                    async {
                        gate.withPermit {
                            val tags = knownTagsByRepo[repo.lowercase()].orEmpty()
                            out[repo.lowercase()] = fetchMissingGithubReleases(repo, allowZip, tags, tokens)
                        }
                    }
                }.awaitAll()
            }
        }
        out
    }

    /**
     * Fetches only GitHub releases missing from [knownTags] using ETag conditional validation (`304 Not Modified`),
     * early-stopping sequential fetches and skipping `/releases/tag` calls when tag/title already signals a pre-release.
     */
    suspend fun fetchMissingGithubReleases(
        repoPath: String,
        allowZip: Boolean = false,
        knownTags: Set<String> = emptySet(),
        tokens: HostTokens = HostTokens(),
    ): Pair<Boolean, List<CatalogProcessor.Release>> = withContext(Dispatchers.IO) {
        val repoUrl = "https://github.com/$repoPath"
        val repoKey = repoPath.lowercase()
        val tok = resolveTokenForUrl(repoUrl, tokens)
        if (tok.isNotBlank()) {
            val apiKey = "libapi:$repoKey:$allowZip"
            val cachedApi = feedCache[apiKey]
            val apiAttempt = runCatching {
                val h = bearer(tok)
                val cond = Net.textConditional(
                    "https://api.github.com/repos/$repoPath/releases?per_page=20",
                    etag = cachedApi?.etag,
                    lastModified = cachedApi?.lastModified,
                    headers = h,
                )
                if (cond.notModified && cachedApi != null) {
                    cachedApi.releases.map { it.toRelease() }
                } else {
                    gitReleases(json.parseToJsonElement(cond.body), allowZip, false).also { parsed ->
                        if (!cond.etag.isNullOrBlank() || !cond.lastModified.isNullOrBlank()) {
                            putFeedCache(apiKey, CachedFeedEntry(cond.etag, cond.lastModified, System.currentTimeMillis(), parsed.map { it.toDto() }))
                        }
                    }
                }
            }
            if (apiAttempt.isSuccess) return@withContext true to apiAttempt.getOrDefault(emptyList())
        }
        val atomKey = "atom:$repoKey:${knownTags.size}:$allowZip"
        val cachedAtom = feedCache[atomKey]
        val atomCond = runCatching {
            Net.textConditional(
                "$repoUrl/releases.atom",
                etag = cachedAtom?.etag,
                lastModified = cachedAtom?.lastModified,
                c = Net.browser,
            )
        }.getOrNull() ?: return@withContext false to emptyList()
        if (atomCond.notModified && cachedAtom != null) {
            return@withContext true to cachedAtom.releases.map { it.toRelease() }
        }
        val atomXml = atomCond.body
        if (atomXml.isBlank()) return@withContext false to emptyList()
        val entries = parseAtomEntries(atomXml, limit = 8)
        if (entries.isEmpty()) return@withContext true to emptyList()
        val missing = if (knownTags.isEmpty()) entries.filter { it.tag.isNotBlank() }.take(8)
        else entries.takeWhile { it.tag.isNotBlank() && it.tag.lowercase() !in knownTags }.take(2)
        if (missing.isEmpty()) {
            if (!atomCond.etag.isNullOrBlank() || !atomCond.lastModified.isNullOrBlank()) {
                putFeedCache(atomKey, CachedFeedEntry(atomCond.etag, atomCond.lastModified, System.currentTimeMillis(), emptyList()))
            }
            return@withContext true to emptyList()
        }
        val fetched = ArrayList<CatalogProcessor.Release>(missing.size)
        var allRequestsOk = true
        if (knownTags.isEmpty() && missing.size > 1) {
            val gate = Semaphore(4)
            val results = coroutineScope {
                missing.map { entry ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val encTag = enc(entry.tag).replace("%2F", "/")
                            val expUrl = "$repoUrl/releases/expanded_assets/$encTag"
                            val expHtml = runCatching { Net.text(expUrl, c = Net.browser) }.getOrNull()
                            if (expHtml.isNullOrBlank()) return@withPermit false to null
                            val assets = parseExpandedAssets(expHtml, allowZip)
                            if (assets.isEmpty()) return@withPermit true to null
                            var isPre = "prerelease" in entry.tag.lowercase() ||
                                CatalogProcessor.detectStream(assets.first().first, entry.tag, false, entry.title) != "Stable"
                            if (!isPre) {
                                val tagHtml = runCatching { Net.text("$repoUrl/releases/tag/$encTag", c = Net.browser) }.getOrNull().orEmpty()
                                if (tagHtml.isNotBlank()) {
                                    isPre = entry.tag in parseGithubReleasesPreTags(tagHtml) ||
                                        Regex("""Label--(?:warning|attention)[^>]*>\s*Pre-release\s*</span>""", RegexOption.IGNORE_CASE).containsMatchIn(tagHtml)
                                }
                            }
                            true to CatalogProcessor.Release(entry.tag, entry.title, isPre, entry.updated, assets, notes = entry.notes)
                        }
                    }
                }.awaitAll()
            }
            results.forEach { (ok, rel) ->
                if (!ok) allRequestsOk = false
                if (rel != null) fetched += rel
            }
        } else {
            for (entry in missing) {
                val encTag = enc(entry.tag).replace("%2F", "/")
                val expUrl = "$repoUrl/releases/expanded_assets/$encTag"
                val expHtml = runCatching { Net.text(expUrl, c = Net.browser) }.getOrNull()
                if (expHtml.isNullOrBlank()) { allRequestsOk = false; continue }
                val assets = parseExpandedAssets(expHtml, allowZip)
                if (assets.isEmpty()) continue
                var isPre = "prerelease" in entry.tag.lowercase() ||
                    CatalogProcessor.detectStream(assets.first().first, entry.tag, false, entry.title) != "Stable"
                if (!isPre) {
                    val tagHtml = runCatching { Net.text("$repoUrl/releases/tag/$encTag", c = Net.browser) }.getOrNull().orEmpty()
                    if (tagHtml.isNotBlank()) {
                        isPre = entry.tag in parseGithubReleasesPreTags(tagHtml) ||
                            Regex("""Label--(?:warning|attention)[^>]*>\s*Pre-release\s*</span>""", RegexOption.IGNORE_CASE).containsMatchIn(tagHtml)
                    }
                }
                fetched += CatalogProcessor.Release(entry.tag, entry.title, isPre, entry.updated, assets, notes = entry.notes)
                // Stop once a missing tag provides installable APKs when shard already holds prior history (saves extra expanded_assets requests)
                if (knownTags.isNotEmpty() && assets.isNotEmpty()) break
            }
        }
        if (allRequestsOk && (!atomCond.etag.isNullOrBlank() || !atomCond.lastModified.isNullOrBlank())) {
            putFeedCache(atomKey, CachedFeedEntry(atomCond.etag, atomCond.lastModified, System.currentTimeMillis(), fetched.map { it.toDto() }))
        }
        true to fetched
    }

    /** Direct GitHub Atom + /releases HTML + expanded_assets scraper used when API quota (403/429) is exhausted, keeping Orbit direct without mirrors. */
    internal suspend fun githubWebReleases(
        repoPath: String,
        allowZip: Boolean,
        allowEmptyAssets: Boolean = false,
        includePre: Boolean = true,
    ): List<CatalogProcessor.Release> = withContext(Dispatchers.IO) {
        val atomDeferred = async { runCatching { Net.text("https://github.com/$repoPath/releases.atom", noStore = true, c = Net.browser) }.getOrNull().orEmpty() }
        val pageDeferred = async { runCatching { Net.text("https://github.com/$repoPath/releases", noStore = true, c = Net.browser) }.getOrNull().orEmpty() }
        val atom = atomDeferred.await()
        val pageHtml = pageDeferred.await()
        val preTags = parseGithubReleasesPreTags(pageHtml)
        val atomEntries = parseAtomEntries(atom, limit = 15)
        val htmlTagOrder = Regex("""/""" + Regex.escape(repoPath) + """/releases/tag/([^"'\s<>?#]+)""", RegexOption.IGNORE_CASE)
            .findAll(pageHtml)
            .mapNotNull { runCatching { java.net.URLDecoder.decode(it.groupValues[1], "UTF-8").trim() }.getOrNull() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(15)
            .toList()
        val seenTags = atomEntries.mapTo(HashSet()) { it.tag.lowercase() }
        val entries = (atomEntries + htmlTagOrder.filter { it.lowercase() !in seenTags }.map { AtomEntry(it, it, "", null) }).take(15)
        if (entries.isEmpty()) return@withContext emptyList()
        val candidates = if (includePre) {
            fun isKnownPre(e: AtomEntry) = e.tag in preTags || "prerelease" in e.tag.lowercase() ||
                CatalogProcessor.detectStream("", e.tag, false, e.title) != "Stable"
            val pickedTags = LinkedHashSet<String>()
            entries.filter(::isKnownPre).take(6).forEach { pickedTags += it.tag }
            val stablePicks = entries.filterNot(::isKnownPre).take(4)
            stablePicks.forEach { pickedTags += it.tag }
            val extra = if (stablePicks.isEmpty()) {
                val latestTag = runCatching { Net.open("https://github.com/$repoPath/releases/latest").url }
                    .getOrNull()?.substringAfter("/releases/tag/", "")?.substringBefore('?')?.substringBefore('#')
                    ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8").trim() }.getOrNull() }
                    ?.takeIf { it.isNotBlank() && "latest" !in it.lowercase() && it !in pickedTags }
                if (latestTag != null) listOf(AtomEntry(latestTag, latestTag, "", null)) else emptyList()
            } else emptyList()
            entries.filter { it.tag in pickedTags } + extra
        } else entries.filter { e ->
            val knownPre = e.tag in preTags || "prerelease" in e.tag.lowercase()
            val chan = CatalogProcessor.detectStream("", e.tag, knownPre, e.title)
            !knownPre && (chan == "Stable" || listOf("nightly", "daily", "snapshot").any { it in e.tag.lowercase() || it in e.title.lowercase() })
        }.take(6).ifEmpty {
            // If 15 top releases are all pre-releases, resolve /releases/latest directly so Stable is never dropped
            val latestTag = runCatching { Net.open("https://github.com/$repoPath/releases/latest").url }
                .getOrNull()?.substringAfter("/releases/tag/", "")?.substringBefore('?')?.substringBefore('#')
                ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8").trim() }.getOrNull() }
                ?.takeIf { it.isNotBlank() && "latest" !in it.lowercase() }
            if (latestTag != null) listOf(AtomEntry(latestTag, latestTag, "", null)) else emptyList()
        }
        if (candidates.isEmpty()) return@withContext emptyList()
        val results = coroutineScope {
            candidates.map { entry ->
                async {
                    githubWebGate.withPermit {
                        val expUrl = "https://github.com/$repoPath/releases/expanded_assets/${enc(entry.tag).replace("%2F", "/")}"
                        var html = ""
                        var err: Throwable? = null
                        for (attempt in 0..1) {
                            try {
                                html = Net.text(expUrl, c = Net.browser)
                                err = null
                                break
                            } catch (t: Throwable) {
                                err = t
                                val retryable = (t as? HttpError)?.let { it.code == 429 || it.code >= 500 } ?: true
                                if (attempt == 0 && retryable) kotlinx.coroutines.delay(350) else break
                            }
                        }
                        if (err != null || html.isBlank()) return@withPermit null to err
                        val assets = parseExpandedAssets(html, allowZip)
                        val isPre = entry.tag in preTags || "prerelease" in entry.tag.lowercase()
                        val rel = if (assets.isEmpty() && (!allowEmptyAssets || entry.tag.isBlank())) null
                        else CatalogProcessor.Release(entry.tag, entry.title, isPre, entry.updated, assets, notes = entry.notes)
                        rel to null
                    }
                }
            }.awaitAll()
        }
        val releases = results.mapNotNull { it.first }
        // Never overwrite fresher history with older releases when the newest entry itself failed due to 403/429/timeout
        val leadErr = results.firstOrNull()?.second
        if (leadErr != null && (leadErr as? HttpError)?.code in setOf(403, 429)) throw leadErr
        if (releases.isEmpty()) {
            results.firstNotNullOfOrNull { it.second }?.let { throw it }
        }
        releases
    }

    /** GitHub and Codeberg releases. An APK linked from the release note counts when nothing was uploaded as an asset. */
    private fun gitReleases(root: JsonElement, allowZip: Boolean = false, allowEmptyAssets: Boolean = false): List<CatalogProcessor.Release> {
        val arr = root as? JsonArray ?: return CatalogProcessor.releasesFrom(root, allowZip)
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val have = CatalogProcessor.releasesFrom(JsonArray(listOf(o)), allowZip)
            if (have.isNotEmpty()) have.first()
            else {
                val files = bodyFiles(o.str("body"))
                val tag = o.str("tag_name")
                val draft = (o["draft"] as? JsonPrimitive)?.booleanOrNull == true
                if (files.isNotEmpty() || (allowEmptyAssets && !draft && tag.isNotBlank())) {
                    CatalogProcessor.Release(tag, o.str("name"), (o["prerelease"] as? JsonPrimitive)?.booleanOrNull == true, o.str("published_at").ifEmpty { o.str("created_at") }, files, notes = o.str("body").ifBlank { null })
                } else null
            }
        }
    }

    /** Any web page that links to APKs. If the page only links to a download step, that step is read too. */
    private suspend fun page(url: String, linkFilter: String = ""): List<CatalogProcessor.Release> {
        val links = linkedPackages(url, hop = true, linkFilter = linkFilter.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() })
        val releases = ArrayList<CatalogProcessor.Release>(links.size)
        for (u in links) {
            val f = u.substringBefore('?').substringAfterLast('/')
            val len = runCatching { Net.length(u) }.getOrNull()
            releases += CatalogProcessor.Release(CatalogProcessor.extractVersion(f) ?: f, f, false, "", listOf(Triple(f, u, len)))
        }
        return releases.sortedWith { a, b -> compareVersions(b.tag, a.tag) }
    }

    private suspend fun linkedPackages(url: String, hop: Boolean, linkFilter: Regex? = null): List<String> {
        val html = Net.text(url, c = Net.browser); val base = URI(url)
        fun abs(h: String) = runCatching { base.resolve(h.replace("&amp;", "&")).toString() }.getOrNull()
        val direct = (HREF.findAll(html).map { it.groupValues[1] }.mapNotNull(::abs) + FILE_URL.findAll(html).map { it.value }).distinct().filter(::pkgFile).filter { linkFilter == null || linkFilter.containsMatchIn(it) }.take(8).toList()
        if (direct.isNotEmpty() || !hop) return direct
        val next = ANY_HREF.findAll(html).map { it.groupValues[1] }.mapNotNull(::abs).distinct().filter { link ->
            val uri = runCatching { URI(link) }.getOrNull() ?: return@filter false
            uri.host.equals(base.host, true) && HOP.containsMatchIn(uri.path.orEmpty()) && !pkgFile(link)
        }.take(4).toList()
        return next.flatMap { runCatching { linkedPackages(it, hop = false, linkFilter = linkFilter) }.getOrDefault(emptyList()) }.distinct().take(8)
    }

    /** "31 MB" and the same shapes the stores print next to a file. */
    fun humanBytes(text: String): Long? {
        val m = Regex("""([0-9]+(?:[.,][0-9]+)?)\s*(bytes|[KMGT]?B)\b""", RegexOption.IGNORE_CASE).find(text) ?: return null
        val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val mul = when (m.groupValues[2].uppercase()) { "TB" -> 1L shl 40; "GB" -> 1L shl 30; "MB" -> 1L shl 20; "KB" -> 1L shl 10; else -> 1L }
        return (n * mul).toLong().takeIf { it > 0 }
    }

    /** One itch.io upload row: file name, upload id, and the size printed on the page. The download button is not a link. */
    fun itchUploads(html: String): List<Triple<String, String, Long?>> {
        return Regex("""class="upload"""").split(html).drop(1).mapNotNull { block ->
            val id = Regex("""data-upload_id\s*=\s*["'](\d+)["']""").find(block)?.groupValues?.get(1) ?: return@mapNotNull null
            val raw = Regex("""<strong[^>]*title\s*=\s*["']([^"']+)["']""").find(block)?.groupValues?.get(1)
                ?: Regex("""class="name"[^>]*>([^<]+)""").find(block)?.groupValues?.get(1)?.trim().orEmpty()
            if (raw.isEmpty()) return@mapNotNull null
            val android = "icon-android" in block
            if (!pkgFile(raw) && !android) return@mapNotNull null
            val name = if (pkgFile(raw)) raw else "$raw.apk"
            val size = Regex("""class="file_size"[\s\S]{0,120}?([0-9]+(?:[.,][0-9]+)?\s*[KMGT]?B)""", RegexOption.IGNORE_CASE).find(block)?.groupValues?.get(1)?.let(::humanBytes)
            Triple(name, id, size)
        }
    }

    private fun itchGame(url: String): String {
        val uri = URI(url.trim())
        val game = uri.path.orEmpty().trim('/').substringBefore('/')
        return "${uri.scheme}://${uri.host}/$game"
    }

    /** itch.io answers 429 until the visitor has a cookie from the front page. */
    private suspend fun itchHtml(url: String): String = runCatching { Net.text(url, c = Net.browser) }.getOrElse { e ->
        if (e !is HttpError || e.code != 429) throw e
        runCatching { Net.text("https://itch.io/", c = Net.browser) }
        Net.text(url, c = Net.browser)
    }

    private suspend fun itch(url: String): List<CatalogProcessor.Release> {
        val game = itchGame(url)
        val rows = itchUploads(itchHtml(game))
        return rows.map { (name, id, size) ->
            val ver = CatalogProcessor.extractVersion(name) ?: "latest"
            CatalogProcessor.Release(ver, name, false, "", listOf(Triple(name, "$game/file/$id", size)))
        }
    }

    /** The file link itch.io returns only lasts about a minute, so it is fetched when the download starts. */
    private suspend fun itchReal(fileUrl: String): String {
        val game = fileUrl.substringBefore("/file/")
        val html = itchHtml(game)
        val csrf = Regex("""name="csrf_token"\s+value="([^"]+)"""").find(html)?.groupValues?.get(1) ?: throw HttpError(403, "no token")
        val (code, body) = Net.postForm(fileUrl, "csrf_token=${enc(csrf)}", mapOf(
            "X-Requested-With" to "XMLHttpRequest", "Referer" to game, "Accept" to "application/json", "Origin" to "https://${URI(game).host}"))
        if (code != 200) throw HttpError(code, body.take(180))
        return (json.parseToJsonElement(body) as? JsonObject)?.str("url")?.takeIf { it.startsWith("http") } ?: throw HttpError(502, body.take(180))
    }

    /** SourceHut keeps release files on the refs page, or linked from a build. */
    private suspend fun sourcehut(url: String): List<CatalogProcessor.Release> {
        val root = url.trim().substringBefore('?').trimEnd('/')
        val refs = if ("/refs" in root || "/job/" in root) root else "$root/refs"
        val found = runCatching { page(refs) }.getOrDefault(emptyList())
        return found.ifEmpty { runCatching { page(root) }.getOrDefault(emptyList()) }
    }

    /** A path piece that looks like a package id. APKPure puts it after the app name, and sometimes after a two-letter language. */
    fun apkPurePackage(url: String) = runCatching { URI(url.trim()).path }.getOrNull().orEmpty().trim('/').split('/')
        .filter { it.isNotEmpty() }.lastOrNull { Regex("""^[A-Za-z][\w]*(\.[A-Za-z0-9_]+)+$""").matches(it) }

    private fun JsonElement.apkPureRows(): List<JsonObject> = when (this) {
        is JsonObject -> if (this["asset"] is JsonObject && str("version_name").isNotEmpty()) listOf(this) else values.flatMap { it.apkPureRows() }
        is JsonArray -> flatMap { it.apkPureRows() }
        else -> emptyList()
    }

    private suspend fun apkpure(url: String): List<CatalogProcessor.Release> {
        val pkg = apkPurePackage(url) ?: apkPureFromPage(url) ?: return emptyList()
        val body = Net.text("https://tapi.pureapk.com/v3/get_app_his_version?package_name=${enc(pkg)}&hl=en", mapOf(
            "Accept" to "application/json", "Ual-Access-Businessid" to "projecta", "Ual-Access-ProjectA" to """{"device_info":{"os_ver":"34"}}"""), c = Net.browser)
        val list = ((json.parseToJsonElement(body) as? JsonObject)?.get("version_list") as? JsonArray).orEmpty().ifEmpty { JsonArray(json.parseToJsonElement(body).apkPureRows()) }
        val byVer = LinkedHashMap<String, MutableList<Triple<String, String, Long?>>>()
        for (el in list) {
            val row = el as? JsonObject ?: continue
            val ver = row.str("version_name"); if (ver.isEmpty() || byVer.size >= 8 && ver !in byVer) continue
            val asset = row["asset"] as? JsonObject ?: continue
            val u = asset.str("url"); if (!u.startsWith("http")) continue
            val kind = asset.str("type").lowercase()
            val ext = when { "xapk" in kind -> "xapk"; "apks" in kind -> "apks"; else -> "apk" }
            val bytes = asset.str("size").toLongOrNull()?.takeIf { it > 0 }
            byVer.getOrPut(ver) { ArrayList() }.add(Triple("$pkg-${row.str("version_code").ifEmpty { "0" }}.$ext", u, bytes))
        }
        return byVer.map { (ver, files) -> CatalogProcessor.Release(ver, ver, false, "", files.distinctBy { it.second }.take(4)) }
    }

    private suspend fun apkPureFromPage(url: String) = runCatching {
        val html = Net.text(url, c = Net.browser)
        Regex("""(?:package_name|packageName)["'\s:=]+([A-Za-z][\w]*(?:\.[A-Za-z0-9_]+)+)""").find(html)?.groupValues?.get(1)
    }.getOrNull()

    /** LiteAPKs: the page is rendered by script, so the listing comes from the site's JSON API (post by slug, then its versions).
     *  Only the newest version is listed. Each file link carries the page address after a `#`: the downloader sends it as the Referer
     *  and [prepareDownload] signs the link, both of which the file host asks for. */
    private suspend fun liteapks(url: String): List<CatalogProcessor.Release> {
        val page = url.trim().substringBefore('#').substringBefore('?').trimEnd('/')
        val uri = runCatching { URI(page) }.getOrNull() ?: return emptyList()
        val origin = "${uri.scheme}://${uri.host}"
        val slug = uri.path.orEmpty().trim('/').substringAfterLast('/').substringBefore('.')
        if (slug.isEmpty()) return emptyList()
        val head = mapOf("Referer" to page)
        val posts = json.parseToJsonElement(Net.text("$origin/wp-json/wp/v2/posts?slug=$slug", head, c = Net.browser)) as? JsonArray ?: return emptyList()
        val id = ((posts.firstOrNull() as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val root = json.parseToJsonElement(Net.text("$origin/wp-json/v2/posts/$id", head, c = Net.browser)) as? JsonObject ?: return emptyList()
        val versions = (root["data"] as? JsonObject)?.get("versions") as? JsonArray ?: return emptyList()
        val picked = versions.mapNotNull { el ->
            val v = el as? JsonObject ?: return@mapNotNull null
            val dls = (v["version_downloads"] as? JsonArray).orEmpty().mapNotNull { dEl ->
                val obj = dEl as? JsonObject ?: return@mapNotNull null
                val link = obj.str("version_download_link").ifEmpty { return@mapNotNull null }
                val rawName = obj.str("version_download_name").ifEmpty {
                    runCatching { URLDecoder.decode(link.substringBefore('?').trimEnd('/').substringAfterLast('/').replace("+", "%2B"), "UTF-8") }.getOrDefault(link)
                }
                val fileName = liteApksFileName(rawName, link)
                Triple(fileName, "$link#$page", null as Long?)
            }
            if (dls.isEmpty()) null else v to dls
        }.firstOrNull() ?: return emptyList()
        val (first, files) = picked
        val ver = first.str("version").ifEmpty { return emptyList() }
        return listOf(CatalogProcessor.Release(CatalogProcessor.extractVersion(ver) ?: ver, ver, false, "", files))
    }

    internal fun liteApksFileName(rawName: String, link: String): String {
        val base = rawName.trim().ifEmpty { "app.apk" }
        val lower = base.lowercase()
        return if (lower.endsWith(".apk") || lower.endsWith(".apks") || lower.endsWith(".xapk") || lower.endsWith(".apkm") || ".apk" in link.lowercase()) base else "$base.apk"
    }

    private fun base64(input: String): String {
        val abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val b = input.toByteArray(Charsets.UTF_8); val out = StringBuilder()
        var i = 0
        while (i < b.size) {
            val n = ((b[i].toInt() and 0xff) shl 16) or ((if (i + 1 < b.size) b[i + 1].toInt() and 0xff else 0) shl 8) or (if (i + 2 < b.size) b[i + 2].toInt() and 0xff else 0)
            out.append(abc[(n shr 18) and 63]).append(abc[(n shr 12) and 63])
            out.append(if (i + 1 < b.size) abc[(n shr 6) and 63] else '=').append(if (i + 2 < b.size) abc[n and 63] else '=')
            i += 3
        }
        return out.toString()
    }

    /** A LiteAPKs file link with the time-limited token the host asks for: the Unix time three hours from now, in base64 twice.
     *  The `#page` part stays at the end (it is the Referer, not part of the request). */
    fun liteApksSigned(url: String, nowSec: Long = System.currentTimeMillis() / 1000): String {
        val token = base64(base64((nowSec + 3 * 3600).toString())).replace("=", "%3D")
        return if ('#' in url) "${url.substringBefore('#')}?token=$token#${url.substringAfter('#')}" else "$url?token=$token"
    }

    private suspend fun aptoide(url: String): List<CatalogProcessor.Release> {
        val html = Net.text(url, c = Net.browser)
        val id = Regex(""""app"\s*:\s*\{\s*"id"\s*:\s*(\d+)""").find(html)?.groupValues?.get(1) ?: return emptyList()
        val root = json.parseToJsonElement(Net.text("https://ws2.aptoide.com/api/7/getApp/app_id/$id", c = Net.browser)) as? JsonObject ?: return emptyList()
        val data = ((root["nodes"] as? JsonObject)?.get("meta") as? JsonObject)?.get("data") as? JsonObject ?: return emptyList()
        val file = data["file"] as? JsonObject ?: return emptyList()
        val ver = file.str("vername").ifEmpty { return emptyList() }
        val path = file.str("path").ifEmpty { return emptyList() }
        val name = data.str("package").ifEmpty { "app" } + ".apk"
        return listOf(CatalogProcessor.Release(ver, ver, false, data.str("updated"), listOf(Triple(name, path, (file["filesize"] as? JsonPrimitive)?.longOrNull))))
    }

    private suspend fun sourceforge(url: String): List<CatalogProcessor.Release> {
        val project = Regex("""/projects/([^/?#]+)""").find(url)?.groupValues?.get(1) ?: return emptyList()
        val rss = Net.text("https://sourceforge.net/projects/$project/rss?path=/", mapOf("Accept" to "application/rss+xml, application/xml, text/xml"), c = Net.browser)
        // The feed's link is the file page, ending in /download. The real name is the piece before that.
        val guids = Regex("""<guid[^>]*>([^<]+)""").findAll(rss).map { it.groupValues[1].trim().replace("&amp;", "&") }.filter(::pkgFile).distinct().take(12).toList()
        return guids.groupBy { u ->
            val segs = u.substringBefore('?').trimEnd('/').split('/').filter { it.isNotEmpty() }
            val fileAt = segs.indexOfLast { pkgFile(it) }
            segs.getOrNull(fileAt - 1).orEmpty().ifEmpty { segs.getOrNull(fileAt).orEmpty() }
        }.entries.take(8).map { (ver, urls) ->
            CatalogProcessor.Release(ver, ver, false, "", urls.map { u -> Triple(sfName(u), u, null) })
        }
    }

    private fun sfName(url: String): String {
        val segs = url.substringBefore('?').trimEnd('/').split('/').filter { it.isNotEmpty() }
        return segs.lastOrNull { pkgFile(it) } ?: segs.lastOrNull().orEmpty()
    }

    private suspend fun jenkins(url: String): List<CatalogProcessor.Release> {
        val m = JOB.find(url) ?: return emptyList()
        val job = m.value.trimEnd('/')
        val root = json.parseToJsonElement(Net.text("$job/lastSuccessfulBuild/api/json", c = Net.browser)) as? JsonObject ?: return emptyList()
        val num = (root["number"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
        val files = (root["artifacts"] as? JsonArray).orEmpty().mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val rel = o.str("relativePath"); val name = o.str("fileName").ifEmpty { rel.substringAfterLast('/') }
            if (rel.isEmpty() || !pkgFile(name)) null else Triple(name, "$job/lastSuccessfulBuild/artifact/$rel", null as Long?)
        }
        val label = job.substringAfterLast('/')
        return if (files.isEmpty()) emptyList() else listOf(CatalogProcessor.Release(num, label, false, "", files))
    }

    /** Official Telegram, or the APK files posted in a public channel (t.me/name). */
    private suspend fun telegram(url: String): List<CatalogProcessor.Release> {
        val uri = runCatching { URI(url.trim()) }.getOrNull()
        val host = uri?.host.orEmpty().lowercase()
        val segs = uri?.path.orEmpty().trim('/').split('/').filter { it.isNotEmpty() }
        val channel = if (host == "t.me" || host == "telegram.me") (if (segs.firstOrNull() == "s") segs.getOrNull(1) else segs.firstOrNull()) else null
        if (channel.isNullOrBlank() || channel in setOf("android", "dl", "share", "s")) {
            val len = runCatching { Net.length("https://telegram.org/dl/android/apk") }.getOrNull()
            return listOf(CatalogProcessor.Release("latest", "Telegram.apk", false, "", listOf(Triple("Telegram.apk", "https://telegram.org/dl/android/apk", len))))
        }
        val html = Net.text("https://t.me/s/$channel", c = Net.browser)
        var files = channelFiles(html)
        if (files.none { pkgFile(it.first) }) {
            val pages = files.map { it.first }.filter { it.startsWith("https://t.me/") }.distinct().take(4)
            files = pages.flatMap { link -> runCatching { channelFiles(Net.text(link, c = Net.browser)) }.getOrDefault(emptyList()) }
        }
        val apks = files.filter { pkgFile(it.first) || pkgFile(it.second) }.distinctBy { it.first }.take(8)
        if (apks.isEmpty()) return emptyList()
        return apks.map { (u, name) ->
            val ver = CatalogProcessor.extractVersion(name) ?: CatalogProcessor.extractVersion(u) ?: "latest"
            CatalogProcessor.Release(ver, name, false, "", listOf(Triple(name, u, null)))
        }
    }

    /** APK links in a Telegram preview: a real file URL, or the message that holds a document whose name ends in apk. */
    fun channelFiles(html: String): List<Pair<String, String>> {
        val direct = FILE_URL.findAll(html).map { it.value.trimEnd('.', ',', ')') }.distinct().map { u -> u to u.substringBefore('?').substringAfterLast('/') }.toList()
        if (direct.isNotEmpty()) return direct.take(8)
        return Regex("""href="(https://t\.me/[^"]+)"[\s\S]{0,500}?tgme_widget_message_document_title[^>]*>([^<]+)""", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.groupValues[1] to it.groupValues[2].trim() }.filter { pkgFile(it.second) }.distinctBy { it.first }.take(8).toList()
    }

    /** Discord does not publish an APK on its own site. An attachment link is the file. discord.com itself uses the APKMirror listing. */
    private suspend fun discord(url: String): List<CatalogProcessor.Release> {
        if (pkgFile(url)) return listOf(direct(url))
        val html = runCatching { Net.text(url, c = Net.browser) }.getOrNull().orEmpty()
        val files = FILE_URL.findAll(html).map { it.value.trimEnd('.', ',', ')') }.distinct().take(8).toList()
        if (files.isNotEmpty()) return files.map { u ->
            val name = u.substringBefore('?').substringAfterLast('/')
            CatalogProcessor.Release(CatalogProcessor.extractVersion(name) ?: "latest", name, false, "", listOf(Triple(name, u, null)))
        }
        val host = runCatching { URI(url.trim()).host.orEmpty().lowercase() }.getOrDefault("")
        return if (host == "discord.com" || host == "www.discord.com") apkmirror("https://www.apkmirror.com/apk/discord-inc/discord-chat-for-gamers/") else emptyList()
    }

    private fun pkgFile(name: String): Boolean = assetFile(name, allowZip = false)

    private fun assetFile(name: String, allowZip: Boolean = false): Boolean {
        var path = name.substringBefore('?').substringBefore('#').lowercase().trimEnd('/')
        if (path.endsWith("/download")) path = path.removeSuffix("/download")
        val file = path.substringAfterLast('/')
        return PKG.containsMatchIn(file) || (allowZip && ZIP.containsMatchIn(file))
    }

    // region Uptodown and APKMirror
    private const val UP_UA = "Dalvik/2.1.0 (Linux; U; Android 16; Pixel 8 Pro Build/BP4A.260205.001)"
    private const val UP_KEY = "MDGMXUMdvHJBG/vjdFgmqX6LUdy7ecfwvYNd0gyfOCs="
    @Volatile private var upToken: String? = null
    @Volatile private var upExp = 0L

    private fun attr(tag: String, name: String) = Regex("""$name\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.get(1)
    private fun tagById(html: String, id: String) = Regex("""<[^>]*id\s*=\s*["']$id["'][^>]*>""", RegexOption.IGNORE_CASE).find(html)?.value

    /** Package name from an Uptodown "Technical information" table. */
    fun uptodownPackage(html: String) = Regex("""<th[^>]*>\s*package name\s*</th>\s*<td[^>]*>([\s\S]*?)</td>""", RegexOption.IGNORE_CASE)
        .find(html)?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), "")?.trim()?.takeIf { '.' in it }

    private fun upPage(url: String): String {
        val host = runCatching { URI(url.trim()).host.orEmpty().lowercase() }.getOrDefault("")
        val slug = host.removeSuffix(".uptodown.com").removeSuffix(".en").substringBefore('.')
        return "https://$slug.en.uptodown.com/android/download"
    }

    /** Uptodown's download button is not an APK link. The file id on the page, plus their app API, is. */
    private suspend fun uptodown(url: String): List<CatalogProcessor.Release> {
        val page = upPage(url)
        val html = Net.text(page, c = Net.browser)
        val ver = Regex("""<div[^>]*class\s*=\s*["'][^"']*\bversion\b[^"']*["'][^>]*>\s*([^<]+)""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.trim()?.substringBefore(" ") ?: "latest"
        val fileId = tagById(html, "detail-download-button")?.let { attr(it, "data-file-id") }
            ?: tagById(html, "detail-app-name")?.let { attr(it, "data-file-id") }
            ?: Regex("""data-file-id\s*=\s*["'](\d+)["']""").find(html)?.groupValues?.get(1)
            ?: return emptyList()
        val ext = (Regex("""<th[^>]*>\s*file type\s*</th>\s*<td[^>]*>([\s\S]*?)</td>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?.replace(Regex("<[^>]+>"), "")?.trim() ?: "apk").lowercase().let { if (it == "xapk") "xapk" else "apk" }
        val filePage = "$page/$fileId-x"
        val len = humanBytes(Regex("""class="size"[^>]*>\s*([^<]+)""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1).orEmpty())
            ?: humanBytes(Regex("""<th[^>]*>\s*Size\s*</th>\s*<td[^>]*>\s*([^<]+)""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1).orEmpty())
        return listOf(CatalogProcessor.Release(ver, "$fileId.$ext", false, "", listOf(Triple("$fileId.$ext", filePage, len))))
    }

    private suspend fun uptodownToken(): String {
        val now = System.currentTimeMillis() / 1000
        upToken?.takeIf { now < upExp - 60 }?.let { return it }
        val id = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val ts = now.toString()
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(UP_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val sig = mac.doFinal(ts.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val (code, text) = Net.postForm("https://www.uptodown.app/eapi/auth/token?identifier=$id",
            "identifier=$id&id_plataforma=13&lang=en&unixtime=$ts&hmac=$sig",
            mapOf("User-Agent" to UP_UA, "Identificador" to "Uptodown_Android", "Identificador-Version" to "739"))
        if (code != 200) throw HttpError(code, text)
        val token = (json.parseToJsonElement(text) as JsonObject).str("token")
        val payload = token.split('.').getOrNull(1).orEmpty()
        val exp = runCatching {
            val pad = payload.replace('-', '+').replace('_', '/') + "=".repeat((4 - payload.length % 4) % 4)
            val body = String(android.util.Base64.decode(pad, android.util.Base64.DEFAULT))
            ((json.parseToJsonElement(body) as JsonObject)["exp"] as? JsonPrimitive)?.longOrNull
        }.getOrNull() ?: now + 3600
        upToken = token; upExp = exp
        return token
    }

    private suspend fun uptodownReal(filePage: String): String {
        val html = Net.text(filePage, c = Net.browser)
        val button = tagById(html, "detail-download-button").orEmpty()
        val heading = tagById(html, "detail-app-name").orEmpty()
        val appId = attr(button, "data-app-id") ?: attr(heading, "data-code") ?: throw HttpError(404, "no app")
        val fileId = attr(button, "data-file-id") ?: attr(heading, "data-file-id") ?: throw HttpError(404, "no file")
        val body = Net.text("https://www.uptodown.app/eapi/apps/$appId/file/$fileId/downloadUrl", mapOf(
            "User-Agent" to UP_UA, "Identificador" to "Uptodown_Android", "Identificador-Version" to "739", "Authorization" to "Bearer ${uptodownToken()}"
        ), c = Net.browser)
        val data = (json.parseToJsonElement(body) as? JsonObject)?.get("data") as? JsonObject
        return data?.str("downloadURL")?.takeIf { it.startsWith("http") } ?: throw HttpError(502, body.take(180))
    }

    private fun apkmirrorApp(url: String): String {
        val parts = runCatching { URI(url.trim()).path }.getOrDefault("").split('/').filter { it.isNotEmpty() }
        val i = parts.indexOf("apk")
        val keep = if (i >= 0 && parts.size >= i + 3) parts.subList(0, i + 3) else parts.take(3)
        return "https://www.apkmirror.com/${keep.joinToString("/")}/"
    }

    /** Links to an APKMirror release's download pages. */
    fun apkMirrorDownloadPages(html: String, releaseUrl: String): List<String> {
        val base = runCatching { URI(releaseUrl) }.getOrNull() ?: return emptyList()
        return Regex("""href\s*=\s*["']([^"']+-apk-download/?)["']""", RegexOption.IGNORE_CASE).findAll(html).mapNotNull { m ->
            runCatching { base.resolve(m.groupValues[1].replace("&amp;", "&")).toString() }.getOrNull()
        }.distinct().toList()
    }

    fun apkMirrorSize(text: String): Long? {
        val m = Regex("""File size:[\s\S]{0,160}?([0-9][0-9.]*)\s*(B|KB|MB|GB)\b""", RegexOption.IGNORE_CASE).find(text) ?: return null
        return humanBytes("${m.groupValues[1]} ${m.groupValues[2]}")
    }

    /** The app page lists each version and its size in separate tags, before any release page is opened. */
    fun apkMirrorVersionSizes(html: String): Map<String, Long> {
        val re = Regex("""infoSlide-name">Version:</span>\s*<span class="infoSlide-value">\s*([^<]+)</span>[\s\S]{0,600}?File size:</span>\s*<span class="infoSlide-value">\s*([0-9][0-9.]*)\s*(B|KB|MB|GB)""", RegexOption.IGNORE_CASE)
        return re.findAll(html).mapNotNull { m ->
            val bytes = humanBytes("${m.groupValues[2]} ${m.groupValues[3]}") ?: return@mapNotNull null
            m.groupValues[1].trim() to bytes
        }.toMap()
    }

    /** APKMirror's HTML answers 403 to a bare client. The RSS feed, with a browser identity, is the listing. */
    private suspend fun apkmirror(url: String): List<CatalogProcessor.Release> {
        val appPage = apkmirrorApp(url)
        val listed = runCatching { apkMirrorVersionSizes(Net.text(appPage, c = Net.browser)) }.getOrDefault(emptyMap())
        val feed = Net.text("${appPage}feed/", c = Net.browser)
        val items = Regex("(?s)<item>(.*?)</item>").findAll(feed).map { it.groupValues[1] }.take(5).toList()
        return items.mapNotNull { block ->
            val title = Regex("<title>(?:<!\\[CDATA\\[)?([\\s\\S]*?)(?:]]>)?</title>").find(block)?.groupValues?.get(1)?.trim().orEmpty()
            val link = Regex("<link>([^<]+)</link>").find(block)?.groupValues?.get(1)?.trim() ?: return@mapNotNull null
            val ver = CatalogProcessor.extractVersion(title) ?: title.substringBefore(" by ").trim().ifBlank { return@mapNotNull null }
            val html = runCatching { Net.text(link, c = Net.browser) }.getOrNull()
            val pages = html?.let { apkMirrorDownloadPages(it, link) }.orEmpty()
            val size = html?.let { apkMirrorSize(it) } ?: listed[ver] ?: listed.entries.firstOrNull { it.key.startsWith(ver) || ver.startsWith(it.key) }?.value
            val assets = if (pages.isEmpty()) listOf(Triple("$ver.apk", link, size)) else pages.map { p ->
                val low = p.lowercase()
                val ext = when { "apkm" in low || "bundle" in low -> "apkm"; "xapk" in low -> "xapk"; else -> "apk" }
                Triple("$ver.$ext", p, size)
            }
            CatalogProcessor.Release(ver, title, false, "", assets)
        }
    }

    private suspend fun apkmirrorReal(url: String): String {
        var page = url
        repeat(3) {
            val got = Net.open(page)
            if (got.code == 403 || got.code == 429) throw HttpError(got.code, got.body)
            if (got.code >= 400) throw HttpError(got.code, got.body.take(180))
            if (got.body.isEmpty()) return got.url
            val next = Regex("""href\s*=\s*["']([^"']*(?:download\.php|\.(?:apks|xapk|apkm|apk))[^"']*)["']""", RegexOption.IGNORE_CASE).find(got.body)?.groupValues?.get(1) ?: return got.url
            val abs = runCatching { URI(got.url).resolve(next.replace("&amp;", "&")).toString() }.getOrDefault(next)
            if (abs == page) return abs
            page = abs
        }
        return page
    }

    /** Turns a listing page into the file the downloader should request. Other links pass through. */
    suspend fun prepareDownload(url: String): String {
        val path = url.substringBefore('?').lowercase()
        val host = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        val file = path.substringAfterLast('/')
        val referer = url.substringAfter('#', "")
        return when {
            referer.isNotEmpty() && runCatching { URI(referer).host.orEmpty().lowercase().endsWith("liteapks.com") }.getOrDefault(false) -> liteApksSigned(url)
            host == "magisk-modules-alt-repo.github.io" -> if (Net.alive(url, timeoutMs = 3500)) url else MagiskRepo.fallbackZipUrl(url)
            host.endsWith("uptodown.com") && !pkgFile(file) && "/download/" in path -> uptodownReal(url)
            host.endsWith("itch.io") && "/file/" in path && !pkgFile(file) -> itchReal(url)
            appGalleryId(url) != null -> withContext(Dispatchers.IO) { runCatching { appGalleryApp(appGalleryId(url)!!)?.url }.getOrNull() } ?: url
            host.endsWith("apkmirror.com") && !pkgFile(file) -> apkmirrorReal(url)
            host.endsWith("telegram.org") && "/dl/" in path -> runCatching { Net.open(url).url }.getOrNull()?.takeIf { pkgFile(it) } ?: url
            else -> url
        }
    }
    // endregion
    // endregion

    /** A Nightly, daily or snapshot build stays visible even when pre-releases are off. It is a channel, not a generic preview. */
    private fun channelBuild(r: CatalogProcessor.Release): Boolean {
        val t = "${r.tag} ${r.name} ${r.assets.joinToString(" ") { it.first }}".lowercase()
        return listOf("nightly", "daily", "snapshot").any { it in t }
    }

    /** Releases into versions: APK assets that pass the filter, pre-releases when asked on the entry or globally, version read from the tag. */
    fun versionsOf(o: OrbitApp, rel: List<CatalogProcessor.Release>, globalIncludePre: Boolean = false): List<VersionOption> {
        val allowPre = o.includePre || globalIncludePre
        val filter = o.apkFilter.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() }
        val vre = o.versionRegex.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
        val rFilter = o.releaseFilter.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() }
        return CatalogProcessor.filterByPackage(rel, o.packageName).filter { r ->
            if (rFilter != null && !rFilter.containsMatchIn(r.name) && !rFilter.containsMatchIn(r.tag)) return@filter false
            if (o.verifyLatestTag && !allowPre) {
                val stream = r.channel ?: CatalogProcessor.detectStream(r.assets.firstOrNull()?.first.orEmpty(), r.tag, r.prerelease, r.name)
                if (stream != "Stable" || r.prerelease) return@filter false
            }
            allowPre || !r.prerelease || channelBuild(r)
        }.mapNotNull { r ->
            val allowZip = releases(o)
            val rawApks = r.assets.filter { (n, u) -> assetFile(n, allowZip) || assetFile(u, allowZip) }
            val apks = rawApks.filter { (n, _) -> filter == null || filter.containsMatchIn(n) != o.apkFilterInvert }
            if (apks.isEmpty() && !o.trackOnly) return@mapNotNull null
            val fromTag = vre?.find(r.tag)?.let { m -> m.groupValues.getOrNull(1)?.ifEmpty { null } ?: m.value }
            val ver = fromTag ?: CatalogProcessor.extractVersion(r.tag) ?: r.tag.removePrefix("v").ifBlank { null } ?: apks.firstOrNull()?.first?.let(CatalogProcessor::extractVersion) ?: r.date.substringBefore('T')
            val variants = apks.map { (n, u, s) ->
                val vDate = CatalogProcessor.maxIsoDate(r.date, r.assetDates[u] ?: r.assetDates[n])
                AppVariant(CatalogProcessor.determineArch(n), u, s, n, date = vDate, id = r.assetIds[u] ?: r.assetIds[n])
            }.distinctBy { it.url }
            val secondary = if (filter != null && !allowZip && rawApks.size in (apks.size + 1)..24) {
                val primaryUrls = apks.mapTo(HashSet()) { it.second }
                rawApks.filter { it.second !in primaryUrls }
                    .map { (n, u, s) ->
                        val vDate = CatalogProcessor.maxIsoDate(r.date, r.assetDates[u] ?: r.assetDates[n])
                        AppVariant(CatalogProcessor.determineArch(n), u, s, n, date = vDate, id = r.assetIds[u] ?: r.assetIds[n])
                    }.distinctBy { it.url }
            } else emptyList()
            val optDate = variants.fold(r.date) { acc, v -> CatalogProcessor.maxIsoDate(acc, v.date) }
            val streamAsset = (apks.firstOrNull { "debug" !in it.first.lowercase() } ?: apks.firstOrNull())?.first.orEmpty()
            VersionOption(
                r.channel ?: CatalogProcessor.detectStream(streamAsset, r.tag, r.prerelease, r.name),
                ver,
                optDate,
                variants,
                r.tag,
                notes = r.notes?.let(::cleanNotes)?.let(::clipNotes).orEmpty(),
                id = r.id,
                secondaryVariants = secondary,
            )
        }.sortedWith(::compareReleases).take(15)
    }

    /** Applies [rel] against the entry's current filters; [keepEmptyFallback] preserves previously cached versions during background refreshes. */
    fun applyReleases(o: OrbitApp, rel: List<CatalogProcessor.Release>, now: Long, keepEmptyFallback: Boolean = false, globalIncludePre: Boolean = false): OrbitApp {
        val v = versionsOf(o, rel, globalIncludePre)
        val count = rel.sumOf { it.downloads }
        return o.copy(
            versions = if (keepEmptyFallback) v.ifEmpty { o.versions } else v,
            downloads = if (count > 0) count else o.downloads,
            checkedAt = now,
            error = if (v.isEmpty()) (if (releases(o)) "No ZIP matched in the latest releases" else "No APK matched in the latest releases") else null
        )
    }

    private val metaEnrichedIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Checks the source again. Errors are kept on the entry, so the Orbit list can say why an app stopped updating. */
    suspend fun refresh(o: OrbitApp, tokens: HostTokens, now: Long, globalIncludePre: Boolean = false, enrichMeta: Boolean = true): OrbitApp {
        val base = if (enrichMeta && (o.icon.isBlank() || o.about.isBlank() || o.author.isBlank()) && metaEnrichedIds.add(o.id)) enrichMetadata(o, tokens) else o
        return runCatching {
            releases(base, tokens, includePre = o.includePre || globalIncludePre)
        }.fold(
            { rel -> applyReleases(base, rel, now, keepEmptyFallback = true, globalIncludePre = globalIncludePre) },
            { e -> base.copy(checkedAt = now, error = (e as? HttpError)?.let {
                when {
                    it.code == 429 && sourceOf(base.url) == OrbitSource.GITLAB -> "GitLab is limiting this network. Wait a few minutes, then check again."
                    it.code == 403 || it.code == 429 -> "Rate limited by the host, try later"
                    else -> "The source answered ${it.code}"
                }
            } ?: "Couldn't reach the source") })
    }

    suspend fun refreshAll(list: List<OrbitApp>, tokens: HostTokens, now: Long, globalIncludePre: Boolean = false): List<OrbitApp> = coroutineScope {
        // A refresh of the whole Orbit list used to run six repositories at once. Each one parses a release payload, so
        // the heap filled in bursts and the collector kept stealing frames from the screen. Three at a time keeps the
        // same total work with a much lower peak, and the list still fills in a couple of seconds.
        val gate = Semaphore(3)
        list.map { o -> async { if (o.paused) o else gate.withPermit { refresh(o, tokens, now, globalIncludePre) } } }.awaitAll()
    }

    private val META = { html: String, prop: String ->
        val raw = Regex("""<meta[^>]+(?:property|name)\s*=\s*["']$prop["'][^>]*content\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?: Regex("""<meta[^>]+content\s*=\s*["']([^"']*)["'][^>]*(?:property|name)\s*=\s*["']$prop["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
        raw?.let(::decodeHtmlEntities)
    }

    private fun decodeHtmlEntities(s: String): String {
        val base = s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
            .replace("&#x27;", "'").replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">")
        return Regex("""&#(x?)([0-9a-fA-F]+);""").replace(base) { m ->
            val cp = m.groupValues[2].toIntOrNull(if (m.groupValues[1].isNotEmpty()) 16 else 10)
            if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else m.value
        }
    }

    /** Strips GitHub's boilerplate "Contribute to owner/repo development..." footer from HTML og:description fallbacks. */
    internal fun cleanRepoMetaDescription(raw: String, repoPath: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val noBoilerplate = trimmed
            .replace(Regex("""\s*[-–.]?\s*Contribute to\s+${Regex.escape(repoPath)}\s+development by creating an account on GitHub\.?\s*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*[-–]\s*${Regex.escape(repoPath)}\s*$""", RegexOption.IGNORE_CASE), "")
            .trim()
        return if (noBoilerplate.equals(repoPath, ignoreCase = true) || noBoilerplate.startsWith("GitHub - ", ignoreCase = true)) "" else noBoilerplate
    }

    /** ReVanced and Metrolist are not kept in Orbit. The text is what the user sees.
     *  The package name alone is not enough: MicroG RE is a Morphe project and its package contains "revanced". */
    fun refused(url: String, name: String = "", pkg: String = "", author: String = ""): String? {
        val urlL = url.lowercase(); val nameL = name.lowercase().trim(); val authorL = author.lowercase().trim(); val pkgL = pkg.lowercase().trim()
        val morphe = "morpheapp/" in urlL || "morphe" in authorL || pkgL == "app.revanced.android.gms" || pkgL == "com.mgoogle.android.gms"
        val revanced = !morphe && (Regex("""github\.com/revanced(/|$)""").containsMatchIn(urlL) || nameL == "revanced" || nameL.startsWith("revanced ") || authorL == "revanced" || authorL.startsWith("revanced "))
        val metrolist = "metrolist" in "$urlL $nameL $authorL"
        return when {
            revanced -> "Orbit can't maintain ReVanced apps. Follow Morphe instead."
            metrolist -> "Orion does not want Metrolist to be added on Orion."
            else -> null
        }
    }

    /** Fills missing icon, description, author, packageName, and screenshots for a newly added or migrated Orbit entry (#268). */
    suspend fun enrichMetadata(base: OrbitApp, tokens: HostTokens): OrbitApp {
        var o = base
        val clean = o.url.trim()
        val missing = o.icon.isBlank() || o.about.isBlank() || o.author.isBlank() || o.name.isBlank() || o.packageName.isNullOrBlank()
        if (!missing) return o
        when (val src = sourceOf(clean)) {
            OrbitSource.GITHUB, OrbitSource.GITLAB, OrbitSource.CODEBERG, OrbitSource.FORGEJO -> {
                val r = repoPath(clean)
                if (r != null) {
                    runCatching { detectRepo(r, tokens, appToken = o.token) }.getOrNull()?.let { d ->
                        o = o.copy(
                            name = o.name.ifBlank { d.name.orEmpty() },
                            author = o.author.ifBlank { d.author.orEmpty() },
                            about = o.about.ifBlank { d.description.orEmpty() },
                            icon = o.icon.ifBlank { d.icon.orEmpty() },
                            packageName = o.packageName ?: d.packageName,
                            screenshots = o.screenshots.ifEmpty { d.shots },
                        )
                    }
                    // When the host API is rate-limited (e.g. batch Obtainium/ObtainX import), probe raw files + public HTML without burning API quota
                    if (src == OrbitSource.GITHUB && o.icon.isBlank()) {
                        val rawIcon = ICON_PATHS.take(6).firstNotNullOfOrNull { p ->
                            "https://raw.githubusercontent.com/${r.owner}/${r.repo}/HEAD/$p".takeIf { Net.alive(it, 4000) }
                        }
                        if (rawIcon != null) o = o.copy(icon = rawIcon)
                    }
                    if (o.about.isBlank() || o.name.isBlank() || (src != OrbitSource.GITHUB && o.icon.isBlank())) {
                        runCatching { Net.open(clean.substringBefore('#')) }.getOrNull()
                            ?.takeIf { it.code in 200..399 && it.body.isNotEmpty() }?.body?.let { html ->
                                val ogDesc = (META(html, "og:description") ?: META(html, "description")).orEmpty()
                                    .let { cleanRepoMetaDescription(it, r.repoPath) }
                                val ogIcon = if (src != OrbitSource.GITHUB) META(html, "og:image").orEmpty() else ""
                                o = o.copy(
                                    name = o.name.ifBlank { humanizeRepoName(r.repo) },
                                    about = o.about.ifBlank { ogDesc },
                                    icon = o.icon.ifBlank { ogIcon },
                                )
                            }
                    }
                    o = o.copy(
                        name = o.name.ifBlank { humanizeRepoName(r.repo) },
                        author = o.author.ifBlank { r.owner },
                    )
                    if (src == OrbitSource.GITHUB && o.icon.isBlank()) {
                        o = o.copy(icon = "https://github.com/${r.owner}.png")
                    }
                }
            }
            OrbitSource.APPGALLERY -> appGalleryId(clean)?.let { id ->
                runCatching { appGalleryApp(id) }.getOrNull()?.let { d ->
                    o = o.copy(
                        name = o.name.ifBlank { d.name },
                        author = o.author.ifBlank { d.developer },
                        about = o.about.ifBlank { d.description },
                        icon = o.icon.ifBlank { d.icon },
                        packageName = o.packageName ?: d.packageName.takeIf { it.isNotBlank() },
                        screenshots = o.screenshots.ifEmpty { d.screenshots }
                    )
                }
            }
            OrbitSource.APK -> {}
            else -> runCatching { Net.open(clean.substringBefore('#')) }.getOrNull()?.takeIf { it.code in 200..399 && it.body.isNotEmpty() }?.body?.let { html ->
                val pkg = FDROID.find(clean)?.groupValues?.get(1) ?: IZZY.find(clean)?.groupValues?.get(1) ?: if (src == OrbitSource.UPTODOWN) uptodownPackage(html) else null
                val title = META(html, "og:title") ?: Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.let(::decodeHtmlEntities)
                val shots = Regex("""<img[^>]+src\s*=\s*["']([^"']*(?:phoneScreenshots|screenshot)[^"']*)["']""", RegexOption.IGNORE_CASE).findAll(html)
                    .map { runCatching { URI(clean).resolve(it.groupValues[1]).toString() }.getOrDefault(it.groupValues[1]) }.distinct().take(8).toList()
                val fdroidIcon = pkg?.let { if (src == OrbitSource.IZZY) "https://apt.izzysoft.de/fdroid/repo/$it/en-US/icon.png" else if (src == OrbitSource.FDROID) "https://f-droid.org/repo/$it/en-US/icon.png" else null }
                o = o.copy(name = o.name.ifBlank { title?.substringBefore(" | ")?.substringBefore(" - F-Droid")?.substringBefore(" - Download")?.trim().orEmpty() }, about = o.about.ifBlank { META(html, "og:description") ?: META(html, "description") ?: "" },
                    icon = o.icon.ifBlank { fdroidIcon?.takeIf { Net.alive(it, 5000) } ?: META(html, "og:image").orEmpty() }, packageName = o.packageName ?: pkg, screenshots = o.screenshots.ifEmpty { shots })
            }
        }
        return o
    }

    /** A new entry for a link: what the source says about the app (name, author, icon, about, screenshots, package) plus its releases. */
    suspend fun probe(url: String, tokens: HostTokens, now: Long, base: OrbitApp? = null, globalIncludePre: Boolean = false): OrbitApp {
        val clean = url.trim()
        var o = enrichMetadata(base ?: OrbitApp(idFor(clean), clean, addedAt = now), tokens)
        if (o.name.isBlank()) o = o.copy(name = humanizeRepoName(clean.substringBefore('?').trimEnd('/').substringAfterLast('/').replace(Regex("""\.(apk[sm]?|xapk)$""", RegexOption.IGNORE_CASE), "")))
        return refresh(o, tokens, now, globalIncludePre, enrichMeta = false)
    }

    // region Obtainium
    /** Obtainium's per-app JSON (export entries, directory configs and obtainium://app/ links all share it) as an Orbit entry. */
    fun fromObtainium(o: JsonObject, now: Long, icon: String = "", about: String = ""): OrbitApp? {
        val url = o.str("url").takeIf { it.startsWith("http") } ?: return null
        val extra = (o["additionalSettings"] as? JsonPrimitive)?.contentOrNull?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            ?: o["additionalSettings"] as? JsonObject
        fun x(k: String) = (extra?.get(k) as? JsonPrimitive)?.contentOrNull.orEmpty()
        val id = o.str("id")
        val tags = ((o["categories"] as? JsonArray) ?: (extra?.get("categories") as? JsonArray)).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }.filter { it.isNotEmpty() }
        fun flag(k: String): Boolean {
            val v = extra?.get(k) ?: o[k]
            return (v as? JsonPrimitive)?.let { it.booleanOrNull == true || it.contentOrNull == "true" } == true
        }
        val age = x("minimumUpdateAgeDays").ifEmpty { o.str("minimumUpdateAgeDays") }.toIntOrNull() ?: -1
        val relFilter = x("filterReleaseTitlesByRegEx").ifEmpty { x("releaseFilter") }
        val invert = flag("invertAPKFilter")
        val vLatest = flag("verifyLatestTag") || flag("verifyLatestVersion")
        val resolvedIcon = listOf(icon, o.str("icon"), o.str("iconUrl"), x("icon"), x("iconUrl")).firstOrNull { it.startsWith("http", ignoreCase = true) }.orEmpty()
        val resolvedAbout = listOf(about, o.str("about"), o.str("description"), x("about"), x("description")).firstOrNull { it.isNotBlank() }.orEmpty()
        // One repo can hold several Obtainium entries (one per app or per file filter). Those need different Orbit ids, or adding
        // the second link replaces/ignores the first. A plain repo link keeps the old URL-only id.
        val pkgId = id.takeIf { '.' in it && ' ' !in it }
        val displayName = o.str("name").ifBlank { x("appName") }
        val identity = buildList {
            if (pkgId != null) add(pkgId)
            else if (displayName.isNotBlank()) add(displayName)
            if (invert && x("apkFilterRegEx").isNotBlank()) add("invert")
            addAll(listOf(x("customLinkFilterRegex"), x("apkFilterRegEx"), x("versionExtractionRegEx"), relFilter, x("filterReleaseTitlesByRegEx")).filter { it.isNotBlank() })
        }
        val appId = if (identity.isEmpty()) idFor(url) else idFor(url, identity.joinToString("|"))
        return OrbitApp(appId, url, name = displayName, author = o.str("author").ifBlank { x("appAuthor") },
            icon = resolvedIcon, about = resolvedAbout, packageName = id.takeIf { '.' in it && ' ' !in it },
            apkFilter = x("apkFilterRegEx"), apkFilterInvert = invert && x("apkFilterRegEx").isNotBlank(), linkFilter = x("customLinkFilterRegex"),
            includePre = x("includePrereleases") == "true", versionRegex = x("versionExtractionRegEx"),
            releaseFilter = relFilter, verifyLatestTag = vLatest, tags = tags, addedAt = now,
            trackOnly = flag("trackOnly"), minAgeDays = age)
    }

    private val ADD_LINK = Regex("""obtainium(://|%3A%2F%2F)add((?:/|%2F|\?|%3F)\S+)""", RegexOption.IGNORE_CASE)
    private val JSON_LINK = Regex("""obtainium://apps?(?:/?\?url=|/)""", RegexOption.IGNORE_CASE)

    private val WRAPPED_LINK = Regex("""obtainium(?:://|%3A%2F%2F)(?:add|apps?)(?:/|%2F|\?|%3F)""", RegexOption.IGNORE_CASE)

    /** True when [url] is or wraps an obtainium:// link that adds apps. */
    fun carriesObtainiumLink(url: String) = WRAPPED_LINK.containsMatchIn(url)

    /** The Orbit entries an Obtainium id points at. Obtainium names apps by package, which Orion may have learned from the installed
     *  APK ([resolved], by entry id). One package can be followed from several sources. */
    fun entriesFor(list: List<OrbitApp>, id: String, resolved: Map<String, String> = emptyMap()): List<OrbitApp> {
        val pkg = normalizePackageName(id)
        if (pkg.isEmpty()) return emptyList()
        return list.filter { normalizePackageName(it.packageName) == pkg || normalizePackageName(resolved[it.id]) == pkg }
    }

    private fun decodeLink(s: String) = runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrNull()

    /** The source page inside an obtainium://add/<url> or obtainium://add?url=<url> link, which carries a plain link instead of an
     *  app's JSON (#418). It can be URL-encoded, sit in the directory's redirect link, or have lost a slash on the way ("https:/github.com/..."). */
    private fun addLinkUrl(line: String): String? {
        val (scheme, tail) = ADD_LINK.find(line)?.destructured ?: return null
        // A link encoded as a whole is another link's parameter, so it ends where that parameter does
        val rest = (if (scheme == "://") tail else decodeLink(tail.substringBefore('&')) ?: return null).replaceFirst(Regex("^(?:/|%2F)", RegexOption.IGNORE_CASE), "")
        val raw = if (rest.startsWith("?")) rest.drop(1).split('&').firstOrNull { it.startsWith("url=") }?.removePrefix("url=") ?: return null else rest
        val url = if (Regex("^https?%3A", RegexOption.IGNORE_CASE).containsMatchIn(raw)) decodeLink(raw) ?: return null else raw
        val m = Regex("^(https?):/+(.+)$", RegexOption.IGNORE_CASE).find(url) ?: return null
        return "${m.groupValues[1].lowercase()}://${m.groupValues[2]}"
    }

    /** Whatever the user brings: an Obtainium export file, a JSON list, one app, plain links, or obtainium://app/, obtainium://apps/,
     *  obtainium://add/ and directory redirect links. */
    fun parseImport(text: String, now: Long): List<OrbitApp> {
        val t = text.trim()
        // A redirect link like https://apps.obtainium.imranr.dev/redirect?r=... can carry the whole obtainium:// link encoded, so
        // that one is decoded first (#418)
        val candidate = Regex("""[?&]r=(obtainium%3A[^&\s]+)""", RegexOption.IGNORE_CASE).find(t)?.let { decodeLink(it.groupValues[1]) }?.takeIf { JSON_LINK.containsMatchIn(it) } ?: t
        // The JSON rides after obtainium://app/ (one app) or obtainium://apps/ (a list), URL-encoded or plain; names can hold spaces once decoded
        val link = JSON_LINK.find(candidate)?.let { m ->
            val raw = candidate.substring(m.range.last + 1).substringBefore('\n')
            if (raw.startsWith("{") || raw.startsWith("[")) raw else decodeLink(raw.substringBefore(' '))
        }?.let { d ->
            when { d.startsWith("{") -> d.substring(0, d.lastIndexOf('}') + 1); d.startsWith("[") -> d.substring(0, d.lastIndexOf(']') + 1); else -> null }
        }?.takeIf { it.isNotEmpty() }
        val root = runCatching { json.parseToJsonElement(link ?: t) }.getOrNull() ?: if (link != null) return emptyList() else return t.lines().map { it.trim() }
            .mapNotNull { addLinkUrl(it) ?: it.takeIf { l -> l.startsWith("http://", true) || l.startsWith("https://", true) } }
            .map { OrbitApp(idFor(it), it, addedAt = now) }
        val arr = when (root) { is JsonArray -> root; is JsonObject -> (root["apps"] as? JsonArray) ?: JsonArray(listOf(root)); else -> JsonArray(emptyList()) }
        return arr.mapNotNull { (it as? JsonObject)?.let { o -> fromObtainium(o, now) } }.distinctBy { it.id }
    }

    /** One page of the Obtainium apps directory (apps.obtainium.imranr.dev), searchable. */
    suspend fun directory(query: String, page: Int, now: Long): Pair<List<DirectoryApp>, Boolean> {
        val r = (json.parseToJsonElement(Net.text("https://apps.obtainium.imranr.dev/api/apps?limit=30&page=$page&q=${enc(query.trim())}")) as? JsonObject)
            ?: return emptyList<DirectoryApp>() to false
        val apps = (r["apps"] as? JsonArray).orEmpty().mapNotNull { e ->
            val a = e as? JsonObject ?: return@mapNotNull null
            val about = ((a["description"] as? JsonObject)?.get("en") as? JsonPrimitive)?.contentOrNull.orEmpty()
            val icon = a.str("icon")
            val cfgs = ((a["configs"] as? JsonArray).orEmpty() + listOfNotNull(a["config"])).mapNotNull { (it as? JsonObject)?.let { c -> fromObtainium(c, now, icon, about) } }
            val first = cfgs.firstOrNull() ?: return@mapNotNull null
            DirectoryApp(first.name, first.author, icon, about, (a["categories"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }, cfgs)
        }
        val pg = r["pagination"] as? JsonObject
        val more = ((pg?.get("page") as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: page) < ((pg?.get("totalPages") as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: page)
        return apps to more
    }

    /** The global wait written in an Obtainium export, when that file has one. */
    fun importMinAge(text: String): Int? {
        val root = runCatching { json.parseToJsonElement(text.trim()) as? JsonObject }.getOrNull() ?: return null
        val s = root["settings"] as? JsonObject ?: return null
        return (s["minimumUpdateAgeDays"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    }

    /** Back out as an Obtainium export, so nothing kept in Orbit is ever locked in. */
    fun export(list: List<OrbitApp>, minAgeDays: Int = 0): String = json.encodeToString(JsonObject.serializer(), buildJsonObject {
        put("settings", buildJsonObject { put("minimumUpdateAgeDays", minAgeDays) })
        put("apps", JsonArray(list.map { o ->
            buildJsonObject {
                put("id", o.packageName ?: o.id.removePrefix(PREFIX)); put("url", o.url); put("author", o.author); put("name", o.name)
                put("additionalSettings", json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    if (o.apkFilter.isNotBlank()) put("apkFilterRegEx", o.apkFilter); if (o.apkFilterInvert && o.apkFilter.isNotBlank()) put("invertAPKFilter", true)
                    if (o.linkFilter.isNotBlank()) put("customLinkFilterRegex", o.linkFilter); if (o.includePre) put("includePrereleases", true)
                    if (o.versionRegex.isNotBlank()) put("versionExtractionRegEx", o.versionRegex); if (o.about.isNotBlank()) put("about", o.about)
                    if (o.releaseFilter.isNotBlank()) put("filterReleaseTitlesByRegEx", o.releaseFilter); if (o.verifyLatestTag) put("verifyLatestTag", true)
                    if (o.trackOnly) put("trackOnly", true); if (o.minAgeDays >= 0) put("minimumUpdateAgeDays", o.minAgeDays)
                }))
            }
        }))
    })
    // endregion

    /** Sharing needs a source the catalog's mirror bot can follow, and enough to fill a store page. Empty when ready. */
    fun publishGaps(o: OrbitApp, allowNoShots: Boolean = false): List<String> = buildList {
        val src = sourceOf(o.url)
        if (src !in setOf(OrbitSource.GITHUB, OrbitSource.GITLAB, OrbitSource.CODEBERG)) add("a GitHub, GitLab or Codeberg source")
        if (o.packageName.isNullOrBlank()) add("its package name (install it once)")
        if (o.icon.isBlank()) add("an icon")
        else if (isLocalMediaUri(o.icon)) add("a public icon URL (local files can't be shared)")
        if (o.about.isBlank()) add("a description")
        if (!allowNoShots && o.screenshots.size < 3) add("${3 - o.screenshots.size} more screenshot${if (3 - o.screenshots.size == 1) "" else "s"}")
    }

    /** The catalog entry an Orbit app becomes when shared: the same JSON the submission form makes. */
    fun catalogJson(o: OrbitApp): JsonObject {
        val r = repoPath(o.url); val src = sourceOf(o.url)
        // The catalog filters assets by a plain keyword, so only a filter that is plain text carries over
        val kw = o.apkFilter.takeIf { it.isNotBlank() && it.all { c -> c.isLetterOrDigit() || c in "-_." } } ?: "apk"
        val publicIcon = if (isLocalMediaUri(o.icon)) "" else sanitizeGitHubImageUrl(o.icon)
        return buildJsonObject {
            put("name", o.name); put("id", slugId(o.name)); put("description", o.about); put("icon", publicIcon); put("repoUrl", o.url)
            put("githubRepo", if (src == OrbitSource.GITHUB) r?.repoPath.orEmpty() else ""); put("gitlabRepo", if (src == OrbitSource.GITLAB) r?.repoPath.orEmpty() else "")
            put("gitlabDomain", if (src == OrbitSource.GITLAB) r?.domain.orEmpty() else ""); put("codebergRepo", if (src == OrbitSource.CODEBERG) r?.repoPath.orEmpty() else "")
            put("releaseKeyword", kw); put("packageName", o.packageName.orEmpty()); put("category", o.category); put("author", o.author.ifBlank { r?.owner.orEmpty() })
            put("downloadUrl", ""); put("screenshots", JsonArray(o.screenshots.map(::JsonPrimitive))); put("platform", Platform.ANDROID)
        }
    }

    data class AppGalleryDetail(
        val id: String,
        val name: String,
        val developer: String,
        val version: String,
        val versionCode: Long,
        val packageName: String,
        val size: Long,
        val url: String,
        val icon: String,
        val description: String,
        val screenshots: List<String>,
        val releaseDate: String,
        val downloads: Int
    )

    private var gallerySign: String = ""
    private var galleryHost: String = "store-dre.hispace.dbankcloud.com"
    private var gallerySignExpiry: Long = 0L
    private val galleryDevId: String by lazy {
        val chars = "0123456789abcdef"
        (1..64).map { chars.random() }.joinToString("")
    }

    private val DR2_ZONES = setOf(
        "AE", "AF", "AG", "AI", "AM", "AO", "AQ", "AR", "AS", "AW", "AZ", "BB", "BD", "BF", "BH", "BI", "BJ", "BL", "BM", "BN", "BO", "BR", "BS", "BT", "BV", "BW", "BY", "BZ", "CC", "CD", "CF", "CG", "CI", "CK", "CL", "CM", "CO", "CR", "CU", "CV", "CX", "DJ", "DM", "DO", "DZ", "EC", "EG", "EH", "ER", "ET", "FJ", "FK", "FM", "GA", "GD", "GE", "GF", "GH", "GM", "GN", "GP", "GQ", "GS", "GT", "GU", "GW", "GY", "HK", "HM", "HN", "HT", "ID", "IN", "IO", "IQ", "JM", "JO", "JP", "KE", "KG", "KH", "KI", "KM", "KN", "KP", "KR", "KW", "KY", "KZ", "LA", "LB", "LC", "LK", "LR", "LS", "LY", "MA", "MG", "MH", "ML", "MM", "MN", "MO", "MP", "MQ", "MR", "MS", "MU", "MV", "MW", "MX", "MY", "MZ", "NA", "NC", "NE", "NF", "NG", "NI", "NP", "NR", "NU", "OM", "PA", "PE", "PF", "PG", "PH", "PK", "PN", "PR", "PS", "PW", "PY", "QA", "RE", "RW", "SA", "SB", "SC", "SD", "SG", "SH", "SL", "SN", "SO", "SR", "SS", "ST", "SV", "SY", "SZ", "TC", "TD", "TF", "TG", "TH", "TJ", "TK", "TL", "TM", "TN", "TO", "TT", "TV", "TW", "TZ", "UG", "UY", "UZ", "VE", "VG", "VI", "VN", "VU", "WF", "WS", "YE", "YT", "ZA", "ZM", "ZW"
    )

    private fun postHiSpace(host: String, params: Map<String, String>): JsonObject? {
        val bodyStr = params.entries.sortedBy { it.key }.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val req = Request.Builder()
            .url("https://$host/hwmarket/api/clientApi")
            .header("User-Agent", "HiSpace##16.5.1.301##google##Pixel 8 Pro")
            .header("Accept", "application/json")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .post(bodyStr.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        return runCatching {
            Net.client.newCall(req).execute().use { resp ->
                val raw = resp.body.string()
                json.parseToJsonElement(raw) as? JsonObject
            }
        }.getOrNull()
    }

    private fun ensureGallerySession(): Pair<String, String>? {
        val now = System.currentTimeMillis()
        if (gallerySign.isNotEmpty() && now < gallerySignExpiry) {
            return galleryHost to gallerySign
        }
        val common = mapOf(
            "ver" to "1.1",
            "locale" to "en_US",
            "serviceType" to "0",
            "ts" to now.toString(),
            "net" to "1",
            "brand" to "google",
            "manufacturer" to "Google",
            "subBrand" to "0",
            "deviceId" to galleryDevId,
            "deviceIdType" to "9",
            "packageName" to "com.huawei.appmarket"
        )
        val frontParams = common + mapOf(
            "method" to "client.front2",
            "version" to "16.5.1",
            "versionCode" to "160501301",
            "zone" to "1",
            "phoneType" to "Pixel 8 Pro",
            "firmwareVersion" to "16",
            "isFirstLaunch" to "1",
            "oobe" to "0",
            "needServiceZone" to "1"
        )
        val initial = postHiSpace("store-dre.hispace.dbankcloud.com", frontParams)
            ?: postHiSpace("store-dra.hispace.dbankcloud.com", frontParams)
            ?: return null
        val zone = initial.str("serviceZone")
        var sign = initial.str("sign")
        val host = when {
            zone == "CN" -> "store-drcn.hispace.dbankcloud.com"
            zone == "RU" -> "store-drru.hispace.dbankcloud.ru"
            zone in DR2_ZONES -> "store-dra.hispace.dbankcloud.com"
            else -> "store-dre.hispace.dbankcloud.com"
        }
        if (host != "store-dre.hispace.dbankcloud.com" || sign.isEmpty()) {
            val regionalParams = frontParams + mapOf("needServiceZone" to "0", "ts" to System.currentTimeMillis().toString())
            val regional = postHiSpace(host, regionalParams)
            sign = regional?.str("sign")?.takeIf { it.isNotEmpty() } ?: sign
        }
        if (sign.isEmpty()) return null
        galleryHost = host
        gallerySign = sign
        gallerySignExpiry = now + 4 * 3600_000L
        return host to sign
    }

    suspend fun appGalleryApp(id: String): AppGalleryDetail? = withContext(Dispatchers.IO) {
        val (host, sign) = ensureGallerySession() ?: return@withContext null
        val params = mapOf(
            "ver" to "1.1",
            "locale" to "en_US",
            "serviceType" to "0",
            "ts" to System.currentTimeMillis().toString(),
            "net" to "1",
            "brand" to "google",
            "manufacturer" to "Google",
            "subBrand" to "0",
            "deviceId" to galleryDevId,
            "deviceIdType" to "9",
            "packageName" to "com.huawei.appmarket",
            "method" to "client.appDetailById",
            "sign" to sign,
            "id" to id
        )
        val res = postHiSpace(host, params) ?: run {
            gallerySign = ""
            return@withContext null
        }
        val list = (res["detailInfo"] as? JsonArray).orEmpty()
        val info = list.firstOrNull() as? JsonObject ?: return@withContext null

        val name = info.str("name")
        if (name.isBlank()) return@withContext null
        val developer = info.str("developer")
        val version = info.str("versionName")
        val versionCode = (info["versionCode"] as? JsonPrimitive)?.longOrNull ?: 0L
        val packageName = info.str("package")
        val size = (info["size"] as? JsonPrimitive)?.longOrNull ?: (info["fullSize"] as? JsonPrimitive)?.longOrNull ?: 0L
        val url = info.str("url")
        val icon = info.str("icoUri")
        val desc = info.str("description").ifBlank { info.str("briefDescription") }
        val shots = (info["images"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val releaseDate = info.str("releaseDate")
        val downloads = (info["download"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0

        AppGalleryDetail(
            id = id,
            name = name,
            developer = developer,
            version = version,
            versionCode = versionCode,
            packageName = packageName,
            size = size,
            url = url,
            icon = icon,
            description = desc,
            screenshots = shots,
            releaseDate = releaseDate,
            downloads = downloads
        )
    }

    /** AppGallery app releases via Huawei's HiSpace client API. */
    private suspend fun appGallery(url: String): List<CatalogProcessor.Release> = withContext(Dispatchers.IO) {
        val id = appGalleryId(url) ?: return@withContext emptyList()
        val d = runCatching { appGalleryApp(id) }.getOrNull() ?: return@withContext emptyList()
        if (d.url.isBlank()) return@withContext emptyList()
        val fileName = "${if (d.packageName.isNotBlank()) d.packageName else id}.${d.version}.apk"
        listOf(
            CatalogProcessor.Release(
                tag = d.version,
                name = d.name,
                prerelease = false,
                date = d.releaseDate,
                assets = listOf(Triple(fileName, d.url, d.size.takeIf { it > 0 })),
                downloads = d.downloads.toLong()
            )
        )
    }

    private val GH_RELEASE = Regex("""https://(?:www\.)?github\.com/([^/]+)/([^/]+)/releases/download/([^/]+)/([^?#]+)""", RegexOption.IGNORE_CASE)

    /** Private GitHub release files answer 404 on the public link. The same file is fetched from the API when a token is saved. */
    suspend fun privateDownloadUrl(url: String, tokens: HostTokens, appToken: String = ""): String {
        val tok = resolveTokenForUrl(url, tokens, appToken)
        if (tok.isEmpty()) return url
        val m = GH_RELEASE.find(url) ?: return url
        val code = runCatching {
            withContext(Dispatchers.IO) {
                Net.client.newBuilder().followRedirects(false).build().newCall(
                    Request.Builder().url(url).header("Range", "bytes=0-0").header("User-Agent", "Mozilla/5.0 (Linux; Android 13) Chrome/110.0.0.0").build()
                ).execute().use { it.code }
            }
        }.getOrDefault(0)
        if (code !in setOf(401, 403, 404)) return url
        val repo = "${m.groupValues[1]}/${m.groupValues[2]}"
        val tag = runCatching { java.net.URLDecoder.decode(m.groupValues[3].replace("+", "%2B"), "UTF-8") }.getOrDefault(m.groupValues[3])
        val name = runCatching { java.net.URLDecoder.decode(m.groupValues[4].replace("+", "%2B"), "UTF-8") }.getOrDefault(m.groupValues[4])
        val body = runCatching { Net.text("https://api.github.com/repos/$repo/releases/tags/${enc(tag).replace("%2F", "/")}", mapOf("Authorization" to "Bearer $tok", "Accept" to "application/vnd.github+json")) }.getOrNull() ?: return url
        return runCatching { githubAssetApiUrl(json.parseToJsonElement(body), name) }.getOrNull() ?: url
    }

    /** The same app already living in the Orion library: same package, or the same repository. */
    fun sameCatalog(o: OrbitApp, a: AppItem): Boolean {
        if (owns(a.id)) return false
        val pkg = o.packageName?.trim()?.lowercase()
        if (!pkg.isNullOrEmpty() && a.packageName?.trim()?.equals(pkg, true) == true) return true
        val repo = o.url.trim().trimEnd('/').lowercase()
        if (a.repoUrl?.trim()?.trimEnd('/')?.equals(repo, true) == true) return true
        val path = parseRepoSource(o.url)?.repoPath?.lowercase() ?: return false
        return listOf(a.githubRepo, a.gitlabRepo, a.codebergRepo).any { it?.trim()?.trimEnd('/')?.lowercase() == path }
    }

    /** Pre-computes library twins for all Orbit entries in O(N + M) using indexed lookups, avoiding O(N * M) per-card scans. */
    fun findTwins(orbit: List<OrbitApp>, apps: List<AppItem>): Map<String, AppItem> {
        if (apps.isEmpty() || orbit.isEmpty()) return emptyMap()
        val byPkg = HashMap<String, AppItem>(apps.size)
        val byRepo = HashMap<String, AppItem>(apps.size)
        val byPath = HashMap<String, AppItem>(apps.size)
        for (a in apps) {
            if (owns(a.id)) continue
            a.packageName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { byPkg.putIfAbsent(it, a) }
            a.repoUrl?.trim()?.trimEnd('/')?.lowercase()?.takeIf { it.isNotEmpty() }?.let { byRepo.putIfAbsent(it, a) }
            a.githubRepo?.trim()?.trimEnd('/')?.lowercase()?.takeIf { it.isNotEmpty() }?.let { byPath.putIfAbsent(it, a) }
            a.gitlabRepo?.trim()?.trimEnd('/')?.lowercase()?.takeIf { it.isNotEmpty() }?.let { byPath.putIfAbsent(it, a) }
            a.codebergRepo?.trim()?.trimEnd('/')?.lowercase()?.takeIf { it.isNotEmpty() }?.let { byPath.putIfAbsent(it, a) }
        }
        val result = HashMap<String, AppItem>(orbit.size)
        for (o in orbit) {
            val pkg = o.packageName?.trim()?.lowercase()
            val repo = o.url.trim().trimEnd('/').lowercase()
            val path = parseRepoSource(o.url)?.repoPath?.lowercase()
            val match = (if (!pkg.isNullOrEmpty()) byPkg[pkg] else null)
                ?: byRepo[repo]
                ?: (if (path != null) byPath[path] else null)
            if (match != null) result[o.id] = match
        }
        return result
    }

    /** Finds an existing Orbit entry matching a Store catalog [app] by twin rules or resolved source id. */
    fun findForCatalog(orbit: List<OrbitApp>, app: AppItem): OrbitApp? {
        val id = catalogSourceUrl(app)?.let(::idFor)
        return orbit.firstOrNull { (id != null && it.id == id) || sameCatalog(it, app) }
    }

    /** Converts a Store catalog [app] into an [OrbitApp] pre-seeded with catalog metadata and known releases. */
    fun fromCatalogApp(app: AppItem, now: Long): OrbitApp? {
        val url = catalogSourceUrl(app) ?: return null
        return OrbitApp(
            id = idFor(url),
            url = url,
            name = app.name,
            author = app.author,
            icon = app.icon,
            about = app.description,
            packageName = app.packageName,
            apkFilter = app.releaseKeyword.orEmpty(),
            screenshots = app.screenshots,
            category = app.category.ifBlank { "Utility" },
            tags = app.tags.filter { it.isNotBlank() && it != ORBIT_TAG && it != TRACK_ONLY_TAG },
            addedAt = now,
            checkedAt = if (app.availableVersions.isNotEmpty()) now else 0L,
            versions = app.availableVersions,
            downloads = app.downloadCount ?: 0L,
        )
    }

    /** [entry], made from the catalog's [app], narrowed to the flavor that is on the phone: the file whose size matches the
     *  installed one, else the one the catalog itself would install. */
    fun keepFlavor(entry: OrbitApp, app: AppItem, stream: String, build: InstalledBuild?, installedSize: Long, s: Settings, deviceArch: String, abis: List<String>): OrbitApp {
        val size = build?.apkSize?.takeIf { it > 0L } ?: installedSize
        val bySize = if (size <= 0L || !build?.variantKey.isNullOrEmpty()) null else app.availableVersions.firstNotNullOfOrNull { o -> o.variants.firstOrNull { it.size == size }?.let { o to it } }
        val (option, picked) = bySize ?: resolveTargetVariant(app, stream, build?.variantKey, s, deviceArch, abis).let { (it.option ?: return entry) to (it.variant ?: return entry) }
        val filter = flavorFilter(entry.apkFilter, picked, option.variants.filter(::isInstallableVariant))
        if (filter == entry.apkFilter) return entry
        val rx = Regex(filter, RegexOption.IGNORE_CASE)
        // The versions carried over from the catalog follow the new filter right away, not only after the first check
        return entry.copy(apkFilter = filter, versions = entry.versions.mapNotNull { v ->
            val (keep, rest) = v.variants.partition { rx.containsMatchIn(it.name) }
            if (keep.isEmpty()) null else v.copy(variants = keep, secondaryVariants = rest + v.secondaryVariants)
        })
    }
}

/** Whole days since a release date of the form yyyy-MM-dd. Null when the source gave no date. */
fun VersionOption.ageDays(now: Long): Int? {
    val d = date.take(10)
    if (d.length < 10 || d[4] != '-') return null
    return IsoTime.daysSince(d, now)

}

/** Releases old enough to offer. A missing date is offered, because there is nothing to wait on. */
fun OrbitApp.offered(minDays: Int, now: Long = System.currentTimeMillis()): List<VersionOption> {
    if (minDays <= 0) return versions
    return versions.filter { v -> val age = v.ageDays(now); age == null || age >= minDays }
}

fun Settings.daysFor(o: OrbitApp) = if (o.minAgeDays >= 0) o.minAgeDays else orbitMinAgeDays

/** The catalog-shaped item every Orion screen understands: detail page, versions, downloads, installs, updates, inspector. */
fun OrbitApp.toItem(minDays: Int = 0, stream: String = "Stable", now: Long = System.currentTimeMillis(), allowPre: Boolean = includePre): AppItem {
    val r = parseRepoSource(url); val src = Orbit.sourceOf(url)
    val pool = offered(minDays, now)
    val shown = (if (allowPre) pool else pool.filter { it.type == "Stable" || isDedicatedChannelOption(it) }.ifEmpty { pool }).sortedWith(::compareReleases)
    val def = when {
        !allowPre -> shown.filter { it.type == "Stable" }.sortedWith(::compareReleases).firstOrNull()
            ?: shown.filter { it.type == stream }.sortedWith(::compareReleases).firstOrNull()
            ?: shown.firstOrNull()
        stream != "Stable" -> shown.filter { it.type == stream }.sortedWith(::compareReleases).firstOrNull()
            ?: newestVersionOption(shown)
            ?: shown.firstOrNull()
        else -> newestVersionOption(shown) ?: shown.firstOrNull()
    }
    val v0 = def?.variants?.firstOrNull()
    return AppItem(id = id, name = name.ifBlank { "Untitled app" }, description = about, icon = icon, version = def?.version ?: "Latest", latestVersion = def?.version ?: "Latest",
        downloadUrl = v0?.url ?: "#", variants = def?.variants.orEmpty(), availableVersions = shown, repoUrl = url,
        githubRepo = r?.repoPath?.takeIf { src == OrbitSource.GITHUB }, gitlabRepo = r?.repoPath?.takeIf { src == OrbitSource.GITLAB }, gitlabDomain = r?.domain?.takeIf { src == OrbitSource.GITLAB },
        codebergRepo = r?.repoPath?.takeIf { src == OrbitSource.CODEBERG }, packageName = packageName, category = category,
        tags = if (trackOnly) listOf(ORBIT_TAG, TRACK_ONLY_TAG) else listOf(ORBIT_TAG), platform = Platform.ANDROID,
        size = v0?.size?.let(CatalogProcessor::formatSize) ?: "Varies", author = author.ifBlank { src.label }, screenshots = screenshots,
        downloadCount = downloads.takeIf { it > 0 })
}

/** This entry with what a check of its source found in [f]. Everything the user set or edited stays. Null when the entry was
 *  pointed at another source or given other filters since the check began: [f] then answers an old question. */
fun OrbitApp.withCheck(f: OrbitApp): OrbitApp? {
    if (url != f.url || apkFilter != f.apkFilter || apkFilterInvert != f.apkFilterInvert || linkFilter != f.linkFilter || versionRegex != f.versionRegex || releaseFilter != f.releaseFilter ||
        includePre != f.includePre || verifyLatestTag != f.verifyLatestTag || token != f.token) return null
    return copy(
        name = name.ifBlank { f.name },
        author = author.ifBlank { f.author },
        icon = icon.ifBlank { f.icon },
        about = about.ifBlank { f.about },
        packageName = packageName ?: f.packageName,
        screenshots = screenshots.ifEmpty { f.screenshots },
        versions = f.versions,
        downloads = maxOf(downloads, f.downloads),
        checkedAt = f.checkedAt,
        error = f.error,
    )
}

/** The Orbit list as store items. */
class OrbitItems(val source: List<OrbitApp>, val list: List<AppItem>) {
    val byId: Map<String, AppItem> = list.associateBy { it.id }
}

/** Keeps the store item of every Orbit entry, so a change to one entry builds one item instead of all of them, and a change
 *  that does not touch any entry (a download starting, an app being installed) builds none. Safe to use from any thread. */
class OrbitItemCache {
    /** Everything [toItem] reads besides the entry itself. [day] only counts while a release has to reach a minimum age. */
    private data class Basis(val minDays: Int, val stream: String, val allowPre: Boolean, val day: Long)
    private class Built(val from: OrbitApp, val basis: Basis, val item: AppItem)

    private val built = java.util.concurrent.ConcurrentHashMap<String, Built>()
    @Volatile private var last = OrbitItems(emptyList(), emptyList())

    fun item(o: OrbitApp, s: Settings, now: Long = System.currentTimeMillis()): AppItem {
        val minDays = s.daysFor(o)
        val basis = Basis(minDays, s.orbitStreamOf(o), o.includePre || s.orbitIncludePre, if (minDays > 0) now / 86_400_000L else 0L)
        built[o.id]?.let { if (it.from === o && it.basis == basis) return it.item }
        return o.toItem(minDays, basis.stream, now, basis.allowPre).also { built[o.id] = Built(o, basis, it) }
    }

    /** Returns the same object as last time when nothing changed, so screens that remember it have nothing to redo. */
    fun items(orbit: List<OrbitApp>, s: Settings, now: Long = System.currentTimeMillis()): OrbitItems {
        val list = orbit.map { item(it, s, now) }
        val prev = last
        if (prev.source === orbit && prev.list.size == list.size && list.indices.all { prev.list[it] === list[it] }) return prev
        val next = OrbitItems(orbit, list)
        if (built.size > next.byId.size) built.keys.retainAll(next.byId.keys)
        last = next
        return next
    }
}

const val ORBIT_TAG = "Orbit"
const val TRACK_ONLY_TAG = "Track only"
