package com.orion.store.data

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Everything Orion can learn about an app from its repo: name, description, package, author, topics, icon and screenshots.
 *  Shared by app submissions and Orbit. [reached] is false when the host could not be read at all, so a typo'd link and a
 *  repo that simply has no Android package can be told apart. */
data class Detected(val name: String?, val description: String?, val packageName: String?, val author: String?, val topics: List<String> = emptyList(),
    val icon: String? = null, val shots: List<String> = emptyList(), val releaseHint: String? = null, val reached: Boolean = true,
    /** The host answered 403/429: it is throttling this address, not rejecting the link. Worth its own message. */
    val blocked: Boolean = false)

// Both the literal form (`applicationId "com.app.id"`) and the variable form (`applicationId = SOME_ID`), which many repos
// use; the value is then resolved against what their scripts and gradle.properties declare. The value is captured up to a
// quote or whitespace so the pattern itself needs no brace characters: Android's ICU regex engine rejects a bare `}`.
private val APPLICATION_ID_EXPR = Regex("""applicationId(?!Suffix)\b\s*(?:=)?\s*["']?([^\s"']+)""")
private val NAMESPACE_EXPR = Regex("""namespace\b\s*(?:=)?\s*["']?([^\s"']+)""")
private val EXT_PROP_RE = Regex("""(?:ext\.|val\s+|var\s+)?([a-zA-Z_][a-zA-Z0-9_]*)\s*=\s*["']([^"'\n]+)["']""")
private val EXTRA_PROP_RE = Regex("""extra\[["']([a-zA-Z_][a-zA-Z0-9_]*)["']]\s*=\s*["']([^"'\n]+)["']""")
// Android compiles regex with ICU, which rejects a bare `}` (desktop java.util.regex tolerates it). Escaping both braces
// is required: an unescaped one here threw PatternSyntaxException from this file's initialiser, which reached the screen
// as "could not auto-detect repo metadata" on every device.
private val VAR_INTERP_RE = Regex("""\$\{([a-zA-Z0-9_.]+)\}|\$([a-zA-Z_][a-zA-Z0-9_]*)""")
private val FLAVOR_SECTION_RE = Regex("""\b(?:productFlavors|flavorDimensions|buildTypes)\b""")
private val VALID_PKG_ID_RE = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$""")
private val PRIMARY_MODULE_NAME = Regex("""(?:^|[/-])(?:app|mobile|core|android|client|phone|launcher)(?:$|[/-])""", RegexOption.IGNORE_CASE)
private val TV_WORD = Regex("""(^|[^a-z])(androidtv|tv)([^a-z]|$)""")
private class ModulePick(val pkg: String, val dir: String, val rank: Int)
private val CAMEL_TV = Regex("""[a-z]T[Vv](?![a-zA-Z])""")
private val XML_COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
private val MODULE_FILES = listOf("build.gradle.kts", "build.gradle")

/** Extracts `key=value` string entries from a Gradle properties file. */
internal fun parseGradleProperties(raw: String): Map<String, String> = buildMap {
    raw.lineSequence().forEach { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) return@forEach
        val sep = trimmed.indexOfFirst { it == '=' || it == ':' }
        if (sep > 0) {
            val k = trimmed.substring(0, sep).trim()
            val v = trimmed.substring(sep + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) put(k, v)
        }
    }
}

private fun resolveGradleIdentifier(gradleText: String, pattern: Regex, rootProps: Map<String, String>): String? {
    val localProps = HashMap<String, String>(rootProps)
    EXT_PROP_RE.findAll(gradleText).forEach { localProps[it.groupValues[1]] = it.groupValues[2] }
    EXTRA_PROP_RE.findAll(gradleText).forEach { localProps[it.groupValues[1]] = it.groupValues[2] }

    fun expand(expr: String): String? {
        var cur = expr.trim()
        repeat(4) {
            if (VALID_PKG_ID_RE.matches(cur)) return cur
            // A bare identifier (`namespace = SOME_ID`) is a reference to a value declared elsewhere.
            val next = if ('$' in cur) {
                var missing = false
                VAR_INTERP_RE.replace(cur) { m ->
                    val rawKey = m.groupValues[1].ifEmpty { m.groupValues[2] }
                    val shortKey = rawKey.substringAfterLast('.')
                    localProps[rawKey] ?: localProps[shortKey] ?: run { missing = true; m.value }
                }.takeIf { !missing }
            } else localProps[cur]
            if (next == null || next == cur) return null
            cur = next.trim()
        }
        return cur.takeIf { VALID_PKG_ID_RE.matches(it) }
    }

    val allMatches = pattern.findAll(gradleText).toList()
    if (allMatches.isEmpty()) return null
    val flavorBoundary = FLAVOR_SECTION_RE.find(gradleText)?.range?.first ?: Int.MAX_VALUE
    val (primary, secondary) = allMatches.partition { it.range.first < flavorBoundary }
    return (primary + secondary).firstNotNullOfOrNull { expand(it.groupValues[1]) }
}

/** Resolves the primary Android `applicationId` from a Gradle build script, keeping `defaultConfig` ahead of secondary product flavors. */
internal fun resolveGradleApplicationId(gradleText: String, rootProps: Map<String, String> = emptyMap()): String? =
    resolveGradleIdentifier(gradleText, APPLICATION_ID_EXPR, rootProps)

internal fun resolveGradleNamespace(gradleText: String, rootProps: Map<String, String> = emptyMap()): String? =
    resolveGradleIdentifier(gradleText, NAMESPACE_EXPR, rootProps)

internal fun stripXmlComments(xml: String): String = xml.replace(XML_COMMENT, "")

internal fun moduleRank(manifest: String, preferTv: Boolean): Int {
    val tvLauncher = "LEANBACK_LAUNCHER" in manifest
    val launcher = "category.LAUNCHER" in manifest
    val leanback = "leanback" in manifest.lowercase()
    return when {
        !tvLauncher && !launcher -> 3
        preferTv -> if (tvLauncher) 0 else if (leanback) 1 else 2
        else -> if (!tvLauncher) 0 else 1
    }
}

internal fun tvKeywordFromAssetNames(names: List<String>): String? = names
    .filter { it.lowercase().endsWith(".apk") }
    .firstNotNullOfOrNull { n -> TV_WORD.find(n.lowercase())?.groupValues?.get(2) ?: "tv".takeIf { CAMEL_TV.containsMatchIn(n) } }

/** The repo's file list in one call (GitHub and Codeberg), for projects whose manifest is not at a well known path. Null when the host refuses or the list is cut short. */
private suspend fun repoFiles(src: RepoSource, branch: String, h: Map<String, String>): List<String>? = runCatching {
    val api = if (src.provider == "github") "https://api.github.com/repos/${src.owner}/${src.repo}/git/trees/${enc(branch)}?recursive=1"
        else "https://${src.domain}/api/v1/repos/${src.owner}/${src.repo}/git/trees/${enc(branch)}?recursive=true&per_page=1000"
    val tree = json.parseToJsonElement(Net.text(api, h)).jsonObject
    (tree["tree"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("path")?.jsonPrimitive?.contentOrNull }
}.getOrNull()

/** Walks the repo's modules to find the app's package name and module directory for multi-app repos. */
private suspend fun packageFromModules(src: RepoSource, raw: String, branch: String, h: Map<String, String>, preferTv: Boolean): ModulePick? {
    val files = repoFiles(src, branch, h) ?: return null
    fun hint(m: String) = if (TV_WORD.containsMatchIn(m.lowercase()) == preferTv) 0 else 1
    fun coreBias(m: String) = if (PRIMARY_MODULE_NAME.containsMatchIn(m)) 0 else 1
    val modules = files.filter { it.endsWith("/src/main/AndroidManifest.xml") && listOf("/build/", "/test/", "androidTest", "/sample", "/example", "/demo").none(it::contains) }
        .map { it.removeSuffix("/src/main/AndroidManifest.xml") }.distinct().sortedWith(compareBy({ hint(it) }, { coreBias(it) }, { it.count { c -> c == '/' } }, { it })).take(10)
    if (modules.isEmpty()) return null
    val rootGradleFile = MODULE_FILES.firstOrNull { it in files }
    val rootGradle = if (rootGradleFile != null) runCatching { Net.text("$raw/$rootGradleFile", h) }.getOrNull().orEmpty() else ""
    val gradleProps = if ("gradle.properties" in files) runCatching { Net.text("$raw/gradle.properties", h) }.getOrNull().orEmpty() else ""
    val rootProps = buildMap {
        putAll(parseGradleProperties(gradleProps))
        EXT_PROP_RE.findAll(rootGradle).forEach { put(it.groupValues[1], it.groupValues[2]) }
        EXTRA_PROP_RE.findAll(rootGradle).forEach { put(it.groupValues[1], it.groupValues[2]) }
    }
    val read = kotlinx.coroutines.coroutineScope {
        modules.map { m -> async {
            // Comments are stripped so disabled or sample Leanback blocks do not affect module ranking
            val manifest = stripXmlComments(runCatching { Net.text("$raw/$m/src/main/AndroidManifest.xml", h) }.getOrNull().orEmpty())
            val gradle = MODULE_FILES.map { "$m/$it" }.firstOrNull { it in files }?.let { runCatching { Net.text("$raw/$it", h) }.getOrNull() }.orEmpty()
            val app = "com.android.application" in gradle || APPLICATION_ID_EXPR.containsMatchIn(gradle) || ("<application" in manifest && gradle.isEmpty())
            val pkg = resolveGradleApplicationId(gradle, rootProps) ?: extractPackageName(manifest) ?: if (app) resolveGradleNamespace(gradle, rootProps) ?: extractPackageName(gradle) else null
            val rank = moduleRank(manifest, preferTv)
            if (pkg != null && app) ModulePick(pkg, m, rank) else null
        } }.map { it.await() }
    }
    return read.filterNotNull().minByOrNull { it.rank }
}

/** A word in the release's APK names that marks the TV build, to suggest as the release keyword. */
private suspend fun tvKeyword(src: RepoSource, h: Map<String, String>): String? = runCatching {
    val api = if (src.provider == "github") "https://api.github.com/repos/${src.owner}/${src.repo}/releases?per_page=5"
        else "https://${src.domain}/api/v1/repos/${src.owner}/${src.repo}/releases?limit=5"
    val names = (json.parseToJsonElement(Net.text(api, h)) as? JsonArray).orEmpty().flatMap { r ->
        ((r as? JsonObject)?.get("assets") as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull }
    }
    tvKeywordFromAssetNames(names)
}.getOrNull()

/** Screenshots in the repo's fastlane / F-Droid folder, listed through the host's contents API. */
private suspend fun metadataShots(src: RepoSource, raw: String, branch: String, h: Map<String, String>): List<String> {
    for (dir in SCREENSHOT_DIRS) {
        val names = runCatching {
            val api = when (src.provider) {
                "github" -> "https://api.github.com/repos/${src.owner}/${src.repo}/contents/$dir?ref=${enc(branch)}"
                "gitlab" -> "https://${src.domain}/api/v4/projects/${enc(src.repoPath)}/repository/tree?path=${enc(dir)}&ref=${enc(branch)}&per_page=50"
                else -> "https://${src.domain}/api/v1/repos/${src.owner}/${src.repo}/contents/$dir?ref=${enc(branch)}"
            }
            (json.parseToJsonElement(Net.text(api, h)) as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull }
        }.getOrNull().orEmpty().filter { n -> IMAGE_EXT.any { n.lowercase().endsWith(it) } }.sortedWith(compareBy({ it.takeWhile(Char::isDigit).toIntOrNull() ?: Int.MAX_VALUE }, { it }))
        if (names.isNotEmpty()) return names.take(8).map { "$raw/$dir/$it" }
    }
    return emptyList()
}

private val TV_IMAGE = Regex("""(^|[^a-z])(android[ _-]?tv|tv)([^a-z]|$)""")
internal fun isTvImage(url: String, alt: String) = listOf(url.substringAfterLast('/'), alt).any { val t = it.lowercase(); TV_IMAGE.containsMatchIn(t) && "apple" !in t }

/** The first launcher icon the repo really has, checking the chosen module first, else a README icon or logo. */
private suspend fun repoIcon(raw: String, readme: List<Pair<String, String>>, h: Map<String, String>, module: String? = null): String? = kotlinx.coroutines.coroutineScope<String?> {
    val own = module?.let { m -> listOf("xxxhdpi", "xxhdpi", "xhdpi").flatMap { d -> listOf("png", "webp").map { e -> "$m/src/main/res/mipmap-$d/ic_launcher.$e" } } }.orEmpty()
    val probes = (own + ICON_PATHS).map { p -> async { "$raw/$p".takeIf { Net.alive(it, 6000, h) } } }
    probes.firstNotNullOfOrNull { it.await() } ?: pickReadmeIcon(readme)
}

/** GitLab.com counts every API and raw request against the same IP, and a burst bans the browser too. One call at a time, with a pause, and a quiet minute after a 429. */
object GitlabPace {
    private val gate = Mutex()
    @Volatile private var next = 0L
    @Volatile private var quietUntil = 0L
    private val headers = mapOf("User-Agent" to "OrionStore", "Accept" to "application/json")

    suspend fun text(url: String, extra: Map<String, String> = emptyMap()): String = gate.withLock {
        val now = System.currentTimeMillis()
        if (now < quietUntil) throw HttpError(429, "GitLab asked for a pause")
        val wait = next - now
        if (wait > 0) delay(wait)
        try {
            Net.text(url, headers + extra).also { next = System.currentTimeMillis() + 1500 }
        } catch (e: HttpError) {
            if (e.code == 429) quietUntil = System.currentTimeMillis() + 90_000
            throw e
        }
    }

    /** Rate-limited conditional GitLab GET supporting `If-None-Match` / `If-Modified-Since` (`304 Not Modified`). */
    suspend fun textConditional(
        url: String,
        etag: String? = null,
        lastModified: String? = null,
        extra: Map<String, String> = emptyMap(),
    ): Net.ConditionalResponse = gate.withLock {
        val now = System.currentTimeMillis()
        if (now < quietUntil) throw HttpError(429, "GitLab asked for a pause")
        val wait = next - now
        if (wait > 0) delay(wait)
        try {
            Net.textConditional(url, etag = etag, lastModified = lastModified, headers = headers + extra)
                .also { next = System.currentTimeMillis() + 1500 }
        } catch (e: HttpError) {
            if (e.code == 429) quietUntil = System.currentTimeMillis() + 90_000
            throw e
        }
    }
}

/** Repo facts from the public page, for when the host's API is throttled. GitHub allows 60 unauthenticated API calls an hour
 *  per address and a carrier's shared address burns that in minutes, which is why auto-detect used to fill nothing at all.
 *  The page carries the same three things the API answer provided: default branch, description and social icon. */
private suspend fun repoPageMeta(src: RepoSource, h: Map<String, String>): Triple<String?, String?, String?> = runCatching {
    // GitHub carries no domain of its own in RepoSource, so it must be defaulted here; using it raw requested
    // "https://null/owner/repo" and made every fallback field come back empty whenever the API was rate limited.
    val host = src.domain ?: when (src.provider) {
        "github" -> "github.com"
        "codeberg" -> "codeberg.org"
        else -> "gitlab.com"
    }
    val page = Net.open("https://$host/${src.repoPath}", h).body
    if (page.isEmpty()) return@runCatching Triple(null, null, null)
    fun meta(name: String) = listOf(
        Regex("""<meta[^>]+(?:property|name)\s*=\s*["']$name["'][^>]*content\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+content\s*=\s*["']([^"']*)["'][^>]*(?:property|name)\s*=\s*["']$name["']""", RegexOption.IGNORE_CASE),
    ).firstNotNullOfOrNull { it.find(page)?.groupValues?.get(1) }
        ?.let { s -> s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">") }
    val branch = Regex(""""defaultBranch"\s*:\s*"([^"]+)"""").find(page)?.groupValues?.get(1)?.ifBlank { null }
    val path = src.repoPath.orEmpty()
    val desc = meta("og:description")?.let { Orbit.cleanRepoMetaDescription(it, path) }?.takeIf { it.isNotBlank() }
    val icon = meta("og:image")?.takeIf { it.startsWith("http") }
    Triple(branch, desc, icon)
}.getOrDefault(Triple(null, null, null))

