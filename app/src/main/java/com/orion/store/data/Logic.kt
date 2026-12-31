package com.orion.store.data

import android.content.Context
import com.orion.store.R
import com.orion.store.platform.PkgInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.Collator

const val ONE_WEEK_MS = 7L * 24 * 60 * 60 * 1000
val collator: Collator = Collator.getInstance().apply { strength = Collator.SECONDARY }

fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20").replace("%21", "!").replace("%27", "'")
    .replace("%28", "(").replace("%29", ")").replace("%7E", "~").replace("*", "%2A")

fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

// region versioning
private val PAREN_BRACKET_NOISE = Regex("""\([^)]*\)|\[[^\]]*]""")
private val PKG_EXT_SUFFIX = Regex("""\.(?:apk[sm]?|xapk)$""", RegexOption.IGNORE_CASE)
private val SIMPLE_REV_R = Regex("""^r(\d+)$""", RegexOption.IGNORE_CASE)
private val LEADING_VERSION_PREFIX = Regex("""^(?:(?:[a-z0-9._-]+?[-_. ])?(?:v(?!\d+a(?![a-z0-9]))|ver|version|rel|release)[-_. ]*)(?=\d)""", RegexOption.IGNORE_CASE)
private val LEADING_SLUG_V_PREFIX = Regex("""^[a-z0-9._-]+?[-_. ]+v(?!\d+a(?![a-z0-9]))(?=\d)""", RegexOption.IGNORE_CASE)
private val CORE_DOTTED_HEAD = Regex("""^v?\d+\.\d+""", RegexOption.IGNORE_CASE)
private val LEADING_WORDS_NO_PRE = setOf("dev", "nightly", "daily", "canary", "snapshot", "ci", "git", "debug", "alpha", "beta", "pre", "preview", "rc", "test", "experimental")
private val ISO_DATE_ONLY = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")
private val DOTTED_VER_TOKEN = Regex("""\d+\.\d+""")
private val CORE_NUM_SPLIT = Regex("""^(\d+(?:\.\d+)*)(.*)$""")
private val OPAQUE_SEG_SPLIT = Regex("""\d+|[a-z]+""", RegexOption.IGNORE_CASE)

private val UNSTABLE_RANKS = mapOf(
    "dev" to 1, "nightly" to 2, "daily" to 2, "canary" to 3, "snapshot" to 4, "ci" to 5, "git" to 6, "debug" to 7,
)
private val PRERELEASE_RANKS = mapOf(
    "alpha" to 1, "a" to 1, "beta" to 2, "b" to 2, "pre" to 3, "preview" to 3, "test" to 4, "experimental" to 4, "rc" to 5,
)
private val GA_WORDS = setOf(
    "release", "prod", "stable", "final", "ga", "official",
    "universal", "all", "arm", "arm64", "armeabi", "armv7", "arm7", "arm8", "v7a", "v8a",
    "x86", "x64", "i386", "i686", "amd64", "tv", "androidtv", "fdroid", "foss", "play", "gplay",
    "gms", "microg", "signed", "unsigned", "android", "windows", "win32", "win64", "linux", "macos", "osx",
)
private val POST_RELEASE_WORDS = mapOf(
    "fix" to "fix", "patch" to "patch", "hotfix" to "hotfix", "hf" to "hotfix", "sp" to "sp",
)

private val PRERELEASE_TOKEN = Regex("""[-._ ](prerelease|pre[-._]?release|preview|pre|alpha|beta|nightly|daily|canary|snapshot|experimental|testing|test|debug|dev|rc|a|b)(?=$|[^a-z])(?:[-._]?(\d+(?:\.\d+)*))?(?:$|[+]|[^a-z])""", RegexOption.IGNORE_CASE)
private val CUSTOM_DASH_TAG = Regex("""\d+(?:\.\d+)+-([a-z]+(?:[._-]?\d+(?:\.\d+)*)?)(?:$|[-+_\s]|[^a-z0-9.])""", RegexOption.IGNORE_CASE)
private val NON_PRERELEASE_TAGS = GA_WORDS
private val VERSION_DISPLAY_TOKEN = Regex("""v?(\d+(?:\.\d+)+(?:[-._ ](?:prerelease|pre[-._]?release|preview|pre|alpha|beta|nightly|daily|canary|snapshot|experimental|testing|test|debug|dev|rc|a|b)(?=$|[^a-z])(?:[-._]?\d+(?:\.\d+)*)?|-[a-z]+(?:[._-]?\d+(?:\.\d+)*)?|[-._]\d+(?![a-z0-9]))*)""", RegexOption.IGNORE_CASE)

internal data class ParsedVersion(
    val core: List<Long>,
    val tier: Int,
    val subRank: Int,
    val tagKey: String,
    val nums: List<Long>,
    val opaque: List<String> = emptyList(),
)

private fun prenormalizeRawVersion(v: String?): String {
    var s = v?.trim().orEmpty()
    if (s.isEmpty()) return ""
    s = PKG_EXT_SUFFIX.replace(s, "")
    s = PAREN_BRACKET_NOISE.replace(s, "").substringBefore('(').substringBefore('[').substringBefore('+').trim()
    s = s.replace(Regex("""\s+"""), "-").trim('-', '_', '.')
    if (s.isEmpty()) return ""
    if (SIMPLE_REV_R.matches(s)) return s
    // Strip harmless slug + v prefixes (e.g. "app-v4.2.1-release") without stripping genuine prerelease heads like "beta-2.0"
    // or eating an already-started dotted version when a trailing ABI suffix contains "-v8a"/"-v7a" (e.g. Gboard Morphe, #378).
    if (!CORE_DOTTED_HEAD.containsMatchIn(s)) {
        val slugM = LEADING_SLUG_V_PREFIX.find(s)
        if (slugM != null) {
            val head = slugM.value.lowercase().split('-', '_', '.').firstOrNull().orEmpty()
            if (head !in LEADING_WORDS_NO_PRE) s = s.substring(slugM.range.last + 1)
        }
        val prefM = LEADING_VERSION_PREFIX.find(s)
        if (prefM != null) {
            val head = prefM.value.lowercase().split('-', '_', '.').firstOrNull().orEmpty()
            if (head !in LEADING_WORDS_NO_PRE) s = s.substring(prefM.range.last + 1)
        }
    }
    if (s.startsWith("v", ignoreCase = true) && s.length > 1 && s[1].isDigit()) s = s.substring(1)
    return s.trim('-', '_', '.')
}

private fun trimTrailingZeros(nums: List<Long>): List<Long> {
    var end = nums.size
    while (end > 1 && nums[end - 1] == 0L) end--
    return nums.subList(0, end)
}

private fun parseLongSegments(raw: String): List<Long> =
    raw.split('.', '-', '_').mapNotNull { it.toLongOrNull() }

/**
 * Parses any version string into a canonical tuple `(core, tier, subRank, tagKey, nums, opaque)` defining a
 * strict weak order across the catalog:
 * Tier 1 = unstable/CI, Tier 2 = named prerelease, Tier 3 = opaque dash tags (`-T112`),
 * Tier 4 = bare / GA (`-release`, `-prod.01`, `-stable`), Tier 5 = post-release (`1.2.3a`, `-hotfix`, `_83`).
 */
internal fun parseVersionSpec(v: String?): ParsedVersion? {
    val raw = v.orEmpty()
    parsedVersions[raw]?.let { return it.version }
    val parsed = readVersionSpec(raw)
    if (parsedVersions.size > 4096) parsedVersions.clear()
    parsedVersions[raw] = CachedVersion(parsed)
    return parsed
}

/** Sorting releases asks for the same version strings over and over, and reading one runs up to a dozen patterns. */
private val parsedVersions = java.util.concurrent.ConcurrentHashMap<String, CachedVersion>()
private class CachedVersion(val version: ParsedVersion?)

private fun readVersionSpec(v: String): ParsedVersion? {
    val s = prenormalizeRawVersion(v)
    if (s.isEmpty()) return null
    SIMPLE_REV_R.matchEntire(s)?.let { m ->
        val n = m.groupValues[1].toLongOrNull() ?: return null
        return ParsedVersion(listOf(n), 4, 0, "", emptyList())
    }
    // An ISO date carrying a GA word ("2026-09-17-release") is the same build as the bare date: the release tag says
    // 2026-09-17 while the APK's own versionName keeps the suffix, so they have to compare equal (#344).
    Regex("""^(\d{4})-(\d{2})-(\d{2})[-_.](?:release|stable|final|prod|ga|official)$""", RegexOption.IGNORE_CASE).matchEntire(s)?.let { dm ->
        val y = dm.groupValues[1].toLongOrNull() ?: return null
        val mo = dm.groupValues[2].toLongOrNull() ?: return null
        val d = dm.groupValues[3].toLongOrNull() ?: return null
        return ParsedVersion(trimTrailingZeros(listOf(y, mo, d)), 4, 0, "", emptyList())
    }
    ISO_DATE_ONLY.matchEntire(s)?.let { dm ->
        val y = dm.groupValues[1].toLongOrNull() ?: return null
        val mo = dm.groupValues[2].toLongOrNull() ?: return null
        val d = dm.groupValues[3].toLongOrNull() ?: return null
        return ParsedVersion(trimTrailingZeros(listOf(y, mo, d)), 4, 0, "", emptyList())
    }
    val m = CORE_NUM_SPLIT.find(s) ?: return null
    val rawCore = m.groupValues[1].split('.').mapNotNull { it.toLongOrNull() }.toMutableList()
    if (rawCore.isEmpty()) return null
    var rest = m.groupValues[2]

    // Legacy numeric dash tail (e.g. "4.3.4-4445") folds into core build digits without swallowing hex git SHAs ("-11507ac..."); underscore `_83` stays Tier 5c.
    if (rest.startsWith("-") && rest.length > 1 && rest[1].isDigit()) {
        val buildM = Regex("""^-(\d+(?:\.\d+)*)(?=$|[^a-z0-9])(.*)$""", RegexOption.IGNORE_CASE).find(rest)
        if (buildM != null) {
            buildM.groupValues[1].split('.').mapNotNull { it.toLongOrNull() }.forEach { rawCore += it }
            rest = buildM.groupValues[2]
        }
    }
    val core = trimTrailingZeros(rawCore)
    if (rest.isEmpty()) return ParsedVersion(core, 4, 0, "", emptyList())

    // 5a: Single attached letter with no separator and no trailing digits ("1.2.3a", "v0.5.5j") -> post-release above bare.
    if (rest.length == 1 && rest[0].isLetter()) {
        return ParsedVersion(core, 5, 1, rest.lowercase(), emptyList())
    }
    // 5c: Underscore numeric build revision ("5.7.0_83") -> post-release above bare & hotfix.
    Regex("""^_(\d+(?:[._]\d+)*)$""").matchEntire(rest)?.let { um ->
        return ParsedVersion(core, 5, 3, "", parseLongSegments(um.groupValues[1]))
    }
    // Attached short prerelease "a1"/"b2" directly following digits ("1.2.3a1").
    Regex("""^([ab])[._-]?(\d+(?:\.\d+)*)(?:[-_.].*)?$""", RegexOption.IGNORE_CASE).matchEntire(rest)?.let { am ->
        val key = am.groupValues[1].lowercase()
        val sub = if (key == "a") 1 else 2
        return ParsedVersion(core, 2, sub, "", parseLongSegments(am.groupValues[2]))
    }

    val body = rest.trimStart('-', '_', '.', ' ').lowercase()
    if (body.isEmpty()) return ParsedVersion(core, 4, 0, "", emptyList())

    // Any 7..40 char hex git commit hash (e.g. "a1b2c3d", "b3f8901", "c402281") is a Tier 3 identity
    // suffix, never an alpha/beta prerelease ("a" + "1" + "b2c3d").
    if (GIT_HASH.matches(body)) {
        val segs = OPAQUE_SEG_SPLIT.findAll(body).map { it.value.lowercase() }.toList()
        return ParsedVersion(core, 3, 0, segs.firstOrNull { it.first().isLetter() }.orEmpty(), emptyList(), segs)
    }

    val kwMatch = Regex("""^([a-z]+)(?:[-_.]?(\d+(?:\.\d+)*))?(.*)$""").matchEntire(body)
    if (kwMatch != null) {
        val word = kwMatch.groupValues[1]
        val numStr = kwMatch.groupValues[2]
        val tail = kwMatch.groupValues[3]
        val nums = if (numStr.isNotEmpty()) parseLongSegments(numStr) else emptyList()

        UNSTABLE_RANKS[word]?.let { r ->
            return ParsedVersion(core, 1, r, "", nums)
        }
        PRERELEASE_RANKS[word]?.let { r ->
            return ParsedVersion(core, 2, r, "", nums)
        }
        if (word in GA_WORDS || word.startsWith("arm") || word.startsWith("x86") || word.startsWith("win")) {
            // If trailing tail has a real prerelease/build marker (e.g. "android-beta.2"), evaluate tail instead of discarding it
            val innerPre = tail.takeIf { it.isNotBlank() }?.let { PRERELEASE_TOKEN.find("0$it") }
            if (innerPre != null) {
                val innerWord = innerPre.groupValues[1].lowercase()
                val innerNums = innerPre.groupValues[2].takeIf { it.isNotEmpty() }?.let(::parseLongSegments).orEmpty()
                UNSTABLE_RANKS[innerWord]?.let { return ParsedVersion(core, 1, it, "", innerNums) }
                PRERELEASE_RANKS[innerWord]?.let { return ParsedVersion(core, 2, it, "", innerNums) }
            }
            return ParsedVersion(core, 4, 0, "", emptyList())
        }
        POST_RELEASE_WORDS[word]?.let { canonical ->
            return ParsedVersion(core, 5, 2, canonical, nums)
        }
    }

    // Tier 3: Opaque dash/underscore tag (e.g. "-T112", "-T115", "-t6cac91817"). Tokenize strictly for total weak order.
    val segs = OPAQUE_SEG_SPLIT.findAll(body).map { it.value.lowercase() }.toList()
    return ParsedVersion(core, 3, 0, segs.firstOrNull { it.first().isLetter() }.orEmpty(), emptyList(), segs)
}

private val COUNTER_TOKEN = Regex("""^[a-z]{1,2}\d+$""")

/** A git commit hash: 7 to 40 hex characters holding both a letter and a digit. Git never shortens one below 7 by default. */
private val GIT_HASH = Regex("""^(?=.*[a-f])(?=.*\d)[0-9a-f]{7,40}$""")
private val GIT_HASH_SUFFIX = Regex("""[-_.]([0-9a-f]{7,40})$""", RegexOption.IGNORE_CASE)

/** Extracts a trailing git commit hash (7..40 hex chars with both a letter and a digit) from a version, tag, or filename stem. */
internal fun extractGitHash(raw: String?): String? {
    val s = raw?.trim().orEmpty()
    val m = GIT_HASH_SUFFIX.find(s) ?: return null
    val tok = m.groupValues[1].lowercase()
    return tok.takeIf { GIT_HASH.matches(it) }
}

/** True when [app] publishes more than one distinct release tag on the same stream and parsed version (e.g. `v1.0-release.2` and `v1.0-release.3`). */
private fun hasDistinctReleaseRevision(app: AppItem, offerOpt: VersionOption?): Boolean {
    if (offerOpt == null) return false
    val tag = offerOpt.tag.trim()
    if (tag.isEmpty()) return false
    return app.availableVersions.any {
        it.type == offerOpt.type && it.tag.isNotBlank() &&
            !it.tag.equals(tag, ignoreCase = true) &&
            compareVersions(it.version, offerOpt.version) == 0
    }
}

/** True when a Tier 3 opaque tag identifies the same build as the bare release instead of ordering
 *  against it. Apps bake all kinds of identity into a versionName: a git hash ("13.4.6-71ffa46"),
 *  a release codename ("3.7.5-Saffron", "3.7.5 Saffron"), a codename phrase
 *  ("3.7.5-Saffron-Edition"), a hash-like build id ("1.0.0-t6cac91817"). None of those order
 *  builds, and ranking them below the bare form made the installed build read as older than its
 *  own release forever. Counter tags DO order builds and never qualify: a short letter prefix
 *  plus digits ("T115", "r2") is how apps like NagramX number real updates (T112 -> T115), and
 *  bare number tokens stay ordering tags too. */
private fun isIdentitySuffix(p: ParsedVersion): Boolean {
    if (p.tier != 3 || p.opaque.isEmpty()) return false
    val joined = p.opaque.joinToString("")
    // Checked before the counter shape: some hashes happen to be one letter and then only digits ("c402281", #399).
    if (GIT_HASH.matches(joined)) return true
    // A hash or hash-like build id is one unbroken run of letters and digits, at least 6 long,
    // with both present ("71ffa46", "t6cac91817"). The tokenizer splits digit and letter runs
    // apart, so this is judged on the joined suffix, never per token, and counter tags are out.
    if (joined.length >= 6 && joined.any { it.isDigit() } && joined.any { it.isLetter() } && !COUNTER_TOKEN.matches(joined)) return true
    // Otherwise every token must be a plain codename word with no digits at all ("saffron").
    return p.opaque.all { tok -> tok.none { it.isDigit() } }
}

/** True when two parsed cores name the same release line: either identical, or one is the other
 *  plus only versionCode-sized trailing components (a folded build stamp, "26.12.3-5444789").
 *  Small extra components are real build numbers ("4.3.4-4445") and do not match. */
private fun coresMatch(a: List<Long>, b: List<Long>): Boolean {
    val common = minOf(a.size, b.size)
    for (i in 0 until common) if (a[i] != b[i]) return false
    if (a.size == b.size) return true
    val extra = (if (a.size > b.size) a else b).drop(common)
    return extra.all { it >= 100_000L }
}

