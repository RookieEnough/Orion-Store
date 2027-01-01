package com.orion.store.data

import android.content.Context
import androidx.core.util.AtomicFile
import com.orion.store.R
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.ConnectionSpec
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

class HttpError(val code: Int, val body: String) : IOException("Request failed with status $code")

/** System DNS first. When it fails or answers with a sinkhole (0.0.0.0, loopback: what DNS ad blockers and some ISPs hand out for GitHub hosts),
 *  Cloudflare and then Google answer over HTTPS instead, so a poisoned resolver no longer empties the store. */
private object FallbackDns : Dns {
    internal val tlsSpecs = listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS)
    internal val clientSpecs = listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT)
    private val doh by lazy {
        val base = OkHttpClient.Builder().connectionSpecs(tlsSpecs).connectTimeout(5, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build()
        fun ips(vararg a: String) = a.map(InetAddress::getByName)
        listOf(
            DnsOverHttps.Builder().client(base).url("https://cloudflare-dns.com/dns-query".toHttpUrl()).bootstrapDnsHosts(ips("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111")).build(),
            DnsOverHttps.Builder().client(base).url("https://dns.google/dns-query".toHttpUrl()).bootstrapDnsHosts(ips("8.8.8.8", "8.8.4.4", "2001:4860:4860::8888")).build(),
        )
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val sys = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull()?.filterNot { it.isAnyLocalAddress || it.isLoopbackAddress }
        if (!sys.isNullOrEmpty()) return sys
        for (d in doh) {
            val resolved = try {
                d.lookup(hostname).filterNot { it.isAnyLocalAddress || it.isLoopbackAddress }
            } catch (_: Throwable) {
                emptyList()
            }
            if (resolved.isNotEmpty()) return resolved
        }
        throw UnknownHostException(hostname)
    }
}

object Net {
    @Volatile private var cacheDir: File? = null
    /** Called from OrionApp before anything fetches, so the catalog client gets its disk cache. */
    fun init(ctx: Context) { cacheDir = File(ctx.cacheDir, "http") }

    /** Built on first use, not in [init]: constructing the client (and the TLS/DNS stack behind it) was part of the
     *  work `Application.onCreate` did on the main thread before the first frame. The first caller is always a fetch
     *  on Dispatchers.IO, and the image loader's call factory runs off the main thread too. */
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder().dns(FallbackDns).connectionSpecs(FallbackDns.clientSpecs)
            .connectTimeout(Defaults.NETWORK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(Defaults.NETWORK_TIMEOUT_MS, TimeUnit.MILLISECONDS).callTimeout(Defaults.NETWORK_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()
    }

    /** Catalog and mirror bodies are big on slow mobile data: no 8 second cap on the whole call, only a stall timeout.
     *  The disk cache lets the mirror revalidate with its ETag (a 304 when nothing changed) and serves the last good copy offline. */
    val catalog: OkHttpClient by lazy {
        client.newBuilder().callTimeout(120, TimeUnit.SECONDS).connectTimeout(10, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS)
            .apply { cacheDir?.let { cache(Cache(it, 24L * 1024 * 1024)) } }.build()
    }

    const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val cookies = object : CookieJar {
        private val box = java.util.concurrent.ConcurrentHashMap<String, List<Cookie>>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            cookies.forEach { c ->
                val key = c.domain.removePrefix(".")
                box[key] = (box[key].orEmpty().filter { it.name != c.name || it.path != c.path } + c)
            }
        }
        // A cookie set on itch.io has to be sent to user.itch.io too
        override fun loadForRequest(url: HttpUrl) = box.values.flatten().filter { it.matches(url) }
    }

