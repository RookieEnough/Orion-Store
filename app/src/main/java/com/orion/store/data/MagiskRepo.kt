package com.orion.store.data

import android.content.Context
import androidx.annotation.StringRes
import androidx.core.util.AtomicFile
import com.orion.store.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

@Serializable
data class MagiskVersion(
    val timestamp: Double = 0.0,
    val version: String = "",
    val versionCode: Long = 0L,
    val zipUrl: String = "",
    val changelog: String? = null,
)

@Serializable
data class MagiskModule(
    val id: String = "",
    val name: String = "",
    val version: String = "",
    val versionCode: Long = 0L,
    val author: String = "",
    val description: String = "",
    val minApi: Int? = null,
    val maxApi: Int? = null,
    val donate: String? = null,
    val support: String? = null,
    val verified: Boolean = false,
    val timestamp: Long = 0L,
    val size: Long? = null,
    val permissions: List<String> = emptyList(),
    val antifeatures: List<String> = emptyList(),
    val stars: Int = 0,
    val sourceUrl: String? = null,
    val trackType: String? = null,
    val zipUrl: String = "",
    val notesUrl: String? = null,
    val propUrl: String? = null,
    val versions: List<MagiskVersion> = emptyList(),
) {
    val displayName: String
        get() = name.trim().ifEmpty {
            id.split('-', '_').filter { it.isNotEmpty() }.joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
        }

    val latestZipUrl: String
        get() = versions.firstOrNull { it.zipUrl.isNotBlank() }?.zipUrl ?: zipUrl

    val orbitSourceUrl: String?
        get() = listOfNotNull(
            sourceUrl?.trim()?.removeSuffix(".git"),
            notesUrl?.substringBefore("/raw/")?.takeIf { "github.com" in it || "gitlab.com" in it },
            propUrl?.let { u -> Regex("^https?://raw\\.githubusercontent\\.com/([^/]+/[^/]+)/").find(u)?.let { "https://github.com/${it.groupValues[1]}" } },
            support?.takeIf { "github.com" in it || "gitlab.com" in it },
            latestZipUrl,
        )
            .map { it.trim() }
            .firstOrNull { it.startsWith("http") && !it.endsWith("README.md", true) }

    fun toVersionOptions(): List<VersionOption> {
        val opts = versions.filter { it.zipUrl.isNotBlank() }.map { v ->
            val tsSec = v.timestamp.toLong().let { if (it > 10_000_000_000L) it / 1000L else it }
            val date = if (tsSec > 0L) IsoTime.isoDateFromEpochSeconds(tsSec) else ""
            val fileName = v.zipUrl.substringBefore('?').substringAfterLast('/').ifBlank { "$id-${v.version}.zip" }
            VersionOption(
                type = "Stable",
                version = v.version.ifBlank { "v${v.versionCode}" },
                date = date,
                variants = listOf(AppVariant("universal", v.zipUrl, size, fileName)),
                tag = v.version,
            )
        }
        if (opts.isNotEmpty()) return opts
        if (latestZipUrl.isBlank()) return emptyList()
        val fileName = latestZipUrl.substringBefore('?').substringAfterLast('/').ifBlank { "$id.zip" }
        val date = if (timestamp > 0L) IsoTime.isoDateFromEpochSeconds(if (timestamp > 10_000_000_000L) timestamp / 1000L else timestamp) else ""
        return listOf(VersionOption("Stable", version.ifBlank { "Latest" }, date, listOf(AppVariant("universal", latestZipUrl, size, fileName)), version))
    }

    fun toAppItem(): AppItem {
        val opts = toVersionOptions()
        val src = orbitSourceUrl
        val gh = src?.let { Regex("github\\.com/([^/\\s#?]+/[^/\\s#?]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.removeSuffix(".git") }
        val gl = src?.let { Regex("gitlab\\.com/([^/\\s#?]+/[^/\\s#?]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.removeSuffix(".git") }
        val cb = src?.let { Regex("codeberg\\.org/([^/\\s#?]+/[^/\\s#?]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.removeSuffix(".git") }
        val topUrl = opts.firstOrNull()?.variants?.firstOrNull()?.url ?: latestZipUrl.ifBlank { "#" }
        return AppItem(
            id = "magisk:$id",
            name = displayName,
            description = description.ifBlank { "Magisk module ($id)" },
            icon = "",
            version = version.ifBlank { "Latest" },
            latestVersion = version.ifBlank { "Latest" },
            downloadUrl = topUrl,
            variants = opts.firstOrNull()?.variants.orEmpty(),
            availableVersions = opts,
            repoUrl = src,
            githubRepo = gh,
            gitlabRepo = gl,
            codebergRepo = cb,
            packageName = null,
            platform = Platform.ANDROID,
            category = "Magisk",
            author = author.ifBlank { "Community" },
            size = size?.let(::formatBytes).orEmpty(),
            stars = stars.takeIf { it > 0 },
            tags = buildList {
                if (verified) add("Verified")
                antifeatures.forEach { add(it) }
            },
        )
    }

    fun toOrbitApp(now: Long): OrbitApp? {
        val url = orbitSourceUrl ?: return null
        return OrbitApp(
            id = Orbit.idFor(url),
            url = url,
            name = displayName,
            author = author,
            about = description,
            apkFilter = "\\.zip$",
            assetMode = "zip",
            category = "Magisk",
            tags = if (verified) listOf("Verified") else emptyList(),
            addedAt = now,
            checkedAt = if (toVersionOptions().isNotEmpty()) now else 0L,
            versions = toVersionOptions(),
        )
    }
}

@Serializable
data class MagiskCache(
    val fetchedAt: Long = 0L,
    val repoUpdated: Long = 0L,
    val modules: List<MagiskModule> = emptyList(),
)

data class InstalledMagiskModule(
    val id: String,
    val name: String,
    val version: String,
    val versionCode: Long,
    val disabled: Boolean = false,
)

enum class MagiskCompat { COMPATIBLE, UNKNOWN, UNSUPPORTED }

data class MagiskCompatInfo(
    val status: MagiskCompat,
    val reasonKey: String,
    val minApi: Int? = null,
    val maxApi: Int? = null,
)

private val TV_COMPAT_HINTS = listOf("android tv", "google tv", "leanback", "tv launcher", "atv", "fire tv", "shield tv")
private val TV_UNSUPPORTED_HINTS = listOf(
    "not for tv", "no tv", "unsupported on tv", "android tv not supported",
    "phone only", "phones only", "fingerprint", "telephony", "dialer", "always on display", "touchscreen only",
)

/** Evaluates Magisk module compatibility for the current Android SDK and TV/custom ROM form factor. */
fun magiskCompatibility(module: MagiskModule, sdk: Int, isTv: Boolean): MagiskCompatInfo {
    val minApi = module.minApi?.takeIf { it > 0 }
    val maxApi = module.maxApi?.takeIf { it > 0 }
    if (minApi != null && sdk < minApi) return MagiskCompatInfo(MagiskCompat.UNSUPPORTED, "min_api", minApi, maxApi)
    if (maxApi != null && sdk > maxApi) return MagiskCompatInfo(MagiskCompat.UNSUPPORTED, "max_api", minApi, maxApi)
    val text = "${module.id} ${module.name} ${module.description}".lowercase()
    if (isTv) {
        if (TV_UNSUPPORTED_HINTS.any { it in text }) return MagiskCompatInfo(MagiskCompat.UNSUPPORTED, "tv_unsupported", minApi, maxApi)
        if (TV_COMPAT_HINTS.any { it in text }) return MagiskCompatInfo(MagiskCompat.COMPATIBLE, "tv_compatible", minApi, maxApi)
        return MagiskCompatInfo(MagiskCompat.UNKNOWN, "tv_unknown", minApi, maxApi)
    }
    return if (minApi != null || maxApi != null) {
        MagiskCompatInfo(MagiskCompat.COMPATIBLE, "api_compatible", minApi, maxApi)
    } else {
        MagiskCompatInfo(MagiskCompat.UNKNOWN, "no_api_info", null, null)
    }
}

enum class MagiskSort(val label: String, @StringRes val labelRes: Int) {
    RECENT("Recently Updated", R.string.sort_recently_updated),
    STARS("Most Starred", R.string.sort_most_starred),
    VERIFIED("Verified First", R.string.magisk_sort_verified),
    NAME("Name (A-Z)", R.string.sort_name_az),
}

private fun formatBytes(bytes: Long): String = when {
    bytes <= 0L -> ""
    bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

/** Repository loader, merger (json-v2 + json v1), and root module flasher for Magisk Store. */
object MagiskRepo {
    const val V2_JSON_URL = "https://magisk-modules-alt-repo.github.io/json-v2/json/modules.json"
    const val V2_RAW_URL = "https://raw.githubusercontent.com/Magisk-Modules-Alt-Repo/json-v2/main/json/modules.json"
    const val V1_JSON_URL = "https://raw.githubusercontent.com/Magisk-Modules-Alt-Repo/json/main/modules.json"
    private const val CACHE_FILE = "magisk_cache_v2.json"

    private val V2_URLS get() = listOf(V2_JSON_URL) + rawMirrors(V2_RAW_URL)

    fun fallbackZipUrl(url: String): String {
        val prefix = "https://magisk-modules-alt-repo.github.io/json-v2/"
        return if (url.startsWith(prefix)) {
            "https://raw.githubusercontent.com/Magisk-Modules-Alt-Repo/json-v2/main/" + url.removePrefix(prefix)
        } else url
    }

    fun loadCached(ctx: Context): MagiskCache? = runCatching {
        val af = AtomicFile(File(ctx.filesDir, CACHE_FILE))
        json.decodeFromString(MagiskCache.serializer(), af.readFully().decodeToString())
    }.getOrNull()

    private fun saveCache(ctx: Context, cache: MagiskCache) = runCatching {
        val af = AtomicFile(File(ctx.filesDir, CACHE_FILE))
        val out = af.startWrite()
        runCatching {
            out.write(json.encodeToString(MagiskCache.serializer(), cache).toByteArray())
            af.finishWrite(out)
        }.onFailure { af.failWrite(out) }
    }

    private suspend fun fetchFirstText(urls: List<String>, noStore: Boolean): String? {
        for (u in urls.distinct()) {
            val text = runCatching { Net.text(u, noStore = noStore, c = Net.catalog) }.getOrNull()
            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    suspend fun syncAll(ctx: Context, noStore: Boolean = false): MagiskCache = withContext(Dispatchers.IO) {
        coroutineScope {
            val v2Deferred = async { fetchFirstText(V2_URLS, noStore) }
            val v1Deferred = async { fetchFirstText(rawMirrors(V1_JSON_URL), noStore) }
            val v2Raw = v2Deferred.await()
            val v1Raw = v1Deferred.await()
            if (v2Raw == null && v1Raw == null) error("Could not reach Magisk Alt-Repo mirrors")
            val merged = mergeRepos(v2Raw, v1Raw)
            val updatedAt = merged.maxOfOrNull { it.timestamp } ?: 0L
            val cache = MagiskCache(System.currentTimeMillis(), updatedAt, merged)
            if (merged.isNotEmpty()) saveCache(ctx, cache)
            cache
        }
    }

    private fun normModuleId(id: String): String = id.lowercase().replace(Regex("[^a-z0-9]"), "")

    /** Parses and merges Magisk-Modules-Alt-Repo/json-v2 (rich metadata + versions + sizes) with Magisk-Modules-Alt-Repo/json v1 (full catalog + module.prop/notes URLs). */
    fun mergeRepos(v2Raw: String?, v1Raw: String?): List<MagiskModule> {
        val byId = LinkedHashMap<String, MagiskModule>()
        val normToId = HashMap<String, String>()
        if (!v2Raw.isNullOrBlank()) {
            parseV2(v2Raw).forEach { m ->
                byId[m.id] = m
                normToId.putIfAbsent(normModuleId(m.id), m.id)
            }
        }
        if (!v1Raw.isNullOrBlank()) {
            parseV1(v1Raw).forEach { v1 ->
                val targetId = byId[v1.id]?.id ?: normToId[normModuleId(v1.id)] ?: v1.id
                val cur = byId[targetId]
                byId[targetId] = if (cur == null) v1 else cur.copy(
                    notesUrl = cur.notesUrl ?: v1.notesUrl,
                    propUrl = cur.propUrl ?: v1.propUrl,
                    stars = maxOf(cur.stars, v1.stars),
                    zipUrl = cur.zipUrl.ifBlank { v1.zipUrl },
                    timestamp = maxOf(cur.timestamp, v1.timestamp),
                )
            }
        }
        return byId.values.toList()
    }

    private fun JsonObject.str(k: String): String = (get(k) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    private fun JsonObject.longOrZero(k: String): Long = (get(k) as? JsonPrimitive)?.let {
        it.longOrNull ?: it.doubleOrNull?.toLong()
    } ?: 0L
    private fun JsonObject.intOrNull(k: String): Int? = (get(k) as? JsonPrimitive)?.let {
        it.intOrNull ?: it.contentOrNull?.trim()?.toIntOrNull()
    }
    private fun JsonObject.bool(k: String): Boolean = (get(k) as? JsonPrimitive)?.booleanOrNull ?: false

    private fun parseV2(raw: String): List<MagiskModule> {
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyList()
        val arr = root["modules"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.str("id").ifBlank { return@mapNotNull null }
            val track = o["track"] as? JsonObject
            val versions = (o["versions"] as? JsonArray).orEmpty().mapNotNull { vel ->
                val vo = vel as? JsonObject ?: return@mapNotNull null
                MagiskVersion(
                    timestamp = (vo["timestamp"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
                    version = vo.str("version"),
                    versionCode = vo.longOrZero("versionCode"),
                    zipUrl = vo.str("zipUrl"),
                    changelog = vo.str("changelog").ifEmpty { null },
                )
            }.sortedByDescending { it.timestamp }
            val perms = (o["permissions"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
            val antis = (track?.get("antifeatures") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
            val latestTs = versions.firstOrNull()?.timestamp?.toLong()?.let { if (it > 10_000_000_000L) it / 1000L else it }
                ?: o.longOrZero("timestamp").let { if (it > 10_000_000_000L) it / 1000L else it }
            MagiskModule(
                id = id,
                name = o.str("name"),
                version = o.str("version").ifBlank { versions.firstOrNull()?.version.orEmpty() },
                versionCode = o.longOrZero("versionCode").takeIf { it > 0L } ?: (versions.firstOrNull()?.versionCode ?: 0L),
                author = o.str("author"),
                description = o.str("description"),
                minApi = o.intOrNull("minApi"),
                maxApi = o.intOrNull("maxApi"),
                donate = o.str("donate").ifEmpty { null },
                support = o.str("support").ifEmpty { null },
                verified = o.bool("verified"),
                timestamp = latestTs,
                size = o.longOrZero("size").takeIf { it > 0L },
                permissions = perms,
                antifeatures = antis,
                stars = (o.intOrNull("stars") ?: 0),
                sourceUrl = track?.str("source")?.ifEmpty { null },
                trackType = track?.str("type")?.ifEmpty { null },
                zipUrl = versions.firstOrNull()?.zipUrl.orEmpty(),
                versions = versions,
            )
        }
    }

    private fun parseV1(raw: String): List<MagiskModule> {
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyList()
        val arr = root["modules"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.str("id").ifBlank { return@mapNotNull null }
            val ts = o.longOrZero("last_update").let { if (it > 10_000_000_000L) it / 1000L else it }
            val zip = o.str("zip_url")
            val prop = o.str("prop_url").ifEmpty { null }
            val notes = o.str("notes_url").ifEmpty { null }
            val repoHint = extractGitHubRepo(notes ?: zip)
            MagiskModule(
                id = id,
                stars = o.intOrNull("stars") ?: 0,
                timestamp = ts,
                sourceUrl = repoHint,
                zipUrl = zip,
                notesUrl = notes,
                propUrl = prop,
            )
        }
    }

    private fun extractGitHubRepo(url: String): String? {
        val ghRaw = Regex("^https?://raw\\.githubusercontent\\.com/([^/]+/[^/]+)/").find(url)
        if (ghRaw != null) return "https://github.com/${ghRaw.groupValues[1]}"
        val gh = Regex("^https?://github\\.com/([^/]+/[^/]+)").find(url)
        if (gh != null) return "https://github.com/${gh.groupValues[1]}"
        return null
    }

    fun parseModuleProp(raw: String): Map<String, String> = buildMap {
        raw.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || '=' !in trimmed) return@forEach
            val k = trimmed.substringBefore('=').trim()
            val v = trimmed.substringAfter('=').trim()
            if (k.isNotEmpty()) put(k, v)
        }
    }

    suspend fun enrichFromProp(m: MagiskModule): MagiskModule {
        val url = m.propUrl ?: return m
        val props = runCatching { parseModuleProp(Net.text(url, c = Net.browser)) }.getOrNull() ?: return m
        return m.copy(
            name = m.name.ifBlank { props["name"].orEmpty() },
            author = m.author.ifBlank { props["author"].orEmpty() },
            version = m.version.ifBlank { props["version"].orEmpty() },
            versionCode = m.versionCode.takeIf { it > 0L } ?: props["versionCode"]?.toLongOrNull() ?: 0L,
            description = m.description.ifBlank { props["description"].orEmpty() },
        )
    }

    suspend fun fetchNotes(url: String): String = withContext(Dispatchers.IO) {
        val u = Regex("^https?://github\\.com/([^/]+/[^/]+)/blob/([^/]+)/(.*)$").find(url.trim())?.let {
            "https://raw.githubusercontent.com/${it.groupValues[1]}/${it.groupValues[2]}/${it.groupValues[3]}"
        } ?: url.trim()
        ShizuRepo.cleanMarkdown(Net.text(u, c = Net.browser))
    }

    /** Enriches a Magisk module from module.prop/notes and resolves direct .zip release assets via Orbit when missing. */
    suspend fun resolveModuleItem(m0: MagiskModule, tokens: HostTokens = HostTokens()): Pair<MagiskModule, AppItem> = withContext(Dispatchers.IO) {
        val m = if ((m0.name.isBlank() || m0.description.isBlank()) && m0.propUrl != null) {
            runCatching { withTimeoutOrNull(4000L) { enrichFromProp(m0) } }.getOrNull() ?: m0
        } else m0
        val notes = (m.notesUrl ?: m.versions.firstOrNull()?.changelog)?.takeIf { it.isNotBlank() }?.let { url ->
            runCatching { withTimeoutOrNull(4000L) { fetchNotes(url) } }.getOrNull()
        }?.trim().orEmpty()
        var item = m.toAppItem()
        val isArchiveFallback = "/archive/" in item.downloadUrl.lowercase()
        val hasDirectZip = item.downloadUrl.lowercase().substringBefore('?').endsWith(".zip") && item.availableVersions.isNotEmpty()
        if (!hasDirectZip || isArchiveFallback) {
            val src = m.orbitSourceUrl
            if (src != null && Orbit.sourceOf(src) != OrbitSource.WEB) {
                val probe = OrbitApp(id = Orbit.idFor(src), url = src, name = m.displayName, apkFilter = "\\.zip$", assetMode = "zip")
                val rels = runCatching { withTimeoutOrNull(5000L) { Orbit.fetchRawReleases(probe, tokens) } }.getOrNull().orEmpty()
                val opts = Orbit.versionsOf(probe, rels)
                if (opts.isNotEmpty()) {
                    val def = opts.firstOrNull { it.type == "Stable" } ?: opts.first()
                    val v0 = def.variants.firstOrNull()
                    item = item.copy(
                        version = def.version,
                        latestVersion = def.version,
                        downloadUrl = v0?.url ?: item.downloadUrl,
                        variants = def.variants,
                        availableVersions = opts,
                        size = v0?.size?.takeIf { it > 0L }?.let(CatalogProcessor::formatSize) ?: item.size,
                    )
                }
            }
        }
        if (item.size.isBlank() && item.downloadUrl != "#") {
            val resolvedLen = runCatching { withTimeoutOrNull(2000L) { Net.length(fallbackZipUrl(item.downloadUrl)) } }.getOrNull()
            val formatted = resolvedLen?.let(CatalogProcessor::formatSize)?.takeIf { it.isNotBlank() } ?: "Varies"
            item = item.copy(
                size = formatted,
                variants = if (resolvedLen != null) item.variants.map { it.copy(size = it.size ?: resolvedLen) } else item.variants,
            )
        }
        if (notes.isNotEmpty()) {
            item = item.copy(releaseNotes = notes)
        }
        m to item
    }

    fun filterModules(
        modules: List<MagiskModule>,
        query: String,
        sort: MagiskSort,
        verifiedOnly: Boolean,
        installedIds: Set<String>,
        installedOnly: Boolean,
    ): List<MagiskModule> {
        val q = query.trim().lowercase()
        val filtered = modules.filter { m ->
            if (verifiedOnly && !m.verified) return@filter false
            if (installedOnly && m.id !in installedIds) return@filter false
            if (q.isEmpty()) return@filter true
            m.displayName.contains(q, true) ||
                m.id.contains(q, true) ||
                m.description.contains(q, true) ||
                m.author.contains(q, true)
        }
        return when (sort) {
            MagiskSort.RECENT -> filtered.sortedWith(compareByDescending<MagiskModule> { it.timestamp }.thenByDescending { it.stars })
            MagiskSort.STARS -> filtered.sortedWith(compareByDescending<MagiskModule> { it.stars }.thenBy { it.displayName.lowercase() })
            MagiskSort.VERIFIED -> filtered.sortedWith(compareByDescending<MagiskModule> { it.verified }.thenByDescending { it.stars }.thenByDescending { it.timestamp })
            MagiskSort.NAME -> filtered.sortedBy { it.displayName.lowercase() }
        }
    }

    suspend fun probeInstalledModules(): Map<String, InstalledMagiskModule> = withContext(Dispatchers.IO) {
        runCatching {
            val cmd = """for d in /data/adb/modules/*; do [ -f "${'$'}d/module.prop" ] || continue; echo "===MOD:${'$'}(basename "${'$'}d")"; [ -f "${'$'}d/disable" ] && echo "orion_disabled=true"; cat "${'$'}d/module.prop"; done"""
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(8, TimeUnit.SECONDS)
            val map = LinkedHashMap<String, InstalledMagiskModule>()
            var curId = ""
            val cur = LinkedHashMap<String, String>()
            fun flush() {
                if (curId.isBlank()) return
                val id = cur["id"].orEmpty().ifBlank { curId }
                map[id] = InstalledMagiskModule(
                    id = id,
                    name = cur["name"].orEmpty().ifBlank { id },
                    version = cur["version"].orEmpty(),
                    versionCode = cur["versionCode"]?.toLongOrNull() ?: 0L,
                    disabled = cur["orion_disabled"] == "true",
                )
            }
            out.lineSequence().forEach { line ->
                if (line.startsWith("===MOD:")) {
                    flush(); cur.clear(); curId = line.removePrefix("===MOD:").trim()
                } else if ('=' in line) {
                    cur[line.substringBefore('=').trim()] = line.substringAfter('=').trim()
                }
            }
            flush()
            map
        }.getOrDefault(emptyMap())
    }

    /** What a module says about itself in its module.prop. */
    data class ZipModule(val id: String, val name: String, val version: String)

    /** The root module inside [zip], or null when the file is not one: every root manager needs a module.prop with an id at the top of the zip. */
    fun moduleInZip(zip: File): ZipModule? = runCatching {
        ZipFile(zip).use { z ->
            val entry = z.getEntry("module.prop") ?: return null
            val bytes = z.getInputStream(entry).use { it.readNBytesCompat(64 * 1024) }
            val props = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF").lineSequence().filter { '=' in it }
                .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
            // Shown in a dialog the user decides on, so it stays short and on one line
            fun text(key: String) = props[key].orEmpty().filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.take(80)
            val id = text("id").ifBlank { return null }
            ZipModule(id, text("name").ifBlank { id }, text("version"))
        }
    }.getOrNull()

    /** InputStream.readNBytes needs Android 13. */
    private fun InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = ByteArrayOutputStream(); val buf = ByteArray(8192)
        while (out.size() < max) { val n = read(buf, 0, minOf(buf.size, max - out.size())); if (n < 0) break; out.write(buf, 0, n) }
        return out.toByteArray()
    }

    suspend fun flashModuleZip(ctx: Context, zipFile: File): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val escaped = zipFile.absolutePath.replace("'", "'\\''")
            val script = """
                if command -v ksud >/dev/null 2>&1; then
                  ksud module install '$escaped'
                elif command -v apd >/dev/null 2>&1; then
                  apd module install '$escaped'
                elif command -v magisk >/dev/null 2>&1; then
                  magisk --install-module '$escaped'
                else
                  echo "No root module installer found (magisk, ksud, or apd)." >&2
                  exit 127
                fi
            """.trimIndent()
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", script))
            val stdout = p.inputStream.bufferedReader().readText()
            val stderr = p.errorStream.bufferedReader().readText()
            val code = if (p.waitFor(90, TimeUnit.SECONDS)) p.exitValue() else -1
            if (code != 0) throw IllegalStateException((stderr.ifBlank { stdout }).trim().ifEmpty { ctx.getString(R.string.magisk_flash_failed, code) })
            stdout.trim().ifBlank { ctx.getString(R.string.magisk_flash_installed) }
        }
    }

    suspend fun toggleRemoveModule(ctx: Context, id: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val safe = id.replace(Regex("[^a-zA-Z0-9._-]"), "")
            val cmd = """if [ -d "/data/adb/modules/$safe" ]; then touch "/data/adb/modules/$safe/remove" && echo "Marked for removal on next reboot."; else exit 1; fi"""
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(10, TimeUnit.SECONDS) || p.exitValue() != 0) error(ctx.getString(R.string.magisk_dir_not_found))
            out.trim().ifBlank { ctx.getString(R.string.magisk_marked_remove) }
        }
    }
}