/** Files a repo may name its package in, most specific first. Read directly, never through the host API. */
private val PACKAGE_FILES = listOf(
    "app/src/main/AndroidManifest.xml", "src/main/AndroidManifest.xml", "android/app/src/main/AndroidManifest.xml",
    "app/build.gradle.kts", "app/build.gradle", "android/app/build.gradle.kts", "android/app/build.gradle",
    "build.gradle.kts", "build.gradle",
)

/** Values that module build scripts refer to, from the files that usually declare them. */
private suspend fun gradleValues(raw: String, h: Map<String, String>, reached: () -> Unit): Map<String, String> = buildMap {
    for (p in listOf("gradle.properties", "build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle")) {
        val text = runCatching { Net.text("$raw/$p", h) }.onSuccess { reached() }.getOrNull() ?: continue
        if (p == "gradle.properties") putAll(parseGradleProperties(text))
        EXT_PROP_RE.findAll(text).forEach { put(it.groupValues[1], it.groupValues[2]) }
        EXTRA_PROP_RE.findAll(text).forEach { put(it.groupValues[1], it.groupValues[2]) }
    }
}

/** The app's package, read from the repo itself. Literal `package=` / `namespace` values are found first; scripts writing
 *  `namespace = SOME_CONSTANT` are then resolved against the values their root scripts and `gradle.properties` declare.
 *  None of this uses the host API, which is rate limited per address and used to be the reason detection came back empty.
 *  [PkgHit.hasFlavors] tells the caller the build ships product flavors, whose `applicationId` may differ from the default. */