    /** Pages and files outside GitHub. The 8 second catalog client times out on F-Droid and gets blocked, as okhttp, by Uptodown and APKMirror. */
    val browser: OkHttpClient by lazy {
        client.newBuilder().callTimeout(30, TimeUnit.SECONDS).connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).cookieJar(cookies)
            .addInterceptor { chain ->
                val req = chain.request(); val b = req.newBuilder()
                if (req.header("User-Agent") == null) b.header("User-Agent", BROWSER_UA)
                if (req.header("Accept") == null) b.header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                if (req.header("Accept-Language") == null) b.header("Accept-Language", "en-US,en;q=0.9")
                chain.proceed(b.build())
            }.build()
    }

    data class Page(val url: String, val code: Int, val type: String, val body: String)
    data class ConditionalResponse(val notModified: Boolean, val body: String = "", val etag: String? = null, val lastModified: String? = null)

    suspend fun text(url: String, headers: Map<String, String> = emptyMap(), noStore: Boolean = false, c: OkHttpClient = client): String = withContext(Dispatchers.IO) {
        val rb = Request.Builder().url(url); headers.forEach(rb::header)
        if (noStore) rb.cacheControl(CacheControl.FORCE_NETWORK).header("Cache-Control", "no-store")
        c.newCall(rb.build()).execute().use { r -> val b = r.body.string(); if (!r.isSuccessful) throw HttpError(r.code, b); b }
    }

    /** Sends conditional validation headers (`If-None-Match` / `If-Modified-Since`) straight to upstream so unchanged feeds short-circuit on HTTP 304. */
    suspend fun textConditional(
        url: String,
        etag: String? = null,
        lastModified: String? = null,
        headers: Map<String, String> = emptyMap(),
        c: OkHttpClient = client,
    ): ConditionalResponse = withContext(Dispatchers.IO) {
        val rb = Request.Builder().url(url).cacheControl(CacheControl.FORCE_NETWORK)
        headers.forEach(rb::header)
        if (!etag.isNullOrBlank()) rb.header("If-None-Match", etag)
        if (!lastModified.isNullOrBlank()) rb.header("If-Modified-Since", lastModified)
        c.newCall(rb.build()).execute().use { r ->
            if (r.code == 304) {
                return@use ConditionalResponse(
                    notModified = true,
                    etag = r.header("ETag") ?: etag,
                    lastModified = r.header("Last-Modified") ?: lastModified,
                )
            }
            val b = r.body.string()
            if (!r.isSuccessful) throw HttpError(r.code, b)
            ConditionalResponse(false, b, r.header("ETag"), r.header("Last-Modified"))
        }
    }

    suspend fun retry(url: String, retries: Int = 3, backoff: Long = 1000, noStore: Boolean = false, c: OkHttpClient = client): String {
        repeat(retries - 1) { i -> runCatching { return text(url, noStore = noStore, c = c) }; delay(backoff * (i + 1)) }
        return text(url, noStore = noStore, c = c)
    }

    suspend fun postJson(url: String, body: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> = withContext(Dispatchers.IO) {
        val rb = Request.Builder().url(url).post(body.toRequestBody("application/json".toMediaType())); headers.forEach(rb::header)
        client.newCall(rb.build()).execute().use { it.code to it.body.string() }
    }

    suspend fun alive(url: String, timeoutMs: Long = 5000, headers: Map<String, String> = emptyMap()): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val rb = Request.Builder().url(url).head(); headers.forEach(rb::header)
            client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build().newCall(rb.build()).execute().use { it.code in 200..399 }
        }.getOrDefault(false)
    }

    suspend fun postForm(url: String, body: String, headers: Map<String, String> = emptyMap(), c: OkHttpClient = browser): Pair<Int, String> = withContext(Dispatchers.IO) {
        val rb = Request.Builder().url(url).post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType())); headers.forEach(rb::header)
        c.newCall(rb.build()).execute().use { it.code to it.body.string() }
    }

    /** Follows redirects. Binary responses come back with an empty body so a download link is not pulled into memory. */
    suspend fun open(url: String, headers: Map<String, String> = emptyMap(), c: OkHttpClient = browser): Page = withContext(Dispatchers.IO) {
        val rb = Request.Builder().url(url); headers.forEach(rb::header)
        c.newCall(rb.build()).execute().use { r ->
            val type = r.header("Content-Type").orEmpty()
            val binary = r.isSuccessful && listOf("html", "text", "json", "xml", "javascript").none { it in type }
            Page(r.request.url.toString(), r.code, type, if (binary) "" else r.body.string())
        }
    }

    /** Bytes in the file. A one-byte range answers Content-Length: 1 for the single byte, so the full size is the
     *  number after the slash in Content-Range. Anything under 2 KB is not an APK and is ignored. */
    suspend fun length(url: String): Long? = withContext(Dispatchers.IO) {
        fun len(r: okhttp3.Response): Long? {
            val total = r.header("Content-Range")?.let { Regex("""/(\d+)\s*$""").find(it)?.groupValues?.get(1)?.toLongOrNull() }?.takeIf { it > 0 }
            val cl = r.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }
            return if (r.code == 206) total else total?.takeIf { cl == null || it >= cl } ?: cl
        }
        val head = runCatching { browser.newCall(Request.Builder().url(url).head().build()).execute().use { r -> if (r.isSuccessful) len(r) else null } }.getOrNull()
        if (head != null && head >= 2048) return@withContext head
        val ranged = runCatching { browser.newCall(Request.Builder().url(url).header("Range", "bytes=0-0").build()).execute().use { r -> if (r.code == 200 || r.code == 206) len(r) else null } }.getOrNull()
        listOfNotNull(head, ranged).filter { it >= 2048 }.maxOrNull()
    }
}