private fun compareParsedVersions(a: ParsedVersion, b: ParsedVersion): Int {
    val common = minOf(a.core.size, b.core.size)
    for (i in 0 until common) {
        if (a.core[i] != b.core[i]) return a.core[i].compareTo(b.core[i])
    }
    if (a.core.size != b.core.size) {
        // A longer core normally means a genuinely deeper version ("4.3.4-4445" over "4.3.4").
        // The exception is a folded build stamp: some apps glue the versionCode onto the version
        // ("26.12.3-5444789") while the installed app reports the plain "26.12.3". When every
        // extra component is versionCode-sized, it is the same build, not a newer release.
        if (!coresMatch(a.core, b.core)) return if (a.core.size > b.core.size) 1 else -1
    }
    // A bare release and the same core carrying only an identity suffix are the same build: some
    // apps bake a git hash or a release codename into versionName, and ranking that form below
    // bare made the installed build read as older than its own release forever. Counter tags
    // ("-T115") are not identity suffixes and keep ranking below bare.
    if ((a.tier == 4 && b.tier == 3 && isIdentitySuffix(b)) || (a.tier == 3 && b.tier == 4 && isIdentitySuffix(a))) return 0
    if (a.tier != b.tier) return a.tier.compareTo(b.tier)
    if (a.subRank != b.subRank) return a.subRank.compareTo(b.subRank)
    if (a.tier == 3 && (a.opaque.isNotEmpty() || b.opaque.isNotEmpty())) {
        // Two git commit hashes never carry alphabetical order: date/revision decides whether one is newer.
        if (GIT_HASH.matches(a.opaque.joinToString("")) && GIT_HASH.matches(b.opaque.joinToString(""))) return 0
        for (i in 0 until maxOf(a.opaque.size, b.opaque.size)) {
            val s1 = a.opaque.getOrNull(i) ?: return -1
            val s2 = b.opaque.getOrNull(i) ?: return 1
            val n1 = s1.toLongOrNull(); val n2 = s2.toLongOrNull()
            val cmp = when {
                n1 != null && n2 != null -> n1.compareTo(n2)
                n1 != null -> -1
                n2 != null -> 1
                else -> s1.compareTo(s2)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }
    if (a.tagKey != b.tagKey) return a.tagKey.compareTo(b.tagKey)
    for (i in 0 until minOf(a.nums.size, b.nums.size)) {
        val c = a.nums[i].compareTo(b.nums[i])
        if (c != 0) return c
    }
    return a.nums.size.compareTo(b.nums.size)
}

/**
 * The comparable core form of a version string (preserving stated core zeros like `17.3.0`).
 */
fun normalizeVersion(v: String?): String {
    var s = (v ?: "").lowercase().trim().removePrefix("v").substringBefore('+')
        .replace(PAREN_BRACKET_NOISE, "").substringBefore('(').substringBefore('[')
    val pre = LEADING_VERSION_PREFIX.find(s)
    if (pre != null) {
        val head = pre.value.lowercase().split('-', '_', '.').firstOrNull().orEmpty()
        if (head !in LEADING_WORDS_NO_PRE) s = s.substring(pre.range.last + 1)
    }
    if (ISO_DATE_ONLY.matches(s)) return s.replace('-', '.')
    val dash = s.indexOf('-')
    if (dash > 0) {
        val tail = s.substring(dash + 1)
        s = if (tail.isNotEmpty() && tail.first().isDigit()) s.replace('-', '.') else s.substring(0, dash)
    }
    return s.substringBefore('_').replace(Regex("[^0-9.]"), "").trim().trim('.')
}

fun isComparableVersion(v: String?) = parseVersionSpec(v) != null || normalizeVersion(v).isNotEmpty()

/** Legacy-compatible prerelease triple helper used for display-version extraction and bare/channel matching. */
internal fun prereleaseSpec(v: String?): Triple<Int, String, List<Long>>? {
    val p = parseVersionSpec(v) ?: return null
    return when (p.tier) {
        1, 2 -> Triple(if (p.tier == 1) 2 else when (p.subRank) { 1 -> 1; 5 -> 4; else -> 3 }, p.tagKey, p.nums)
        3 -> Triple(0, p.tagKey, p.opaque.mapNotNull { it.toLongOrNull() })
        else -> null
    }
}

fun VersionOption.rawVersion(): String = tag.takeIf { it.isNotBlank() } ?: variants.firstOrNull()?.name?.takeIf { it.isNotBlank() } ?: version

fun VersionOption.displayVersion(): String {
    if (prereleaseSpec(version) != null) return version.removePrefix("v")
    val raw = tag.takeIf { it.isNotBlank() && prereleaseSpec(it) != null }
        ?: variants.firstOrNull()?.name?.takeIf { it.isNotBlank() && prereleaseSpec(it) != null }
    val extracted = raw?.let { VERSION_DISPLAY_TOKEN.find(it)?.groupValues?.get(1) }?.takeIf { prereleaseSpec(it) != null }
    return extracted ?: version.removePrefix("v")
}

fun isDedicatedChannelOption(v: VersionOption): Boolean {
    val t = "${v.tag} ${v.version} ${v.variants.joinToString(" ") { it.name }}".lowercase()
    return listOf("nightly", "daily", "snapshot").any { it in t }
}

fun isSameVersion(a: String?, b: String?): Boolean {
    if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false
    val pa = parseVersionSpec(a) ?: return false
    val pb = parseVersionSpec(b) ?: return false
    if (!coresMatch(pa.core, pb.core)) return false
    if (compareParsedVersions(pa, pb) == 0) return true
    // Keep bare label equivalence ("v2.0" == "2.0-rc") while separating numbered tags, post-release tiers, and numbered prereleases
    if (pa.tier in 1..2 && pb.tier == 4 && pa.nums.isEmpty() && pa.tagKey.isEmpty()) return true
    if (pb.tier in 1..2 && pa.tier == 4 && pb.nums.isEmpty() && pb.tagKey.isEmpty()) return true
    return false
}

/** Strict weak ordering comparator over version strings. Uncomparable non-empty strings rank strictly below parsed versions so TimSort never violates transitivity. */
fun compareVersions(a: String?, b: String?): Int {
    if (a.isNullOrEmpty() || b.isNullOrEmpty()) return 0
    val pa = parseVersionSpec(a)
    val pb = parseVersionSpec(b)
    if (pa == null && pb == null) return 0
    if (pa == null) return -1
    if (pb == null) return 1
    return compareParsedVersions(pa, pb)
}

/** Parses ISO-8601 timestamps (full `2026-12-04T15:02:00Z` or date-only `2026-12-04`) to UTC epoch milliseconds.
 *  Cached: update badges ask for the same handful of release dates from every row, on every recomposition. */
private val epochCache = java.util.concurrent.ConcurrentHashMap<String, Long>()
fun parseReleaseEpochMs(raw: String?): Long {
    val s = raw?.trim().orEmpty()
    if (s.isEmpty()) return 0L
    epochCache[s]?.let { return it }
    val parsed = IsoTime.parseMillis(s)

    if (epochCache.size > 512) epochCache.clear()
    epochCache[s] = parsed
    return parsed
}

private fun effectiveOptionEpochMs(o: VersionOption): Long {
    val variantMax = o.variants.maxOfOrNull { parseReleaseEpochMs(it.date) } ?: 0L
    return maxOf(parseReleaseEpochMs(o.date), variantMax)
}

/** True when [o] has only a synthetic `YYYY-MM-DD` date fallback because neither its tag nor APK carried a real version number. */
fun isSyntheticDateFallback(o: VersionOption): Boolean {
    val v = o.version.trim()
    if (!ISO_DATE_ONLY.matches(v)) return false
    val hay = "${o.tag} ${o.variants.firstOrNull()?.name.orEmpty()}"
    if (v in hay || v.replace('-', '.') in hay) return false
    return !DOTTED_VER_TOKEN.containsMatchIn(hay)
}

/** Deterministic descending release comparator (< 0 means [a] ranks newer/before [b]):
 *  unversioned date fallbacks never outrank explicit versioned releases on the same stream, then:
 *  (1) compareVersions, (2) apkVersionCode, (3) per-file releaseDate epoch, (4) non-prerelease before prerelease, (5) upstream numeric id, (6) tagName. */
fun compareReleases(a: VersionOption, b: VersionOption): Int {
    val aFb = isSyntheticDateFallback(a)
    val bFb = isSyntheticDateFallback(b)
    if (aFb != bFb) {
        if (a.type == b.type) return if (aFb) 1 else -1
        val dt = effectiveOptionEpochMs(b).compareTo(effectiveOptionEpochMs(a))
        if (dt != 0) return dt
        return if (aFb) 1 else -1
    }
    val vCmp = compareVersions(b.displayVersion(), a.displayVersion())
    if (vCmp != 0) return vCmp
    val avc = a.versionCode ?: 0L; val bvc = b.versionCode ?: 0L
    if (avc > 0L && bvc > 0L && avc != bvc) return bvc.compareTo(avc)
    val dtCmp = effectiveOptionEpochMs(b).compareTo(effectiveOptionEpochMs(a))
    if (dtCmp != 0) return dtCmp
    val aStream = STREAMS.indexOf(a.type).let { if (it < 0) 99 else it }
    val bStream = STREAMS.indexOf(b.type).let { if (it < 0) 99 else it }
    if (aStream != bStream) return aStream.compareTo(bStream)
    val aid = a.id ?: a.variants.firstNotNullOfOrNull { it.id } ?: 0L
    val bid = b.id ?: b.variants.firstNotNullOfOrNull { it.id } ?: 0L
    if (aid != bid) return bid.compareTo(aid)
    return b.rawVersion().compareTo(a.rawVersion())
}

/** The release to offer: the newest one **by release date**, with the version number only settling releases published in the
 *  same instant. Version numbers alone are not a reliable anchor — AppWatcher numbers its 2018 prerelease 1.23 while its
 *  current line is 1.7.x, so ranking by number offered a six-year-old build as an update, and only `.aab`-bearing releases
 *  (invisible to Orion) can sit beyond the newest installable one. Release dates are what Obtainium anchors on for the same
 *  reason. Options without any date fall back to version ordering. */
fun newestVersionOption(versions: List<VersionOption>): VersionOption? {
    if (versions.isEmpty()) return null
    val dated = versions.filter { effectiveOptionEpochMs(it) > 0L }
    if (dated.isEmpty()) return versions.sortedWith(::compareReleases).firstOrNull()
    return dated.sortedWith(
        compareByDescending<VersionOption> { effectiveOptionEpochMs(it) }
            .thenComparator { a, b -> compareVersions(b.displayVersion(), a.displayVersion()) }
    ).firstOrNull()
}

fun preferredVersionOption(app: AppItem, stream: String = "Stable"): VersionOption? {
    if (app.availableVersions.isEmpty()) return null
    val matching = app.availableVersions.filter { it.type == stream }
    if (matching.isNotEmpty()) return matching.sortedWith(::compareReleases).firstOrNull()
    if (stream != "Stable") {
        val stable = app.availableVersions.filter { it.type == "Stable" }
        if (stable.isNotEmpty()) return stable.sortedWith(::compareReleases).firstOrNull()
    }
    return app.availableVersions.sortedWith(::compareReleases).firstOrNull()
}

fun preferredVersion(app: AppItem, stream: String = "Stable"): String =
    preferredVersionOption(app, stream)?.version ?: app.latestVersion

val FOREIGN_STORE_INSTALLERS = setOf(
    "com.android.vending",
    "com.sec.android.app.samsungapps",
    "com.aurora.store",
    "com.xiaomi.mipicks",
    "com.heytap.market",
    "com.huawei.appmarket",
    "org.fdroid.fdroid",
    "org.fdroid.fdroid.privileged",
    "com.machiav3lli.fdroid",
)

private val PATCHED_REPO_MARKER = Regex("""(?:^|/)(?:community-builds|revanced-and-revanced-extended)(?:$|[^a-z0-9])""", RegexOption.IGNORE_CASE)
private val PATCHED_APK_MARKER = Regex("""[-_.](?:morphe-patches|morphe|revanced|piko)(?:[-_.]|\.apk$)""", RegexOption.IGNORE_CASE)
private val ROLLING_TAG = Regex("""^(?:latest|all|rolling|continuous)$""", RegexOption.IGNORE_CASE)
private val patchedBuildCache = java.util.IdentityHashMap<AppItem, Boolean>()

/** True only when [app] genuinely ships patched/rolling rebuilds whose builds can refresh without bumping APK versionName. */
fun isPatchedBuildApp(app: AppItem): Boolean {
    synchronized(patchedBuildCache) { patchedBuildCache[app]?.let { return it } }
    val result = computeIsPatchedBuildApp(app)
    synchronized(patchedBuildCache) {
        if (patchedBuildCache.size >= 2048) patchedBuildCache.clear()
        patchedBuildCache[app] = result
    }
    return result
}

private fun computeIsPatchedBuildApp(app: AppItem): Boolean {
    if (app.patches.isNotEmpty()) return true
    if (app.tags.any { it.equals("patched", ignoreCase = true) || it.equals("rolling", ignoreCase = true) }) return true
    val repoMeta = listOf(app.repoUrl, app.githubRepo, app.gitlabRepo, app.codebergRepo)
        .filterNotNull()
        .joinToString(" ")
        .lowercase()
    if (PATCHED_REPO_MARKER.containsMatchIn(repoMeta)) return true
    val hasRollingTag = app.availableVersions.any { v ->
        val t = v.tag.trim()
        ROLLING_TAG.matches(t) || "rolling" in t.lowercase()
    }
    if (!hasRollingTag) return false
    val assetAndKw = buildString {
        append(app.releaseKeyword.orEmpty()).append(' ')
        app.variants.forEach { append(it.name).append(' ') }
        app.availableVersions.forEach { v -> v.variants.forEach { append(it.name).append(' ') } }
    }
    return PATCHED_APK_MARKER.containsMatchIn(assetAndKw)
}

fun isForeignStoreManagedPatchedBuild(app: AppItem, installerPkg: String?, build: InstalledBuild?): Boolean =
    isPatchedBuildApp(app) && !installerPkg.isNullOrBlank() && installerPkg in FOREIGN_STORE_INSTALLERS &&
        build?.sourceAppId != app.id

data class TargetVariant(
    val option: VersionOption?,
    val variant: AppVariant?,
    val variantKey: String,
    val releaseDate: String,
    val assetSize: Long,
    val versionCode: Long,
)

/** Resolves the exact target release option, ABI/flavor variant, disambiguated key, per-file release date, and size. */
fun resolveTargetVariant(
    app: AppItem,
    stream: String = "Stable",
    preferredVariantKey: String? = null,
    s: Settings = Settings(),
    deviceArch: String = "Universal",
    abis: List<String> = emptyList(),
    explicitUrl: String? = null,
    explicitOption: VersionOption? = null,
): TargetVariant {
    val option = explicitOption ?: if (explicitUrl != null) {
        app.availableVersions.firstOrNull { v -> v.variants.any { it.url == explicitUrl } } ?: preferredVersionOption(app, stream)
    } else {
        preferredVersionOption(app, stream)
    }
    val rawPool = option?.variants?.ifEmpty { null } ?: app.variants
    val pool = rawPool.filter(::isInstallableVariant).ifEmpty { rawPool }
    val variant = when {
        explicitUrl != null -> pool.firstOrNull { it.url == explicitUrl } ?: pickVariant(pool, s, deviceArch, abis)
        !preferredVariantKey.isNullOrBlank() -> pool.firstOrNull { variantLabel(it, pool).equals(preferredVariantKey, ignoreCase = true) }
            ?: pickVariant(pool, s, deviceArch, abis)
        else -> pickVariant(pool, s, deviceArch, abis)
    }
    val variantKey = variant?.let { variantLabel(it, pool) }.orEmpty()
    val releaseDate = variant?.date?.ifBlank { null } ?: option?.date.orEmpty()
    val assetSize = variant?.size?.takeIf { it > 0L } ?: 0L
    val versionCode = option?.versionCode ?: 0L
    return TargetVariant(option, variant, variantKey, releaseDate, assetSize, versionCode)
}

data class ReconcileResult(
    val build: InstalledBuild,
    val matchedPending: Boolean,
    val ownerAppId: String?,
)

/** Reconciles a freshly inspected Android package against any live [PendingBuildInstall] or existing [InstalledBuild]. */
fun reconcileInstalledBuild(
    appId: String,
    freshVersion: String,
    freshLastUpdateTime: Long,
    freshApkSize: Long,
    freshIsSplit: Boolean,
    installerPkg: String,
    existing: InstalledBuild?,
    pendingForPackage: List<PendingBuildInstall>,
    now: Long,
    preferredAppId: String? = null,
    fallbackOffered: String = "",
): ReconcileResult {
    val eligible = pendingForPackage.filter { p ->
        if (preferredAppId != null && p.appId != preferredAppId) return@filter false
        val ttlMs = if (p.isSilent) 15 * 60_000L else 2 * 60 * 60_000L
        if (now - p.startedAtMs !in 0L..ttlMs) return@filter false
        if (freshLastUpdateTime <= 0L || freshLastUpdateTime == p.previousLastUpdateTime) return@filter false
        if (p.expectedVersionName.isNotBlank() && compareVersions(freshVersion, p.expectedVersionName) != 0) return@filter false
        if (installerPkg.isNotBlank() && installerPkg in FOREIGN_STORE_INSTALLERS) return@filter false
        if (!freshIsSplit && p.downloadedApkSize > 0L && freshApkSize > 0L && freshApkSize != p.downloadedApkSize) return@filter false
        true
    }
    val matched = if (eligible.size <= 1) eligible.firstOrNull() else eligible.maxByOrNull { it.startedAtMs }
    if (matched != null) {
        if (matched.appId == appId) {
            return ReconcileResult(
                build = InstalledBuild(
                    versionName = freshVersion,
                    offered = matched.expectedVersionName.ifBlank { existing?.offered.orEmpty().ifBlank { fallbackOffered } },
                    releaseDate = matched.targetReleaseDate,
                    lastUpdateTime = freshLastUpdateTime,
                    sourceAppId = matched.appId,
                    variantKey = matched.variantKey,
                    apkSize = freshApkSize,
                    downloadedAtMs = matched.downloadedAtMs,
                ),
                matchedPending = true,
                ownerAppId = matched.appId,
            )
        }
        // Another listing owning this package installed its build: never leak its date/source into this listing.
        return ReconcileResult(
            build = InstalledBuild(
                versionName = freshVersion,
                offered = fallbackOffered,
                releaseDate = "",
                lastUpdateTime = freshLastUpdateTime,
                sourceAppId = "",
                variantKey = "",
                apkSize = freshApkSize,
            ),
            matchedPending = true,
            ownerAppId = matched.appId,
        )
    }
    // Passive sync: APK on device did not change
    if (existing != null && existing.lastUpdateTime > 0L && existing.versionName == freshVersion &&
        (freshLastUpdateTime == 0L || existing.lastUpdateTime == freshLastUpdateTime)) {
        val kept = if (existing.apkSize == 0L && freshApkSize > 0L) existing.copy(apkSize = freshApkSize) else existing
        return ReconcileResult(kept, matchedPending = false, ownerAppId = existing.sourceAppId.ifBlank { null })
    }
    // One-time v3.5.4 -> v3.5.5 migration: stamp lastUpdateTime and apkSize while preserving valid existing releaseDate once
    if (existing != null && existing.lastUpdateTime == 0L && existing.versionName == freshVersion) {
        return ReconcileResult(
            build = existing.copy(
                lastUpdateTime = freshLastUpdateTime,
                apkSize = freshApkSize.takeIf { it > 0L } ?: existing.apkSize,
            ),
            matchedPending = false,
            ownerAppId = existing.sourceAppId.ifBlank { null },
        )
    }
    // External install or device restore: the remote release date no longer describes a build we installed, unless the same
    // version is on the device and no other store put it there (patched rebuilds keep one version name forever, so dropping
    // their recorded date re-armed the size/time guess and made update rows appear and then vanish).
    val foreignInstaller = installerPkg.isNotBlank() && installerPkg in FOREIGN_STORE_INSTALLERS
    val sameVersionOnDevice = existing != null && !foreignInstaller &&
        (existing.versionName == freshVersion || compareVersions(existing.versionName, freshVersion) == 0)
    return ReconcileResult(
        build = InstalledBuild(
            versionName = freshVersion,
            offered = existing?.offered?.takeIf { it.isNotBlank() } ?: fallbackOffered,
            releaseDate = if (sameVersionOnDevice) existing.releaseDate else "",
            lastUpdateTime = freshLastUpdateTime,
            sourceAppId = "",
            variantKey = "",
            apkSize = freshApkSize,
        ),
        matchedPending = false,
        ownerAppId = null,
    )
}

/** The catalog version the installed build stands for. A Beta or Nightly often names itself differently from its release
 *  (1.4.2 on the phone, 20261020 or 1.5.0-beta3 in the catalog), so the build Orion installed is matched by its recorded
 *  offer first, then by an exact name. The recorded offer is stamped from the newest build offered on the active channel,
 *  so turning pre-releases on writes a preview (7.4.1 while 7.4.0 is on the phone) that was never installed. Whenever the
 *  catalog names the installed version itself, that offer must not win, or the preview it names stays unofferable. */
fun installedAs(app: AppItem, installed: String, build: InstalledBuild?): VersionOption? {
    val ip = prereleaseSpec(installed)
    val byStamp = build?.takeIf { it.versionName == installed || compareVersions(it.versionName, installed) == 0 }?.let { b ->
        val candidates = app.availableVersions.filter { it.displayVersion() == b.offered || it.version == b.offered }
        if (ip != null) candidates.firstOrNull { val cp = prereleaseSpec(it.displayVersion()) ?: prereleaseSpec(it.rawVersion()); cp == null || cp == ip } else candidates.firstOrNull()
    }
    // Compared in normalized form: the catalog writes 4.3.4.4445 while the phone reports
    // 4.3.4-4445, and a raw string match could never see those as the same build.
    val raw = normalizeVersion(installed)
    val instSpec = parseVersionSpec(installed)
    val baseMatches = app.availableVersions.filter {
        compareVersions(it.displayVersion(), installed) == 0 ||
            (raw.isNotEmpty() && normalizeVersion(it.version) == raw && (parseVersionSpec(it.displayVersion())?.tier ?: 4) == (instSpec?.tier ?: 4))
    }
    // Channel specs (alpha/beta/rc) must match exactly, but an opaque Tier 3 tag is build
    // identity, not a channel: a codename build ("3.7.2 Snow") IS the bare catalog release
    // ("3.7.2"), whose own spec is null, so spec equality could never match it. Tier 3 matches
    // by version equality instead, which still keeps counter tags (T112 vs T115) apart.
    val byName = if (ip != null && instSpec?.tier != 3) {
        baseMatches.firstOrNull { (prereleaseSpec(it.displayVersion()) ?: prereleaseSpec(it.rawVersion())) == ip }
    } else {
        baseMatches.firstOrNull { compareVersions(it.displayVersion(), installed) == 0 }
            ?: baseMatches.firstOrNull { prereleaseSpec(it.displayVersion()) == null && prereleaseSpec(it.rawVersion()) == null }
    }
    // A stamp that names a build newer than the one on the phone is not the build on the phone. That also holds when nothing
    // in the catalog carries the installed name (an older release can drop out of the list): both sides are plain dotted
    // releases and the recorded offer is the higher one, so the phone is behind it. Returning it hid every later update
    // ("3.2.1 installed, 3.2.2 recorded").
    val stampAhead = byStamp != null && stampNamesNewerBuild(byStamp.displayVersion(), installed)
    // An option whose version is the very build on the phone outranks a stale stamp naming an
    // older release (the phone was updated outside Orion after the stamp was written).
    if (byName != null && compareVersions(byName.displayVersion(), installed) == 0 &&
        (byStamp == null || stampAhead || compareVersions(byStamp.displayVersion(), installed) != 0)) return byName
    if (byStamp != null && !stampAhead && (byName == null || compareVersions(byStamp.displayVersion(), installed) <= 0)) return byStamp
    if (byName != null) return byName
    return byStamp.takeIf { !stampAhead }
}

/** True when [offered] and [installed] are both plain dotted releases (no channel suffix, no date or build-number naming) and
 *  [offered] is the higher one. Such a recorded offer cannot be the build on the phone. */
internal fun isPlainReleaseAheadOf(offered: String, installed: String): Boolean {
    val sp = parseVersionSpec(offered) ?: return false
    val ip = parseVersionSpec(installed) ?: return false
    return sp.tier == 4 && ip.tier == 4 &&
        (sp.core.firstOrNull() ?: 0L) < 10_000L && (ip.core.firstOrNull() ?: 0L) < 10_000L &&
        compareVersions(offered, installed) > 0
}

/** True when a recorded offer names a build that is not the one on the phone because it is newer:
 *  the plain-release case (isPlainReleaseAheadOf) plus every other version shape. A codename
 *  build ("3.7.2 Snow") parses as an opaque tag, not a plain release, so the plain check alone
 *  let a record stamped with the current offer (3.7.5) pose as the installed build and hide the
 *  real update. An offer that merely labels the same build differently (identity suffix, folded
 *  build stamp) is not newer: isSameVersion already treats those as the same build. */
internal fun stampNamesNewerBuild(offered: String, installed: String): Boolean {
    if (isPlainReleaseAheadOf(offered, installed)) return true
    val sp = parseVersionSpec(offered) ?: return false
    val ip = parseVersionSpec(installed) ?: return false
    // Date-versioned builds (a first component of 10000+) are exempt, the same guard the plain
    // check carries: a catalog that labels builds by date legitimately stamps a date the
    // phone's dotted version name can never be compared against.
    if ((sp.core.firstOrNull() ?: 0L) >= 10_000L || (ip.core.firstOrNull() ?: 0L) >= 10_000L) return false
    return compareVersions(offered, installed) > 0 && !isSameVersion(offered, installed)
}

/** Formats the version transition for Update pills and rows, showing release dates when a rebuild keeps the same APK version. */
fun formatUpdateTransition(installed: String?, offered: String, build: InstalledBuild? = null, offerDate: String = ""): String {
    val instClean = installed.orEmpty().removePrefix("v")
    val offClean = offered.removePrefix("v")
    if (installed.isNullOrEmpty()) return "v$offClean"
    if ((instClean.equals(offClean, ignoreCase = true) || compareVersions(instClean, offClean) == 0) && offerDate.take(10).isNotEmpty()) {
        val instDate = build?.takeIf { it.versionName == installed || compareVersions(it.versionName, installed) == 0 }?.releaseDate?.take(10).orEmpty()
        return if (instDate.isNotEmpty() && offerDate.take(10) > instDate) "$instDate → ${offerDate.take(10)}"
        else "v$offClean · ${offerDate.take(10)}"
    }
    return "v$instClean → v$offClean"
}

/** How far an offered release may predate the build on the phone before it is a stale listing rather than an update. A store
 *  ships releases later than the project publishes them, so a few weeks of drift is normal; years are not. */
private const val STALE_OFFER_DAYS = 180L

/** True when the offer was published long before the build on the phone. Appwatcher publishes 1.10 in 2018 while Play ships
 *  1.7.0 today, and comparing the numbers alone turned that stale release into an update. */
fun offerPredatesInstalled(offerDate: String?, installedMs: Long): Boolean {
    if (installedMs <= 0L) return false
    val offered = parseReleaseEpochMs(offerDate)
    if (offered <= 0L) return false
    return offered < installedMs - STALE_OFFER_DAYS * 86_400_000L
}

/** The listed release that is the build on the phone, for projects that put the APK's versionCode into the release name and not
 *  into the version the phone reports. Nagram's 13.4.6.1268 installs as versionName 13.4.6 with versionCode 1268, so comparing
 *  names alone offered it again after every update (#435). Codes below 100 prove nothing: 1.2.1 is an ordinary release after 1.2. */
private fun releaseNamedByVersionCode(app: AppItem, installed: String, versionCode: Long): VersionOption? {
    if (versionCode < 100L) return null
    val core = parseVersionSpec(installed)?.core ?: return null
    return app.availableVersions.firstOrNull { v ->
        val listed = parseVersionSpec(v.displayVersion())?.core ?: return@firstOrNull false
        listed.last() == versionCode && (listed.size == 1 || trimTrailingZeros(listed.dropLast(1)) == core)
    }
}

fun hasAvailableUpdate(
    app: AppItem,
    installed: String?,
    stream: String = "Stable",
    build: InstalledBuild? = null,
    installedVersionCode: Long = 0L,
    installedLastUpdateTime: Long = 0L,
    installedApkSize: Long = 0L,
    installedIsSplit: Boolean = false,
    installerPkg: String = "",
    enableRebuildDateCheck: Boolean = true,
    deviceArch: String = "Universal",
    abis: List<String> = emptyList(),
    settings: Settings? = null,
): Boolean {
    if (installed.isNullOrEmpty()) return false
    if (isForeignStoreManagedPatchedBuild(app, installerPkg, build)) return false

    val target = resolveTargetVariant(app, stream, build?.variantKey, settings ?: Settings(), deviceArch, abis)
    val offerOpt = target.option
    val offer = offerOpt?.version ?: app.latestVersion
    val offerCmp = offerOpt?.displayVersion() ?: offer.removePrefix("v")
    // An older build is never an update. Without this, a release whose payload carries a higher versionCode (a rebuild of
    // an older tag, or a listing whose number lags behind the installed one) flipped a downgrade into an "update".
    if (isComparableVersion(offerCmp) && isComparableVersion(installed) && compareVersions(offerCmp, installed) < 0) return false
    // A release published long before the installed build is an old listing, not an update — however high its number.
    if (offerPredatesInstalled(offerOpt?.date, installedLastUpdateTime)) return false
    if (!isPatchedBuildApp(app)) releaseNamedByVersionCode(app, installed, installedVersionCode)?.let {
        return compareVersions(offerCmp, it.displayVersion()) > 0
    }

    val known = installedAs(app, installed, build) ?: build?.takeIf {
        (it.versionName == installed || compareVersions(it.versionName, installed) == 0) && !stampNamesNewerBuild(it.offered, installed)
    }?.let {
        val offeredTag = if (prereleaseSpec(it.offered) != null || prereleaseSpec(it.versionName) == null) "" else it.versionName
        VersionOption(stream, it.offered, "", emptyList(), offeredTag)
    }

    val sameVersion = if (known != null) {
        val knownCmp = known.displayVersion()
        isComparableVersion(offerCmp) && isComparableVersion(knownCmp) && compareVersions(offerCmp, knownCmp) == 0
    } else {
        isComparableVersion(offerCmp) && isComparableVersion(installed) && compareVersions(offerCmp, installed) == 0
    }

    // Same version either way: the catalog's own label for the installed build, or the phone's version name. The second
    // check matters when the recorded offer is missing or disagrees, which is how a phantom "3.5.5 -> 3.5.5" row appeared
    // for an app carried by both catalogs.
    val sameAsInstalled = isComparableVersion(offerCmp) && isComparableVersion(installed) && compareVersions(offerCmp, installed) == 0
    if (sameVersion || sameAsInstalled) {
        if (!enableRebuildDateCheck) return false
        val patched = isPatchedBuildApp(app)
        val installedHash = extractGitHash(installed)
        val offerHash = extractGitHash(offerOpt?.version)
            ?: extractGitHash(offerOpt?.tag)
            ?: target.variant?.name?.substringBeforeLast('.')?.let(::extractGitHash)
        if (installedHash != null && offerHash != null && installedHash.equals(offerHash, ignoreCase = true)) return false
        val separateRevisions = hasDistinctReleaseRevision(app, offerOpt)
        val commitOrRevisionBuild = installedHash != null || offerHash != null || separateRevisions
        if (!patched && !commitOrRevisionBuild) return false
        val remoteMs = parseReleaseEpochMs(target.releaseDate.ifBlank { offerOpt?.date })
        if (remoteMs <= 0L) return false

        val ownedOrLegacy = build != null && (build.sourceAppId.isBlank() || build.sourceAppId == app.id) &&
            (build.versionName == installed || compareVersions(build.versionName, installed) == 0)
        val recordedMs = if (ownedOrLegacy) parseReleaseEpochMs(build.releaseDate) else 0L
        // For patched rolling builds, two dates are required so unknown builds never guess.
        // For commit-hashed or multi-revision same-version releases (e.g. release.2 -> release.3), fall back to the
        // device install timestamp when releaseDate was not recorded yet so genuinely newer releases still surface
        // without looping on the already-installed release.
        val refMs = if (recordedMs > 0L) recordedMs else if (!patched && commitOrRevisionBuild) installedLastUpdateTime else 0L
        if (refMs <= 0L) return false
        // A rolling release serves its newest file under one link, while the date recorded with the download may come from
        // a catalog copy that had not caught up yet. An upload older than the download is the file already on the phone, so
        // the live check must not offer it again (#417). Revisions with their own tag or commit have their own links, so one
        // that was already out when an older one was downloaded is still an update.
        val otherBuild = separateRevisions || (installedHash != null && offerHash != null)
        if (patched && !otherBuild && ownedOrLegacy && build.downloadedAtMs > 0L && remoteMs <= build.downloadedAtMs) return false
        // A rebuild re-upload moves only the file's upload date. When the served option carries a
        // variant with the exact byte size of the build on the phone, it is the same build, and
        // the newer date alone is not an update (the Morphe rebuild treadmill). A verified install
        // receipt (recorded by this app for this variant) is exempt: a genuine same-day rebuild
        // can share the byte count, and its newer date must still flag.
        val verifiedReceipt = build != null && build.sourceAppId == app.id && build.variantKey.isNotEmpty() && build.variantKey == target.variantKey
        val recordedSize = build?.apkSize?.takeIf { it > 0L } ?: installedApkSize
        if (!verifiedReceipt && recordedSize > 0L && offerOpt?.variants?.any { it.size == recordedSize } == true) return false
        return remoteMs > refMs + 60_000L
    }

    // Update-match bridges when versions differ: manifest apkVersionCode & `_<N>` build suffix
    if (installedVersionCode > 0L) {
        if (target.versionCode > 0L && !isPatchedBuildApp(app)) {
            return installedVersionCode < target.versionCode
        }
        val specOffer = parseVersionSpec(offerCmp)
        val specInst = parseVersionSpec(installed)
        if (specOffer != null && specInst != null && specOffer.tier == 5 && specOffer.subRank == 3 &&
            specOffer.core == specInst.core && specOffer.nums.isNotEmpty() && specInst.tier >= 4) {
            return installedVersionCode < specOffer.nums.first()
        }
    }

    if (known != null) {
        val knownCmp = known.displayVersion()
        val c = compareVersions(offerCmp, knownCmp)
        return if (isComparableVersion(offerCmp) && isComparableVersion(knownCmp) &&
            (normalizeVersion(offerCmp) != normalizeVersion(knownCmp) || prereleaseSpec(offerCmp) != prereleaseSpec(knownCmp))) c > 0
            else !isComparableVersion(offerCmp) && offerOpt?.tag?.isNotBlank() == true && known.tag.isNotBlank() &&
                !offerOpt.tag.equals(known.tag, ignoreCase = true) && offerOpt.type == known.type
    }
    if (!isComparableVersion(offerCmp) || !isComparableVersion(installed)) return false
    return compareVersions(offerCmp, installed) > 0
}

fun isUpdateIgnored(app: AppItem, s: Settings, now: Long): Boolean {
    val ig = s.ignoredUpdates[app.id] ?: return false
    val offeredVer = preferredVersionOption(app, s.streamFor(app))?.displayVersion() ?: preferredVersion(app, s.streamFor(app))
    return when (ig.type) {
        "never" -> true
        "week" -> ig.timestamp != null && now - ig.timestamp < ONE_WEEK_MS
        // Older builds stored latestVersion, which differs from the offered build when an app lists several versions
        "version" -> isSameVersion(ig.version, offeredVer) || isSameVersion(ig.version, app.latestVersion)
        // Stay on this version: anything newer than the saved cap stays hidden
        "cap" -> compareVersions(offeredVer, ig.version) > 0
        else -> false
    }
}

/** The installer, when it is another store. Orion, the system installer screen, adb/Shizuku and unrecorded installs don't count. */
fun otherStore(id: String, s: Settings): String? = s.installSources[id]?.takeIf { p ->
    p.isNotEmpty() && p != com.orion.store.BuildConfig.APPLICATION_ID && p != "com.android.shell" && "packageinstaller" !in p && p != s.installerPackage
}

/** Orbit apps are ones the user added on purpose, so the other-stores filter never drops them. */
fun isManaged(id: String, s: Settings) = s.appManage[id] ?: (Orbit.owns(id) || !(s.skipOtherStores && otherStore(id, s) != null))

/** Hands the install of [catalogId] over to [orbitId] without reinstalling. The result is the state a fresh install from Orbit
 *  leaves behind: the Orbit entry owns the package and the catalog entry holds no install record, so it is neither listed twice
 *  nor parked under Not managed (#396). An entry without a [packageName] (a Magisk module) has no package to own, so there the
 *  catalog entry is marked unmanaged instead. */
fun transferCatalogOwnership(s: Settings, catalogId: String, orbitId: String, packageName: String? = null): Settings {
    val streams = s.appStreams[catalogId]?.let { s.appStreams + (orbitId to it) } ?: s.appStreams
    val handOffs = s.orbitHandOffs + (orbitId to catalogId)
    if (normalizePackageName(packageName).isEmpty()) return s.copy(
        installedVersions = s.installedVersions[catalogId]?.let { s.installedVersions + (orbitId to it) } ?: s.installedVersions,
        installedBuilds = s.installedBuilds[catalogId]?.let { s.installedBuilds + (orbitId to it) } ?: s.installedBuilds,
        installSources = s.installSources[catalogId]?.let { s.installSources + (orbitId to it) } ?: s.installSources,
        appStreams = streams,
        appManage = s.appManage + (catalogId to false) + (orbitId to true),
        orbitHandOffs = handOffs,
    )
    return moveInstallRecord(s, catalogId, orbitId, packageName).copy(appStreams = streams, appManage = s.appManage - orbitId, orbitHandOffs = handOffs)
}

/** Undoes [transferCatalogOwnership] when the Orbit entry is removed, so the app goes back to being tracked by the catalog. Also
 *  clears the Not managed mark that hand offs made before #396 left on the catalog entry. */
fun restoreCatalogOwnership(s: Settings, catalogId: String, orbitId: String, packageName: String?): Settings =
    moveInstallRecord(s, orbitId, catalogId, packageName).let {
        it.copy(appManage = (if (it.appManage[catalogId] == false) it.appManage - catalogId else it.appManage) - orbitId, orbitHandOffs = it.orbitHandOffs - orbitId)
    }

/** Moves everything recorded about an install from one entry to another, including who owns the package. */
private fun moveInstallRecord(s: Settings, from: String, to: String, packageName: String?): Settings {
    fun <T> Map<String, T>.moved(): Map<String, T> = this[from]?.let { this - from + (to to it) } ?: this
    val build = s.installedBuilds[from]?.let { if (it.sourceAppId == from) it.copy(sourceAppId = to) else it }
    // Ownership is looked up by the package an entry declares, installs are filed under the one found on the phone
    val owned = setOf(normalizePackageName(packageName), normalizePackageName(s.resolvedPackageNames[from])).filter { it.isNotEmpty() }.associateWith { to }
    return s.copy(
        installedVersions = s.installedVersions.moved(),
        lastRemoteVersions = s.lastRemoteVersions.moved(),
        installedBuilds = if (build != null) s.installedBuilds - from + (to to build) else s.installedBuilds,
        installSources = s.installSources.moved(),
        resolvedPackageNames = s.resolvedPackageNames.moved(),
        packageOwners = s.packageOwners + owned,
        installProvenance = s.installProvenance + owned,
    )
}

val PC_OS_FILTERS = listOf("All", "Windows", "macOS", "Linux")

fun matchesPcOs(app: AppItem, os: String): Boolean {
    if (os == "All" || app.platform != Platform.PC) return true
    val hay = buildString {
        append(app.downloadUrl).append(' ')
        app.variants.forEach { append(it.arch).append(' ').append(it.name.orEmpty()).append(' ').append(it.url).append(' ') }
        app.tags.forEach { append(it).append(' ') }
    }.lowercase()
    return when (os) {
        "Windows" -> listOf(".exe", ".msi", ".msix", "win32", "win64", "windows").any { it in hay }
        "macOS" -> listOf(".dmg", ".pkg", "macos", "osx", "darwin").any { it in hay }
        "Linux" -> listOf(".appimage", ".deb", ".rpm", ".flatpak", ".snap", ".tar.gz", ".tar.xz", "linux").any { it in hay }
        else -> true
    }
}

/** Several catalog entries can list one package (forks that kept the original application id, or builds of one app). The sync
 *  records the installed copy for one of them. For every other entry the phone's copy is somebody else's, so its page must not
 *  call it installed or offer an update from the other app's version. */
fun packageHeldByAnotherEntry(app: AppItem, s: Settings, catalog: List<AppItem>): Boolean {
    fun recorded(id: String) = !s.installedVersions[id].isNullOrEmpty()
    if (recorded(app.id) || Orbit.owns(app.id)) return false
    val key = normalizePackageName(s.resolvedPackageNames[app.id] ?: app.packageName)
    if (key.isEmpty()) return false
    return catalog.any { o -> o.id != app.id && recorded(o.id) && normalizePackageName(s.resolvedPackageNames[o.id] ?: o.packageName) == key }
}

fun pkgInfoForApp(app: AppItem, s: Settings, installedPkgs: Map<String, PkgInfo>): PkgInfo? {
    val candPkg = normalizePackageName(s.resolvedPackageNames[app.id] ?: app.packageName)
    return if (candPkg.isNotEmpty()) installedPkgs[candPkg] else null
}

fun hasAvailableUpdateForSettings(
    app: AppItem,
    s: Settings,
    installedOverride: String? = null,
    installedPkgs: Map<String, PkgInfo> = emptyMap(),
    deviceArch: String = "Universal",
    abis: List<String> = emptyList(),
): Boolean {
    val pkg = pkgInfoForApp(app, s, installedPkgs)
    // What the phone reports outranks what Orion recorded: an app updated from another store, or by itself, must stop
    // being offered the version it already runs (#336).
    val installed = pkg?.version?.takeIf { it.isNotBlank() && pkg.installed } ?: installedOverride ?: s.installedVersions[app.id]
    val build = s.installedBuilds[app.id]
    return hasAvailableUpdate(
        app = app,
        installed = installed,
        stream = s.streamFor(app),
        build = build,
        installedVersionCode = pkg?.versionCode ?: 0L,
        installedLastUpdateTime = pkg?.lastUpdateTime ?: build?.lastUpdateTime ?: 0L,
        installedApkSize = pkg?.baseApkSize ?: build?.apkSize ?: 0L,
        installedIsSplit = pkg?.isSplit ?: false,
        installerPkg = s.installSources[app.id].orEmpty(),
        enableRebuildDateCheck = s.enableRebuildDateCheck,
        deviceArch = deviceArch,
        abis = abis,
        settings = s,
    )
}

/** A same-version rebuild verdict for one app, decided once from data confirmed against the upstream source. Reading rows
 *  from a verdict instead of re-deriving them keeps them stable: mirror or prefetch writes can no longer make a patched
 *  rebuild row appear and vanish. Persisted with the settings, so a confirmed rebuild is on screen from the first frame of
 *  the next launch instead of surfacing minutes later. A different installed build invalidates it. */
@Serializable
data class RebuildVerdict(val installed: String, val buildStamp: String, val available: Boolean)

/** Identifies the installed build a verdict was decided for; a completed update changes it. */
fun installedBuildStamp(b: InstalledBuild?): String = "${b?.releaseDate.orEmpty()}|${b?.lastUpdateTime ?: 0L}"

fun availableUpdates(
    apps: List<AppItem>,
    s: Settings,
    now: Long,
    installedPkgs: Map<String, PkgInfo> = emptyMap(),
    deviceArch: String = "Universal",
    abis: List<String> = emptyList(),
    /** Verdicts from the upstream pass; a same-version rebuild row is shown only when one of them says so. */
    rebuildVerdicts: Map<String, RebuildVerdict> = emptyMap(),
): List<AppItem> {
    val raw = apps.filter { a ->
        if (TRACK_ONLY_TAG in a.tags || a.id in s.hiddenApps) return@filter false
        val inst = s.installedVersions[a.id]
        if (inst.isNullOrEmpty() || !isManaged(a.id, s)) return@filter false
        if (!hasAvailableUpdateForSettings(a, s, inst, installedPkgs, deviceArch, abis)) return@filter false
        if (isUpdateIgnored(a, s, now)) return@filter false
        // Patched rolling builds keep one version forever and rely on a live upstream verdict so mirror lag never makes rows flicker.
        // Non-patched commit-hashed or multi-revision releases (e.g. release.2 -> release.3) use their own published tags and dates.
        if (isPatchedBuildApp(a) && isSameVersion(offeredUpdateVersion(a, s), inst)) {
            val verdict = rebuildVerdicts[a.id] ?: return@filter false
            if (verdict.installed != inst || verdict.buildStamp != installedBuildStamp(s.installedBuilds[a.id]) || !verdict.available) return@filter false
        }
        true
    }
    // One update per package. When the same install is both a catalog app and an Orbit entry, the
    // Orbit one wins: the user added it on purpose, and the Orbit tab lists updates by Orbit id, so
    // keeping the catalog copy made the update invisible there while a tracker following only the
    // user's source showed it at once.
    val byPkg = LinkedHashMap<String, AppItem>()
    for (a in raw) {
        val k = normalizePackageName(s.resolvedPackageNames[a.id] ?: a.packageName).ifEmpty { a.id }
        val prev = byPkg[k]
        if (prev == null || (!Orbit.owns(prev.id) && Orbit.owns(a.id))) byPkg[k] = a
    }
    return byPkg.values.toList()
}

/** The version an update row will install, resolved with the settings that decided the update exists. Rows used to resolve
 *  it again on their own, which could name the installed version itself ("3.5.5 -> 3.5.5") when the channel resolved
 *  differently at render time. */
fun offeredUpdateVersion(app: AppItem, s: Settings): String =
    (preferredVersionOption(app, s.streamFor(app))?.displayVersion() ?: app.latestVersion).removePrefix("v")

/** The API address of one file inside a GitHub release payload. Private repos serve this, not the public download link. */
fun githubAssetApiUrl(root: kotlinx.serialization.json.JsonElement, fileName: String): String? {
    val o = root as? kotlinx.serialization.json.JsonObject ?: return null
    val want = java.net.URLDecoder.decode(fileName.substringBefore('?').substringAfterLast('/').replace("+", "%2B"), "UTF-8").lowercase()
    if (want.isEmpty()) return null
    return (o["assets"] as? kotlinx.serialization.json.JsonArray).orEmpty().firstNotNullOfOrNull { e ->
        val a = e as? kotlinx.serialization.json.JsonObject ?: return@firstNotNullOfOrNull null
        val n = (a["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (n.equals(want, true)) (a["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("http") } else null
    }
}
// endregion

// region install problems, in words anyone gets
/** Why an APK can't go over what is already on the phone: a different signer installed here, hidden in another profile, or built in. */
enum class Clash { INSTALLED, HIDDEN, SYSTEM }

private const val HIDDEN_SPOTS = "Secure Folder, a Work profile, Dual apps or Second space"
private fun hiddenSpots(ctx: Context) = ctx.getString(R.string.logic_hidden_spots)

fun isVersionCodeDowngrade(archiveCode: Long, installedCode: Long?): Boolean =
    installedCode != null && archiveCode > 0L && archiveCode < installedCode

fun clashText(ctx: Context, c: Clash, name: String): Pair<String, String> = when (c) {
    Clash.INSTALLED -> ctx.getString(R.string.logic_clash_installed_title, name) to
        ctx.getString(R.string.logic_clash_installed_body, name)
    Clash.HIDDEN -> ctx.getString(R.string.logic_clash_hidden_title, name) to
        ctx.getString(R.string.logic_clash_hidden_body, name, hiddenSpots(ctx))
    Clash.SYSTEM -> ctx.getString(R.string.logic_clash_system_title, name) to
        ctx.getString(R.string.logic_clash_system_body, name)
}

/** Turns pm, adb and PackageInstaller failures into a title and a plain explanation. */
fun installFailureText(msg: String?, name: String): Pair<String, String> {
    val m = (msg ?: "").trim(); val l = m.lowercase()
    fun has(vararg k: String) = k.any { it.lowercase() in l }
    return when {
        has("UPDATE_INCOMPATIBLE", "signatures do not match", "SHARED_USER_INCOMPATIBLE", "INCONSISTENT_CERTIFICATES") -> "$name could not be installed" to
            "Another copy of $name on this phone is from a different maker (like Play Store or another mod), and Android won't put this one over it.\n\nFix: uninstall the current $name. Already did? A hidden copy may still be in $HIDDEN_SPOTS. Remove it there too, then try again."
        has("VERSION_DOWNGRADE") -> "Your $name is newer" to "The $name on your phone is a newer version than this one, and Android won't go back to an older version. Uninstall it first if you really want this one."
        has("INSUFFICIENT_STORAGE", "not enough space") -> "Phone storage is full" to "There isn't enough free space to install $name. Delete a few things and try again."
        has("OLDER_SDK", "requires newer sdk") -> "Your Android is too old for this" to "This $name needs a newer Android version than your phone has."
        has("NO_MATCHING_ABIS", "CPU_ABI") -> "Wrong build for your phone" to "This $name was built for a different phone processor. Pick another architecture on the app page."
        has("DUPLICATE_PERMISSION", "CONFLICTING_PROVIDER", "DUPLICATE_PACKAGE") -> "Another app is in the way" to "Another installed app already uses a part $name needs, usually a different version of the same mod. Uninstall that one first."
        has("USER_RESTRICTED") -> "Your phone blocked the install" to "A phone setting stopped it. On Xiaomi, turn on \"Install via USB\" in Developer options. Work or parental rules can block installs too."
        has("VERIFICATION_FAILURE", "ABORTED", "VERIFICATION_TIMEOUT") -> "Android's security check stopped it" to "Play Protect or your phone's own scanner blocked $name. You can try again and choose Install anyway if it asks."
        has("PARSE", "CORRUPT", "invalid", "INVALID_APK") -> "The file is damaged" to "The downloaded file isn't a working app. Delete it and download again."
        has("stream closed", "stream error", "broken pipe") -> "The install connection dropped" to "The APK for $name is still saved. The silent install closed before Android finished reading the file.\n\nFix: install it with the system installer. The saved file is used, so it is not downloaded again."
        has("Shizuku") -> "Shizuku isn't ready" to "The silent install needs Shizuku running and allowed. Open Shizuku, start it, then try again."
        else -> "$name could not be installed" to (Regex("INSTALL_[A-Z_]+").find(m)?.value?.let { "Android said: $it" } ?: m.ifBlank { "Android did not say why." }).take(200)
    }
}

fun installFailureText(ctx: Context, msg: String?, name: String): Pair<String, String> {
    val m = msg.orEmpty(); val l = m.lowercase()
    fun has(vararg k: String) = k.any { it.lowercase() in l }
    return when {
        has("UPDATE_INCOMPATIBLE", "signatures do not match", "SHARED_USER_INCOMPATIBLE", "INCONSISTENT_CERTIFICATES") -> ctx.getString(R.string.logic_fail_could_not_install, name) to
            ctx.getString(R.string.logic_fail_signer_body, name, hiddenSpots(ctx))
        has("VERSION_DOWNGRADE") -> ctx.getString(R.string.logic_fail_downgrade_title, name) to ctx.getString(R.string.logic_fail_downgrade_body, name)
        has("INSUFFICIENT_STORAGE", "not enough space") -> ctx.getString(R.string.logic_fail_storage_title) to ctx.getString(R.string.logic_fail_storage_body, name)
        has("OLDER_SDK", "requires newer sdk") -> ctx.getString(R.string.logic_fail_old_android_title) to ctx.getString(R.string.logic_fail_old_android_body, name)
        has("NO_MATCHING_ABIS", "CPU_ABI") -> ctx.getString(R.string.logic_fail_abi_title) to ctx.getString(R.string.logic_fail_abi_body, name)
        has("DUPLICATE_PERMISSION", "CONFLICTING_PROVIDER", "DUPLICATE_PACKAGE") -> ctx.getString(R.string.logic_fail_conflict_title) to
            ctx.getString(R.string.logic_fail_conflict_body, name)
        has("USER_RESTRICTED") -> ctx.getString(R.string.logic_fail_restricted_title) to
            ctx.getString(R.string.logic_fail_restricted_body)
        has("VERIFICATION_FAILURE", "ABORTED", "VERIFICATION_TIMEOUT") -> ctx.getString(R.string.logic_fail_verify_title) to ctx.getString(R.string.logic_fail_verify_body, name)
        has("PARSE", "CORRUPT", "invalid", "INVALID_APK") -> ctx.getString(R.string.logic_fail_damaged_title) to ctx.getString(R.string.logic_fail_damaged_body)
        has("stream closed", "stream error", "broken pipe") -> ctx.getString(R.string.logic_fail_stream_closed_title) to ctx.getString(R.string.logic_fail_stream_closed_body, name)
        has("Shizuku") -> ctx.getString(R.string.logic_fail_shizuku_title) to ctx.getString(R.string.logic_fail_shizuku_body)
        else -> ctx.getString(R.string.logic_fail_could_not_install, name) to (Regex("INSTALL_[A-Z_]+").find(m)?.value?.let { ctx.getString(R.string.logic_fail_android_said, it) } ?: m.ifBlank { ctx.getString(R.string.logic_fail_no_reason) }).take(200)
    }
}

/** Android failure codes that [installFailureText] explains. They must reach the user, not be treated as a cancelled install that only needs a re-check. */
fun isActionableInstallFailure(msg: String): Boolean = listOf(
    "NO_MATCHING_ABIS", "CPU_ABI", "VERSION_DOWNGRADE", "INSUFFICIENT_STORAGE", "OLDER_SDK",
    "DUPLICATE_PERMISSION", "DUPLICATE_PACKAGE", "CONFLICTING_PROVIDER", "USER_RESTRICTED",
    "VERIFICATION_FAILURE", "VERIFICATION_TIMEOUT",
).any { it in msg }

/** The failure behind [code], the result Android's installer screen hands back, when Play Protect or another verifier stopped the
 *  install. Asking a second time cannot help there. Null for every other result, a cancel included. */
fun verifierBlock(code: Int): String? = when (code) {
    -21 -> "INSTALL_FAILED_VERIFICATION_TIMEOUT"
    -22 -> "INSTALL_FAILED_VERIFICATION_FAILURE"
    else -> null
}
// endregion

fun sanitizeDownloadUrl(url: String?): String {
    val t = url?.trim().orEmpty()
    if (t.isEmpty()) return "#"
    fun web(s: String) = runCatching { URI(s).takeIf { it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrEmpty() }?.let { s } }.getOrNull()
    // Some hosts publish file links with raw spaces or brackets ("…/Photomath v8.48.0 (PREMIUM).apk"), which URI rejects: the link
    // is then read again with only the characters a URL cannot hold percent-encoded, and everything else stays as it was.
    return web(t) ?: web(ILLEGAL_URL_CHARS.replace(t) { m -> m.value.toByteArray(Charsets.UTF_8).joinToString("") { b -> "%%%02X".format(b.toInt() and 0xff) } }) ?: "#"
}

private val ILLEGAL_URL_CHARS = Regex("[^A-Za-z0-9\\-._~:/?#@!$&'()*+,;=%]")

// region deep links
object Share {
    const val BADGE_BASE = "https://rookieenough.github.io/Orion-Data"
    const val BADGE_IMG = "https://raw.githubusercontent.com/RookieEnough/Orion-Store/main/assets/orion-badge.png"
    fun deepLink(id: String) = "orionstore://app/${enc(id)}"
    /** Short and clean: the page reads only the id. redirect.html stays up for old links. */
    fun webLink(id: String) = "$BADGE_BASE/app/?id=${enc(id)}"
    fun markdown(web: String) = "[![Get it on Orion Store]($BADGE_IMG)]($web)"
    fun html(web: String) = "<a href=\"$web\">\n  <img src=\"$BADGE_IMG\" alt=\"Get it on Orion Store\" height=\"60\">\n</a>"
}
// endregion

// region discovery
private val NON_ALNUM = Regex("[^a-z0-9\\s]+"); private val SPACES = Regex("\\s+")
private fun norm(v: String) = v.lowercase().replace(NON_ALNUM, " ").replace(SPACES, " ").trim()

/** Maps category aliases/typos onto canonical catalog categories so filter pills and cards stay disjoint without duplicate buckets. */
fun canonicalCategory(raw: String): String = when (norm(raw)) {
    "utilities", "utility" -> "Utility"
    "media", "streaming" -> "Media"
    "productivity" -> "Productivity"
    "music" -> "Music"
    "customization" -> "Customization"
    "privacy" -> "Privacy"
    "social" -> "Social"
    "developer", "development" -> "Development"
    "reading" -> "Reading"
    "games" -> "Games"
    "anime" -> "Anime"
    "health" -> "Health"
    "educational", "education" -> "Education"
    "browsers" -> "Browsers"
    "tv" -> "TV"
    else -> raw.trim().ifEmpty { "Utility" }
}

private class CategoryStyle(val id: String, val label: String, val icon: String, val accent: String, val gradient: List<String>)
/** An app's normalized canonical category, explicit tags and search text, built once per app instance and cached. */
private class Normed(val src: AppItem) {
    private val a get() = src
    val cat = norm(canonicalCategory(a.category))
    val rawCat = norm(a.category)
    val tags = a.tags.map(::norm)
    /** Padded with spaces so whole-word checks never split subwords. */
    val hay by lazy { " " + norm("${a.name} ${a.description} ${a.tags.joinToString(" ")}") + " " }
}

private val CATEGORY_STYLES = listOf(
    CategoryStyle("utility", "Utility", "fa-toolbox", "#94a3b8", listOf("#475569", "#0f172a")),
    CategoryStyle("media", "Media", "fa-film", "#fb923c", listOf("#f97316", "#ef4444")),
    CategoryStyle("productivity", "Productivity", "fa-briefcase", "#06b6d4", listOf("#06b6d4", "#3b82f6")),
    CategoryStyle("music", "Music", "fa-headphones", "#f472b6", listOf("#ec4899", "#8b5cf6")),
    CategoryStyle("customization", "Customization", "fa-wand-magic-sparkles", "#c084fc", listOf("#a855f7", "#6366f1")),
    CategoryStyle("privacy", "Privacy", "fa-user-shield", "#2dd4bf", listOf("#14b8a6", "#06b6d4")),
    CategoryStyle("social", "Social", "fa-comments", "#60a5fa", listOf("#3b82f6", "#6366f1")),
    CategoryStyle("development", "Development", "fa-code", "#f59e0b", listOf("#f59e0b", "#f97316")),
    CategoryStyle("reading", "Reading", "fa-book-open", "#22c55e", listOf("#22c55e", "#84cc16")),
    CategoryStyle("games", "Games", "fa-gamepad", "#f43f5e", listOf("#e11d48", "#be123c")),
    CategoryStyle("anime", "Anime", "fa-dragon", "#a78bfa", listOf("#8b5cf6", "#ec4899")),
    CategoryStyle("health", "Health", "fa-heart-pulse", "#34d399", listOf("#10b981", "#14b8a6")),
    CategoryStyle("education", "Education", "fa-graduation-cap", "#38bdf8", listOf("#0284c7", "#2563eb")),
    CategoryStyle("browsers", "Browsers", "fa-globe", "#818cf8", listOf("#6366f1", "#4f46e5")),
).associateBy { it.id }

private val LEGACY_MOVIE_KEYWORDS = listOf("movie", "movies", "film", "cinema", "video", "videos", "watch", "netflix", "twitch", "youtube", "streamflix")

private val normCache = java.util.concurrent.ConcurrentHashMap<String, Normed>()
private fun normed(a: AppItem) = normCache[a.id]?.takeIf { it.src === a } ?: Normed(a).also { normCache[a.id] = it }

/** Filters strictly by canonical category (or explicit tag) so Music apps and unrelated utilities never leak across category pills. */
fun categoryFilter(category: String): (AppItem) -> Boolean {
    if (category.isEmpty() || category == "All") return { true }
    val rawNorm = norm(category)
    if (rawNorm == "movies") {
        // Legacy "Movies" saved state/deep link: strictly scoped to Media/Movies/Streaming video apps, never Music or Utilities
        return { a ->
            val n = normed(a)
            n.rawCat == "movies" || "movies" in n.tags ||
                (n.cat == "media" && n.hay.let { h -> LEGACY_MOVIE_KEYWORDS.any { " $it " in h } })
        }
    }
    val canonicalNorm = norm(canonicalCategory(category))
    return { a ->
        val n = normed(a)
        n.cat == canonicalNorm || n.rawCat == rawNorm || canonicalNorm in n.tags || rawNorm in n.tags
    }
}

fun appMatchesCategoryFilter(a: AppItem, category: String) = categoryFilter(category)(a)

fun homepageCategoryCards(apps: List<AppItem>, limit: Int = 10): List<CategoryCard> {
    val counts = apps.groupingBy { canonicalCategory(it.category) }.eachCount()
    return counts.entries
        .filter { (cat, count) -> count > 0 && !cat.equals("All", ignoreCase = true) }
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenComparator { a, b -> collator.compare(a.key, b.key) })
        .map { (cat, count) ->
            val key = norm(cat)
            val style = CATEGORY_STYLES[key]
            if (style != null) {
                CategoryCard(style.id, cat, style.icon, count, style.accent, style.gradient)
            } else {
                CategoryCard("raw-${key.replace(SPACES, "-")}", cat, if ("social" in key) "fa-comments" else if ("media" in key) "fa-photo-film" else "fa-layer-group", count, "#64748b", listOf("#334155", "#0f172a"))
            }
        }
        .take(limit)
}

private val CATEGORY_STRINGS = mapOf(
    "all" to R.string.cat_all,
    "anime" to R.string.cat_anime,
    "automation" to R.string.cat_automation,
    "browsers" to R.string.cat_browsers,
    "communication" to R.string.cat_communication,
    "customization" to R.string.cat_customization,
    "developer" to R.string.cat_developer,
    "development" to R.string.cat_development,
    "education" to R.string.cat_education,
    "educational" to R.string.cat_educational,
    "entertainment" to R.string.cat_entertainment,
    "files" to R.string.cat_files,
    "finance" to R.string.cat_finance,
    "games" to R.string.cat_games,
    "health" to R.string.cat_health,
    "lifestyle" to R.string.cat_lifestyle,
    "media" to R.string.cat_media,
    "movies" to R.string.cat_movies,
    "music" to R.string.cat_music,
    "navigation" to R.string.cat_navigation,
    "network" to R.string.cat_network,
    "news" to R.string.cat_news,
    "photography" to R.string.cat_photography,
    "privacy" to R.string.cat_privacy,
    "productivity" to R.string.cat_productivity,
    "reading" to R.string.cat_reading,
    "security" to R.string.cat_security,
    "social" to R.string.cat_social,
    "system" to R.string.cat_system,
    "tools" to R.string.cat_tools,
    "utilities" to R.string.cat_utilities,
    "utility" to R.string.cat_utility,
)

/** Localized display label for standard store categories while keeping filter keys canonical. */
fun localizedCategory(ctx: Context?, raw: String): String {
    if (ctx == null || raw.isBlank()) return raw
    return CATEGORY_STRINGS[raw.trim().lowercase()]?.let { ctx.getString(it) } ?: raw
}

fun availableFilterCategories(apps: List<AppItem>): List<String> {
    val counts = apps.groupingBy { canonicalCategory(it.category) }.eachCount()
    val ordered = counts.entries
        .filter { (cat, count) -> count > 0 && !cat.equals("All", ignoreCase = true) }
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenComparator { a, b -> collator.compare(a.key, b.key) })
        .map { it.key }
    return (listOf("All") + ordered).distinctBy(::norm)
}
// endregion

// region device arch
enum class Arch { ARM64, ARMv7, x64, x86, Universal, Unknown }

fun normalizeArch(arch: String?): Arch {
    val l = arch?.lowercase()?.trim() ?: return Arch.Unknown
    return when {
        "arm64" in l || "aarch64" in l || "v8a" in l || "armv8" in l || "arm-v8" in l || "arm8" in l -> Arch.ARM64
        "armeabi" in l || "armv7" in l || "arm-v7" in l || "arm7" in l || "v7a" in l || l == "arm" -> Arch.ARMv7
        "x86_64" in l || "x86-64" in l || "x64" in l || "amd64" in l -> Arch.x64
        "x86" in l || "i386" in l || "i686" in l -> Arch.x86
        "universal" in l || "all" in l || l == "any" || "tv" in l -> Arch.Universal
        else -> Arch.Unknown
    }
}

fun friendlyArch(arch: String) = when (normalizeArch(arch)) {
    Arch.ARM64 -> "ARMv8a (64-bit)"; Arch.ARMv7 -> "ARMv7a (32-bit)"; Arch.x64 -> "x86_64 (64-bit)"; Arch.x86 -> "x86 (32-bit)"
    Arch.Universal -> "Universal"; Arch.Unknown -> arch.uppercase().ifEmpty { "Unknown" }
}

/** @return compatible to recommended */
fun archCompat(variant: String, device: String, abis: List<String>): Pair<Boolean, Boolean> {
    val v = normalizeArch(variant); val d = normalizeArch(device)
    if (v == d && d != Arch.Unknown) return true to true
    if (v == Arch.Universal) return true to (d == Arch.Unknown)
    val lv = variant.lowercase().trim()
    abis.forEach { abi -> if (v == normalizeArch(abi) || lv.contains(abi.lowercase())) return true to (abi == abis.first()) }
    if ((d == Arch.ARM64 && v == Arch.ARMv7) || (d == Arch.x64 && v == Arch.x86)) return true to false
    return false to false
}

/** Compatibility of a *secondary* APK: the files an app's own filter left out (SystemWebView builds beside a browser, for
 *  one). They keep the compatibility hint but are never the recommended pick, however well their architecture matches. */
fun secondaryArchCompat(variant: String, device: String, abis: List<String>): Pair<Boolean, Boolean> =
    archCompat(variant, device, abis).let { it.first to false }

private val ARCH_KEYWORDS = listOf(
    "arm64", "aarch64", "armv8", "arm-v8", "arm8", "v8a",
    "armv7", "arm-v7", "arm7", "armeabi", "v7a",
    "x86_64", "x86-64", "x64", "amd64", "x86", "i386", "i686",
    "universal", "android-tv", "androidtv", "atv", "tv", "release", "debug", "beta", "nightly"
)
private val ARCH_KW_REGEX = Regex("""(?:^|[-_.\s])(${ARCH_KEYWORDS.joinToString("|") { Regex.escape(it) }})(?=$|[-_.\s])""", RegexOption.IGNORE_CASE)

/** Filters out checksums, signatures, metadata and non-Android assets from variant pickers while keeping extensionless redirect links. */
fun isInstallableVariant(v: AppVariant): Boolean {
    // One implementation with the catalog's own asset filter, so a name the data layer dropped can never
    // reappear in a picker (and the reverse).
    val raw = v.name.ifBlank { v.url }
    if (raw.isBlank() || CatalogProcessor.assetLeaf(raw).isEmpty()) return true
    return CatalogProcessor.isInstallerAsset(raw)
}

private val VARIANT_TOKEN = Regex("""[^-_. ]+""")

private fun variantStem(v: AppVariant): String =
    v.name.ifBlank { v.url.substringBefore('?').substringBefore('#').substringAfterLast('/') }
        .replace(Regex("""\.(apk[sm]?|xapk)$""", RegexOption.IGNORE_CASE), "")

private fun baseVariantArchLabel(v: AppVariant): String {
    // TV builds carry their real ABI in arch now, so the label comes from form factor
    if (variantFormFactor(v) == FormFactor.TV) return "TV"
    val raw = v.name.ifBlank { v.url.substringBefore('?').substringBefore('#').substringAfterLast('/') }
    val arch = if (v.name.isNotBlank()) {
        CatalogProcessor.determineArch(v.name, v.product)
    } else if (raw.isNotBlank() && ("." in raw || CatalogProcessor.determineArch(raw, v.product) != "Universal")) {
        CatalogProcessor.determineArch(raw, v.product)
    } else {
        v.arch
    }
    val chosen = if (v.name.isBlank() && arch == "Universal" && v.arch in setOf("ARM64", "ARMv8a", "ARMv7", "ARMv7a", "x86_64", "x64", "x86", "TV")) v.arch else arch
    return when {
        "tv" in chosen.lowercase() -> "TV"
        normalizeArch(chosen) == Arch.ARM64 -> "ARMv8a"
        normalizeArch(chosen) == Arch.ARMv7 -> "ARMv7a"
        normalizeArch(chosen) == Arch.x64 -> "x86_64"
        normalizeArch(chosen) == Arch.x86 -> "x86"
        else -> "Universal"
    }
}

private fun variantDisambiguator(v: AppVariant, siblings: List<AppVariant>): String? {
    val stems = siblings.map(::variantStem)
    val tokenized = stems.map { VARIANT_TOKEN.findAll(it).toList() }
    val minLen = tokenized.minOfOrNull { it.size } ?: 0
    var prefixCount = 0
    while (prefixCount < minLen && tokenized.all { it[prefixCount].value == tokenized[0][prefixCount].value }) {
        prefixCount++
    }
    val remainings = tokenized.map { it.drop(prefixCount) }
    val minRem = remainings.minOfOrNull { it.size } ?: 0
    var suffixCount = 0
    while (suffixCount < minRem && remainings.all {
        it[it.size - 1 - suffixCount].value == remainings[0][remainings[0].size - 1 - suffixCount].value
    }) {
        suffixCount++
    }
    fun flavorAt(idx: Int): String {
        val tokens = tokenized[idx]
        val end = tokens.size - suffixCount
        return if (end > prefixCount) {
            stems[idx].substring(tokens[prefixCount].range.first, tokens[end - 1].range.last + 1).trim('-', '_', '.', ' ')
        } else {
            "default"
        }
    }
    val myIdx = siblings.indexOfFirst { it === v }.takeIf { it >= 0 }
        ?: siblings.indexOfFirst { it == v }.takeIf { it >= 0 }
        ?: return null
    val rawFlavors = siblings.indices.map(::flavorAt)
    val myFlavor = rawFlavors[myIdx]
    if (rawFlavors.count { it == myFlavor } > 1) {
        val hosts = siblings.map { runCatching { URI(it.url).host?.removePrefix("www.").orEmpty() }.getOrDefault("") }
        val h = hosts[myIdx]
        if (h.isNotBlank() && hosts.count { it == h } == 1) {
            return if (myFlavor == "default" || rawFlavors.all { it == "default" }) h else "$myFlavor · $h"
        }
    }
    return myFlavor
}

/** Strict variant display label: returns "ARMv7a", "ARMv8a", "TV", or "Universal", appending only the distinguishing build token when siblings collide. */
fun variantLabel(v: AppVariant, all: List<AppVariant> = emptyList()): String {
    val base = baseVariantArchLabel(v)
    if (all.size <= 1) return base
    val siblings = all.filter { baseVariantArchLabel(it) == base }
    if (siblings.size <= 1) return base
    val extra = variantDisambiguator(v, siblings)?.takeIf { it.isNotBlank() } ?: return base
    // The distinguishing token sometimes just repeats the base ("Universal · universal", "Universal · all",
    // or compound "Universal · full-universal" / "Universal · foss-universal" on SimpMusic, #337).
    val clean = if (base == "Universal") {
        extra.replace(REDUNDANT_UNIVERSAL_TOKEN, "").trim('-', '_', '.', ' ').ifBlank { extra }
    } else extra
    if (clean.equals(base, ignoreCase = true) || (base == "Universal" && clean.lowercase() in setOf("universal", "all"))) return base
    return "$base · $clean"
}

private val REDUNDANT_UNIVERSAL_TOKEN = Regex("""(?:^|[-_. ])universal(?=$|[-_. ])""", RegexOption.IGNORE_CASE)

enum class FormFactor { PHONE, TV, WATCH }

private val TV_BUILD_WORD = Regex("""(?:^|[^a-z])(?:android[-_ ]?tv|atv|tv)(?:$|[^a-z])""", RegexOption.IGNORE_CASE)
private val TV_BUILD_CAMEL = Regex("""[a-z]TV(?:$|[^A-Za-z])""")
private val WATCH_BUILD_WORD = Regex("""(?:^|[^a-z])(?:wear(?:[-_ ]?os)?|watch)(?:$|[^a-z])""", RegexOption.IGNORE_CASE)
private val WATCH_BUILD_CAMEL = Regex("""[a-z]Wear(?:$|[^A-Za-z])""")

/** Which kind of device a build is made for, judged from its file name only ("AudifyTV-1.9.6.apk" is TV, "AudifyWear" is a watch). */
fun variantFormFactor(v: AppVariant): FormFactor {
    val full = v.name.ifBlank { v.url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/') }
    // The app's own name is not a build marker: "OwnTV-Mobile-v1.1.2.apk" is a phone build of an app called OwnTV Mobile
    val n = v.product.split(' ').filter { it.isNotEmpty() }.fold(full) { acc, w -> acc.replace(w, "", ignoreCase = true) }
    return when {
        TV_BUILD_WORD.containsMatchIn(n) || TV_BUILD_CAMEL.containsMatchIn(n) -> FormFactor.TV
        WATCH_BUILD_WORD.containsMatchIn(n) || WATCH_BUILD_CAMEL.containsMatchIn(n) -> FormFactor.WATCH
        else -> FormFactor.PHONE
    }
}

/** Puts builds made for [device] first and marks only those as recommended. When no build matches the device (a phone-only app on
 *  a TV), the list is left as it was, so the architecture recommendation still applies. */
fun applyFormFactor(list: List<Pair<AppVariant, Pair<Boolean, Boolean>>>, device: FormFactor): List<Pair<AppVariant, Pair<Boolean, Boolean>>> {
    if (list.none { variantFormFactor(it.first) == device }) return list
    return list.map { (v, c) -> v to (c.first to (c.second && variantFormFactor(v) == device)) }
        .sortedByDescending { variantFormFactor(it.first) == device }
}

/**
 * The variant the lock may pick without asking, or null when the user should choose.
 * The lock answers the architecture question only, never the flavor question: candidates
 * are every locked-arch build across primary and keyword-filtered secondary variants,
 * and silent download happens only when exactly one such build exists and it is a
 * primary. Several flavors sharing the locked arch (full vs foss, or a standard build
 * the listing keyword pushed into secondary beside an fdroid primary) open the picker,
 * as does a lone secondary build, which the user should see and tap themselves.
 */
fun lockedVariantPick(
    picks: List<AppVariant>,
    secondary: List<AppVariant>,
    s: Settings,
    device: FormFactor = if (Device.isTv) FormFactor.TV else FormFactor.PHONE,
): AppVariant? {
    if (!s.lockVariant || s.preferredVariant.isEmpty()) return null
    val wantTv = device == FormFactor.TV || s.preferredVariant.equals("TV", true)
    val allMatches = (picks + secondary.filter(::isInstallableVariant))
        .distinctBy { it.url }
        .filter { it.arch.equals(s.preferredVariant, true) }
    // On a phone/tablet, TV builds (e.g. BitChordTV-arm64-v8a) belong in extra APKs and must not
    // trigger the picker against a single phone build of the locked architecture (#337).
    val scoped = if (!wantTv) allMatches.filter { variantFormFactor(it) == FormFactor.PHONE }.ifEmpty { allMatches }
        else allMatches.filter { variantFormFactor(it) == FormFactor.TV }.ifEmpty { allMatches }
    val only = scoped.singleOrNull() ?: return null
    if (picks.none { it.url == only.url }) return null
    // A TV or watch build is a different form factor, not the locked phone arch flavor
    if (variantFormFactor(only) != FormFactor.PHONE && !s.preferredVariant.equals("TV", true)) return null
    return only
}

/** Splits variant picker rows for a locked arch. The sheet shows locked-arch builds from both
 *  primary and secondary variants, ordered by flavor rank, because a listing keyword can push
 *  the standard build into secondary while an fdroid flavor stays primary; the lock the user
 *  set should surface the best flavor of their arch, not whichever the keyword kept. Other-arch
 *  and wrong-form-factor builds tuck into the hidden "show all APKs" section so nothing becomes
 *  unreachable. When no locked-arch build exists anywhere the full primary list shows, never an
 *  empty picker, and secondary builds keep their existing hidden behavior. */
fun lockedPickerSplit(
    primary: List<AppVariant>,
    secondary: List<AppVariant>,
    s: Settings,
    device: FormFactor = if (Device.isTv) FormFactor.TV else FormFactor.PHONE,
): Pair<List<AppVariant>, List<AppVariant>> {
    val primaryUrls = primary.mapTo(HashSet()) { it.url }
    val extra = secondary.filter { it.url !in primaryUrls }.distinctBy { it.url }
    if (!s.lockVariant || s.preferredVariant.isEmpty()) return primary to extra
    val pool = (primary + extra).distinctBy { it.url }
    val archMatches = pool.filter { it.arch.equals(s.preferredVariant, true) }
        .sortedBy { CatalogProcessor.flavorRank(it.name.ifBlank { it.url }) }
    if (archMatches.isEmpty()) return primary to extra
    val wantTv = device == FormFactor.TV || s.preferredVariant.equals("TV", true)
    val shown = if (!wantTv) archMatches.filter { variantFormFactor(it) == FormFactor.PHONE }.ifEmpty { archMatches }
        else archMatches.filter { variantFormFactor(it) == FormFactor.TV }.ifEmpty { archMatches }
    val shownUrls = shown.mapTo(HashSet()) { it.url }
    return shown to pool.filter { it.url !in shownUrls }
}

/** Chooses the best installable variant for this device: locked preferred architecture first (when enabled and present),
 *  then recommended ABI, then compatible ABI. */
fun pickVariant(variants: List<AppVariant>, s: Settings, deviceArch: String, abis: List<String>): AppVariant? {
    val pool = variants.filter(::isInstallableVariant).ifEmpty { variants }
    if (pool.isEmpty()) return null
    lockedVariantPick(pool, emptyList(), s)?.let { return it }
    return pool.firstOrNull { archCompat(it.arch, deviceArch, abis).second }
        ?: pool.firstOrNull { archCompat(it.arch, deviceArch, abis).first }
        ?: pool.firstOrNull()
}
// endregion

// region images
val IMAGE_EXT = listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".avif", ".svg")

fun isLocalMediaUri(url: String?): Boolean = url?.trim()?.let { it.startsWith("file:") || it.startsWith("/") } == true

fun explainRejectedImageLink(url: String?): String? {
    val t = url?.trim().orEmpty()
    if (t.isEmpty()) return null
    if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(t)) return "Link must start with http:// or https://"
    val u = runCatching { URI(t) }.getOrNull()?.takeIf { !it.host.isNullOrEmpty() } ?: return "Link is not a valid URL."
    val host = u.host.lowercase(); val path = u.rawPath.orEmpty()
    if (host.startsWith("private-user")) return "Private-user links are not accepted. Use a public image link."
    val ok = IMAGE_EXT.any { path.lowercase().endsWith(it) } ||
        (host.endsWith("googleusercontent.com") && path.startsWith("/play-lh")) ||
        host == "raw.githubusercontent.com" || host == "camo.githubusercontent.com" || host == "user-images.githubusercontent.com" ||
        ((host == "github.com" || host.endsWith(".github.com")) && path.startsWith("/user-attachments/assets/")) ||
        ((host.endsWith("gitlab.com") || host.endsWith("gitlab.io")) && "/-/raw/" in path) ||
        (host == "codeberg.org" && "/raw/branch/" in path)
    return if (ok) null else "Only image links are accepted (jpg/png/webp/gif/bmp/avif/svg, Play Store scraped links, or GitHub/GitLab/Codeberg image links)."
}

