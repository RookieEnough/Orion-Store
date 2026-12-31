package com.orion.store.data

import android.content.Context
import com.orion.store.R
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.decodeFromStream
import java.io.InputStream
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow

object CatalogProcessor {
    private val STRING_KEYS = setOf("id", "name", "description", "icon", "version", "latestVersion", "downloadUrl", "repoUrl", "githubRepo", "gitlabRepo",
        "codebergRepo", "gitlabDomain", "releaseKeyword", "packageName", "category", "platform", "size", "author", "officialSite")
    private val LIST_KEYS = setOf("tags", "screenshots", "patches")
    private val PC_TAGS = setOf("windows", "pc", "desktop", "win32", "win64")

    private val TV_WORD = Regex("""(?:^|[^a-z])(?:android[-_ ]?tv|atv|tv)(?:$|[^a-z])""", RegexOption.IGNORE_CASE)
    /** CamelCase TV names (BitChordTV, SonaraTV) have no word boundary for TV_WORD; checked on the original name. */
    private val TV_CAMEL = Regex("""[a-z]TV(?:$|[^A-Za-z])""")
    private val ARM_WORD = Regex("""(?:^|[^a-z])arm(?:$|[^a-z0-9])""", RegexOption.IGNORE_CASE)
    /** "ARM 64", "ARM-64", "arm_64": a spaced name that the plain "arm64" check misses and ARM_WORD would read as 32-bit. */
    private val ARM_64_WORD = Regex("""(?:^|[^a-z])arm[ _-]64(?:$|[^a-z0-9])""", RegexOption.IGNORE_CASE)
    private val X64_NAME = Regex("""(?:^|[^a-z0-9])(?:x86[_-]?64|x64|amd64)(?:$|[^a-z0-9])""", RegexOption.IGNORE_CASE)
    private val X86_NAME = Regex("""(?:^|[^a-z0-9])(?:x86|i[36]86)(?:$|[^a-z0-9])""", RegexOption.IGNORE_CASE)

    fun determineArch(name: String, product: String = ""): String = name.lowercase().let {
        // The app's own name is not a TV marker: "OwnTV-Mobile-v1.1.3.apk" is a phone build of an app called OwnTV Mobile
        val bare = product.split(' ').filter { w -> w.isNotEmpty() }.fold(name) { acc, w -> acc.replace(w, "", ignoreCase = true) }
        val hasTv = TV_WORD.containsMatchIn(bare.lowercase()) || TV_CAMEL.containsMatchIn(bare)
        val isArm64 = "arm64" in it || "aarch64" in it || "v8a" in it || "armv8" in it || "arm-v8" in it || "arm_v8" in it || "arm8" in it || ARM_64_WORD.containsMatchIn(it)
        val isArmv7 = "armeabi" in it || "armv7" in it || "arm-v7" in it || "arm_v7" in it || "arm7" in it || "v7a" in it || ARM_WORD.containsMatchIn(it)
        val isX64 = X64_NAME.containsMatchIn(it)
        val isX86 = !isX64 && X86_NAME.containsMatchIn(it)
        // A TV build keeps its real ABI here; form factor (variantFormFactor) carries TV-ness
        // for labels and picker ordering, instead of the ABI being discarded into "TV"/Universal.
        when {
            isArm64 -> "ARMv8a"
            isArmv7 -> "ARMv7a"
            isX64 -> "x86_64"
            isX86 -> "x86"
            hasTv -> "TV"
            else -> "Universal"
        }
    }

    private val VERSION_NOISE = listOf("armeabi-v7a", "arm64-v8a", "x86_64", "x86", "v7a", "v8a", "-all", "_all", "-universal", "_universal", "universal", ".apks", ".xapk", ".apkm", ".apk", "release", "mod", "beta", "alpha", "nightly", "debug")
    private val PRERELEASE_SUFFIX = Regex("[-._]?(?:beta|alpha|nightly|debug)(?:\\.?\\d+)?")
    // The trailing group keeps a numeric build number ("4.3.4-4445") or short alphanumeric tag suffix ("1.7.5-tv8")
    // while rejecting hex git SHA prefixes ("-11507ac106...") and bare ABI/SDK tags ("-arm64", "-x64", "-api21").
    // An attached "a"/"b" prerelease ("1.2.3a1", "1.27.1a.29") stays part of the version, so it equals the installed version name
    // and parseVersionSpec ranks it as the prerelease it is
    private val VERSION = Regex("v?(\\d+(?:\\.\\d+)+(?:[-._]\\d+(?![a-z0-9]))*(?:[ab][._]?\\d+(?:\\.\\d+)*(?![a-z0-9]))?(?:-(?![0-9a-f]{6,}(?![a-z0-9]))(?!(?:arm64|armv[678]|arm[78]|aarch64|x86|x64|amd64|i386|i686|v[78]|api\\d+)(?![a-z0-9]))[a-z]{1,6}\\d+(?![a-z0-9]))?)")
    private val ATTACHED_PRE_VERSION = Regex("\\d+(?:\\.\\d+)+[ab][._]?\\d+(?:\\.\\d+)*")
    private val NUMERIC_DASH = Regex("(?<=\\d)-(?=\\d)")
    private val REPO_HOST = Regex("^https?://(www\\.)?(github\\.com|gitlab\\.com|codeberg\\.org)/")
    fun extractVersion(s: String?): String? {
        var c = s?.lowercase()?.trim() ?: return null
        c = PRERELEASE_SUFFIX.replace(c, "")
        VERSION_NOISE.forEach { c = c.replace(it, "") }
        return VERSION.find(c)?.groupValues?.get(1)?.replace(NUMERIC_DASH, ".")
    }

    fun formatSize(bytes: Long?): String {
        if (bytes == null || bytes <= 0) return "Varies"
        val units = listOf("B", "KB", "MB", "GB", "TB"); val i = floor(ln(bytes.toDouble()) / ln(1024.0)).toInt().coerceIn(0, 4)
        val v = "%.1f".format(java.util.Locale.US, bytes / 1024.0.pow(i)).toDouble()
        return "${if (v % 1.0 == 0.0) v.toLong().toString() else v.toString()} ${units[i]}"
    }

    private val NIGHTLY_STREAM = Regex("""(?:^|[^a-z]|(?<=\d))(?:nightly|daily|snapshot)\d*(?:$|[^a-z])""")
    private val ALPHA_STREAM = Regex("""(?:^|[^a-z]|(?<=\d))(?:alpha|canary|debug)\d*(?:$|[^a-z])""")
    private val BETA_STREAM = Regex("""(?:^|[^a-z]|(?<=\d))(?:beta|preview|prerelease|pre[-._]?release|rc|dev|pre)\d*(?:$|[^a-z])""")

    /** Which channel a release belongs to. [flagAuthoritative] means the host carries a real pre-release flag: the
     *  developer marked the release, so that decision wins over words like "beta" in the title (#330 — Flambo's
     *  "First Beta" is marked Latest and was hidden from Stable). Without such a flag the name is the only signal. */
    fun detectStream(file: String, tag: String, prerelease: Boolean, title: String = "", flagAuthoritative: Boolean = false): String {
        val t = "$file $tag $title".lowercase()
        if (flagAuthoritative) return when {
            !prerelease -> "Stable"
            NIGHTLY_STREAM.containsMatchIn(t) -> "Nightly"
            ALPHA_STREAM.containsMatchIn(t) -> "Alpha"
            else -> "Beta"
        }
        return when {
            NIGHTLY_STREAM.containsMatchIn(t) -> "Nightly"
            ALPHA_STREAM.containsMatchIn(t) -> "Alpha"
            prerelease || BETA_STREAM.containsMatchIn(t) -> "Beta"
            else -> "Stable"
        }
    }