/** Every host serving a raw GitHub file, in order: GitHub itself, then raw.githack and jsDelivr for networks that block raw.githubusercontent.com. Other URLs stay as they are. */
fun rawMirrors(url: String): List<String> {
    val m = Regex("^https://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/(?:refs/heads/)?([^/]+)/(.+)$").find(url.trim()) ?: return listOf(url)
    val (o, r, b, p) = m.destructured
    return listOf(url, "https://raw.githack.com/$o/$r/$b/$p", "https://cdn.jsdelivr.net/gh/$o/$r@$b/$p")
}

data class CatalogLoad(val rawApps: JsonElement?, val mirror: Map<String, List<CatalogProcessor.Release>>?, val config: StoreConfig?, val source: String, val devError: String? = null, val failed: Boolean = false,
    val stars: Map<String, Int>? = null)

/** Last good catalog, already processed, so boot paints from disk while the network refresh runs. */
@Serializable data class CatalogCache(val apps: List<AppItem>, val config: StoreConfig? = null, val source: String = "")

class Repository(private val ctx: Context) {
    fun embeddedApps(): JsonElement = json.parseToJsonElement(ctx.assets.open("local_apps.json").bufferedReader().use { it.readText() })

    private val cache = AtomicFile(File(ctx.filesDir, "catalog.json"))
    fun cached(): CatalogCache? = runCatching {
        val decoded = json.decodeFromString(CatalogCache.serializer(), cache.readFully().decodeToString())
        decoded.copy(apps = decoded.apps.map { a ->
            if (a.latestVersion.equals("Latest", ignoreCase = true) && a.version.isNotBlank() && !a.version.equals("Latest", ignoreCase = true)) {
                a.copy(latestVersion = a.version)
            } else a
        })
    }.getOrNull()
    fun saveCache(c: CatalogCache) {
        val out = cache.startWrite()
        runCatching { out.write(json.encodeToString(CatalogCache.serializer(), c).toByteArray()); cache.finishWrite(out) }.onFailure { cache.failWrite(out) }
    }

    // region release tier
    /** Parsed buckets, kept for the session. A bucket holds a few dozen repositories, so a
     *  second app in the same bucket costs no request. */
    private val bucketCache = java.util.concurrent.ConcurrentHashMap<String, Map<String, List<CatalogProcessor.Release>>>()
    private val bucketInFlight = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Map<String, List<CatalogProcessor.Release>>>>()
    @Volatile private var bucketEpoch: Long = 0L

    /** A manual refresh drops both the session buckets and any stale HTTP cache epoch. */
    fun invalidateBuckets() {
        bucketCache.clear()
        bucketEpoch = System.currentTimeMillis()
    }

    /**
     * One repository's release history from tier 3 of the data plane.
     * Empty when the repository has no releases, or the tier is unreachable.
     */
    suspend fun releasesFor(repo: String): List<CatalogProcessor.Release> {
        val key = repo.trim().trim('/').lowercase()
        if (key.isEmpty()) return emptyList()
        val (h1, h2) = OrionDataPlane.shardOf(key)
        val url = Defaults.DATA_BASE + "releases/$h1/$h2.json"
        val epoch = bucketEpoch
        val cacheKey = "$epoch|$url"
        bucketCache[cacheKey]?.let { return it[key].orEmpty() }
        val existing = bucketInFlight[cacheKey]
        if (existing != null) return runCatching { existing.await()[key].orEmpty() }.getOrDefault(emptyList())
        return coroutineScope {
            val created = async(Dispatchers.IO) {
                val root = fetchBucket(url, epoch) ?: return@async emptyMap()
                val parsed = (root as? JsonObject)?.keys.orEmpty().associate { k ->
                    k.lowercase() to CatalogProcessor.releasesFromBucket(k, root)
                }
                if (parsed.isNotEmpty() && epoch == bucketEpoch) bucketCache[cacheKey] = parsed
                parsed
            }
            val race = bucketInFlight.putIfAbsent(cacheKey, created)
            if (race != null) {
                created.cancel()
                runCatching { race.await()[key].orEmpty() }.getOrDefault(emptyList())
            } else {
                try {
                    created.await()[key].orEmpty()
                } finally {
                    bucketInFlight.remove(cacheKey, created)
                }
            }
        }
    }

