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
 *  Shared by app submissions and Orbit. */
data class Detected(val name: String?, val description: String?, val packageName: String?, val author: String?, val topics: List<String> = emptyList(),
    val icon: String? = null, val shots: List<String> = emptyList(), val releaseHint: String? = null)

private val APPLICATION_ID = Regex("""applicationId\s*(?:=)?\s*["']([a-zA-Z0-9_.]+)["']""")
private val TV_WORD = Regex("""(^|[^a-z])(androidtv|tv)([^a-z]|$)""")
/** The module a package name came from, so its launcher icon can be found too. */
private class ModulePick(val pkg: String, val dir: String, val rank: Int)
private val CAMEL_TV = Regex("""[a-z]TV(?![a-zA-Z])""")
private val XML_COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
private val MODULE_FILES = listOf("build.gradle.kts", "build.gradle")

/** The repo's file list in one call (GitHub and Codeberg), for projects whose manifest is not at a well known path. Null when the host refuses or the list is cut short. */
private suspend fun repoFiles(src: RepoSource, branch: String, h: Map<String, String>): List<String>? = runCatching {
    val api = if (src.provider == "github") "https://api.github.com/repos/${src.owner}/${src.repo}/git/trees/${enc(branch)}?recursive=1"
        else "https://codeberg.org/api/v1/repos/${src.owner}/${src.repo}/git/trees/${enc(branch)}?recursive=true&per_page=1000"
    val tree = json.parseToJsonElement(Net.text(api, h)).jsonObject
    (tree["tree"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("path")?.jsonPrimitive?.contentOrNull }
}.getOrNull()

/** Walks the repo's modules to find the app's package name, for repos with more than one app (a phone app and a TV app, say).
 *  With [preferTv] the module launchable on a TV wins, without it a module that is not a TV one. Only the first few modules are read. */
private suspend fun packageFromModules(src: RepoSource, raw: String, branch: String, h: Map<String, String>, preferTv: Boolean): ModulePick? {
    val files = repoFiles(src, branch, h) ?: return null
    fun hint(m: String) = if (TV_WORD.containsMatchIn(m.lowercase()) == preferTv) 0 else 1
    val modules = files.filter { it.endsWith("/src/main/AndroidManifest.xml") && listOf("/build/", "/test/", "androidTest", "/sample", "/example", "/demo").none(it::contains) }
        .map { it.removeSuffix("/src/main/AndroidManifest.xml") }.distinct().sortedWith(compareBy({ hint(it) }, { it.count { c -> c == '/' } }, { it })).take(10)
    if (modules.isEmpty()) return null
    val read = kotlinx.coroutines.coroutineScope {
        modules.map { m -> async {
            // Comments are dropped: a manifest may mention LEANBACK_LAUNCHER only to say it has none
            val manifest = runCatching { Net.text("$raw/$m/src/main/AndroidManifest.xml", h) }.getOrNull().orEmpty().replace(XML_COMMENT, "")
            val gradle = MODULE_FILES.map { "$m/$it" }.firstOrNull { it in files }?.let { runCatching { Net.text("$raw/$it", h) }.getOrNull() }.orEmpty()
            val app = "com.android.application" in gradle || APPLICATION_ID.containsMatchIn(gradle) || "<application" in manifest && gradle.isEmpty()
            val pkg = APPLICATION_ID.find(gradle)?.groupValues?.get(1) ?: extractPackageName(manifest) ?: if (app) extractPackageName(gradle) else null
            val tvLauncher = "LEANBACK_LAUNCHER" in manifest; val launcher = "category.LAUNCHER" in manifest; val leanback = "leanback" in manifest.lowercase()
            // Lower wins. A module nobody can open from a home screen (a plugin, a helper app) always comes last
            val rank = when {
                !tvLauncher && !launcher -> 3
                preferTv -> if (tvLauncher) 0 else if (leanback) 1 else 2
                else -> if (!tvLauncher) 0 else 1
            }
            if (pkg != null && app) ModulePick(pkg, m, rank) else null
        } }.map { it.await() }
    }
    return read.filterNotNull().minByOrNull { it.rank }
}

/** A word in the release's APK names that marks the TV build ("AuraMusic-Tv.apk"), to suggest as the release keyword. */
private suspend fun tvKeyword(src: RepoSource, h: Map<String, String>): String? = runCatching {
    val api = if (src.provider == "github") "https://api.github.com/repos/${src.owner}/${src.repo}/releases?per_page=5"
        else "https://codeberg.org/api/v1/repos/${src.owner}/${src.repo}/releases?limit=5"
    val names = (json.parseToJsonElement(Net.text(api, h)) as? JsonArray).orEmpty().flatMap { r ->
        ((r as? JsonObject)?.get("assets") as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull }
    }.filter { it.lowercase().endsWith(".apk") }
    // "AppName-tv.apk" and "AppNameTV-1.0.apk" both mark the TV build; the camel-case form has no separator to match on
    names.firstNotNullOfOrNull { n -> TV_WORD.find(n.lowercase())?.groupValues?.get(2) ?: "tv".takeIf { CAMEL_TV.containsMatchIn(n) } }
}.getOrNull()

/** Screenshots in the repo's fastlane / F-Droid folder, listed through the host's contents API. */
private suspend fun metadataShots(src: RepoSource, raw: String, branch: String, h: Map<String, String>): List<String> {
    for (dir in SCREENSHOT_DIRS) {
        val names = runCatching {
            val api = when (src.provider) {
                "github" -> "https://api.github.com/repos/${src.owner}/${src.repo}/contents/$dir?ref=${enc(branch)}"
                "gitlab" -> "https://${src.domain}/api/v4/projects/${enc(src.repoPath)}/repository/tree?path=${enc(dir)}&ref=${enc(branch)}&per_page=50"
                else -> "https://codeberg.org/api/v1/repos/${src.owner}/${src.repo}/contents/$dir?ref=${enc(branch)}"
            }
            (json.parseToJsonElement(Net.text(api, h)) as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull }
        }.getOrNull().orEmpty().filter { n -> IMAGE_EXT.any { n.lowercase().endsWith(it) } }.sortedWith(compareBy({ it.takeWhile(Char::isDigit).toIntOrNull() ?: Int.MAX_VALUE }, { it }))
        if (names.isNotEmpty()) return names.take(8).map { "$raw/$dir/$it" }
    }
    return emptyList()
}

private val TV_IMAGE = Regex("""(^|[^a-z])(android[ _-]?tv|tv)([^a-z]|$)""")
private fun isTvImage(url: String, alt: String) = listOf(url.substringAfterLast('/'), alt).any { val t = it.lowercase(); TV_IMAGE.containsMatchIn(t) && "apple" !in t }

/** The first launcher icon the repo really has (the chosen module's own first), probed in parallel; else an icon or logo its README shows. */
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
}