private val PLAY_SIZE = Regex("=[swh]\\d+"); private val PLAY_SIZE_TAIL = Regex("=[swh]\\d+[^/]*$")
fun optimizedImageUrl(url: String?, width: Int? = null, height: Int? = null): String {
    if (url.isNullOrEmpty()) return ""
    if (url.startsWith("data:") || url.startsWith("blob:") || url.startsWith("file:") || url.startsWith("/")) return url
    // Play images resize on Google's own CDN: ask for the display size directly instead of a full-size fetch transcoded by the proxy.
    if ("googleusercontent.com" in url || "ggpht.com" in url) {
        val base = if (PLAY_SIZE.containsMatchIn(url)) url.replace(PLAY_SIZE_TAIL, "") else url
        return base + "=" + (listOfNotNull(width?.let { "w$it" }, height?.let { "h$it" }).ifEmpty { listOf("w2560", "h1440") }).joinToString("-") + "-rw"
    }
    val src = url
    val q = when { width != null && width <= 112 -> 60; width != null && width < 200 -> 68; else -> 95 }
    return buildString {
        append("https://wsrv.nl/?url=${enc(src)}&output=webp&q=$q&l=1&il=${if (width != null && width < 200) 0 else 1}&maxage=31d&n=-1")
        width?.let { append("&w=$it") }; height?.let { append("&h=$it") }
    }
}
// endregion