    /** Every host that serves raw GitHub, using HTTP cache while fresh and cache-busting after manual refresh. */
    private suspend fun fetchBucket(url: String, epoch: Long): JsonElement? {
        val hosts = rawMirrors(url)
        val cc = if (epoch > 0L) CacheControl.Builder().noCache().build() else CacheControl.Builder().build()
        for (u in hosts) {
            val target = if (epoch > 0L) bust(u, epoch.toString()) else u
            val text = runCatching {
                Net.catalog.newCall(
                    Request.Builder()
                        .url(target)
                        .cacheControl(cc)
                        .build(),
                ).execute().use { r -> if (r.isSuccessful) r.body.string() else null }
            }.getOrNull() ?: continue
            return runCatching { json.parseToJsonElement(text) }.getOrNull() ?: continue
        }
        for (u in hosts) {
            val cached = runCatching {
                Net.catalog.newCall(
                    Request.Builder().url(u).cacheControl(CacheControl.FORCE_CACHE).build(),
                ).execute().use { r -> if (r.isSuccessful) r.body.string() else null }
            }.getOrNull() ?: continue
            return runCatching { json.parseToJsonElement(cached) }.getOrNull() ?: continue
        }
        return null
    }
    // endregion

    /** GitHub → GitLab → Codeberg → JSDelivr → embedded local_apps.json. */
    suspend fun loadCatalog(s: Settings, manual: Boolean, withMirror: Boolean = true): CatalogLoad {
        val useDev = s.devConfigEnabled; val remote = useDev || s.useRemoteJson
        val ts = System.currentTimeMillis().toString(); val a = Attempt()
        if (!remote) return if (s.loadLocalData) CatalogLoad(embeddedApps(), null, null, "Disabled") else CatalogLoad(null, null, null, "Disabled & Blocked Local", failed = true)
        var devError: String? = null
        if (useDev) {
            try {
                val url = s.devConfigUrl.trim().ifEmpty { throw IOException(ctx.getString(R.string.repository_enter_a_developer_config_url_before)) }
                val cfgText = try { Net.retry(bust(url, ts), 1, noStore = true) } catch (e: HttpError) { throw IOException(ctx.getString(R.string.repository_dev_config_request_failed_with, e.code)) }
                val cfg = CatalogProcessor.parseConfig(cfgText)
                if (cfg.appsJsonUrl.isEmpty()) throw IOException(ctx.getString(R.string.repository_dev_config_is_missing_appsjsonurl))
                val (apps, mirror, stars) = try { fetchSet(cfg, null, null, ts, a, mirrorEnabled = withMirror) } catch (e: HttpError) { throw IOException(ctx.getString(R.string.repository_dev_apps_request_failed_with, e.code)) }
                return CatalogLoad(apps, mirror, cfg, "Developer Config", stars = stars)
            } catch (e: Exception) { devError = e.message ?: "Failed to load developer config." }
        } else {
            loadCatalogFromHosts(ts = ts, mirrorEnabled = withMirror)?.let { return it }
            if (!withMirror) {
                loadCatalogFromHosts(
                    appsUrls = Defaults.CONFIG_URLS.map { it.replace("config.json", "apps.json") },
                    ts = ts,
                    mirrorEnabled = true,
                )?.let { return it }
            }
        }
        return if (s.loadLocalData) CatalogLoad(embeddedApps(), null, null, if (useDev) "Developer Config Failed (Local Fallback)" else "Offline (Local)", devError)
        else CatalogLoad(null, null, null, if (useDev) "Developer Config Failed" else "Failed (Offline)", devError, failed = true)
    }