    /** The file that tells which channel a release is on. Many projects attach a debug APK beside the real one, and GitHub lists
     *  "app-debug.apk" before "app.apk", so a debug file only counts when there is nothing else (#403). */
    fun streamFile(assets: List<Triple<String, String, Long?>>): String =
        (assets.firstOrNull { "debug" !in it.first.lowercase() } ?: assets.firstOrNull())?.first.orEmpty()

    private fun sanitizeUrl(u: String?): String = u?.trim().let { if (it.isNullOrEmpty() || it.lowercase().startsWith("javascript:")) "#" else it }

    fun parseSize(s: String?): Double {
        val l = s?.lowercase() ?: return 0.0
        if ("varies" in l) return 0.0
        val n = l.replace(Regex("[^0-9.]"), "").toDoubleOrNull() ?: return 0.0
        return when { "gb" in l -> n * 1024; "kb" in l -> n / 1024; else -> n }
    }

    private fun normalizePlatform(p: String?) = when (p?.lowercase()?.trim()) { "pc", "desktop", "windows" -> Platform.PC; "tv" -> Platform.TV; else -> Platform.ANDROID }

    private fun coerce(o: JsonObject) = JsonObject(o.mapNotNull { (k, v) ->
        when {
            k in STRING_KEYS -> (v as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { k to JsonPrimitive(it.content) }
            k in LIST_KEYS -> (v as? JsonArray)?.let { a -> k to JsonArray(a.mapNotNull { e -> (e as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { JsonPrimitive(it.content.trim()) } }) }
            else -> k to v
        }
    }.toMap())

    fun sanitizeApp(raw: JsonElement): AppItem? {
        val o = raw as? JsonObject ?: return null
        val hasIdentity = listOf("id", "packageName", "name").any { k ->
            (o[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.isNotBlank() == true
        }
        if (!hasIdentity) return null
        val a = runCatching { json.decodeFromJsonElement(AppItem.serializer(), coerce(o)) }.getOrNull() ?: return null
        val plat = normalizePlatform(a.platform).let { if (it == Platform.ANDROID && a.tags.any { t -> t.lowercase() in PC_TAGS }) Platform.PC else it }
        val cat = canonicalCategory(a.category.trim().ifEmpty { "Utility" })
        val resolvedVer = a.latestVersion.takeIf { it.isNotBlank() && !it.equals("Latest", ignoreCase = true) }
            ?: a.version.takeIf { it.isNotBlank() && !it.equals("Latest", ignoreCase = true) }
            ?: "Latest"
        val resolvedId = a.id.trim().ifEmpty { a.packageName?.trim()?.ifEmpty { null } ?: a.name.trim() }
        if (resolvedId.isBlank()) return null
        return a.copy(
            id = resolvedId, category = cat, platform = plat, tags = a.tags.filter { it.isNotEmpty() },
            icon = sanitizeUrl(a.icon).let { if (it == "#") "" else it }, version = a.version.ifEmpty { resolvedVer }, latestVersion = resolvedVer,
            downloadUrl = sanitizeUrl(a.downloadUrl), screenshots = a.screenshots.map(::sanitizeUrl).filter { it != "#" }, availableVersions = emptyList(),
        )
    }

    // region mirror
    class Release(
        val tag: String,
        val name: String,
        val prerelease: Boolean,
        val date: String,
        val assets: List<Triple<String, String, Long?>>,
        val downloads: Long = 0,
        val channel: String? = null,
        val notes: String? = null,
        val id: Long? = null,
        val assetDates: Map<String, String> = emptyMap(),
        val assetIds: Map<String, Long> = emptyMap(),
    )

    internal fun maxIsoDate(a: String?, b: String?): String {
        val ca = a?.trim().orEmpty(); val cb = b?.trim().orEmpty()
        if (ca.isEmpty()) return cb
        if (cb.isEmpty()) return ca
        return if (parseReleaseEpochMs(cb) > parseReleaseEpochMs(ca)) cb else ca
    }

    private val INSTALLER_EXT = Regex("""\.(?:apk|apks|xapk|apkm)$""", RegexOption.IGNORE_CASE)
    private val NON_INSTALLER_EXT = Regex("""\.(?=[^.]*[a-z])[a-z0-9]{1,8}$""", RegexOption.IGNORE_CASE)

    /** The file-name part of an asset name or URL, without query/fragment, trailing whitespace/encoded spaces, or a GitHub-style trailing `/download`. */
    fun assetLeaf(raw: String): String = raw.substringBefore('?').substringBefore('#').trimEnd('/')
        .let { if (it.lowercase().endsWith("/download")) it.dropLast(9) else it }
        .substringAfterLast('/')
        .let { runCatching { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it) }
        .trim()

    /**
     * True when an asset name or URL is something that can be installed.
     *
     * Repos publish signature and checksum files next to the APK (`app.apk.idsig`, `app.apk.sha256`,
     * `app.apk.sig`). They carry "apk" in the name, so the old `"apk" in name` test kept them, and a
     * 300 B `.sha256` classified as "Universal" ranked ahead of the real splits: the app's download
     * link and its published size became the checksum. Nothing installable is lost here -- an asset
     * with no extension at all (a redirect link) still counts.
     */
    fun isInstallerAsset(raw: String?): Boolean {
        val leaf = assetLeaf(raw.orEmpty())
        if (leaf.isEmpty()) return false
        return INSTALLER_EXT.containsMatchIn(leaf) || !NON_INSTALLER_EXT.containsMatchIn(leaf)
    }

    /** [name] wins when it names a file; a URL is only consulted when the asset has no name. */
    fun isInstallerAsset(name: String?, url: String?): Boolean =
        isInstallerAsset(name?.takeIf { it.isNotBlank() } ?: url)

    fun parseMirror(root: JsonElement?): Map<String, List<Release>> = (root as? JsonObject)?.mapNotNull { (k, v) -> releasesOf(v)?.let { k.lowercase() to it } }?.toMap().orEmpty()

    /** One repo's releases, keeping only APK assets (or ZIP modules when requested by Orbit). */
    private fun releasesOf(v: JsonElement, allowZip: Boolean = false): List<Release>? {
        val arr = when (v) { is JsonArray -> v; is JsonObject -> JsonArray(listOf(v)); else -> return null }
        return arr.mapNotNull { r ->
            val o = r as? JsonObject ?: return@mapNotNull null
            fun s(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val relDate = s("published_at").ifEmpty { s("created_at") }
            val relId = (o["id"] as? JsonPrimitive)?.longOrNull
            var got = 0L
            val assetDates = mutableMapOf<String, String>()
            val assetIds = mutableMapOf<String, Long>()
            val assets = (o["assets"] as? JsonArray).orEmpty().mapNotNull { e ->
                val ao = e as? JsonObject ?: return@mapNotNull null
                val n = (ao["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(); val u = (ao["browser_download_url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val count = (ao["download_count"] as? JsonPrimitive)?.longOrNull ?: 0L
                val ln = n.lowercase()
                val keep = isInstallerAsset(n, u) || (allowZip && (ln.endsWith(".zip") || ".zip" in ln))
                if (!keep) null else {
                    got += count
                    val upd = (ao["updated_at"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val eff = maxIsoDate(relDate, upd)
                    if (eff.isNotEmpty()) { if (u.isNotEmpty()) assetDates[u] = eff; if (n.isNotEmpty()) assetDates[n] = eff }
                    (ao["id"] as? JsonPrimitive)?.longOrNull?.let { aid -> if (u.isNotEmpty()) assetIds[u] = aid; if (n.isNotEmpty()) assetIds[n] = aid }
                    Triple(n, u, (ao["size"] as? JsonPrimitive)?.longOrNull)
                }
            }
            if (assets.isEmpty()) null
            else Release(s("tag_name"), s("name"), (o["prerelease"] as? JsonPrimitive)?.booleanOrNull ?: false, relDate, assets, got,
                notes = s("body").ifEmpty { null }, id = relId, assetDates = assetDates, assetIds = assetIds)
        }
    }

    /** GitHub-shaped releases (GitHub, Codeberg, Forgejo, Gitea) from any API response. */
    fun releasesFrom(v: JsonElement, allowZip: Boolean = false): List<Release> = releasesOf(v, allowZip).orEmpty()

    /** Decodes repo by repo, so only one repo's JSON tree is alive at a time. */
    private object ReleasesSerializer : KSerializer<List<Release>> {
        override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor
        override fun deserialize(decoder: Decoder): List<Release> = releasesOf((decoder as JsonDecoder).decodeJsonElement()).orEmpty()
        override fun serialize(encoder: Encoder, value: List<Release>) = throw UnsupportedOperationException()
    }

    @OptIn(ExperimentalSerializationApi::class)
    fun decodeMirror(input: InputStream): Map<String, List<Release>> =
        json.decodeFromStream(MapSerializer(String.serializer(), ReleasesSerializer), input).entries.filter { it.value.isNotEmpty() }.associate { it.key.lowercase() to it.value }

    /**
     * Every key [processItem] will look up for [app], in the order it tries them.
     * Lets a caller hand `processItem` a map keyed by the plain `owner/repo` the
     * data plane uses for its buckets.
     */
    fun mirrorKeys(app: AppItem): List<String> {
        val key = when {
            !app.githubRepo.isNullOrEmpty() -> "github::github.com::${app.githubRepo.lowercase()}"
            !app.gitlabRepo.isNullOrEmpty() -> "gitlab::${app.gitlabDomain?.ifEmpty { null } ?: "gitlab.com"}::${app.gitlabRepo.lowercase()}"
            !app.codebergRepo.isNullOrEmpty() -> "codeberg::codeberg.org::${app.codebergRepo.lowercase()}"
            else -> null
        }
        val clean = app.repoUrl.orEmpty().replace(REPO_HOST, "").removeSuffix("/").removeSuffix(".git").removeSuffix("/").lowercase()
        return listOfNotNull(
            key?.lowercase(), clean.ifEmpty { null },
            app.githubRepo?.lowercase(), app.gitlabRepo?.lowercase(), app.codebergRepo?.lowercase(),
        ).distinct()
    }

    /**
     * One repository's release history from tier 3 of the data plane.
     *
     * Bucket shape (`docs/DATA_CONTRACT.md` §7 in Orion-Data):
     *   { "owner/repo": { "p": "<asset url prefix>", "r": [ {
     *       "t": tag, "n": name, "p": 0|1, "d": epochSeconds, "b": base override,
     *       "a": [ { "n": file, "s": size, "u": url or "", "c": downloads } ] } ] } }
     *
     * `u` is "" when the URL is exactly `base + n`, so it is rebuilt here. Never
     * rebuild from the file name alone: hosts encode names inconsistently.
     */
    fun releasesFromBucket(repo: String, root: JsonElement?): List<Release> {
        val map = root as? JsonObject ?: return emptyList()
        val bucket = (map[repo] ?: map[repo.lowercase()]) as? JsonObject ?: return emptyList()
        val repoPrefix = (bucket["p"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val entries = bucket["r"] as? JsonArray ?: return emptyList()
        return entries.mapNotNull { entry ->
            val o = entry as? JsonObject ?: return@mapNotNull null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val tag = s("t")
            val stored = s("b")
            val base = when {
                stored.isEmpty() -> if (repoPrefix.isEmpty()) "" else "$repoPrefix$tag/"
                stored.startsWith("http") -> stored
                else -> repoPrefix + stored
            }
            var got = 0L
            val relIso = epochIso(s("d").toLongOrNull())
            val assetDates = mutableMapOf<String, String>()
            val assets = (o["a"] as? JsonArray).orEmpty().mapNotNull { a ->
                val ao = a as? JsonObject ?: return@mapNotNull null
                val n = (ao["n"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val url = ((ao["u"] as? JsonPrimitive)?.contentOrNull.orEmpty()).ifEmpty { base + n }
                val count = (ao["c"] as? JsonPrimitive)?.longOrNull ?: 0L
                if (!isInstallerAsset(n, url)) null
                else {
                    got += count
                    val aIso = epochIso((ao["d"] as? JsonPrimitive)?.longOrNull)
                    val eff = maxIsoDate(relIso, aIso)
                    if (eff.isNotEmpty()) { if (url.isNotEmpty()) assetDates[url] = eff; if (n.isNotEmpty()) assetDates[n] = eff }
                    Triple(n, url, (ao["s"] as? JsonPrimitive)?.longOrNull)
                }
            }
            if (assets.isEmpty()) null
            else Release(tag, s("n").ifEmpty { tag }, s("p") == "1" || s("p").equals("true", ignoreCase = true), relIso, assets, got,
                notes = s("x").ifEmpty { null }, assetDates = assetDates)
        }
    }

    /** Epoch seconds to the ISO-8601 string [processItem] parses. */
    private fun epochIso(seconds: Long?): String =
        if (seconds == null || seconds <= 0) "" else IsoTime.isoFromEpochSeconds(seconds)

    /** A refresh whose mirror failed keeps each app's last known releases instead of marking the whole catalog unavailable, while new and edited apps still come through with their fresh version and size. */
    fun carryVersions(fresh: List<AppItem>, old: List<AppItem>): List<AppItem> {
        val prev = old.filter { it.availableVersions.isNotEmpty() }.associateBy { it.id }
        if (prev.isEmpty()) return fresh
        return fresh.map { a ->
            val p = prev[a.id]?.takeIf { a.availableVersions.isEmpty() } ?: return@map a
            val rawOnly = a.version == "Latest" && a.latestVersion == "Latest" && a.size.isEmpty()
            val unchanged = a.version == p.version && a.latestVersion == p.latestVersion &&
                (a.size.isEmpty() || a.size == "Varies" || a.size == p.size)
            if (!rawOnly && !unchanged) return@map a
            a.copy(
                version = if (rawOnly) p.version else a.version,
                latestVersion = if (rawOnly) p.latestVersion else a.latestVersion,
                downloadUrl = p.downloadUrl,
                variants = p.variants,
                availableVersions = p.availableVersions,
                size = if (a.size.isNotEmpty() && a.size != "Varies") a.size else p.size,
                // Counts come from the mirror tier. A refresh that lost the mirror keeps the last known total
                // instead of wiping the storefront counters until the next good pass.
                downloadCount = p.downloadCount ?: a.downloadCount,
            )
        }
    }

    /**
     * An installed app whose fresh catalog entry carries no releases yet keeps its last known release state (versions, files, size,
     * download count, notes). Everything the catalog describes (icon, name, description, screenshots, links) comes from the fresh
     * entry, so a catalog change reaches an installed app on the next load instead of staying at the cached copy.
     */
    fun keepReleaseState(fresh: AppItem, old: AppItem): AppItem = fresh.copy(
        version = old.version, latestVersion = old.latestVersion, downloadUrl = old.downloadUrl, variants = old.variants,
        availableVersions = old.availableVersions, size = old.size, downloadCount = old.downloadCount, releaseNotes = old.releaseNotes,
        stars = fresh.stars ?: old.stars,
    )

    private fun dateMillis(d: String) = IsoTime.parseMillis(d)
    /**
     * Rank of each architecture label when a release ships several builds. The first one wins, because
     * `processItem` takes the app's download link and size from it -- and the data plane publishes the
     * card's size with the same ranking (`_ARCH_ORDER` in `scripts/orion_data.py`). The two orders have
     * to stay in step or the card's size disagrees with the picker's first entry for a second.
     *
     * x86 splits rank last: no phone ships them, they are emulator builds, and something has to rank
     * above them for the card to describe a real install.
     */
    private val ARCH_ORDER = mapOf("Universal" to 1, "ARM64" to 2, "ARMv8a" to 2, "ARMv7" to 3, "ARMv7a" to 3, "TV" to 4, "x86_64" to 5, "x86" to 6)

    /**
     * Flavor rank within one architecture. Alphabetical asset order used to make `debug` the
     * default download and put fdroid/foss sizes on the card, because d and f sort before r and u.
     * Standard builds win, fdroid/foss flavors follow, debug goes last. Mirrored by `_flavor_rank`
     * in scripts/orion_data.py so the card size and the picker first entry stay the same asset.
     */
    fun flavorRank(name: String): Int {
        val lowered = name.lowercase()
        val tokens = lowered.split(Regex("[^a-z0-9]+")).toSet()
        return when {
            "debug" in tokens -> 3
            tokens.any { it in setOf("fdroid", "foss", "libre") } || "f-droid" in lowered -> 2
            tokens.any { it in setOf("full", "universal", "release", "standard") } -> 0
            else -> 1
        }
    }
    private val PKG_ID_IN_RELEASE = Regex("""(?:^|[^a-z0-9_])([a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*){2,})(?:$|[^a-z0-9_])""")

    /** Scopes multi-app repository releases (e.g. `com.akylas.documentscanner/...` vs `com.akylas.cardwallet/...`)
     *  to [packageName] when releases carry package IDs and at least one matches [packageName]. */
    fun filterByPackage(releases: List<Release>, packageName: String?): List<Release> {
        val pkg = normalizePackageName(packageName)
        if (pkg.isEmpty() || releases.none { pkg in "${it.tag} ${it.name}".lowercase() }) return releases
        return releases.filter { r ->
            val hay = "${r.tag} ${r.name}".lowercase()
            pkg in hay || !PKG_ID_IN_RELEASE.containsMatchIn(hay)
        }
    }

    private fun matchKeyword(kw: String, cands: List<Triple<String, String, Long?>>, r: Release): List<Triple<String, String, Long?>> {
        val uName: (String) -> String = { u -> u.substringBefore('?').substringAfterLast('/').lowercase() }
        val direct = cands.filter { (n, u) -> kw in n.lowercase() || kw in uName(u) }
        if (direct.isNotEmpty()) return direct
        if (kw in r.name.lowercase() || kw in r.tag.lowercase()) return cands
        val words = kw.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size <= 1) return emptyList()
        val rel = "${r.name} ${r.tag}".lowercase()
        return cands.filter { (n, u) -> val hay = "${n.lowercase()} ${uName(u)} $rel"; words.all { it in hay } }
    }

    private val TRAILING_EXT = Regex("""\.(?:apk|apks|xapk|apkm|zip)$""", RegexOption.IGNORE_CASE)
    private val TRAILING_VERSION = Regex("""[-_. ]?v?\d+(?:[._-]\d+)*$""")

    /**
     * The keyword that pins a version (`nextplayer-v0.14.1`) stops matching the day upstream tags the
     * next release, and the app then fails with "No downloadable release link found" although its
     * releases are healthy -- the catalog entry looks broken, not the keyword. Retrying without the
     * pinned version (and without a pinned file extension) heals the entry at read time, without
     * widening the filter for keywords that do match: `youtube` in a 200-APK monorepo still matches
     * only `youtube`.
     */
    private fun matchKeywordRelaxed(kw: String, cands: List<Triple<String, String, Long?>>, r: Release): List<Triple<String, String, Long?>> {
        matchKeyword(kw, cands, r).let { if (it.isNotEmpty()) return it }
        val stem = TRAILING_EXT.replace(kw, "").let { TRAILING_VERSION.replace(it, "") }.trim(' ', '-', '_', '.')
        if (stem.isEmpty() || stem == kw) return emptyList()
        return matchKeyword(stem, cands, r)
    }

    /** Preserves any fresher or stream-specific releases (e.g. cached/live upstream pre-releases) when a shard-only refresh omits them. */
    fun preserveFresherStreams(fresh: AppItem, existing: AppItem?): AppItem {
        if (existing == null || existing.availableVersions.isEmpty()) return fresh
        if (fresh.availableVersions.isEmpty()) return carryVersions(listOf(fresh), listOf(existing)).first()
        var changed = false
        // Whole stream lists are carried: a shard that arrives with no release for a stream inherits the existing
        // history, and a newer fresh list keeps its own instead of being collapsed to one entry per stream, which is
        // what made rollbacks to older stable builds impossible (#338).
        val merged = STREAMS.flatMap { st ->
            val f = fresh.availableVersions.filter { it.type == st }.sortedWith(::compareReleases)
            val e = existing.availableVersions.filter { it.type == st }.sortedWith(::compareReleases)
            when {
                f.isEmpty() && e.isNotEmpty() -> { changed = true; e }
                // A stored release whose tag the fresh list carries again is not newer, it is an earlier reading of the same
                // release: the fresh list re-derived its version and wins. Otherwise a version stored before a parsing fix
                // ("1.27.1" for the tag v1.27.1a.29) ranks above the corrected one ("1.27.1a.29" is a pre-release of 1.27.1)
                // and the stale list is carried forward on every refresh.
                f.isNotEmpty() && e.isNotEmpty() && compareReleases(e.first(), f.first()) < 0 &&
                    f.none { it.tag.isNotBlank() && it.tag == e.first().tag } -> { changed = true; e }
                else -> f
            }
        }
        if (!changed) return fresh
        val def = merged.firstOrNull { it.type == "Stable" } ?: merged.first()
        val v0 = def.variants.firstOrNull()
        return fresh.copy(
            version = def.version,
            latestVersion = def.version,
            downloadUrl = v0?.url?.ifEmpty { null } ?: fresh.downloadUrl,
            variants = def.variants.ifEmpty { fresh.variants },
            availableVersions = merged,
            size = v0?.size?.takeIf { it > 0L }?.let(::formatSize) ?: fresh.size,
        )
    }

    private val MONOREPO_ROLLING_TAG = Regex("""^(?:latest|all|rolling|continuous)$""", RegexOption.IGNORE_CASE)
    private val MONOREPO_ARCH_TOKEN = Regex("""[-_.](?:arm64-v8a|armeabi-v7a|armeabi|arm64|armv8a?|armv7a?|x86_64|x86|x64|amd64|universal|noarch)(?=[-_.])""", RegexOption.IGNORE_CASE)

    private fun decodedAssetName(urlOrName: String): String =
        runCatching { java.net.URLDecoder.decode(urlOrName.substringBefore('?').substringAfterLast('/').replace("+", "%2B"), "UTF-8") }
            .getOrDefault(urlOrName.substringBefore('?').substringAfterLast('/'))
            .lowercase()

    /** Normalizes a rolling monorepo APK filename into `(appStem + version)` so arch variants share a release while separate apps/versions split cleanly. */
    internal fun monorepoAssetGroupKey(fileName: String): String {
        val clean = fileName.trim().lowercase()
            .removeSuffix(".apk").removeSuffix(".apks").removeSuffix(".xapk").removeSuffix(".apkm").removeSuffix(".zip")
        val noArch = MONOREPO_ARCH_TOKEN.replace(clean, "-")
        return noArch.replace(Regex("[-_.]{2,}"), "-").trim('-', '_', '.')
            .ifEmpty { clean }
    }

    /** Splits a rolling monorepo release that carries per-file upload timestamps into per-app/version releases matching Orion-Data shards. */
    internal fun splitMonorepoRelease(r: Release, alwaysSplitWhenMultiGroup: Boolean = false): List<Release> {
        if (r.assetDates.isEmpty() || r.assets.size <= 1) return listOf(r)
        val shouldSplit = alwaysSplitWhenMultiGroup || MONOREPO_ROLLING_TAG.matches(r.tag.trim()) || r.assets.size >= 8
        if (!shouldSplit) return listOf(r)
        val groups = LinkedHashMap<String, MutableList<Triple<String, String, Long?>>>()
        for (asset in r.assets) {
            groups.getOrPut(monorepoAssetGroupKey(asset.first.ifEmpty { decodedAssetName(asset.second) })) { ArrayList() }.add(asset)
        }
        if (groups.size <= 1) return listOf(r)
        return groups.values.mapIndexed { idx, list ->
            val gDates = HashMap<String, String>(list.size * 2)
            val gIds = HashMap<String, Long>(list.size)
            var maxDate = ""
            for ((n, u, _) in list) {
                val eff = r.assetDates[u] ?: r.assetDates[n] ?: r.assetDates[decodedAssetName(u)]
                if (!eff.isNullOrEmpty()) {
                    if (u.isNotEmpty()) gDates[u] = eff
                    if (n.isNotEmpty()) gDates[n] = eff
                    maxDate = maxIsoDate(maxDate, eff)
                }
                val aid = r.assetIds[u] ?: r.assetIds[n]
                if (aid != null && u.isNotEmpty()) gIds[u] = aid
            }
            Release(
                tag = r.tag,
                name = r.name,
                prerelease = r.prerelease,
                date = maxDate.ifEmpty { r.date },
                assets = list,
                downloads = if (idx == 0) r.downloads else 0L,
                channel = r.channel,
                notes = if (idx == 0) r.notes else null,
                id = r.id,
                assetDates = gDates,
                assetIds = gIds,
            )
        }
    }

    /** Merges two release lists (e.g. live upstream + cached shard), keeping [primary] entries on matching tags while enriching sizes/per-file dates from [secondary] so rolling monorepo rebuilds never lose timestamps. */
    fun mergeReleases(primary: List<Release>, secondary: List<Release>): List<Release> {
        if (primary.isEmpty()) return secondary
        if (secondary.isEmpty()) return primary
        val secByTag = HashMap<String, MutableList<Release>>()
        for (s in secondary) {
            val k = s.tag.trim().lowercase()
            if (k.isNotEmpty()) secByTag.getOrPut(k) { ArrayList() }.add(s)
        }
        val out = ArrayList<Release>(primary.size + secondary.size)
        val seenTags = HashSet<String>(primary.size)
        for (p in primary) {
            val k = p.tag.trim().lowercase()
            if (k.isNotEmpty()) seenTags += k
            val secList = if (k.isNotEmpty()) secByTag[k].orEmpty() else emptyList()
            if (secList.isEmpty()) {
                out += p
                continue
            }
            val secByUrl = HashMap<String, Triple<Long?, String, Long?>>()
            val secByName = HashMap<String, Triple<Long?, String, Long?>>()
            val secExtras = ArrayList<Triple<Triple<String, String, Long?>, String, Long?>>()
            for (sr in secList) {
                for (a in sr.assets) {
                    val (sn, su, ss) = a
                    val effDate = maxIsoDate(sr.date, sr.assetDates[su] ?: sr.assetDates[sn])
                    val aid = sr.assetIds[su] ?: sr.assetIds[sn]
                    val meta = Triple(ss, effDate, aid)
                    if (su.isNotEmpty()) {
                        secByUrl[su] = meta
                        secByName[decodedAssetName(su)] = meta
                    }
                    if (sn.isNotEmpty()) secByName[sn.lowercase()] = meta
                    secExtras += Triple(a, effDate, aid)
                }
            }
            val mergedDates = HashMap<String, String>(p.assetDates)
            val mergedIds = HashMap<String, Long>(p.assetIds)
            val seenAssetUrls = HashSet<String>(p.assets.size)
            val seenAssetNames = HashSet<String>(p.assets.size)
            val enrichedAssets = p.assets.map { (n, u, s) ->
                if (u.isNotEmpty()) seenAssetUrls += u
                if (n.isNotEmpty()) seenAssetNames += n.lowercase()
                val dec = if (u.isNotEmpty()) decodedAssetName(u) else n.lowercase()
                seenAssetNames += dec
                val meta = secByUrl[u] ?: secByName[n.lowercase()] ?: secByName[dec]
                val nextSize = s ?: meta?.first?.takeIf { it > 0L }
                val pOwnDate = p.assetDates[u] ?: p.assetDates[n]
                val bestDate = maxIsoDate(pOwnDate, meta?.second)
                if (bestDate.isNotEmpty()) {
                    if (u.isNotEmpty()) mergedDates[u] = bestDate
                    if (n.isNotEmpty()) mergedDates[n] = bestDate
                }
                val bestId = p.assetIds[u] ?: meta?.third
                if (bestId != null && u.isNotEmpty()) mergedIds[u] = bestId
                Triple(n, u, nextSize)
            }.toMutableList()

            // Recover assets omitted if an upstream GraphQL query truncated a huge multi-app release (e.g. >50 assets)
            if (p.assets.size >= 20) {
                for ((extraAsset, effDate, aid) in secExtras) {
                    val (en, eu, _) = extraAsset
                    val dec = if (eu.isNotEmpty()) decodedAssetName(eu) else en.lowercase()
                    if ((eu.isEmpty() || eu !in seenAssetUrls) && en.lowercase() !in seenAssetNames && dec !in seenAssetNames) {
                        enrichedAssets += extraAsset
                        if (eu.isNotEmpty()) seenAssetUrls += eu
                        seenAssetNames += en.lowercase()
                        seenAssetNames += dec
                        if (effDate.isNotEmpty()) {
                            if (eu.isNotEmpty()) mergedDates[eu] = effDate
                            if (en.isNotEmpty()) mergedDates[en] = effDate
                        }
                        if (aid != null && eu.isNotEmpty()) mergedIds[eu] = aid
                    }
                }
            }

            val enrichedDate = if (mergedDates.isEmpty() && secList.size == 1) {
                maxIsoDate(p.date, secList[0].date)
            } else {
                p.date
            }
            val enriched = Release(
                tag = p.tag,
                name = p.name,
                prerelease = p.prerelease,
                date = enrichedDate,
                assets = enrichedAssets,
                downloads = maxOf(p.downloads, secList.maxOfOrNull { it.downloads } ?: 0L),
                channel = p.channel,
                notes = p.notes ?: secList.firstNotNullOfOrNull { it.notes },
                id = p.id ?: secList.firstNotNullOfOrNull { it.id },
                assetDates = mergedDates,
                assetIds = mergedIds,
            )
            out += splitMonorepoRelease(enriched, alwaysSplitWhenMultiGroup = secList.size > 1)
        }
        for (s in secondary) {
            val k = s.tag.trim().lowercase()
            if (k.isEmpty() || k !in seenTags) out += s
        }
        return out
    }

    /** Words of an app name that contain "tv" and are longer than "TV" itself ("OwnTV Mobile" gives "OwnTV"). A file name carries them as
     *  part of the product name, so they must not be read as a TV build marker. */
    fun productTvWords(name: String): String =
        name.split(Regex("[^A-Za-z0-9]+")).filter { it.length > 2 && it.contains("tv", ignoreCase = true) }.joinToString(" ")

    /** False when [releases] holds nothing for [app]. The catalog keeps a limited number of releases per repository, so in a
     *  repository shared by many apps (community-builds) most of them are missing from it although the host still serves them. */
    fun listsApp(app: AppItem, releases: List<Release>): Boolean {
        if (releases.isEmpty()) return false
        val bare = app.copy(availableVersions = emptyList())
        return processItem(bare, mirrorKeys(app).associateWith { releases }).availableVersions.isNotEmpty()
    }

    fun processItem(app: AppItem, mirror: Map<String, List<Release>>): AppItem {
        val url = app.repoUrl.orEmpty()
        val gh = !app.githubRepo.isNullOrEmpty() || "github.com" in url
        val gl = !app.gitlabRepo.isNullOrEmpty() || "gitlab" in url
        val cb = !app.codebergRepo.isNullOrEmpty() || "codeberg.org" in url
        if (!gh && !gl && !cb) return app
        val releases = filterByPackage(mirrorKeys(app).firstNotNullOfOrNull { mirror[it] } ?: return app, app.packageName)
        val kw = app.releaseKeyword?.lowercase()?.trim()?.ifEmpty { null }
        val now = IsoTime.nowIso()
        val product = if (app.platform == Platform.TV) "" else productTvWords(app.name)
        val versions = releases.mapNotNull { r ->
            val cands = r.assets.filter { (n, u) -> isInstallerAsset(n, u) }
            val assets = if (kw == null) cands else matchKeywordRelaxed(kw, cands, r)
            if (assets.isEmpty()) return@mapNotNull null
            val stream = r.channel ?: detectStream(streamFile(assets), r.tag, r.prerelease, r.name, flagAuthoritative = true)
            val tagV = r.tag.takeIf { it.lowercase() !in setOf("latest", "all") }?.let(::extractVersion)
            val fileV = extractVersion(assets[0].first)
            // A usable tag version (2+ numeric parts) outranks the asset filename: a misnamed file
            // (WeatherMaster.v5.6.0.apk shipped in the v3.6.0 release) or a build-number suffix
            // (TwoFas-6.1.0-41.apk) must not manufacture a version the release itself does not carry.
            // Repos whose tags carry no usable version still fall back to the filename.
            val tagParts = tagV?.split('.', '_') ?: emptyList()
            val tagWins = tagParts.size >= 2 && (tagParts.all { p -> p.isNotEmpty() && p.all { ch -> ch.isDigit() } } || ATTACHED_PRE_VERSION.matches(tagV.orEmpty()))
            val ver = (if (tagWins) tagV else null) ?: fileV ?: tagV ?: extractVersion(r.name) ?: r.date.ifEmpty { now }.substringBefore('T')
            val variants = assets.map { (n, u, s) ->
                val vDate = maxIsoDate(r.date, r.assetDates[u] ?: r.assetDates[n])
                AppVariant(determineArch(n, product), u, s, n, date = vDate, id = r.assetIds[u] ?: r.assetIds[n], product = product)
            }.sortedWith(compareBy({ ARCH_ORDER[it.arch] ?: 6 }, { flavorRank(it.name) }, { if (X86_NAME.containsMatchIn(it.name) || X64_NAME.containsMatchIn(it.name)) 1 else 0 }))
            // Preserve valid secondary APKs filtered out by releaseKeyword on single-app repos so users can still inspect/install them manually;
            // multi-app monorepos (e.g. ReVanced/Morphe batch releases) are excluded so unrelated apps do not leak into the sheet.
            val secondary = if (kw != null && cands.size in (assets.size + 1)..24 && !isPatchedBuildApp(app)) {
                val primaryUrls = assets.mapTo(HashSet()) { it.second }
                cands.filter { it.second !in primaryUrls && isInstallerAsset(it.first, it.second) }
                    .map { (n, u, s) ->
                        val vDate = maxIsoDate(r.date, r.assetDates[u] ?: r.assetDates[n])
                        AppVariant(determineArch(n, product), u, s, n, date = vDate, id = r.assetIds[u] ?: r.assetIds[n], product = product)
                    }.sortedWith(compareBy({ ARCH_ORDER[it.arch] ?: 6 }, { flavorRank(it.name) }, { if (X86_NAME.containsMatchIn(it.name) || X64_NAME.containsMatchIn(it.name)) 1 else 0 }))
            } else emptyList()
            val optDate = variants.fold(r.date) { acc, v -> maxIsoDate(acc, v.date) }
            VersionOption(stream, ver, optDate, variants, r.tag, notes = r.notes?.let(::cleanNotes)?.let(::clipNotes).orEmpty(), id = r.id, secondaryVariants = secondary)
        }
        if (versions.isEmpty()) return app
        val latest = STREAMS.mapNotNull { st ->
            val inStream = versions.filter { it.type == st }
            inStream.filterNot(::isSyntheticDateFallback).ifEmpty { inStream }
                .sortedWith(::compareReleases)
                .firstOrNull()
        }
        val def = latest.firstOrNull { it.type == "Stable" } ?: latest.first()
        val v0 = def.variants.firstOrNull()
        val counted = releases.sumOf { it.downloads }.takeIf { it > 0 }
        // The newest release's notes travel with the data, so the detail sheet no longer depends on a
        // rate-limited per-app API call to fill "What's new". They belong to the release the page actually shows: when that
        // release came without notes the page fetches them itself, rather than borrowing an older release's text.
        val shownRelease = releases.firstOrNull { def.id != null && it.id == def.id } ?: releases.firstOrNull { def.tag.isNotBlank() && it.tag == def.tag }
        val notes = if (shownRelease != null) shownRelease.notes?.takeIf { n -> n.isNotBlank() }
            else releases.firstNotNullOfOrNull { it.notes?.takeIf { n -> n.isNotBlank() } } ?: app.releaseNotes
        return app.copy(version = def.version, latestVersion = def.version, downloadUrl = v0?.url?.ifEmpty { null } ?: "#", variants = def.variants,
            availableVersions = versions.sortedWith(::compareReleases), size = v0?.size?.takeIf { it > 0L }?.let(::formatSize) ?: app.size, downloadCount = counted ?: app.downloadCount,
            releaseNotes = notes)
    }
    // endregion

    private val GH_REPO = Regex("github\\.com/([^/\\s]+/[^/\\s#?]+)", RegexOption.IGNORE_CASE)
    fun githubKey(a: AppItem): String? = (a.githubRepo?.takeIf { it.isNotBlank() }?.removePrefix("https://github.com/") ?: a.repoUrl?.let { GH_REPO.find(it)?.groupValues?.get(1) })
        ?.removeSuffix("/")?.removeSuffix(".git")?.trim('/')?.lowercase()?.takeIf { '/' in it }

    /** Stars from [stars]; when that file could not be fetched, each app keeps the count it had. */
    fun withStars(apps: List<AppItem>, stars: Map<String, Int>?, old: List<AppItem>): List<AppItem> {
        val prev = if (stars == null) old.filter { it.stars != null }.associate { it.id to it.stars } else emptyMap()
        if (stars.isNullOrEmpty() && prev.isEmpty()) return apps
        return apps.map { a -> a.copy(stars = if (stars != null) githubKey(a)?.let(stars::get) else prev[a.id]) }
    }

    /** Returns true when a catalog payload is missing/empty and should not replace an already-populated store. */
    fun shouldKeepExistingCatalog(raw: JsonElement?, existingCount: Int): Boolean =
        existingCount > 0 && (raw !is JsonArray || raw.isEmpty())

    fun process(rawApps: JsonElement?, mirror: Map<String, List<Release>>): List<AppItem> =
        (rawApps as? JsonArray).orEmpty().mapNotNull(::sanitizeApp).map { processItem(it, mirror) }

    fun search(q: String, category: String, sort: SortOption, apps: List<AppItem>): List<AppItem> {
        val t = q.trim()
        // Every word has to appear somewhere in the app, in any order: "bluetooth battery" used to be searched as one phrase, so it found
        // nothing unless the description had those two words side by side.
        val words = t.split(Regex("\\s+")).filter { it.isNotEmpty() }
        var out = if (t.isEmpty()) apps else apps.mapNotNull { a ->
            if (!words.all { w -> a.name.contains(w, true) || a.author.contains(w, true) || a.description.contains(w, true) || a.id.contains(w, true) }) return@mapNotNull null
            val inName = a.name.contains(t, ignoreCase = true)
            // The whole phrase scores as before, so an exact match still comes first; the words add a little when the query has several
            val s = (if (inName) 10 else 0) +
                (if (inName && a.name.startsWith(t, ignoreCase = true)) 5 else 0) +
                (if (a.author.contains(t, ignoreCase = true)) 5 else 0) +
                (if (a.description.contains(t, ignoreCase = true)) 1 else 0) +
                (if (a.id.contains(t, ignoreCase = true)) 2 else 0) +
                (if (words.size > 1) words.sumOf { w ->
                    (if (a.name.contains(w, true)) 3 else 0) + (if (a.author.contains(w, true)) 2 else 0) +
                        (if (a.id.contains(w, true)) 1 else 0) + (if (a.description.contains(w, true)) 1 else 0)
                } else 0)
            a to s
        }.sortedByDescending { it.second }.map { it.first }
        if (category != "All") out = out.filter(categoryFilter(category))
        return when (sort) {
            SortOption.NAME_ASC -> out.sortedWith { a, b -> collator.compare(a.name, b.name) }
            SortOption.MOST_STARRED -> out.sortedWith(compareByDescending<AppItem> { it.stars ?: -1 }.thenByDescending { it.downloadCount ?: -1L }.thenComparator { a, b -> collator.compare(a.name, b.name) })
            SortOption.MOST_DOWNLOADED -> out.sortedWith(compareByDescending<AppItem> { it.downloadCount ?: -1L }.thenByDescending { it.stars ?: -1 }.thenComparator { a, b -> collator.compare(a.name, b.name) })
            SortOption.RECENTLY_UPDATED -> out.sortedWith(compareByDescending<AppItem> { a -> a.availableVersions.maxOfOrNull { it.date.take(10) }.orEmpty() }.thenByDescending { it.stars ?: -1 }.thenComparator { a, b -> collator.compare(a.name, b.name) })
            SortOption.NEWEST -> if (t.isEmpty()) out.reversed() else out
            else -> out
        }
    }

    // region storefront
    fun dailySeed() = IsoTime.dailySeed()

    fun <T> shuffle(list: List<T>, seed: Int): List<T> {
        var a = seed
        fun rng(): Double { a += 0x6D2B79F5; var t = a; t = (t xor (t ushr 15)) * (t or 1); t = t xor (t + (t xor (t ushr 7)) * (t or 61)); return ((t xor (t ushr 14)).toLong() and 0xffffffffL) / 4294967296.0 }
        val r = list.toMutableList()
        for (i in r.size - 1 downTo 1) { val j = floor(rng() * (i + 1)).toInt(); val tmp = r[i]; r[i] = r[j]; r[j] = tmp }
        return r
    }

    fun monogram(title: String): String {
        val w = title.split(Regex("\\s+")).map { it.replace(Regex("[^A-Za-z0-9]"), "") }.filter { it.isNotEmpty() }
        return when (w.size) { 0 -> "B"; 1 -> w[0].take(1).uppercase(); else -> (w[0].take(1) + w[1].take(1)).uppercase() }
    }

    private fun anim(a: String?) = if (a in setOf("snowfall", "confetti", "spark", "none")) a!! else "snowfall"
    private fun resolve(ids: List<String>?, map: Map<String, AppItem>) = ids.orEmpty().distinct().mapNotNull(map::get)
    private fun forPlatform(m: ModuleConfig, p: String) = (m.platform ?: "all").lowercase().let { it == "all" || it == p.lowercase() }

    private val MODULE_TEXT_RES = mapOf(
        "browse by category" to R.string.relay_browse_by_category,
        "swipe the cards, then tap one to show only matching apps" to R.string.relay_browse_by_category_sub,
        "curated spotlight" to R.string.relay_curated_spotlight,
        "a quick 6-app mix you should not miss" to R.string.relay_curated_spotlight_sub,
        "recommended app bundles" to R.string.vm_recommended_app_bundles,
        "install in packs for faster setup" to R.string.store_install_in_packs_sub,
        "curated picks for your platform" to R.string.vm_curated_picks_for_your_platform,
        "daily driver kit" to R.string.store_bundle_daily_title,
        "core apps for your everyday workflow" to R.string.store_bundle_daily_desc,
        "starter" to R.string.store_bundle_badge_starter,
        "media escape" to R.string.store_bundle_media_title,
        "watch, listen, and unwind quickly" to R.string.store_bundle_media_desc,
        "popular" to R.string.store_bundle_badge_popular,
        "power user stack" to R.string.store_bundle_power_title,
        "advanced tools for people who build and tweak" to R.string.store_bundle_power_desc,
        "pro" to R.string.store_bundle_badge_pro,
        "recommended apps" to R.string.store_recommended_apps,
        "hand-picked apps that work great together" to R.string.store_recommended_pack_desc,
        "hot" to R.string.store_badge_hot,
        "fresh" to R.string.store_badge_fresh,
        "classic" to R.string.store_badge_classic,
    )

    private fun tr(ctx: Context?, text: String): String =
        if (ctx == null || text.isBlank()) text else MODULE_TEXT_RES[text.trim().lowercase()]?.let { ctx.getString(it) } ?: text

    private fun trOrNull(ctx: Context?, text: String?): String? = text?.let { tr(ctx, it) }

    private fun defaultModules(apps: List<AppItem>, seed: Int, ctx: Context?): List<ModuleConfig> {
        val s = shuffle(apps, seed + 17).map { it.id }
        return listOf(
            ModuleConfig("default_category_cards", "category_cards", ctx?.getString(R.string.relay_browse_by_category) ?: "Browse by Category",
                ctx?.getString(R.string.relay_browse_by_category_sub) ?: "Swipe the cards, then tap one to show only matching apps", insertAfterCategory = 0.0, animation = "confetti"),
            ModuleConfig("default_curved_showcase", "curved_apps", ctx?.getString(R.string.relay_curated_spotlight) ?: "Curated Spotlight",
                ctx?.getString(R.string.relay_curated_spotlight_sub) ?: "A quick 6-app mix you should not miss", insertAfterCategory = 2.0, animation = "snowfall", appIds = s.take(6)),
            ModuleConfig("default_recommended_bundles", "recommendation_bundles", ctx?.getString(R.string.vm_recommended_app_bundles) ?: "Recommended App Bundles",
                ctx?.getString(R.string.store_install_in_packs_sub) ?: "Install in packs for faster setup", insertAfterCategory = 4.0, animation = "spark", bundles = listOf(
                ModuleBundleConfig("default_bundle_daily", ctx?.getString(R.string.store_bundle_daily_title) ?: "Daily Driver Kit", ctx?.getString(R.string.store_bundle_daily_desc) ?: "Core apps for your everyday workflow", s.subList(0, minOf(3, s.size)), badge = ctx?.getString(R.string.store_bundle_badge_starter) ?: "Starter", icon = "fa-bolt"),
                ModuleBundleConfig("default_bundle_media", ctx?.getString(R.string.store_bundle_media_title) ?: "Media Escape", ctx?.getString(R.string.store_bundle_media_desc) ?: "Watch, listen, and unwind quickly", s.slice(minOf(3, s.size) until minOf(6, s.size)), badge = ctx?.getString(R.string.store_bundle_badge_popular) ?: "Popular", icon = "fa-photo-film"),
                ModuleBundleConfig("default_bundle_power", ctx?.getString(R.string.store_bundle_power_title) ?: "Power User Stack", ctx?.getString(R.string.store_bundle_power_desc) ?: "Advanced tools for people who build and tweak", s.slice(minOf(6, s.size) until minOf(9, s.size)), badge = ctx?.getString(R.string.store_bundle_badge_pro) ?: "Pro", icon = "fa-terminal"),
            )),
        )
    }

    private fun interlude(m: ModuleConfig, index: Int, apps: List<AppItem>, map: Map<String, AppItem>, seed: Int, ctx: Context?): Pair<Int, StoreCollection>? {
        val ins = maxOf(0, floor(m.insertAfterCategory ?: (2.0 + index * 2)).toInt()); val an = anim(m.animation)
        val mTitle = tr(ctx, m.title); val mSub = trOrNull(ctx, m.subtitle)
        return when (m.type) {
            "category_cards" -> homepageCategoryCards(resolve(m.appIds, map).ifEmpty { apps }).takeIf { it.isNotEmpty() }
                ?.let { ins to StoreCollection(m.id, mTitle, CollectionType.CATEGORY_CARDS, mSub, animation = an, categoryCards = it) }
            "curved_apps" -> {
                val sel = resolve(m.appIds, map).toMutableList(); val taken = sel.map { it.id }.toMutableSet()
                for (a in shuffle(apps, seed + index + 41)) { if (sel.size >= 6) break; if (taken.add(a.id)) sel += a }
                sel.takeIf { it.isNotEmpty() }?.let { ins to StoreCollection(m.id, mTitle, CollectionType.BUNDLE, mSub, animation = an, apps = it.take(6)) }
            }
            "recommendation_bundles" -> {
                val b = m.bundles.orEmpty().mapIndexedNotNull { i, c ->
                    val ap = resolve(c.appIds, map).ifEmpty { return@mapIndexedNotNull null }
                    val rawTitle = c.title.ifEmpty { ctx?.getString(R.string.store_bundle_num, i + 1) ?: "Bundle ${i + 1}" }
                    val title = tr(ctx, rawTitle)
                    val desc = c.description?.ifEmpty { null }?.let { tr(ctx, it) } ?: ctx?.getString(R.string.store_recommended_apps) ?: "Recommended apps"
                    BundleItem(c.id.ifEmpty { "${m.id}-bundle-$i" }, title, desc, c.appIds, ap, c.color, trOrNull(ctx, c.badge), c.icon, c.monogram?.ifEmpty { null } ?: monogram(rawTitle))
                }.ifEmpty {
                    val src = resolve(m.appIds, map).ifEmpty { shuffle(apps, seed + index + 67).take(9) }
                    val badges = listOf(ctx?.getString(R.string.store_badge_hot) ?: "Hot", ctx?.getString(R.string.store_badge_fresh) ?: "Fresh", ctx?.getString(R.string.store_badge_classic) ?: "Classic")
                    (0..2).mapNotNull { i ->
                        val ch = src.drop(i * 3).take(3).takeIf { it.size >= 2 } ?: return@mapNotNull null
                        val packTitle = ctx?.getString(R.string.store_recommended_pack_num, i + 1) ?: "Recommended Pack ${i + 1}"
                        val packDesc = ctx?.getString(R.string.store_recommended_pack_desc) ?: "Hand-picked apps that work great together"
                        BundleItem("${m.id}-bundle-$i", packTitle, packDesc, ch.map { it.id }, ch, null,
                            badges[i], listOf("fa-wand-magic-sparkles", "fa-headphones", "fa-rocket")[i], monogram("Recommended Pack ${i + 1}"))
                    }
                }
                b.takeIf { it.isNotEmpty() }?.let { ins to StoreCollection(m.id, mTitle, CollectionType.RECOMMENDATION_BUNDLES, mSub, animation = an, bundles = it) }
            }
            else -> null
        }
    }

    fun storefront(all: List<AppItem>, platform: String, modules: List<ModuleConfig> = emptyList(), seed: Int = dailySeed(), ctx: Context? = null): List<StoreCollection> {
        val apps = all.filter { it.platform.equals(platform, true) }
        if (apps.isEmpty()) return emptyList()
        val map = apps.associateBy { it.id }
        val byCat = LinkedHashMap<String, MutableList<AppItem>>(); val byTag = LinkedHashMap<String, MutableList<AppItem>>()
        apps.forEach { a -> val c = canonicalCategory(a.category); if (c != "All") byCat.getOrPut(c) { mutableListOf() } += a; a.tags.forEach { byTag.getOrPut(it) { mutableListOf() } += a } }
        val out = mutableListOf(
            StoreCollection("hero_daily", ctx?.getString(R.string.relay_featured_today) ?: "Featured Today", CollectionType.HERO, apps = shuffle(apps, seed).take(5)),
            StoreCollection("recommended_daily", ctx?.getString(R.string.relay_recommended_for_you) ?: "Recommended For You", CollectionType.SWIMLANE, apps = shuffle(apps, seed + 1).take(10)),
            StoreCollection("new_updated", ctx?.getString(R.string.store_new_updated) ?: "New & Updated", CollectionType.SWIMLANE, apps = apps.reversed().take(12), totalAppCount = minOf(apps.size, 18)),
        )
        val rows = byCat.filter { it.value.size >= 3 }.map { (c, l) ->
            val catTitle = localizedCategory(ctx, c)
            StoreCollection("cat_${c.lowercase()}", ctx?.getString(R.string.relay_top_in_category, catTitle) ?: "Top in $c", CollectionType.SWIMLANE, filter = c, apps = l.take(12))
        }
        var active = modules.filter { forPlatform(it, platform) && it.type != "update_pills" }.ifEmpty { defaultModules(apps, seed, ctx) }
        if (active.none { it.type == "category_cards" }) active = listOf(ModuleConfig("default_category_cards_${platform.lowercase()}", "category_cards",
            ctx?.getString(R.string.relay_browse_by_category) ?: "Browse by Category",
            ctx?.getString(R.string.relay_browse_by_category_sub) ?: "Swipe the cards, then tap one to show only matching apps", insertAfterCategory = 0.0, animation = "confetti")) + active
        val inter = active.filter { forPlatform(it, platform) }.mapIndexedNotNull { i, m -> interlude(m, i, apps, map, seed, ctx) }.sortedBy { it.first }
        var ii = 0
        while (ii < inter.size && inter[ii].first <= 0) out += inter[ii++].second
        rows.forEachIndexed { n, r -> out += r; while (ii < inter.size && n + 1 >= inter[ii].first) out += inter[ii++].second }
        while (ii < inter.size) out += inter[ii++].second
        // Most and least starred, three category rows after the bundles (or the end of the rows when there are none)
        val starred = apps.filter { (it.stars ?: 0) > 0 }.sortedByDescending { it.stars }
        if (starred.size >= 12) {
            val b = out.indexOfFirst { it.type == CollectionType.RECOMMENDATION_BUNDLES }
            var at = if (b < 0) out.size else b + 1; var cats = 0
            while (at < out.size && cats < 3) { if (out[at].id.startsWith("cat_")) cats++; at++ }
            val top = starred.take(12); val topIds = top.map { it.id }.toSet()
            out.addAll(at, listOfNotNull(
                StoreCollection("most_popular", ctx?.getString(R.string.relay_most_popular) ?: "Most popular", CollectionType.RANKED, ctx?.getString(R.string.relay_most_starred_github) ?: "The most starred on GitHub", apps = top),
                starred.asReversed().filter { it.id !in topIds }.take(12).takeIf { it.size >= 6 }
                    ?.let { StoreCollection("hidden_gems", ctx?.getString(R.string.relay_hidden_gems) ?: "Hidden gems", CollectionType.RANKED, ctx?.getString(R.string.relay_hidden_gems_sub) ?: "Fewest stars, worth a look", apps = it) },
            ))
        }
        shuffle(byTag.keys.toList(), seed + 2).take(2).forEach { t -> byTag.getValue(t).takeIf { it.size >= 3 }?.let {
            val tagTitle = localizedCategory(ctx, t)
            out += StoreCollection("tag_${t.lowercase()}", ctx?.getString(R.string.store_curated_tag, tagTitle) ?: "Curated: $t", CollectionType.SWIMLANE, filter = t, apps = it.take(12))
        } }
        return out
    }
    // endregion

    fun parseConfig(text: String): StoreConfig = json.decodeFromString(StoreConfig.serializer(), text)
    fun parseRoot(text: String): JsonElement = json.parseToJsonElement(text)
    fun str(e: JsonElement?) = runCatching { e?.jsonPrimitive?.contentOrNull }.getOrNull()
}