fun generateSignature(data: Map<String, Any?>): String =
    sha256Hex((data.keys.sorted().joinToString("|") { "$it:${data[it]}" } + "ORION_OMEGA_PROTOCOL_X9_SECURE_HASH_V1").toByteArray())

// region change requests
data class ChangeField(val key: String, val label: String, val hint: String, val group: String, val kind: String)

private val COMMON_FIELDS = listOf(
    ChangeField("name", "App name", "Visible title", "Basics", "text"), ChangeField("author", "Developer or author", "Creator credit", "Basics", "text"),
    ChangeField("description", "Description", "Store description", "Basics", "textarea"), ChangeField("icon", "Icon URL", "Direct image URL", "Media", "url"),
    ChangeField("screenshots", "Screenshot URLs", "One URL per line", "Media", "urls"), ChangeField("downloadUrl", "Download or source URL", "Working project page", "Source", "url"),
    ChangeField("repoUrl", "Repository URL", "Main repository or website", "Source", "url"), ChangeField("githubRepo", "GitHub repository", "owner/repo or URL", "Source", "text"),
    ChangeField("gitlabRepo", "GitLab project", "Group/project or URL", "Source", "text"), ChangeField("codebergRepo", "Codeberg repository", "owner/repo or URL", "Source", "text"),
    ChangeField("officialSite", "Official website", "Product page", "Source", "url"), ChangeField("category", "Category", "Store category", "Catalog", "text"),
    ChangeField("platform", "Platform", "Android, TV or PC", "Catalog", "text"),
)
fun changeFields(platform: String) = if (platform == Platform.ANDROID) COMMON_FIELDS + listOf(
    ChangeField("releaseKeyword", "Release asset keyword", "Unique APK filename word", "Android", "text"),
    ChangeField("packageName", "Android package name", "com.example.app", "Android", "text"),
) else COMMON_FIELDS