private data class PkgHit(val pkg: String?, val hasFlavors: Boolean)

private suspend fun detectPackage(raw: String, h: Map<String, String>, reached: () -> Unit): PkgHit {
    val scripts = ArrayList<String>(4)
    var flavors = false
    for (p in PACKAGE_FILES) {
        val text = runCatching { Net.text("$raw/$p", h) }.onSuccess { reached() }.getOrNull() ?: continue
        if (FLAVOR_SECTION_RE.containsMatchIn(text)) flavors = true
        extractPackageName(text)?.let { return PkgHit(it, flavors) }
        if ("com.android.application" in text || APPLICATION_ID_EXPR.containsMatchIn(text) || NAMESPACE_EXPR.containsMatchIn(text)) scripts += text
    }
    if (scripts.isEmpty()) return PkgHit(null, flavors)
    val values = gradleValues(raw, h, reached)
    for (text in scripts) {
        resolveGradleApplicationId(text, values)?.let { return PkgHit(it, flavors) }
        resolveGradleNamespace(text, values)?.let { return PkgHit(it, flavors) }
    }
    return PkgHit(null, flavors)
}

suspend fun detectRepo(src: RepoSource, tokens: HostTokens, preferTv: Boolean = false, appToken: String = ""): Detected =
    // Nothing in here may throw: a submission form that answers "could not auto detect" whenever one request fails is
    // useless, and every field it can fill is worth filling. The fallback still names the app from its link, and is itself
    // guarded so a linkage error in a helper cannot escape either.
    runCatching { detectRepoInner(src, tokens, preferTv, appToken) }
        .getOrElse {
            val label = runCatching { humanizeRepoName(src.repo) }.getOrDefault(src.repo)
            Detected(label, null, null, runCatching { src.owner }.getOrNull()?.ifEmpty { null }, reached = false)
        }