    companion object {
        private fun bust(url: String, ts: String) = "$url${if ('?' in url) '&' else '?'}t=$ts"
        private fun host(url: String) = runCatching { URI(url).host }.getOrNull().orEmpty()

        /** One catalog load. Hosts that could not be reached at all are skipped for the rest of it, so a blocked host costs one timeout, not one per file. */
        internal class Attempt { val dead: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet() }

        private suspend fun first(urls: List<String>, a: Attempt, fetch: suspend (String) -> String): String {
            var last: Exception = IOException("No reachable host")
            for (u in urls.distinct()) {
                val h = host(u); if (h in a.dead) continue
                try { return fetch(u) } catch (e: HttpError) { last = e } catch (e: Exception) { last = e; a.dead += h }
            }
            throw last
        }

        /** The mirror is ~30 MB of JSON (under 2 MB gzipped). It streams straight into release lists, so a low-RAM phone never holds the text or a JSON tree;
         *  revalidates against the HTTP cache; tries every host that serves it; and falls back to the last good copy on disk when none answers. */
        private suspend fun fetchMirror(url: String, a: Attempt, c: OkHttpClient = Net.catalog): Map<String, List<CatalogProcessor.Release>>? = withContext(Dispatchers.IO) {
            fun call(u: String, cc: CacheControl) = c.newCall(Request.Builder().url(u).cacheControl(cc).build()).execute().use { r ->
                if (!r.isSuccessful) throw HttpError(r.code, ""); CatalogProcessor.decodeMirror(r.body.byteStream())
            }
            val hosts = rawMirrors(url)
            for (u in hosts) {
                val h = host(u); if (h in a.dead) continue
                try { return@withContext call(u, CacheControl.Builder().noCache().build()) } catch (_: HttpError) {} catch (_: Exception) { a.dead += h }
            }
            hosts.firstNotNullOfOrNull { u -> runCatching { call(u, CacheControl.FORCE_CACHE) }.getOrNull() }
        }

        /** Strict single-host mirror fetch so HTTP errors, timeouts, or invalid JSON advance cleanly to the next mirror host. */
        private suspend fun fetchMirrorDirect(url: String, a: Attempt, c: OkHttpClient = Net.catalog): Map<String, List<CatalogProcessor.Release>> = withContext(Dispatchers.IO) {
            val h = host(url)
            try {
                c.newCall(Request.Builder().url(url).cacheControl(CacheControl.Builder().noCache().build()).build()).execute().use { r ->
                    if (!r.isSuccessful) throw HttpError(r.code, "")
                    CatalogProcessor.decodeMirror(r.body.byteStream())
                }
            } catch (e: HttpError) {
                throw e
            } catch (e: IOException) {
                a.dead += h
                throw e
            }
        }

        /** A few KB of raw file from the data branch, revalidated through the HTTP cache: no GitHub API call, so guests keep their 60 an hour. */
        private suspend fun fetchStars(a: Attempt, c: OkHttpClient = Net.catalog): Map<String, Int>? = withContext(Dispatchers.IO) {
            runCatching {
                first(rawMirrors(Defaults.STARS_JSON), a) { u ->
                    c.newCall(Request.Builder().url(u).cacheControl(CacheControl.Builder().noCache().build()).build()).execute().use { r -> if (!r.isSuccessful) throw HttpError(r.code, ""); r.body.string() }
                }.let { json.decodeFromString(MapSerializer(String.serializer(), Int.serializer()), it) }
                    .mapKeys { it.key.lowercase() }
            }.getOrNull()
        }

        private suspend fun fetchSet(
            config: StoreConfig,
            appsUrlOverride: String?,
            mirrorUrlOverride: String?,
            ts: String,
            a: Attempt,
            catalogClient: OkHttpClient = Net.catalog,
            starsEnabled: Boolean = true,
            mirrorEnabled: Boolean = true,
        ): Triple<JsonElement, Map<String, List<CatalogProcessor.Release>>?, Map<String, Int>?> = coroutineScope {
            val strict = appsUrlOverride != null && mirrorUrlOverride != null
            val appsUrl = appsUrlOverride ?: config.appsJsonUrl.ifEmpty { throw IOException("Dev config is missing appsJsonUrl.") }
            val mirrorUrl = mirrorUrlOverride ?: config.mirrorJsonUrl?.ifEmpty { null } ?: Defaults.MIRROR_JSON
            val mirror = async {
                if (!mirrorEnabled) null
                else if (strict) fetchMirrorDirect(mirrorUrl, a, catalogClient)
                else fetchMirror(mirrorUrl, a, catalogClient)
            }
            val stars = async { if (starsEnabled) fetchStars(a, catalogClient) else null }
            val apps = async {
                if (strict) {
                    val h = host(appsUrl)
                    try {
                        Net.retry(bust(appsUrl, ts), 1, noStore = true, c = catalogClient)
                    } catch (e: IOException) {
                        if (e !is HttpError) a.dead += h
                        throw e
                    }
                } else {
                    first(rawMirrors(appsUrl), a) { Net.text(bust(it, ts), noStore = true, c = catalogClient) }
                }
            }
            val parsedApps = json.parseToJsonElement(apps.await()).also {
                if (it !is JsonArray) throw IOException("Invalid apps JSON from $appsUrl")
            }
            Triple(parsedApps, mirror.await(), stars.await())
        }

        internal suspend fun loadCatalogFromHosts(
            configUrls: List<String> = Defaults.CONFIG_URLS,
            appsUrls: List<String> = Defaults.APPS_URLS,
            mirrorUrls: List<String> = Defaults.MIRROR_URLS,
            labels: List<String> = Defaults.MIRROR_LABELS,
            ts: String = System.currentTimeMillis().toString(),
            configClient: OkHttpClient = Net.client,
            catalogClient: OkHttpClient = Net.catalog,
            starsEnabled: Boolean = true,
            mirrorEnabled: Boolean = true,
        ): CatalogLoad? {
            val a = Attempt()
            for (i in configUrls.indices) {
                val cfgUrl = configUrls[i]
                val appsUrl = appsUrls.getOrNull(i) ?: continue
                val mirrorUrl = mirrorUrls.getOrNull(i) ?: continue
                val label = labels.getOrNull(i) ?: "Mirror ${i + 1}"
                val h = host(cfgUrl)
                if (h in a.dead) continue
                try {
                    val cfg = try {
                        CatalogProcessor.parseConfig(Net.retry(bust(cfgUrl, ts), 1, noStore = true, c = configClient))
                    } catch (e: IOException) {
                        if (e !is HttpError) a.dead += h
                        throw e
                    }
                    val (apps, mirror, stars) = fetchSet(
                        cfg,
                        appsUrlOverride = appsUrl,
                        mirrorUrlOverride = mirrorUrl,
                        ts = ts,
                        a = a,
                        catalogClient = catalogClient,
                        starsEnabled = starsEnabled,
                        mirrorEnabled = mirrorEnabled,
                    )
                    return CatalogLoad(apps, mirror, cfg, label, stars = stars)
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                }
            }
            return null
        }
    }

}