fun currentFieldValue(ctx: Context, app: AppItem, key: String): String = when (key) {
    "screenshots" -> app.screenshots.joinToString("\n")
    else -> when (key) {
        "name" -> app.name; "author" -> app.author; "description" -> app.description; "icon" -> app.icon; "downloadUrl" -> app.downloadUrl
        "repoUrl" -> app.repoUrl; "githubRepo" -> app.githubRepo; "gitlabRepo" -> app.gitlabRepo; "codebergRepo" -> app.codebergRepo
        "officialSite" -> app.officialSite; "category" -> app.category; "platform" -> app.platform; "releaseKeyword" -> app.releaseKeyword; "packageName" -> app.packageName; else -> null
    }?.takeIf { it.isNotEmpty() && it != "#" } ?: ctx.getString(R.string.field_none)
}

fun urlError(ctx: Context, v: String): String {
    val t = v.trim()
    if (t.isEmpty()) return ctx.getString(R.string.field_error_enter_valid_url)
    val u = runCatching { URI(t) }.getOrNull()?.takeIf { it.scheme != null } ?: return ctx.getString(R.string.field_error_use_valid_http_url)
    return if (u.scheme.lowercase() !in setOf("http", "https")) ctx.getString(R.string.field_error_use_http_url) else if (u.host.isNullOrEmpty()) ctx.getString(R.string.field_error_use_valid_http_url) else ""
}

fun splitUrls(v: String) = v.trim().split(Regex("\n|,")).map { it.trim() }.filter { it.isNotEmpty() }