/** The most specific reason behind a failure, unwrapping linkage errors such as `ExceptionInInitializerError`, whose own
 *  message is empty and whose `cause` names the class that actually failed. Lives in [Failure.kt] so reporting a failure
 *  never depends on the initialisation of the code that failed. */

private suspend fun detectRepoInner(src: RepoSource, tokens: HostTokens, preferTv: Boolean, appToken: String): Detected {
    var reached = false
    fun seen() { reached = true }
    val dom = src.domain ?: when (src.provider) {
        "github" -> "github.com"
        "codeberg" -> "codeberg.org"
        else -> "gitlab.com"
    }
    val resolved = Orbit.resolveTokenForUrl("https://$dom/${src.repoPath}", tokens, appToken)
    val h = when (src.provider) {
        "github" -> if (resolved.isNotEmpty()) mapOf("Authorization" to "Bearer $resolved") else emptyMap()
        "gitlab" -> if (resolved.isNotEmpty()) mapOf("PRIVATE-TOKEN" to resolved) else emptyMap()
        else -> if (resolved.isNotEmpty()) mapOf("Authorization" to "token $resolved") else emptyMap()
    }
    val api = when (src.provider) {
        "github" -> "https://api.github.com/repos/${src.owner}/${src.repo}"
        "gitlab" -> "https://${src.domain}/api/v4/projects/${enc(src.repoPath)}"
        else -> "https://${src.domain}/api/v1/repos/${src.owner}/${src.repo}"
    }
    var blocked = false
    fun note(e: Throwable?) { if ((e as? HttpError)?.code in setOf(403, 429)) blocked = true }
    // GitLab counts every request against one address and answers 429 fast, so its detection stays lean: the project call
    // answers name, description, avatar and default branch, and only the package needs a couple of file reads.
    if (src.provider == "gitlab") {
        val attempt = runCatching { json.parseToJsonElement(GitlabPace.text(api, h)).jsonObject }
        note(attempt.exceptionOrNull())
        val info = attempt.onSuccess { seen() }.getOrNull()
        val pageMeta = if (info == null) repoPageMeta(src, h).also { if (it != Triple(null, null, null)) seen() } else null
        if (pageMeta == null && info == null && blocked) return Detected(humanizeRepoName(src.repo), null, null, src.owner.ifEmpty { null }, reached = false, blocked = true)
        val desc = ((info?.get("description") as? JsonPrimitive)?.contentOrNull).orEmpty().ifEmpty { pageMeta?.second.orEmpty() }
        val avatar = ((info?.get("avatar_url") as? JsonPrimitive)?.contentOrNull)?.takeIf { it.startsWith("http") } ?: pageMeta?.third
        val branch = ((info?.get("default_branch") as? JsonPrimitive)?.contentOrNull)?.ifBlank { null } ?: pageMeta?.first ?: "main"
        val pkg = runCatching { detectPackage("https://${src.domain}/${src.repoPath}/-/raw/$branch", h, ::seen).pkg }.getOrNull()
        return Detected(humanizeRepoName(src.repo), desc.ifEmpty { null }, pkg, src.owner.ifEmpty { null }, icon = avatar, reached = reached || pkg != null, blocked = blocked)
    }
    // The API answer is a convenience, never a requirement: it is rate limited per address, and every field below can be
    // read from the repo page and its raw files instead.
    val infoAttempt = runCatching { json.parseToJsonElement(Net.text(api, h)).jsonObject }
    note(infoAttempt.exceptionOrNull())
    val info = infoAttempt.onSuccess { seen() }.getOrNull()
    val pageMeta = if (info == null) repoPageMeta(src, h).also { if (it != Triple(null, null, null)) seen() } else null
    val desc = ((info?.get("description") as? JsonPrimitive)?.contentOrNull).orEmpty().ifEmpty { pageMeta?.second.orEmpty() }
    val branch = ((info?.get("default_branch") as? JsonPrimitive)?.contentOrNull)?.ifBlank { null } ?: pageMeta?.first ?: "main"
    val raw = when (src.provider) {
        "github" -> "https://raw.githubusercontent.com/${src.owner}/${src.repo}/$branch"
        "gitlab" -> "https://${src.domain}/${src.repoPath}/-/raw/$branch"
        else -> "https://${src.domain}/${src.owner}/${src.repo}/raw/branch/$branch"
    }
    // Check modules first on TV so phone-first root manifests do not mask the Leanback module
    val tvModule = if (preferTv) packageFromModules(src, raw, branch, h, true) else null
    val fallbackModule = if (tvModule == null) {
        val hit = detectPackage(raw, h, ::seen)
        val module = if (hit.pkg == null || hit.hasFlavors) {
            // A build with product flavors may publish a different applicationId than its default, so the flavor-aware
            // module scan stays in charge; the script's own answer is the fallback when that scan cannot run.
            if (!preferTv) packageFromModules(src, raw, branch, h, false) else null
        } else null
        module ?: hit.pkg?.let { ModulePick(it, "", 0) }
    } else null
    val chosen = tvModule ?: fallbackModule
    val pkg = chosen?.pkg
    val topics = (info?.get("topics") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    // Icon and screenshots: store metadata first, then what the README shows
    val readme = README_NAMES.firstNotNullOfOrNull { n -> runCatching { Net.text("$raw/$n", h) }.onSuccess { seen() }.getOrNull() }?.let { readmeImages(it, raw) }.orEmpty()
    // On TV submissions, README images referencing TV take priority over phone/desktop shots
    val shotImages = if (preferTv) readme.filter { (u, alt) -> isTvImage(u, alt) }.ifEmpty { readme } else readme
    val shots = metadataShots(src, raw, branch, h).ifEmpty { pickScreenshots(shotImages) }
    // The repo's own launcher icon wins; the page's social image covers repos that only ship one there.
    val icon = repoIcon(raw, readme, h, chosen?.dir?.ifEmpty { null }) ?: pageMeta?.third
    if (icon != null || shots.isNotEmpty()) reached = true
    return Detected(humanizeRepoName(src.repo), desc.ifEmpty { null }, pkg, src.owner.ifEmpty { null }, topics, icon, shots,
        if (preferTv) tvKeyword(src, h) else null, reached = reached || pkg != null, blocked = blocked)
}

private val README_NAMES = listOf("README.md", "readme.md", "Readme.md", "README.MD", "README.markdown", "docs/README.md")