suspend fun detectRepo(src: RepoSource, tokens: HostTokens, preferTv: Boolean = false): Detected {
    val h = when (src.provider) {
        "github" -> if (tokens.github.isNotEmpty()) mapOf("Authorization" to "Bearer ${tokens.github}") else emptyMap()
        "gitlab" -> if (tokens.gitlab.isNotEmpty()) mapOf("PRIVATE-TOKEN" to tokens.gitlab) else emptyMap()
        else -> if (tokens.codeberg.isNotEmpty()) mapOf("Authorization" to "token ${tokens.codeberg}") else emptyMap()
    }
    val api = when (src.provider) {
        "github" -> "https://api.github.com/repos/${src.owner}/${src.repo}"
        "gitlab" -> "https://${src.domain}/api/v4/projects/${enc(src.repoPath)}"
        else -> "https://codeberg.org/api/v1/repos/${src.owner}/${src.repo}"
    }
    // GitLab: the project call already has the name, description and avatar. Walking the tree, README and icon paths is what trips the rate limit.
    if (src.provider == "gitlab") {
        val info = json.parseToJsonElement(GitlabPace.text(api, h)).jsonObject
        val desc = info["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val avatar = info["avatar_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
        return Detected(humanizeRepoName(src.repo), desc.ifEmpty { null }, null, src.owner.ifEmpty { null }, emptyList(), avatar, emptyList())
    }
    val info = json.parseToJsonElement(Net.text(api, h)).jsonObject
    val desc = info["description"]?.jsonPrimitive?.contentOrNull.orEmpty(); val branch = info["default_branch"]?.jsonPrimitive?.contentOrNull ?: "main"
    val raw = when (src.provider) {
        "github" -> "https://raw.githubusercontent.com/${src.owner}/${src.repo}/$branch"
        "gitlab" -> "https://${src.domain}/${src.repoPath}/-/raw/$branch"
        else -> "https://codeberg.org/${src.owner}/${src.repo}/raw/branch/$branch"
    }
    // A repo with several apps is read module by module, so the one for the chosen platform wins; the usual paths cover single-app repos
    val module = if (preferTv) packageFromModules(src, raw, branch, h, true) else null
    val pkg = module?.pkg ?: ANDROID_META_PATHS.firstNotNullOfOrNull { p -> runCatching { Net.text("$raw/$p", h) }.getOrNull()?.let(::extractPackageName) }
        ?: if (preferTv) null else packageFromModules(src, raw, branch, h, false)?.pkg
    val topics = (info["topics"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    // Icon and screenshots: store metadata first, then what the README shows
    val readme = README_NAMES.firstNotNullOfOrNull { n -> runCatching { Net.text("$raw/$n", h) }.getOrNull() }?.let { readmeImages(it, raw) }.orEmpty()
    // On the TV tab, README images that name the TV build win over the phone and desktop ones
    val shotImages = if (preferTv) readme.filter { (u, alt) -> isTvImage(u, alt) }.ifEmpty { readme } else readme
    val shots = metadataShots(src, raw, branch, h).ifEmpty { pickScreenshots(shotImages) }
    val icon = repoIcon(raw, readme, h, module?.dir)
    return Detected(humanizeRepoName(src.repo), desc.ifEmpty { null }, pkg, src.owner.ifEmpty { null }, topics, icon, shots, if (preferTv) tvKeyword(src, h) else null)
}

private val README_NAMES = listOf("README.md", "readme.md", "Readme.md", "README.MD", "README.markdown", "docs/README.md")