fun validateChange(ctx: Context, f: ChangeField, v: String): String {
    val t = v.trim()
    if (t.isEmpty()) return ctx.getString(R.string.field_error_enter_corrected_value)
    if (f.kind == "url") return urlError(ctx, t)
    if (f.kind == "urls") { val u = splitUrls(t); return if (u.isEmpty()) ctx.getString(R.string.field_error_add_screenshot_url) else u.firstOrNull { urlError(ctx, it).isNotEmpty() }?.let { urlError(ctx, it) } ?: "" }
    if (f.key == "platform" && canonicalPlatform(t) == null) return ctx.getString(R.string.field_error_valid_platform)
    if (f.key == "packageName" && !Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$").matches(t)) return ctx.getString(R.string.field_error_valid_package_name)
    return ""
}

/** Normalizes Android, TV, and PC platform names regardless of case or surrounding spaces. */
fun canonicalPlatform(v: String) = listOf(Platform.ANDROID, Platform.TV, Platform.PC).firstOrNull { it.equals(v.trim(), true) }

fun appUpdatePayloadJson(app: AppItem, field: String, value: Any): String {
    val v = if (value is List<*>) value.joinToString(",", "[", "]") { "\"${jsonEsc(it.toString())}\"" } else "\"${jsonEsc(value.toString())}\""
    // A platform change replaces the app's current platform field rather than emitting duplicate "platform" keys
    val platformLine = if (field == "platform") "" else "  \"platform\": \"${jsonEsc(app.platform)}\",\n"
    return "{\n  \"id\": \"${jsonEsc(app.id)}\",\n$platformLine  \"$field\": $v\n}"
}
private fun jsonEsc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

fun appUpdateIssueUrl(app: AppItem, fieldLabel: String, current: String, suggested: String, reason: String, reference: String, payloadJson: String): String {
    val title = "App Update - ${app.name} (${app.platform})"
    val body = listOf(
        "### App Update Request", "", "- App ID: `${app.id}`", "- Platform: **${app.platform}**", "- Field: **$fieldLabel**", "- Current value: ${current.take(500)}", "",
        "### Suggested value", "```text", suggested.trim().take(4000).ifEmpty { "(described in reason)" }, "```", "",
        "### Reason", reason.trim().ifEmpty { "No additional details provided." }, "",
        reference.trim().let { if (it.isNotEmpty()) "**Evidence:** $it" else "" }, "",
        "### Automation payload", "```json", payloadJson, "```", "",
        "*Apply the `approved` label and run the App Update workflow to merge this change.*",
    ).joinToString("\n")
    return "https://github.com/RookieEnough/Orion-Data/issues/new?title=${enc(title)}&body=${enc(body)}"
}
// endregion

/** Formats an app's version string (`Name vVersion`) for clipboard copy on the detail page. */
fun formatAppCopyVersion(appName: String, installed: String?, offered: String?): String {
    val ver = (installed?.takeIf { it.isNotBlank() } ?: offered?.takeIf { it.isNotBlank() } ?: "").removePrefix("v")
    return if (ver.isNotEmpty()) "$appName v$ver" else appName
}

/** Returns the browsable HTTPS source repository URL for [app] when known, or null if none is listed. */
fun sourceRepoWebUrl(app: AppItem): String? {
    val src = appRepo(app) ?: return null
    val path = src.repoPath.trim('/')
    if ('/' !in path) return null
    return when (src.provider) {
        "github" -> "https://github.com/$path"
        "gitlab" -> "https://${src.domain?.ifBlank { null } ?: "gitlab.com"}/$path"
        "codeberg" -> "https://codeberg.org/$path"
        else -> null
    }
}

/** Words in a file name that describe the build, not its flavor. */
private val BUILD_WORDS = setOf("universal", "all", "noarch", "arm", "armeabi", "aarch", "neon", "release", "signed", "aligned", "app", "android")
private val INSTALLER_EXT = Regex("""\.(apk[sm]?|xapk)$""", RegexOption.IGNORE_CASE)
private val EXT_TAIL = Regex("""(?:\.\*)?(?:\\?\.)?(?:apk[sm]?|xapk)\$?$""", RegexOption.IGNORE_CASE)

/** An APK filter for [keyword] that also keeps the flavor of [picked]: "aShellYou" matches the fdroid and the github file of one
 *  release, "aShellYou.*github" only the latter (#397). [siblings] are the files [picked] was chosen from. The flavor is left out
 *  when the files differ by architecture only, or when no lasting word tells them apart (a word with digits is likely a version).
 *  A release can hold plain APKs beside split bundles, and "apk" alone matches ".apks": then the filter also ends in the extension
 *  of [picked] (#425). */
fun flavorFilter(keyword: String, picked: AppVariant, siblings: List<AppVariant>): String {
    fun ext(v: AppVariant) = INSTALLER_EXT.find(v.name)?.groupValues?.get(1)?.lowercase()
    val own = ext(picked)
    // Files of another kind are told apart by the extension, not by a flavor word
    val (kin, others) = siblings.filter { it.name.isNotBlank() }.partition { own == null || ext(it) == own }
    val base = flavorWordFilter(keyword, picked, kin)
    val rx = runCatching { Regex(base, RegexOption.IGNORE_CASE) }.getOrNull() ?: return base
    if (others.none { ext(it) != null && rx.containsMatchIn(it.name) }) return base
    val head = base.replace(EXT_TAIL, "")
    val anchored = if (head.isEmpty()) "\\.$own$" else "$head.*\\.$own$"
    return anchored.takeIf { f -> runCatching { Regex(f, RegexOption.IGNORE_CASE).containsMatchIn(picked.name) }.getOrDefault(false) } ?: base
}

private fun flavorWordFilter(keyword: String, picked: AppVariant, files: List<AppVariant>): String {
    val arch = baseVariantArchLabel(picked)
    val same = files.filter { baseVariantArchLabel(it) == arch }
    if (picked !in same) return keyword
    fun words(v: AppVariant) = VARIANT_TOKEN.findAll(variantStem(v).lowercase()).map { it.value }.filter { w -> w.length > 1 && w !in BUILD_WORDS && w.none { it.isDigit() } }.toSet()
    // How many files carry a word: one used for several architectures is a flavor for sure
    val uses = files.flatMap(::words).groupingBy { it }.eachCount()
    fun word(v: AppVariant, others: List<AppVariant>): String? = variantDisambiguator(v, same)?.takeIf { w -> w.isNotBlank() && w != "default" && w.none { it.isDigit() || it == '·' } }
        // "arm64-v8a-release-github": the flavor sits beside the architecture, so look at the words one by one (#425)
        ?: (words(v) - others.flatMap(::words).toSet()).maxByOrNull { uses[it] ?: 0 }
    fun esc(w: String) = buildString { w.forEach { c -> if (c in "\\^$.|?*+()[]{}") append('\\'); append(c) } }
    val name = picked.name.lowercase()
    val kw = keyword.trim().takeIf { it.isNotEmpty() && it.lowercase() in name }.orEmpty()
    fun withKeyword(own: String): String {
        val at = name.indexOf(own.lowercase()); val kwAt = name.indexOf(kw.lowercase())
        return when {
            kw.isEmpty() -> esc(own)
            at >= kwAt + kw.length -> "${esc(kw)}.*${esc(own)}"
            at + own.length <= kwAt -> "${esc(own)}.*${esc(kw)}"
            else -> esc(own)
        }
    }
    if (same.size == 1) {
        // The only file for its architecture can still be one flavor of several, like the universal build that only the github
        // flavor has. Its word counts when other architectures have it too and some file does not.
        val shared = words(picked).filter { w -> val n = uses[w] ?: 0; n in 2 until files.size }.maxByOrNull { uses[it] ?: 0 } ?: return keyword
        return withKeyword(shared)
    }
    val own = word(picked, same.filter { it != picked })
    val filter = if (own != null) withKeyword(own) else {
        // The plain build has no word of its own ("app.apk" beside "app-fdroid.apk"), so the others are named instead
        val others = same.filter { it != picked }.map { word(it, listOf(picked)) ?: return keyword }.distinct()
        "^(?!.*(?:${others.joinToString("|") { esc(it) }})).*${esc(kw)}"
    }
    val rx = runCatching { Regex(filter, RegexOption.IGNORE_CASE) }.getOrNull() ?: return keyword
    return if (rx.containsMatchIn(picked.name) && same.none { it != picked && rx.containsMatchIn(it.name) }) filter else keyword
}

// region forced store update
private val SEMVER = Regex("(\\d+)\\.(\\d+)\\.(\\d+)")
fun compareSemver(a: String, b: String): Int {
    val x = SEMVER.find(a); val y = SEMVER.find(b)
    if (x == null || y == null) return naturalCompare(a, b)
    for (i in 1..3) { val c = x.groupValues[i].toInt().compareTo(y.groupValues[i].toInt()); if (c != 0) return c }
    return 0
}
private fun naturalCompare(a: String, b: String): Int {
    val ta = Regex("\\d+|\\D+").findAll(a).map { it.value }.toList(); val tb = Regex("\\d+|\\D+").findAll(b).map { it.value }.toList()
    for (i in 0 until minOf(ta.size, tb.size)) {
        val p = ta[i]; val q = tb[i]
        val c = if (p[0].isDigit() && q[0].isDigit()) p.toBigInteger().compareTo(q.toBigInteger()) else collator.compare(p, q)
        if (c != 0) return c
    }
    return ta.size.compareTo(tb.size)
}

fun isStoreUpdateAvailable(cur: String, latest: String?) = !latest.isNullOrEmpty() && compareStoreVersion(cur, latest) < 0
fun shouldForceStoreUpdate(cur: String, min: String?) = !min.isNullOrEmpty() && compareStoreVersion(cur, min) < 0

const val STORE_UPDATE_SNOOZE_DAYS = 3

/** True when the current installed version is still eligible for its single 3-day snooze.
 *  Once snoozed on [cur], the user cannot snooze again — even for a newer release — until they actually update. */
fun canPostponeStoreUpdate(cur: String, min: String?, postponedFromVersion: String): Boolean =
    !shouldForceStoreUpdate(cur, min) && !postponedFromVersion.equals(cur, ignoreCase = true)

/** Returns true when an optional store self-update is currently inside its one-time 3-day snooze window. */
fun isStoreUpdatePostponed(cur: String, min: String?, postponedUntilMs: Long, nowMs: Long): Boolean =
    !shouldForceStoreUpdate(cur, min) && postponedUntilMs > nowMs

/** Version comparison for Orion's own channel, pre-release aware: `3.6.0-beta.2` ranks below `3.6.0`, `beta.10` above
 *  `beta.9`, and `rc.1` above `beta.2`. The catalog's [compareSemver] ignores suffixes on purpose (app versions are compared
 *  by their numbers there), but the store's own beta channel cannot: with the plain comparison a user on `3.6.0-beta.1`
 *  would never be offered `3.6.0-beta.2`, because both read as 3.6.0. */
fun compareStoreVersion(a: String, b: String): Int {
    fun core(v: String) = v.trim().removePrefix("v").removePrefix("V")
    val pa = core(a); val pb = core(b)
    val ca = pa.substringBefore('-'); val prea = pa.substringAfter('-', "").takeIf { it.isNotBlank() }
    val cb = pb.substringBefore('-'); val preb = pb.substringAfter('-', "").takeIf { it.isNotBlank() }
    val na = ca.split('.').map { it.trim().toIntOrNull() ?: -1 }
    val nb = cb.split('.').map { it.trim().toIntOrNull() ?: -1 }
    if (na.any { it < 0 } || nb.any { it < 0 }) return naturalCompare(pa, pb)
    for (i in 0 until maxOf(na.size, nb.size)) {
        val c = na.getOrElse(i) { 0 }.compareTo(nb.getOrElse(i) { 0 })
        if (c != 0) return c
    }
    // Same numbers: a release outranks any pre-release of it.
    if (prea == null && preb == null) return 0
    if (prea == null) return 1
    if (preb == null) return -1
    return comparePrerelease(prea, preb)
}

/** Semver ordering for the pre-release part: numeric identifiers compare numerically and rank below alphanumeric ones. */
private fun comparePrerelease(a: String, b: String): Int {
    val xa = a.split('.', '-', '_').filter { it.isNotEmpty() }
    val xb = b.split('.', '-', '_').filter { it.isNotEmpty() }
    for (i in 0 until maxOf(xa.size, xb.size)) {
        val x = xa.getOrNull(i) ?: return -1
        val y = xb.getOrNull(i) ?: return 1
        val xn = x.toBigIntegerOrNull(); val yn = y.toBigIntegerOrNull()
        val c = when {
            xn != null && yn != null -> xn.compareTo(yn)
            xn != null -> -1
            yn != null -> 1
            else -> x.compareTo(y, ignoreCase = true)
        }
        if (c != 0) return c
    }
    return 0
}
fun forcedStoreFileName(v: String) = "OrionStore_$v.apk"
fun canResumeForcedUpdate(snap: ForcedSnapshot?, cur: String, target: String?, min: String?): Boolean =
    snap != null && snap.schemaVersion == 1 && !target.isNullOrEmpty() && (shouldForceStoreUpdate(cur, min) || isStoreUpdateAvailable(cur, target)) &&
        snap.downloadCompleted && snap.targetVersion == target

data class VtStats(val harmless: Int = 0, val malicious: Int = 0, val suspicious: Int = 0, val undetected: Int = 0, val timeout: Int = 0) {
    val flagged get() = malicious + suspicious
    val total get() = harmless + malicious + suspicious + undetected + timeout
    val verdict get() = if (flagged == 0 && total > 0) "safe" else "caution"
}

data class ForcedAction(val id: String, val label: String, val style: String, val enabled: Boolean = true)
data class ForcedVm(
    val eyebrow: String, val title: String, val body: String, val tone: String, val actions: List<ForcedAction>,
    val showProgress: Boolean, val showVersionRow: Boolean, val showSupportBlock: Boolean, val showExportPath: Boolean, val scanProgress: Float, val verdict: String?,
)

private val FORCED_COPY = mapOf(
    "inactive" to listOf("Standby", "", "", "neutral"),
    "checking" to listOf("Checking", "Checking for the latest Orion build", "Reaching Orion Store to confirm the newest version.", "progress"),
    "mobile_data_confirm" to listOf("Mobile data", "Download Orion update over mobile data?", "You're using mobile data. Download the latest Orion build now anyway?", "neutral"),
    "downloading" to listOf("Downloading", "Downloading the latest Orion build", "The update is being downloaded in the background.", "progress"),
    "download_failed" to listOf("Retry required", "The download needs another try", "Check your connection and retry the download.", "warning"),
    "ready_to_scan_or_install" to listOf("Ready", "The update is ready to install", "Review the next step, then install when you are ready.", "success"),
    "byok_required" to listOf("Scan setup", "A VirusTotal API key is required to scan", "Add your API key in settings to enable scanning before install.", "warning"),
    "scanning" to listOf("Scanning", "Scanning the update before install", "Verifying the APK with VirusTotal before installation.", "progress"),
    "scan_complete" to listOf("Scan complete", "The update is ready for install", "The scan is complete and the build is ready to install.", "success"),
    "installing" to listOf("Installing", "Android is taking over the install", "Continue with the system installer to finish the update.", "progress"),
    "install_failed" to listOf("Install failed", "The install needs a manual fallback", "Save the APK to Downloads and install it manually from Files.", "warning"),
    "export_ready" to listOf("Saved", "The APK is saved to your device", "Open the saved APK from Files to continue installation.", "success"),
    "installed" to listOf("Complete", "Orion Store is up to date", "Reopen Orion Store to continue with the new version.", "success"),
)

fun forcedVm(ctx: Context, status: String, errorText: String?, statusText: String?, canScan: Boolean, canInstall: Boolean, exported: Boolean, exportPath: String?, scanProgress: Float, stats: VtStats?, canDismiss: Boolean = false): ForcedVm {
    val copy = when (status) {
        "checking" -> listOf(ctx.getString(R.string.forced_eyebrow_checking), ctx.getString(R.string.forced_title_checking), ctx.getString(R.string.forced_body_checking), "progress")
        "mobile_data_confirm" -> listOf(ctx.getString(R.string.forced_eyebrow_mobile), ctx.getString(R.string.forced_title_mobile), ctx.getString(R.string.forced_body_mobile), "neutral")
        "downloading" -> listOf(ctx.getString(R.string.forced_eyebrow_downloading), ctx.getString(R.string.forced_title_downloading), ctx.getString(R.string.forced_body_downloading), "progress")
        "download_failed" -> listOf(ctx.getString(R.string.forced_eyebrow_failed), ctx.getString(R.string.forced_title_failed), ctx.getString(R.string.forced_body_failed), "warning")
        "ready_to_scan_or_install" -> listOf(ctx.getString(R.string.forced_eyebrow_ready), ctx.getString(R.string.forced_title_ready), ctx.getString(R.string.forced_body_ready), "success")
        "byok_required" -> listOf(ctx.getString(R.string.forced_eyebrow_byok), ctx.getString(R.string.forced_title_byok), ctx.getString(R.string.forced_body_byok), "warning")
        "scanning" -> listOf(ctx.getString(R.string.forced_eyebrow_scanning), ctx.getString(R.string.forced_title_scanning), ctx.getString(R.string.forced_body_scanning), "progress")
        "scan_complete" -> listOf(ctx.getString(R.string.forced_eyebrow_scan_complete), ctx.getString(R.string.forced_title_scan_complete), ctx.getString(R.string.forced_body_scan_complete), "success")
        "installing" -> listOf(ctx.getString(R.string.forced_eyebrow_installing), ctx.getString(R.string.forced_title_installing), ctx.getString(R.string.forced_body_installing), "progress")
        "install_failed" -> listOf(ctx.getString(R.string.forced_eyebrow_install_failed), ctx.getString(R.string.forced_title_install_failed), ctx.getString(R.string.forced_body_install_failed), "warning")
        "export_ready" -> listOf(ctx.getString(R.string.forced_eyebrow_export_ready), ctx.getString(R.string.forced_title_export_ready), ctx.getString(R.string.forced_body_export_ready), "success")
        "installed" -> listOf(ctx.getString(R.string.forced_eyebrow_installed), ctx.getString(R.string.forced_title_installed), ctx.getString(R.string.forced_body_installed), "success")
        else -> listOf(ctx.getString(R.string.forced_eyebrow_inactive), "", "", "neutral")
    }
    val actions = buildList {
        if (status == "mobile_data_confirm") {
            add(ForcedAction("confirm-mobile", ctx.getString(R.string.forced_action_confirm_mobile), "primary"))
            add(ForcedAction("retry-wifi", ctx.getString(R.string.forced_action_retry_wifi), "secondary"))
            if (canDismiss) add(ForcedAction("wait-wifi", ctx.getString(R.string.forced_action_wait_wifi), "outline"))
        }
        if (status == "download_failed") add(ForcedAction("retry", ctx.getString(R.string.forced_action_retry), "primary"))
        if (status == "byok_required") add(ForcedAction("install", ctx.getString(R.string.forced_action_skip_scan), "secondary"))
        if (status == "ready_to_scan_or_install" && canScan) add(ForcedAction("scan", ctx.getString(R.string.forced_action_scan), "secondary"))
        if (status == "scan_complete" && stats != null) add(ForcedAction("open-report", ctx.getString(R.string.forced_action_report), "secondary"))
        if (status in setOf("ready_to_scan_or_install", "scan_complete", "export_ready") && canInstall) add(ForcedAction("install", ctx.getString(R.string.logic_install_now), "primary"))
        if (status == "install_failed") add(if (exported) ForcedAction("export", ctx.getString(R.string.forced_action_saved_dl), "outline", false) else ForcedAction("export", ctx.getString(R.string.forced_action_save_dl), "outline"))
    }
    return ForcedVm(
        copy[0], copy[1], errorText?.ifEmpty { null } ?: statusText?.ifEmpty { null } ?: copy[2], copy[3], actions,
        status in setOf("checking", "downloading", "scanning"), status != "inactive", status in setOf("install_failed", "download_failed", "export_ready"),
        status == "export_ready" && !exportPath.isNullOrEmpty(), scanProgress.coerceIn(0f, 100f), stats?.verdict,
    )
}

fun forcedVm(status: String, errorText: String?, statusText: String?, canScan: Boolean, canInstall: Boolean, exported: Boolean, exportPath: String?, scanProgress: Float, stats: VtStats?, canDismiss: Boolean = false): ForcedVm {
    val c = FORCED_COPY[status] ?: FORCED_COPY.getValue("inactive")
    val a = buildList {
        if (status == "mobile_data_confirm") {
            add(ForcedAction("confirm-mobile", "Download over mobile data", "primary"))
            add(ForcedAction("retry-wifi", "Check Wi-Fi again", "secondary"))
            if (canDismiss) add(ForcedAction("wait-wifi", "Wait for Wi-Fi", "outline"))
        }
        if (status == "download_failed") add(ForcedAction("retry", "Retry download", "primary"))
        if (status == "byok_required") add(ForcedAction("install", "Skip scan & install", "secondary"))
        if (status == "ready_to_scan_or_install" && canScan) add(ForcedAction("scan", "Scan before install", "secondary"))
        if (status == "scan_complete" && stats != null) add(ForcedAction("open-report", "Open VirusTotal report", "secondary"))
        if (status in setOf("ready_to_scan_or_install", "scan_complete", "export_ready") && canInstall) add(ForcedAction("install", "Install now", "primary"))
        if (status == "install_failed") add(if (exported) ForcedAction("export", "Saved to downloads", "outline", false) else ForcedAction("export", "Save APK to downloads", "outline"))
    }
    return ForcedVm(
        c[0], c[1], errorText?.ifEmpty { null } ?: statusText?.ifEmpty { null } ?: c[2], c[3], a,
        status in setOf("checking", "downloading", "scanning"), status != "inactive", status in setOf("install_failed", "download_failed", "export_ready"),
        status == "export_ready" && !exportPath.isNullOrEmpty(), scanProgress.coerceIn(0f, 100f), stats?.verdict,
    )
}

/** Deduplicates background auto-update results per app, keeping only the newest outcome for each appId. */
fun mergeAutoLog(existing: List<AutoResult>, incoming: List<AutoResult>, max: Int = 30): List<AutoResult> {
    val byApp = LinkedHashMap<String, AutoResult>()
    for (r in existing + incoming) {
        val prev = byApp[r.appId]
        if (prev == null || r.at >= prev.at) byApp[r.appId] = r
    }
    return byApp.values.sortedBy { it.at }.takeLast(max)
}

/** Keeps the latest report per app and drops failures that are already installed, skipped, or no longer pending update. */
fun pruneAutoLog(log: List<AutoResult>, s: Settings, apps: List<AppItem> = emptyList()): List<AutoResult> {
    val deduped = mergeAutoLog(log, emptyList())
    if (deduped.isEmpty()) return emptyList()
    val byId = apps.associateBy { it.id }
    return deduped.filter { r ->
        if (r.ok) return@filter true
        if (r.appId in s.autoSkip) return@filter false
        val inst = s.installedVersions[r.appId]?.ifEmpty { null } ?: return@filter false
        if (isComparableVersion(r.version) && isComparableVersion(inst) && compareVersions(inst, r.version) >= 0) return@filter false
        val app = byId[r.appId]
        app == null || hasAvailableUpdateForSettings(app, s, inst)
    }
}
// endregion

// region my apps
enum class MyAppsFilter(val label: String, val icon: String) {
    ALL("All", "fa-box-archive"),
    INSTALLED("Installed", "fa-circle-check"),
    DOWNLOADED("Downloaded", "fa-download"),
    UPDATES("Updates", "fa-arrow-up"),
    HIDDEN("Hidden apps", "fa-eye-slash"),
}

data class MyAppRow(
    val app: AppItem, val status: String, val installedVersion: String?, val lastRemoteVersion: String?, val readyFile: String?, val cleanupFile: String?,
    val libraryFile: String?, val downloadKey: String?, val hasSavedApk: Boolean, val hasUpdate: Boolean, val isInstalledNow: Boolean,
    val libraryStatus: String?, val progress: Float, val downloadedAt: Long, val installedAt: Long?, val offeredVersion: String? = null,
    val installedBuild: InstalledBuild? = null, val offeredDate: String? = null,
) {
    val savedFile get() = readyFile ?: cleanupFile ?: libraryFile
    val primaryAction get() = when {
        status == "downloading" -> "view"; status == "ready" -> "install"; hasUpdate -> "update"
        isInstalledNow && hasSavedApk -> "delete"; libraryStatus == "downloaded" && hasSavedApk -> "install"; else -> "view"
    }
    val statusLabel get() = when (status) {
        "downloading" -> "${Math.round(progress)}%"; "ready" -> "Ready to install"; "update" -> "Update available"
        "installed" -> if (isInstalledNow) "Installed v$installedVersion" else "Installed previously"
        else -> if (hasSavedApk) "APK saved" else "Downloaded"
    }
    val versionDetail get() = when {
        hasUpdate -> formatUpdateTransition(installedVersion, offeredVersion ?: preferredVersionOption(app)?.displayVersion() ?: preferredVersion(app), installedBuild, offeredDate.orEmpty())
        installedVersion != null -> "v$installedVersion"; lastRemoteVersion != null -> "v$lastRemoteVersion"; else -> "Saved"
    }
}

fun buildMyAppsRows(apps: List<AppItem>, s: Settings, d: DataState, updateIds: Set<String>): List<MyAppRow> = apps.mapNotNull { a ->
    val lib = d.appLibrary[a.id]; val inst = s.installedVersions[a.id]?.ifEmpty { null }
    val ready = d.readyToInstall[a.id]; val cleanup = d.pendingCleanup[a.id]; val key = d.activeDownloads[a.id]
    val saved = ready != null || cleanup != null || lib?.fileName != null
    val upd = a.id in updateIds; val dl = key != null; val now = inst != null
    // Uninstalled apps leave My Apps. A file that is still waiting to install stays, with Install rather than Download.
    if (!now && !dl && ready == null && !upd) return@mapNotNull null
    if (!dl && ready == null && !isManaged(a.id, s)) return@mapNotNull null
    val status = when { dl -> "downloading"; ready != null -> "ready"; upd -> "update"; now || lib?.status == "installed" -> "installed"; else -> "downloaded" }
    val build = s.installedBuilds[a.id]
    val target = if (upd) resolveTargetVariant(a, s.streamFor(a), build?.variantKey, s) else null
    val opt = target?.option
    MyAppRow(a, status, inst, s.lastRemoteVersions[a.id], ready, cleanup?.fileName, lib?.fileName, key, saved, upd, now, lib?.status,
        d.downloadProgress[a.id] ?: 0f, lib?.downloadedAt ?: cleanup?.timestamp ?: 0, lib?.installedAt, opt?.displayVersion(),
        build, (target?.releaseDate?.ifBlank { null } ?: opt?.date)?.take(10))
}.sortedByDescending { it.downloadedAt }

fun myAppsFilterOrder(saved: List<String>) = saved.mapNotNull { n -> MyAppsFilter.entries.firstOrNull { it.name == n } }.distinct().let { it + (MyAppsFilter.entries - it.toSet()) }

fun MyAppRow.matches(f: MyAppsFilter) = when (f) {
    MyAppsFilter.ALL -> true; MyAppsFilter.INSTALLED -> isInstalledNow
    MyAppsFilter.DOWNLOADED -> status in setOf("downloading", "ready", "downloaded"); MyAppsFilter.UPDATES -> hasUpdate
    MyAppsFilter.HIDDEN -> false
}

fun MyAppRow.matchesQuery(q: String) = q.isBlank() || q.trim().lowercase().let { t -> listOfNotNull(app.name, app.author, app.category, app.packageName).any { t in it.lowercase() } }

/** My Apps lists the catalog and the Relay catalog as one set. An app both catalogs carry becomes a single row, and that row
 *  is the listing it was installed from — `Settings.installProvenance` — so the page it opens cannot drift later. Without a
 *  recorded provenance the listing that still carries a local record wins; failing that, the catalog entry with the Relay
 *  icon and category, as before. */
fun mergeCatalogTwins(catalog: List<AppItem>, relay: List<AppItem>, installedIds: Set<String> = emptySet(), touchedIds: Set<String> = emptySet(), provenance: Map<String, String> = emptyMap()): List<AppItem> {
    if (relay.isEmpty()) return catalog
    val relayByPkg = HashMap<String, AppItem>()
    for (r in relay) normalizePackageName(r.packageName).takeIf { it.isNotEmpty() }?.let { k -> relayByPkg.putIfAbsent(k, r) }
    val covered = HashSet<String>()
    val out = ArrayList<AppItem>(catalog.size + relay.size)
    for (a in catalog) {
        val pkg = normalizePackageName(a.packageName)
        val twin = if (pkg.isEmpty() || pkg in covered) null else relayByPkg[pkg]
        if (twin == null) { out += a; continue }
        covered += pkg
        val relayInstalled = twin.id in installedIds; val catalogInstalled = a.id in installedIds
        val relayTouched = relayInstalled || twin.id in touchedIds; val catalogTouched = catalogInstalled || a.id in touchedIds
        val from = provenance[pkg]
        val useRelay = when {
            from == twin.id -> true                              // installed from Relay: its listing, permanently
            from == a.id -> false                                // installed from the catalog: the catalog entry
            relayTouched && !catalogTouched -> true
            relayInstalled && !catalogInstalled -> true
            else -> false
        }
        if (useRelay) { out += twin; continue }
        out += a.copy(
            icon = twin.icon.ifEmpty { a.icon },
            category = twin.category.ifEmpty { a.category },
            shizukuUsage = twin.shizukuUsage ?: a.shizukuUsage,
        )
    }
    relay.forEach { r -> normalizePackageName(r.packageName).let { k -> if (k.isEmpty() || k !in covered) out += r } }
    return out
}


// endregion

// region modern storefront helpers
fun modernSortTitle(sort: SortOption) = when (sort) {
    SortOption.HOME -> "Home Page" to "More Picks For You"
    SortOption.MOST_STARRED -> "Most Starred" to "More Top Starred"
    SortOption.MOST_DOWNLOADED -> "Most Downloaded" to "More Top Downloads"
    SortOption.RECENTLY_UPDATED -> "Recently Updated" to "More Fresh Releases"
    SortOption.NAME_ASC -> "A to Z" to "More A to Z"
    else -> "Recently Added" to "More Fresh Picks"
}

fun sortedModernCollections(apps: List<AppItem>, sort: SortOption, showAll: Boolean = false, ctx: Context? = null): List<StoreCollection> {
    if (apps.isEmpty()) return emptyList()
    val t = ctx?.getString(sort.labelRes) ?: modernSortTitle(sort).first; val sfx = if (showAll) "-all" else ""
    return listOf(
        StoreCollection("sorted-hero-$sort$sfx", t, CollectionType.HERO, apps = apps.take(5)),
        StoreCollection("sorted-grid-$sort$sfx", t, CollectionType.SORTED_GRID, apps = if (showAll) apps else apps.take(12), totalAppCount = apps.size),
    )
}

fun isModernHome(t: TabViewState) = t.category == "All" && t.query.isEmpty() && !t.filterFavorites
fun displaySort(layout: String, t: TabViewState) = when {
    layout != "modern" -> if (t.sort == SortOption.HOME) SortOption.NEWEST else t.sort
    isModernHome(t) && (t.sort == SortOption.NEWEST || t.sort == SortOption.HOME) -> SortOption.HOME
    else -> if (t.sort == SortOption.HOME) SortOption.NEWEST else t.sort
}

/** What "Update all" has to do for [apps]: install the ones whose file is already downloaded, download the rest, and leave
 *  alone whatever is already downloading. Skipping the ready ones (the old behaviour) made the button do nothing at all once
 *  the files were on the phone (#update-all). */
data class UpdateAllPlan(val install: List<AppItem>, val download: List<AppItem>)

fun planUpdateAll(apps: List<AppItem>, readyIds: Collection<String>, downloadingIds: Collection<String>): UpdateAllPlan {
    val ready = readyIds.toHashSet(); val busy = downloadingIds.toHashSet()
    val unique = apps.distinctBy { it.id }.filter { it.installsHere() }
    return UpdateAllPlan(
        install = unique.filter { it.id in ready },
        download = unique.filter { it.id !in ready && it.id !in busy },
    )
}
fun updatesCollection(apps: List<AppItem>, ctx: Context? = null) = if (apps.isEmpty()) null else StoreCollection("updates-available", ctx?.getString(R.string.store_updates_available_title) ?: "Updates Available", CollectionType.SWIMLANE, apps = apps.take(12), totalAppCount = apps.size)


fun injectAfterHero(cols: List<StoreCollection>, inj: StoreCollection?): List<StoreCollection> {
    inj ?: return cols
    val rest = cols.filter { it.id != inj.id }; val h = rest.indexOfFirst { it.type == CollectionType.HERO }
    return if (h == -1) listOf(inj) + rest else rest.take(h + 1) + inj + rest.drop(h + 1)
}
// endregion

// region downloads & ownership
fun sanitizeFileVersionToken(v: String?) = (v?.ifEmpty { null } ?: "latest").replace(Regex("[^a-zA-Z0-9._-]"), "_")
    fun fileExt(url: String?): String {
        val path = url?.substringBefore('?')?.substringBefore('#')?.lowercase().orEmpty()
        return when {
            path.endsWith(".apks") -> "apks"; path.endsWith(".xapk") -> "xapk"; path.endsWith(".apkm") -> "apkm"
            path.endsWith(".zip") -> "zip"; else -> "apk"
        }
    }
/** One name per app version: the store and the background updater find each other's downloads by it. */
fun apkFileName(app: AppItem, version: String, url: String? = null) =
    "${app.name.replace(Regex("[^a-zA-Z0-9]"), "_")}_${sanitizeFileVersionToken(version.ifEmpty { app.latestVersion })}.${fileExt(url ?: app.variants.firstOrNull()?.url ?: app.downloadUrl)}"

fun downloadVersionMeta(app: AppItem, url: String?, stream: String = "Stable"): Pair<String, String> {
    if (url != null) app.availableVersions.firstOrNull { v -> v.variants.any { it.url == url } }?.let { return it.displayVersion() to it.type }
    val opt = preferredVersionOption(app, stream)
    return (opt?.displayVersion() ?: preferredVersion(app, stream)) to (opt?.type ?: stream)
}

fun versionMetaFromFileName(app: AppItem, file: String?, stream: String = "Stable"): Pair<String, String> {
    val f = file?.lowercase() ?: return downloadVersionMeta(app, null, stream)
    app.availableVersions.firstOrNull { v -> sanitizeFileVersionToken(v.displayVersion()).lowercase().let { it.isNotEmpty() && f.contains(it) } }
        ?.let { return it.displayVersion() to it.type }
    app.availableVersions.firstOrNull { v -> sanitizeFileVersionToken(v.version).lowercase().let { it.isNotEmpty() && f.contains(it) } }
        ?.let { return it.displayVersion() to it.type }
    return downloadVersionMeta(app, null, stream)
}

fun normalizePackageName(p: String?) = p?.trim()?.lowercase().orEmpty()

/** One extra name segment that marks a release channel: ".prerelease", ".beta2", ".nightly_build", ".fdroid". */
private val CHANNEL_SEGMENT = Regex("(pre|prerelease|beta|alpha|nightly|debug|dev|canary|preview|test|testing|staging|snapshot|rc|insider|next|edge|unstable|experimental|release|internal|fdroid|foss|play|gplay|github|libre)([0-9]+|_[a-z0-9_]+)?", RegexOption.IGNORE_CASE)
private val CHANNEL_CHAIN = Regex("^${CHANNEL_SEGMENT.pattern}(\\.${CHANNEL_SEGMENT.pattern})*$", RegexOption.IGNORE_CASE)

private val CHANNEL_ID_HINT = Regex("(nightly|canary|beta|alpha|preview|dev|snapshot|experimental|unstable|insider)", RegexOption.IGNORE_CASE)

/** Packages that count as this app being installed. Channel builds install beside the stable app under an extra segment, so any
 *  installed package shaped like that is matched too unless another catalog listing explicitly claims that package name. */
fun packageCandidates(
    app: AppItem,
    resolved: String?,
    installed: Collection<String> = emptyList(),
    excluded: Set<String> = emptySet(),
): List<String> {
    val p = app.packageName?.ifEmpty { null } ?: return emptyList()
    val pLow = normalizePackageName(p)
    // Nightly/channel builds that accidentally carry a shared stable package id must not claim the stable install
    val hint = "${app.id} ${app.name}".lowercase()
    val effectiveBase = if (pLow == "com.brave.browser" && CHANNEL_ID_HINT.containsMatchIn(hint)) {
        if ("beta" in hint) "com.brave.browser_beta" else "com.brave.browser_nightly"
    } else p
    val prefix = "$effectiveBase."
    val under = "${effectiveBase}_"
    val channels = installed.filter {
        val k = normalizePackageName(it)
        k !in excluded &&
            ((it.length > prefix.length && it.startsWith(prefix, true) && CHANNEL_CHAIN.matches(it.substring(prefix.length))) ||
                (it.length > under.length && it.startsWith(under, true) && CHANNEL_SEGMENT.matches(it.substring(under.length))))
    }.sorted()
    val derived = (Defaults.PACKAGE_SUFFIXES.map { effectiveBase + it } + channels)
        .filter { normalizePackageName(it) == pLow || normalizePackageName(it) !in excluded }
    val baseList = if (effectiveBase != p) listOfNotNull(resolved?.ifEmpty { null }?.takeIf { normalizePackageName(it) != pLow }, effectiveBase)
        else listOfNotNull(resolved?.ifEmpty { null }, effectiveBase)
    return (baseList + derived).distinct()
}

fun hasEnoughSpaceForDownload(primary: java.io.File, fallback: java.io.File, minBytes: Long = 64L * 1024 * 1024): Boolean {
    fun avail(f: java.io.File): Pair<Long, Long> {
        runCatching { f.mkdirs() }
        val stat = runCatching { android.os.StatFs(f.absolutePath).availableBytes }.getOrDefault(0L)
        val total = runCatching { maxOf(f.totalSpace, android.os.StatFs(f.absolutePath).totalBytes) }.getOrDefault(0L)
        return maxOf(f.usableSpace, stat) to total
    }
    val (pFree, pTotal) = avail(primary)
    if (pFree >= minBytes) return true
    val (fFree, fTotal) = avail(fallback)
    if (pTotal == 0L && fFree >= minBytes) return true
    if (pFree == 0L && pTotal == 0L && fTotal == 0L) return true
    return false
}

data class InstallExpectation(val appId: String, val version: String?)

/** @param provenance which listing each package was installed from (see Settings.installProvenance). It wins over every
 *  guess: once an app was installed from Relay, the Relay entry stays the owner for good instead of drifting back to the
 *  catalog entry on a later sync. @param preferredIds ids that already hold a local record for this package. */
fun resolveOwnedAppId(group: List<AppItem>, pkgKey: String, installed: String, s: Settings, expectation: InstallExpectation?, preferredIds: Set<String> = emptySet()): String? {
    if (group.isEmpty()) return null
    if (group.size == 1) return group[0].id.ifEmpty { null }
    val ids = group.map { it.id }.toSet()
    if (expectation != null && expectation.appId in ids &&
        (expectation.version.isNullOrEmpty() || !isComparableVersion(expectation.version) || compareVersions(installed, expectation.version) >= 0)) return expectation.appId
    s.installProvenance[pkgKey]?.takeIf { it in ids }?.let { return it }
    preferredIds.singleOrNull { it in ids }?.let { return it }
    val owner = s.packageOwners[pkgKey]?.takeIf { it in ids }
    if (owner != null && isSameVersion(s.lastRemoteVersions[owner], installed)) return owner
    group.filter { isSameVersion(s.lastRemoteVersions[it.id], installed) }.singleOrNull()?.let { return it.id }
    group.filter { isSameVersion(preferredVersion(it, s.streamFor(it)), installed) }.singleOrNull()?.let { return it.id }
    if (owner != null && group.none { isComparableVersion(s.lastRemoteVersions[it.id]) || isComparableVersion(preferredVersion(it, s.streamFor(it))) }) return owner
    return null
}
// endregion

// ---------------- Submission helpers ----------------

data class RepoSource(val provider: String, val repoPath: String, val owner: String, val repo: String, val domain: String? = null)

/** The repo to show as an app's source. TV listings from before the submit form had a repo field keep that link in downloadUrl. */
fun sourceRepoUrl(app: AppItem): String? {
    app.repoUrl?.takeIf { it.isNotBlank() && it != "#" }?.let { return it }
    if (app.platform != Platform.TV) return null
    val link = app.downloadUrl.trim().let { if (it.startsWith("http", true)) it else "https://$it" }
    val src = parseRepoSource(link) ?: return null
    return when (src.provider) { "github" -> "https://github.com/${src.repoPath}"; "codeberg" -> "https://codeberg.org/${src.repoPath}"; else -> "https://${src.domain}/${src.repoPath}" }
}

/** Other catalog or Orbit entries targeting the same Android packageName, letting users switch patch/build sources (#228). */
fun alternativePackageSources(app: AppItem, allApps: List<AppItem>): List<AppItem> {
    val pkg = normalizePackageName(app.packageName)
    if (pkg.isEmpty()) return emptyList()
    return allApps.asSequence()
        .filter { it.id != app.id && normalizePackageName(it.packageName) == pkg }
        .distinctBy { it.id }
        .sortedWith(compareBy<AppItem> { Orbit.owns(it.id) }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        .toList()
}

/** Source URL suitable for tracking a Store catalog entry inside Orbit. */
fun catalogSourceUrl(app: AppItem): String? {
    sourceRepoUrl(app)?.takeIf { it.isNotBlank() && it != "#" }?.let { return it }
    app.githubRepo?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }?.let { return "https://github.com/${it.removePrefix("https://github.com/").trim('/')}" }
    app.codebergRepo?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }?.let { return "https://codeberg.org/$it" }
    app.gitlabRepo?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }?.let {
        val dom = app.gitlabDomain?.trim()?.ifEmpty { null } ?: "gitlab.com"
        return "https://$dom/$it"
    }
    return app.downloadUrl.trim().takeIf { it.startsWith("http", true) && !it.endsWith("/") && Orbit.sourceOf(it) != OrbitSource.WEB }
}