private val notesCache = java.util.concurrent.ConcurrentHashMap<String, String>()

/** [tag]'s release notes for [app], cleaned for display and kept for the session (GitHub allows 60 anonymous calls an hour).
 *  Empty when the release has none, null when they could not be fetched. */
/** The project a repo was forked from: owner/name, its page and its stars when the host says. */
data class ForkInfo(val parent: String, val url: String, val stars: Int?)

private val forkCache = java.util.concurrent.ConcurrentHashMap<String, ForkInfo>()
private val NOT_A_FORK = ForkInfo("", "", null)

/** Asks the repo's host whether it is a fork (GitHub, GitLab and Codeberg all say so in their repo endpoint). Remembered for the
 *  session, a "not a fork" answer too, so reopening a page costs nothing. Null when it isn't a fork or the host didn't answer. */
suspend fun fetchForkOf(app: AppItem, githubToken: String): ForkInfo? {
    val r = appRepo(app) ?: return null
    val dom = r.domain?.ifBlank { null } ?: "codeberg.org"
    val (url, host) = when (r.provider) {
        "github" -> "https://api.github.com/repos/${r.repoPath}" to "https://github.com"
        "gitlab" -> "https://${r.domain}/api/v4/projects/${java.net.URLEncoder.encode(r.repoPath, "UTF-8")}" to "https://${r.domain}"
        else -> "https://$dom/api/v1/repos/${r.repoPath}" to "https://$dom"
    }
    forkCache[url]?.let { return it.takeIf { it !== NOT_A_FORK } }
    val h = if (r.provider == "github" && githubToken.isNotEmpty()) mapOf("Authorization" to "Bearer $githubToken") else emptyMap()
    val body = runCatching { if (r.provider == "gitlab") GitlabPace.text(url, h) else Net.text(url, h) }
        .recoverCatching { e -> if (e is HttpError && (e.code == 401 || e.code == 403) && h.isNotEmpty()) Net.text(url) else throw e }
        .getOrNull() ?: return null
    val o = runCatching { json.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject }.getOrNull() ?: return null
    fun kotlinx.serialization.json.JsonObject.s(k: String) = (get(k) as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
    fun kotlinx.serialization.json.JsonObject.n(k: String) = (get(k) as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()
    val p = (o[if (r.provider == "gitlab") "forked_from_project" else "parent"] as? kotlinx.serialization.json.JsonObject)
    val info = p?.let {
        val name = it.s("full_name") ?: it.s("path_with_namespace") ?: return@let null
        ForkInfo(name, it.s("html_url") ?: it.s("web_url") ?: "$host/$name", it.n("stargazers_count") ?: it.n("stars_count") ?: it.n("star_count"))
    }
    forkCache[url] = info ?: NOT_A_FORK
    return info
}

private fun extractDivByClass(html: String, className: String): String? {
    val bodyIdx = Regex("""class=["'][^"']*\b${Regex.escape(className)}\b[^"']*["'][^>]*>""", RegexOption.IGNORE_CASE).find(html)
        ?.let { m -> html.indexOf('>', m.range.first).takeIf { it >= 0 }?.plus(1) } ?: return null
    val openDiv = Regex("""<div\b[^>]*>""", RegexOption.IGNORE_CASE)
    val closeDiv = Regex("""</div>""", RegexOption.IGNORE_CASE)
    var depth = 1
    var pos = bodyIdx
    while (pos < html.length && depth > 0) {
        val nextOpen = openDiv.find(html, pos)
        val nextClose = closeDiv.find(html, pos) ?: break
        if (nextOpen != null && nextOpen.range.first < nextClose.range.first) {
            depth++
            pos = nextOpen.range.last + 1
        } else {
            depth--
            if (depth == 0) {
                val inner = html.substring(bodyIdx, nextClose.range.first)
                return cleanNotes(inner).takeIf { it.isNotEmpty() }
            }
            pos = nextClose.range.last + 1
        }
    }
    return null
}

/** Extracts the release body HTML block from a public GitHub release web page when API calls hit rate limits. */
internal fun extractGithubWebReleaseNotes(html: String): String? = extractDivByClass(html, "markdown-body")

/** One GitHub release's JSON, fetched once per session however many readers ask for it: the release notes and
 *  [fetchSourceLag] read the same `/releases/tags/` response, so opening a page costs one call, not two.
 *  A failed call is forgotten, so the next page open tries again. */
private val githubReleaseRaw = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<String?>>()

private suspend fun githubReleaseJson(url: String, h: Map<String, String>): String? {
    val mine = kotlinx.coroutines.CompletableDeferred<String?>()
    val held = githubReleaseRaw.putIfAbsent(url, mine)
    if (held != null) return held.await()
    val raw = runCatching { Net.text(url, h) }
        .recoverCatching { e -> if (e is HttpError && (e.code == 401 || e.code == 403) && h.isNotEmpty()) Net.text(url) else throw e }
        .getOrNull()
    if (raw == null) githubReleaseRaw.remove(url, mine)
    mine.complete(raw)
    return raw
}

/**
 * A GitHub release whose files came out long after the code its tag points to.
 *
 * GitHub documents a release's `created_at` as the date of the commit the release was made from, not the date it was
 * published. When a release's APK appears months after that commit, the "Source code" archive on the release is older than
 * the APK next to it, so the APK can't have been built from it. That is how a project can publish closed builds from a repo
 * that looks open: the same old commit gets a new tag for every release while the APKs keep changing.
 *
 * Not proof on its own (a maintainer can publish a draft late, or re-upload a build), which is why it is shown as a fact
 * with both dates, and only past [SOURCE_LAG_DAYS].
 */
data class SourceLag(val sourceAt: Long, val releasedAt: Long, val url: String) {
    val days: Long get() = (releasedAt - sourceAt) / 86_400_000L
}

const val SOURCE_LAG_DAYS = 30L

/** Reads a GitHub release JSON object into a [SourceLag], or null when its files came out within [SOURCE_LAG_DAYS] of its commit. */
internal fun parseSourceLag(raw: String): SourceLag? {
    val o = runCatching { json.parseToJsonElement(raw) as JsonObject }.getOrNull() ?: return null
    fun JsonObject.s(k: String) = (get(k) as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    fun ms(iso: String) = if (iso.isEmpty()) 0L else parseReleaseEpochMs(iso)
    val source = ms(o.s("created_at")).takeIf { it > 0 } ?: return null
    // The newest installable file decides: an APK uploaded later than the release itself is newer than its source too
    val files = (o["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        .filter { CatalogProcessor.isInstallerAsset(it.s("name"), it.s("browser_download_url")) }
    if (files.isEmpty()) return null
    val released = maxOf(ms(o.s("published_at")), files.maxOf { ms(it.s("updated_at")) })
    if (released - source < SOURCE_LAG_DAYS * 86_400_000L) return null
    return SourceLag(source, released, o.s("html_url"))
}

/** [SourceLag] for the release of [app] tagged [tag]. GitHub only: it is the host that documents `created_at` as the commit date. */
suspend fun fetchSourceLag(app: AppItem, tag: String, githubToken: String): SourceLag? {
    if (tag.isBlank() || appRepo(app)?.provider != "github") return null
    val h = if (githubToken.isNotEmpty()) mapOf("Authorization" to "Bearer $githubToken") else emptyMap()
    val altTag = if (tag.startsWith("v", ignoreCase = true)) tag.drop(1) else "v$tag"
    for (t in listOf(tag, altTag).distinct()) {
        val url = releaseNotesApi(app, t)?.first ?: continue
        val raw = githubReleaseJson(url, h) ?: continue
        return parseSourceLag(raw)
    }
    return null
}

suspend fun fetchReleaseNotes(app: AppItem, tag: String, githubToken: String): String? {
    val api = releaseNotesApi(app, tag)
    if (api == null) {
        val repoUrl = app.repoUrl?.trim()?.substringBefore('#').orEmpty()
        if (repoUrl.startsWith("http", true) && Orbit.sourceOf(repoUrl) == OrbitSource.FDROID) {
            notesCache[repoUrl]?.let { return it }
            val html = runCatching { Net.open(repoUrl) }.getOrNull()?.takeIf { it.code in 200..299 && it.body.isNotEmpty() }?.body
            val fdNotes = html?.let { extractDivByClass(it, "package-whats-new") }
            if (fdNotes != null) notesCache[repoUrl] = fdNotes
            return fdNotes
        }
        return null
    }
    val (url, field) = api
    notesCache[url]?.let { return it }
    val r = appRepo(app)
    val h = if ("api.github.com" in url && githubToken.isNotEmpty()) mapOf("Authorization" to "Bearer $githubToken") else emptyMap()
    suspend fun fetchApi(apiUrl: String): String? {
        val raw = (if ("api.github.com" in apiUrl) githubReleaseJson(apiUrl, h)
        else runCatching { if ("gitlab" in apiUrl) GitlabPace.text(apiUrl, h) else Net.text(apiUrl, h) }
            .recoverCatching { e ->
                if (e is HttpError && (e.code == 401 || e.code == 403) && h.isNotEmpty()) Net.text(apiUrl) else throw e
            }.getOrNull()) ?: return null
        return runCatching {
            cleanNotes(CatalogProcessor.str((json.parseToJsonElement(raw) as kotlinx.serialization.json.JsonObject)[field]).orEmpty())
        }.getOrNull()
    }
    fetchApi(url)?.let { notesCache[url] = it; return it }
    val altTag = if (tag.startsWith("v", ignoreCase = true)) tag.drop(1) else "v$tag"
    releaseNotesApi(app, altTag)?.first?.let { altUrl ->
        fetchApi(altUrl)?.let { notesCache[url] = it; return it }
    }
    if (r?.provider == "github") {
        for (tryTag in listOf(tag, altTag).distinct()) {
            val webUrl = "https://github.com/${r.repoPath}/releases/tag/${enc(tryTag).replace("%2F", "/")}"
            val html = runCatching { Net.open(webUrl) }.getOrNull()?.takeIf { it.code in 200..299 && it.body.isNotEmpty() }?.body
            val parsed = html?.let(::extractGithubWebReleaseNotes)
            if (parsed != null) {
                notesCache[url] = parsed
                return parsed
            }
        }
    }
    return null
}