/** github / gitlab (any host containing "gitlab", nested groups) / codeberg; stops at tree, blob, raw, releases. */
fun parseRepoSource(repoUrl: String): RepoSource? = runCatching {
    val u = URI(repoUrl.trim()); val host = u.host ?: return null
    val raw = (u.path ?: "").split('/').filter { it.isNotEmpty() }
    val stop = raw.indexOfFirst { it in setOf("tree", "blob", "raw", "releases") }
    val parts = (if (stop >= 0) raw.take(stop) else raw).filter { it != "-" }
    if (parts.size < 2) return null
    val gitlab = "gitlab" in host; val owner = parts[0]
    val repo = (if (gitlab) parts.last() else parts[1]).replace(GIT_SUFFIX, "")
    val path = (if (gitlab) parts.joinToString("/") else "$owner/$repo").replace(GIT_SUFFIX, "")
    when {
        host.endsWith("github.com") -> RepoSource("github", path, owner, repo)
        gitlab -> RepoSource("gitlab", path, owner, repo, host)
        host.endsWith("codeberg.org") -> RepoSource("codeberg", path, owner, repo, host)
        "forgejo" in host.lowercase() || "gitea" in host.lowercase() || host.lowercase().startsWith("git.") -> RepoSource("forgejo", path, owner, repo, host)
        else -> null
    }
}.getOrNull()

val ANDROID_META_PATHS = listOf("app/src/main/AndroidManifest.xml", "src/main/AndroidManifest.xml", "android/app/src/main/AndroidManifest.xml",
    "app/build.gradle", "app/build.gradle.kts", "android/app/build.gradle", "android/app/build.gradle.kts", "build.gradle", "build.gradle.kts")
private val PACKAGE_PATTERNS = listOf("""applicationId\s*(?:=)?\s*["']([a-zA-Z0-9_.]+)["']""", """namespace\s*(?:=)?\s*["']([a-zA-Z0-9_.]+)["']""", """package\s*=\s*["']([a-zA-Z0-9_.]+)["']""").map(::Regex)

/** Where repos keep their launcher art, most reliable first: F-Droid/fastlane metadata, the Play Store export, then the launcher mipmaps. */
val ICON_PATHS = listOf("fastlane/metadata/android/en-US/images/icon.png", "metadata/en-US/images/icon.png", "app/src/main/ic_launcher-playstore.png",
    "app/src/main/res/mipmap-xxxhdpi/ic_launcher.png", "app/src/main/res/mipmap-xxxhdpi/ic_launcher.webp", "app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png",
    "app/src/main/res/mipmap-xxhdpi/ic_launcher.png", "app/src/main/res/mipmap-xxhdpi/ic_launcher.webp", "android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png",
    "fastlane/metadata/android/en-GB/images/icon.png")
/** Icon links to try for a repo, in order: the store metadata icon (F-Droid/fastlane), then the chosen module's launcher mipmaps
 *  (largest first, PNG before WebP at each size), then the remaining known paths. The first one that answers is used, so a
 *  launcher WebP never beats an icon the project published for stores. */
fun iconCandidates(module: String? = null): List<String> {
    val store = ICON_PATHS.filter { it.endsWith("/images/icon.png") }
    val own = module?.let { m -> listOf("xxxhdpi", "xxhdpi", "xhdpi").flatMap { d -> listOf("png", "webp").map { e -> "$m/src/main/res/mipmap-$d/ic_launcher.$e" } } }.orEmpty()
    return (store + own + ICON_PATHS).distinct()
}
/** Folders of store screenshots in F-Droid/fastlane metadata. */
val SCREENSHOT_DIRS = listOf("fastlane/metadata/android/en-US/images/phoneScreenshots", "metadata/en-US/images/phoneScreenshots", "fastlane/metadata/android/en-GB/images/phoneScreenshots")

private val MD_IMAGE = Regex("""!\[([^\]]*)]\(\s*<?([^)\s>]+)>?(?:\s+"[^"]*")?\s*\)""")
private val HTML_IMAGE = Regex("""<img\b[^>]*?\bsrc\s*=\s*["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE)
private val HTML_ALT = Regex("""\balt\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
/** Badges, store buttons and CI shields: images in a README that are never screenshots. */
private val NOT_A_SHOT = Regex("""shields\.io|badgen|badge|/actions/workflows|get-?it-?on|google-?play|play_store|fdroid|f-droid|obtainium|izzy|apt\.izzysoft|liberapay|ko-?fi|buymeacoffee|paypal|patreon|opencollective|discord|telegram|matrix|weblate|crowdin|contributors|star-?history|license|codecov|sonarcloud|\.svg(\?|$)""", RegexOption.IGNORE_CASE)
private val LOOKS_LIKE_SHOT = Regex("""screen|shot|preview|demo|showcase|phone|mockup|ui|light|dark""", RegexOption.IGNORE_CASE)
private val LOOKS_LIKE_ICON = Regex("""icon|logo|launcher|banner""", RegexOption.IGNORE_CASE)

/** Images in a README as absolute links with their alt text, relative paths resolved against the repo's raw file base. */
fun readmeImages(md: String, rawBase: String): List<Pair<String, String>> {
    val found = MD_IMAGE.findAll(md).map { it.groupValues[2] to it.groupValues[1] } +
        HTML_IMAGE.findAll(md).map { it.groupValues[1] to (HTML_ALT.find(it.value)?.groupValues?.get(1).orEmpty()) }
    return found.mapNotNull { (u, alt) ->
        val t = u.trim()
        val abs = when {
            t.startsWith("http://") || t.startsWith("https://") -> sanitizeGitHubImageUrl(t)
            t.startsWith("//") -> "https:$t"
            t.startsWith("data:") || t.startsWith("#") -> return@mapNotNull null
            else -> rawBase.trimEnd('/') + "/" + t.removePrefix("./").trimStart('/')
        }
        abs to alt
    }.distinctBy { it.first }.toList()
}

/** Screenshot links out of README images: badges and store buttons dropped, ones that say they are screens first, at most [max]. */
fun pickScreenshots(images: List<Pair<String, String>>, max: Int = 8): List<String> {
    val usable = images.filter { (u, alt) -> !NOT_A_SHOT.containsMatchIn(u) && !NOT_A_SHOT.containsMatchIn(alt) && !LOOKS_LIKE_ICON.containsMatchIn(u.substringAfterLast('/')) && explainRejectedImageLink(u) == null }
    val (named, rest) = usable.partition { (u, alt) -> LOOKS_LIKE_SHOT.containsMatchIn(u.substringAfterLast('/')) || LOOKS_LIKE_SHOT.containsMatchIn(alt) }
    return (named + rest).map { it.first }.take(max)
}

/** A README image that says it is the app's icon or logo, when the repo keeps none in the usual places. */
fun pickReadmeIcon(images: List<Pair<String, String>>): String? = images.firstOrNull { (u, alt) ->
    (LOOKS_LIKE_ICON.containsMatchIn(u.substringAfterLast('/')) || LOOKS_LIKE_ICON.containsMatchIn(alt)) && !NOT_A_SHOT.containsMatchIn(u) && explainRejectedImageLink(u) == null && !u.contains("banner", true)
}?.first

fun extractPackageName(content: String): String? = PACKAGE_PATTERNS.firstNotNullOfOrNull { it.find(content)?.groupValues?.get(1) }

private val GIT_SUFFIX = Regex("""\.git$""", RegexOption.IGNORE_CASE)

fun humanizeRepoName(repo: String) = repo.replace(GIT_SUFFIX, "").replace(Regex("[-_]+"), " ").replace(Regex("""\s+"""), " ").trim()
    .replace(Regex("""\b\w""")) { it.value.uppercase() }

/** github.com/o/r/blob/x → raw.githubusercontent.com/o/r/x; anything else unchanged. */
fun sanitizeGitHubImageUrl(url: String): String {
    val t = url.trim(); if (t.isEmpty()) return ""; if (!t.startsWith("http")) return t
    return runCatching {
        val u = URI(t); val seg = (u.path ?: "").split('/').filter { it.isNotEmpty() }.toMutableList()
        if (u.host.orEmpty().endsWith("github.com") && seg.size >= 4 && seg[2] == "blob") { seg.removeAt(2); "https://raw.githubusercontent.com/${seg.joinToString("/")}" } else url
    }.getOrDefault(url)
}

fun slugId(name: String) = name.lowercase().replace(Regex("[^a-z0-9]"), "-").replace(Regex("-+"), "-").trim('-')

/** Catalog entries that already carry [repoPath] or [appPackage]: the submission form warns about them instead of filing a
 *  second, silently duplicate entry (#342). Compared on the same identity the catalog uses: repository path, or package. */
fun catalogEntriesMatching(apps: List<AppItem>, repoPath: String?, appPackage: String?): List<AppItem> {
    val path = repoPath?.trim()?.trim('/')?.lowercase()?.removeSuffix(".git")?.takeIf { it.isNotEmpty() }
    val pkg = normalizePackageName(appPackage)
    if (path == null && pkg.isEmpty()) return emptyList()
    return apps.filter { a ->
        val repos = listOfNotNull(a.githubRepo, a.gitlabRepo, a.codebergRepo, a.repoUrl?.let { url -> parseRepoSource(url)?.repoPath })
        val repoHit = path != null && repos.any { it?.trim()?.trim('/')?.lowercase()?.removeSuffix(".git") == path }
        val pkgHit = pkg.isNotEmpty() && normalizePackageName(a.packageName) == pkg
        repoHit || pkgHit
    }.distinctBy { it.id }
}
fun submissionIssueUrl(apps: String, count: Int, firstName: String?, version: String, note: String? = null): String {
    val title = "App Submission [$count App${if (count > 1) "s" else ""}] - ${firstName ?: "New app"}"
    // [note] carries what the form learned about an existing entry (same repository or package), so the reviewer sees it
    // without the submitter explaining it by hand (#342).
    val extra = note?.takeIf { it.isNotBlank() }?.let { "\n\n**Note:** ${it.trim()}\n" }.orEmpty()
    val body = "### App Submission Request\n\nI would like to submit the following apps to Orion Store.\n\n```json\n$apps\n```$extra\n\n*Generated by Orion Store v$version*"
    return "https://github.com/RookieEnough/Orion-Data/issues/new?title=${enc(title)}&body=${enc(body)}"
}

/** Every XP source in one place: the pilot card, rank badges, submission page and leaderboard all read this. */
object Xp {
    const val AD = 40; const val SUBMISSION = 100; const val APP = 10; const val COSMETIC = 150
    /** [apps] is the library size: each app counts once, so re-downloading the same APK cannot farm XP. */
    fun total(s: Settings, apps: Int) = s.adWatchCount * AD.toLong() + s.submissionCount * SUBMISSION.toLong() + apps * APP.toLong() + s.gameXP +
        COSMETIC_BADGES.count { (_, set) -> set.all { it.unlocked(s) } } * COSMETIC.toLong()
    /** XP from level n to n + 1 grows quadratically: 61, 74, 89... 250 at 10, 1,250 at 30. Bronze (10) takes 1,185 XP, Silver (30) 14,355, Gold (50) 55,125. */
    fun step(n: Int) = 50L + 10L * n + n.toLong() * n

    // Anti-farming limits. Fuel the Code pays out at most AD_DAILY times a day, AD_GAP_MS apart; the mini game at most GAME_DAILY XP a day.
    const val DAY_MS = 86_400_000L; const val AD_DAILY = 20; const val AD_GAP_MS = 30_000L; const val GAME_DAILY = 300L
    private const val SUBMISSION_DAILY = 5
    /** 2026-01-01, before Fuel the Code shipped: no honest pilot can be ahead of a perfect daily grind since then. */
    private const val EPOCH = 1_767_225_600_000L
    /** False when progress is impossible to have earned honestly, e.g. a hand-edited backup. Checked on import and before leaderboard submits. */
    fun plausible(s: Settings, now: Long): Boolean {
        val days = maxOf(1L, (now - EPOCH) / DAY_MS + 1)
        return s.adWatchCount in 0..AD_DAILY * days && s.gameXP in 0..GAME_DAILY * days && s.submissionCount in 0..SUBMISSION_DAILY * days && s.changeRequestCount in 0..s.submissionCount
    }
    fun start(level: Int) = (1 until level).sumOf { step(it) }
    fun level(xp: Long): Int { var l = 1; var left = xp; while (left >= step(l)) { left -= step(l); l++ }; return l }
    fun title(level: Int) = when { level >= 50 -> "Gold pilot"; level >= 30 -> "Silver pilot"; level >= 10 -> "Bronze pilot"; else -> "Cadet" }
}
/** Pilot card tiers and the badge each one awards. */
val TIER_BADGES = listOf(10 to "Bronze Wings", 30 to "Silver Wings", 50 to "Gold Wings")

/** Ad-quest bosses: the level that beats each one and the badge it drops. Shared by the quest, About, Wrapped, and the badge archive. */
data class QuestBoss(val lvl: Int, val name: String, val badge: String, val rank: String = badge)
val QUEST_BOSSES = listOf(
    QuestBoss(3, "Code Golem", "Backer"), QuestBoss(6, "Bug Swarm Queen", "Supernova"), QuestBoss(12, "Void Dragon", "Void Walker"),
    QuestBoss(25, "Entropy", "Guardian", "Cosmic Guardian"),
    QuestBoss(50, "Merge Conflict Hydra", "Merge Tamer"), QuestBoss(100, "Spaghetti Leviathan", "Spaghetti Slayer"), QuestBoss(200, "Null Emperor", "Sudo Sovereign"),
)
/** Chapter 1 ends with Entropy; everything after it is Chapter 2. */
const val CHAPTER_ONE_END = 25
fun questChapter(ads: Int) = if (ads >= CHAPTER_ONE_END) 2 else 1

val DINO_BADGES = listOf(200L to "Dino Rookie", 600L to "Dino Master", 1500L to "Dino Legend")
val SECRET_BADGES = listOf("Legend", "Dev Mode")

// region release notes, straight from GitHub Releases
/** One release boiled down for the What's new sheet: its section titles and one short headline per bullet. */
data class Release(val version: String, val name: String, val publishedAt: Long, val url: String, val sections: List<ReleaseSection>)
data class ReleaseSection(val title: String, val items: List<String>)

private val BOLD_LEAD = Regex("""^\*\*(.+?)\*\*""")
private val MD_LINK = Regex("""\[([^\]]+)]\([^)]*\)""")

/** Headlines for the What's new sheet, with the Markdown markers taken off. */
private fun plainNote(s: String) = s.replace(MD_LINK, "$1").replace(Regex("""[*_`#>]+"""), " ").replace(Regex("""\s+"""), " ").trim()

/** Markdown body → headlines. A bullet's bold lead is its headline; without one, its first sentence, trimmed to fit a line or two. */
fun releaseHighlights(body: String): List<ReleaseSection> {
    val out = mutableListOf<ReleaseSection>(); var title = ""; var items = mutableListOf<String>()
    fun flush() { if (items.isNotEmpty()) out += ReleaseSection(title, items); items = mutableListOf() }
    body.lineSequence().map { it.trim() }.forEach { l ->
        when {
            l.startsWith("#") -> { flush(); title = plainNote(l.trimStart('#').trim()) }
            l.startsWith("- ") || l.startsWith("* ") -> {
                val t = l.drop(2).trim()
                val head = BOLD_LEAD.find(t)?.groupValues?.get(1) ?: t.substringBefore(". ")
                val line = plainNote(head).trimEnd(':', '.').trim()
                if (line.isNotEmpty()) items += if (line.length <= 90) line else line.take(88).substringBeforeLast(' ') + "…"
            }
        }
    }
    flush(); return out
}

/** GitHub's `/releases` JSON, newest first, drafts skipped. */
fun parseReleases(raw: String): List<Release> {
    val time = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
    return json.parseToJsonElement(raw).jsonArray.mapNotNull { e ->
        val o = e.jsonObject; fun str(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if ((o["draft"] as? JsonPrimitive)?.booleanOrNull == true) return@mapNotNull null
        // Release names read like "Orion-RE : The Labyrinth Update"; the part after the colon is the title
        val name = str("name").substringAfter(':').trim().ifEmpty { str("name") }
        Release(str("tag_name").removePrefix("v"), name, runCatching { time.parse(str("published_at"))!!.time }.getOrDefault(0), str("html_url"), releaseHighlights(str("body")))
    }
}
// endregion

// region app release notes
/** The repo an app's releases come from: the catalog's repo fields first, then its repo URL. */
fun appRepo(app: AppItem): RepoSource? {
    fun path(s: String?) = s?.trim()?.substringAfter("://")?.substringAfter(".com/")?.substringAfter(".org/")?.trim('/')?.removeSuffix(".git")?.takeIf { '/' in it }
    path(app.githubRepo)?.let { return RepoSource("github", it, it.substringBefore('/'), it.substringAfterLast('/')) }
    path(app.gitlabRepo)?.let { return RepoSource("gitlab", it, it.substringBefore('/'), it.substringAfterLast('/'), app.gitlabDomain?.ifBlank { null } ?: "gitlab.com") }
    path(app.codebergRepo)?.let { return RepoSource("codeberg", it, it.substringBefore('/'), it.substringAfterLast('/')) }
    return app.repoUrl?.let(::parseRepoSource)
}

/** API URL for one release of [app] and the JSON field holding its notes. */
fun releaseNotesApi(app: AppItem, tag: String): Pair<String, String>? {
    if (tag.isBlank()) return null
    val r = appRepo(app) ?: return null; val t = enc(tag)
    val dom = r.domain?.ifBlank { null } ?: "codeberg.org"
    return when (r.provider) {
        "github" -> "https://api.github.com/repos/${r.repoPath}/releases/tags/$t" to "body"
        "gitlab" -> "https://${r.domain}/api/v4/projects/${enc(r.repoPath)}/releases/$t" to "description"
        else -> "https://$dom/api/v1/repos/${r.repoPath}/releases/tags/$t" to "body"
    }
}

/** Release notes as plain readable lines. Kept: headings (still marked with #) and bullets. Dropped: HTML, images, badges, code blocks,
 *  tables, link targets and bare URLs, emphasis markers, emoji shortcodes, "by @user in #12" credits, checksums, and GitHub's
 *  Full Changelog / New Contributors / Assets boilerplate. Capped at 40 lines. */
/** Keeps [md] within [max] characters without cutting a word in half: the cut lands on the last whole line (or word) and an
 *  ellipsis marks it. A plain `take()` ended release notes mid-word ("• Added o"), which read as if they had not loaded. */
/** The tracked package that will stay installed when [apkPackage] names a different app: Android installs such an APK beside
 *  the existing one instead of updating it, so the user should be told before it lands as a second app. Null when the APK's
 *  package is the installed one, or when nothing of this app is installed yet.
 *
 *  A renamed package (or a build published under another id) is the usual cause; channel builds that Orion already resolved
 *  are handled by passing every package this app is tracked under. */
fun packageInstallsSideBySide(apkPackage: String?, trackedPackages: List<String>, isInstalled: (String) -> Boolean): String? {
    val apk = normalizePackageName(apkPackage)
    if (apk.isEmpty() || isInstalled(apk)) return null
    val tracked = trackedPackages.map(::normalizePackageName).filter { it.isNotEmpty() }
    // A channel build (stable vs ".prerelease", a flavor suffix) is a variant Orion tracks on purpose, not a rename.
    if (tracked.any { it == apk || apk.startsWith("$it.") || it.startsWith("$apk.") }) return null
    return tracked.filter { it != apk }.firstOrNull(isInstalled)
}

/** The names MicroG has had. Version 8 moved from `app.revanced` to `app.morphe`, and Android sees the two as different apps. */
const val MICROG_NEW = "app.morphe.android.gms"
const val MICROG_OLD = "app.revanced.android.gms"
val MICROG_PACKAGES = listOf(MICROG_NEW, MICROG_OLD, "com.mgoogle.android.gms")

/** The MicroG a build signs in through, or null when it uses none. A patched app asks for the push permission of its own MicroG
 *  (`app.morphe.android.c2dm.permission.RECEIVE`), so this holds for each build, also when two versions of one app differ. */
fun microGNeeded(permissions: Collection<String>): String? =
    listOf(MICROG_NEW, MICROG_OLD).firstOrNull { it.removeSuffix("gms") + "c2dm.permission.RECEIVE" in permissions }

/** The MicroG to warn about before installing a build, or null when there is nothing to say: the build needs none, it is MicroG
 *  itself, the right one is installed, or the installed version of the app ([current]) already needs the same one. */
fun missingMicroG(apkPackage: String?, needed: String?, current: String?, isInstalled: (String) -> Boolean): String? =
    needed?.takeIf { normalizePackageName(apkPackage) !in MICROG_PACKAGES && it != current && !isInstalled(it) }

/** One shell argument, taken literally. Anything another app can name (labels, versions, permissions, paths) goes through here. */
fun shQuote(arg: String): String = "'" + arg.replace("'", "'\\''") + "'"

/** File name for an APK copied off the phone. The label and version are free text, so only plain characters are kept. */
fun extractedApkName(label: String, version: String?): String =
    label.replace(Regex("[^a-zA-Z0-9]"), "_").take(80) + "_" + version.orEmpty().replace(Regex("[^a-zA-Z0-9._-]"), "_").take(60) + ".apk"

fun clipNotes(md: String, max: Int = 2000): String {
    if (md.length <= max) return md
    val head = md.substring(0, max)
    val at = head.lastIndexOf('\n').takeIf { it >= max / 2 } ?: head.lastIndexOf(' ').takeIf { it >= max / 2 } ?: max
    return head.substring(0, at).trimEnd() + "…"
}
fun cleanNotes(md: String): String {
    val drop = Regex("""(?i)^[#*_\s]*(full changelog|new contributors|assets|checksums?|sha-?256|md5|download|installation)\b.*""")
    return md.replace("\r", "")
        .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("```.*?```", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("""<details>.*?</details>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
        .replace(Regex("""!\[[^\]]*]\([^)]*\)"""), "")
        .replace(MD_LINK, "$1")
        .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
        .replace(Regex("""<li[^>]*>""", RegexOption.IGNORE_CASE), "\n- ")
        .replace(Regex("""</?(?:p|div|h[1-6]|ul|ol|blockquote|tr)[^>]*>""", RegexOption.IGNORE_CASE), "\n")
        .replace(Regex("<[^>]+>"), "")
        .lines().asSequence().map { it.trim() }
        // A boilerplate heading drops its whole section up to the next heading
        .fold(mutableListOf<String>() to false) { (out, skip), l ->
            val h = l.startsWith("#"); val off = if (h) drop.matches(l) else skip
            if (!off && !(drop.matches(l) && !h)) out += l
            out to off
        }.first.asSequence()
        .filterNot { it.startsWith("|") || it.matches(Regex("[-*_=]{3,}")) || it.matches(Regex("""(?i).*\b[0-9a-f]{32,}\b.*""")) }
        .map { l ->
            l.replace(Regex("""\s+by @[\w-]+( in \S+)?"""), "").replace(Regex("""https?://\S+"""), "").replace(Regex("""(?<!\w):[a-z0-9_+-]+:(?!\w)"""), "")
                .replace(Regex("""(\*\*|__|~~|`)"""), "").replace(Regex("""(?<![\w*])\*(?!\s)([^*]+)\*"""), "$1")
                .replace(Regex("""\(\s*\)"""), "").trimEnd(' ', ':', ',')
        }
        .map { l -> Regex("""^[-*+]\s+(\[[ xX]]\s+)?""").find(l)?.let { "• " + l.substring(it.range.last + 1).trim() } ?: l }
        .filterNot { it == "•" || it.removePrefix("•").isBlank() && it.isNotEmpty() || it.startsWith("#") && it.trimStart('#').trim().let { h -> h.isEmpty() || h.lowercase().matches(Regex("what.?s changed|changelog|changes")) } }
        .toList().joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim()
        .lines().take(40).joinToString("\n")
}
// endregion

// region category guess
/** The catalog's own categories, the ones a submission can pick. */
val SUBMIT_CATEGORIES = listOf("Utility", "Media", "Productivity", "Music", "Customization", "Privacy", "Social", "Development", "Reading", "Games", "Anime", "Health", "Education", "Browsers")

private val STOP = ("the and for with your you that this app apps android from are can all not but has have its into more one use using also any via based open source free " +
    "simple fast lightweight client new best easy made support supports").split(' ').toSet()
private fun words(s: String) = s.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length > 2 && it !in STOP && !it.all(Char::isDigit) }

/** Word counts per category, learned from how the live catalog files its apps. */
class CategoryModel(catalog: List<AppItem>, private val choices: List<String> = SUBMIT_CATEGORIES) {
    private val docs = HashMap<String, Int>(); private val counts = HashMap<String, HashMap<String, Int>>(); private val totals = HashMap<String, Int>()
    private val vocab = HashSet<String>()
    init {
        catalog.forEach { a ->
            val c = choices.firstOrNull { it.equals(a.category, true) } ?: return@forEach
            docs[c] = (docs[c] ?: 0) + 1
            val m = counts.getOrPut(c) { HashMap() }
            words("${a.name} ${a.description}").forEach { w -> m[w] = (m[w] ?: 0) + 1; totals[c] = (totals[c] ?: 0) + 1; vocab += w }
        }
    }

    /** Naive Bayes over the name, description and repo topics (topics count double); null when no word is known to the catalog. */
    fun guess(text: String, topics: List<String> = emptyList()): String? {
        val ws = (words(text) + topics.flatMap { t -> words(t.replace('-', ' ')).let { it + it } }).filter { it in vocab }
        if (ws.isEmpty() || docs.isEmpty()) return null
        val n = docs.values.sum().toDouble(); val v = vocab.size
        return docs.keys.maxByOrNull { c ->
            val m = counts[c].orEmpty(); val t = totals[c] ?: 0
            .5 * kotlin.math.ln(docs.getValue(c) / n) + ws.sumOf { kotlin.math.ln(((m[it] ?: 0) + .5) / (t + .5 * v)) }
        }
    }
}
// endregion

// region cosmetics
/** A launcher icon or dock style. [ads]: lifetime Fuel the Code ads that unlock it, 0 when free. */
data class Cosmetic(val id: String, val label: String, val ads: Int = 0) {
    fun progress(s: Settings) = s.unlockProgress[id] ?: 0
    fun unlocked(s: Settings) = progress(s) >= ads
}

val APP_ICONS = listOf(Cosmetic("default", "Orion"), Cosmetic("midnight", "Midnight"), Cosmetic("sunset", "Sunset"), Cosmetic("ocean", "Ocean"),
    Cosmetic("mint", "Mint"), Cosmetic("neon", "Neon", 50), Cosmetic("gold", "Gold", 100))
val DOCKS = listOf(Cosmetic("pill", "Pill"), Cosmetic("bar", "Classic"), Cosmetic("icons", "Icons"), Cosmetic("labels", "Labeled"),
    Cosmetic("vibrant", "Expressive", 25), Cosmetic("shapes", "Shape shift", 50))
/** Earned once every locked item of the set is unlocked. */
val COSMETIC_BADGES = listOf("Icon Collector" to APP_ICONS.filter { it.ads > 0 }, "Dock Master" to DOCKS.filter { it.ads > 0 })

val PROFILE_BADGES: List<String> =
    QUEST_BOSSES.map { it.badge } + DINO_BADGES.map { it.second } + TIER_BADGES.map { it.second } + COSMETIC_BADGES.map { it.first } + SECRET_BADGES

fun badgeUnlocked(id: String, s: Settings): Boolean = COSMETIC_BADGES.firstOrNull { it.first == id }?.second?.all { it.unlocked(s) }
    ?: QUEST_BOSSES.firstOrNull { it.badge == id }?.let { s.adWatchCount >= it.lvl } ?: when (id) {
    "Legend" -> s.isLegend; "Dev Mode" -> s.isDevUnlocked; else -> id in s.unlockedBadges
}

fun allUnlockedBadges(s: Settings): List<String> = PROFILE_BADGES.filter { badgeUnlocked(it, s) }
// endregion

// region install options
/** One `pm install` switch offered before a root or Shizuku install. [flag] null: handled in [installArgs]. [excludes]: the option it can't be combined with. */
data class InstallOption(val id: String, val label: String, val desc: String, val flag: String?, val minSdk: Int = 0, val excludes: String? = null)

val INSTALL_OPTIONS = listOf(
    InstallOption("downgrade", "Allow downgrade", "Install an older version over a newer one, keeping its data", "-d"),
    InstallOption("grant", "Grant all permissions", "Every runtime permission the app asks for, granted on install. Special access like All files stays manual.", "-g"),
    InstallOption("restricted", "Allow restricted settings", "SMS, call log and accessibility work without Android's restricted-settings block", null),
    InstallOption("test", "Allow test builds", "Debug and test-only APKs install too", "-t"),
    InstallOption("lowsdk", "Bypass target SDK block", "Install apps built for old Android versions", "--bypass-low-target-sdk-block", 34),
    InstallOption("forcesdk", "Allow preview SDK builds", "Install apps built against an unreleased Android preview", "--force-sdk"),
    InstallOption("dontkill", "Keep the app running", "Don't stop the app while it updates", "--dont-kill"),
    InstallOption("currentuser", "Only this user", "Skip other profiles like Work, Secure Folder and Dual apps", "--user current"),
    InstallOption("internal", "Internal storage", "Force the app onto internal storage", "--install-location 1", excludes = "external"),
    InstallOption("external", "Prefer SD card", "Put the app on adopted or external storage when there is room", "--install-location 2", excludes = "internal"),
    InstallOption("rollback", "Enable rollback", "Let Android roll this update back later", "--enable-rollback", 29),
    InstallOption("noverify", "Skip package verification", "No Play Protect style verifier check. Signatures are still checked.", "--skip-verification", 31),
    InstallOption("queryable", "Visible to every app", "Other apps can see this app even when Android's package visibility would hide it", "--force-queryable", 30),
    InstallOption("nodexopt", "Ignore dexopt profile", "Skip the shipped startup profile while compiling the app", "--ignore-dexopt-profile", 35),
    InstallOption("instant", "Instant app", "Install as an instant app that runs without a full install", "--instant", 26, excludes = "full"),
    InstallOption("full", "Full app", "Install as a full app, also turning an instant app into a regular one", "--full", 26, excludes = "instant"),
    InstallOption("preload", "Virtual preload", "Mark the app as preloaded, like the ones that ship with the phone", "--preload", 27),
    InstallOption("play", "Show as installed by Play Store", "For apps that refuse to run unless Google Play installed them", "-i com.android.vending", excludes = "installer"),
    InstallOption("installer", "Custom installer", "Report any package as the app's installer", null, excludes = "play"),
)

private val PACKAGE = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+""")

/** The pm install arguments for [opts] on [sdk]; [owner] is Orion's own installer tag, replaced by an installer spoof.
 *  A custom installer rides along as "installer=<package>". */
/** The install switches actually used. "Only this user" is a setting, not one of the per-install choices: when it is on it
 *  applies even if the user picked individual options, or Shizuku installs the app into the work profile as well (#340). */
fun effectiveInstallOptions(chosen: Collection<String>?, currentUserOnly: Boolean): List<String> {
    val base = chosen?.toList() ?: emptyList()
    return if (currentUserOnly && "currentuser" !in base) base + "currentuser" else base
}
fun installArgs(opts: Collection<String>, sdk: Int, owner: String): String {
    val on = INSTALL_OPTIONS.filter { it.id in opts && sdk >= it.minSdk }.map { it.id }.toSet()
    val custom = opts.firstOrNull { it.startsWith("installer=") }?.substringAfter('=')?.takeIf { "installer" in on && it.matches(PACKAGE) }
    return buildString {
        if ("restricted" !in on) append(" --restrict-permissions")
        if (custom != null) append(" -i $custom") else if ("play" !in on) append(owner)
        INSTALL_OPTIONS.filter { it.id in on }.forEach { o -> o.flag?.let { append(" $it") } }
    }
}

/** Root installs name Orion as the installer; [lock] also asks Android 14+ to keep other stores from updating the app. */
fun ownerArgs(pkg: String, lock: Boolean, sdk: Int): String = " -i $pkg" + if (lock && sdk >= 34) " --update-ownership" else ""

/** [args] without the switch this phone's pm says it does not know, or null when [err] is about something else. */
fun withoutRejectedSwitch(args: String, err: String): String? = when {
    "update-ownership" in err && " --update-ownership" in args -> args.replace(" --update-ownership", "")
    "--user" in err && " --user current" in args -> args.replace(" --user current", "")
    else -> null
}

/** Limits non-critical onboarding/promotional popups to at most [maxPerSession] per launch so they never stack back-to-back. */
class SessionPopupBudget(private val maxPerSession: Int = 1) {
    private var shown = 0
    fun tryConsume(): Boolean = if (shown < maxPerSession) { shown++; true } else false
}

/** Resolves the effective ordered apps inside a bundle after applying removals and user additions without duplicates. */
fun resolveBundleApps(
    baseApps: List<AppItem>,
    removedIds: Collection<String>,
    extraIds: Collection<String>,
    findApp: (String) -> AppItem?,
): List<AppItem> {
    val removed = if (removedIds is Set<*>) removedIds else removedIds.toSet()
    return (baseApps.filter { it.id !in removed } + extraIds.mapNotNull(findApp)).distinctBy { it.id }
}

/** Filters auto-update candidates by the user's configured scope ("library", "orbit", or "both"). */
fun filterAutoUpdateApps(apps: List<AppItem>, scope: String): List<AppItem> = when (scope) {
    "library" -> apps.filter { !Orbit.owns(it.id) }
    "orbit" -> apps.filter { Orbit.owns(it.id) }
    else -> apps
}

/** Formats download progress as MB alongside percentage when byte counts are known. */
fun formatDownloadProgress(downloadedBytes: Long, totalBytes: Long, percent: Int): String {
    val pct = percent.coerceIn(0, 100)
    fun mb(bytes: Long): String = String.format(java.util.Locale.US, "%.1f MB", bytes.coerceAtLeast(0L) / 1_048_576.0)
    return when {
        totalBytes > 0L && downloadedBytes >= 0L -> "${mb(downloadedBytes.coerceAtMost(totalBytes))} / ${mb(totalBytes)} · $pct%"
        downloadedBytes > 0L -> mb(downloadedBytes)
        else -> "$pct%"
    }
}

/** First visible tab key belonging to [targetDock] (0 = Dock 1, 1 = Dock 2), respecting hidden tabs. */
fun firstTabKeyForDock(s: Settings, targetDock: Int): String? {
    val (d1, d2) = s.activeDocks()
    val keys = if (targetDock == 1 && s.dock2Enabled) d2 else d1
    return keys.firstOrNull { it == "about" || it !in s.hiddenTabs }
}

/** Required fields still missing after auto-detection in the step-by-step repo submission flow. */
enum class SubmissionMissingField { REPO_OR_SOURCE, NAME, DESCRIPTION, ICON, PACKAGE_NAME, SCREENSHOTS }

fun missingSubmissionFields(
    android: Boolean,
    tv: Boolean,
    repoUrl: String,
    downloadUrl: String,
    name: String,
    description: String,
    icon: String,
    packageName: String,
    shotsCount: Int,
    allowNoShots: Boolean,
): List<SubmissionMissingField> = buildList {
    val hasSource = if (android) repoUrl.isNotBlank() else if (tv) repoUrl.isNotBlank() || downloadUrl.isNotBlank() else downloadUrl.isNotBlank()
    if (!hasSource) add(SubmissionMissingField.REPO_OR_SOURCE)
    if (name.isBlank()) add(SubmissionMissingField.NAME)
    if (description.isBlank()) add(SubmissionMissingField.DESCRIPTION)
    if (icon.isBlank()) add(SubmissionMissingField.ICON)
    if (android && packageName.isBlank()) add(SubmissionMissingField.PACKAGE_NAME)
    if (!allowNoShots && shotsCount < 3) add(SubmissionMissingField.SCREENSHOTS)
}
// endregion
