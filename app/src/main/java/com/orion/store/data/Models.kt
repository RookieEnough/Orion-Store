package com.orion.store.data

import androidx.annotation.StringRes
import com.orion.store.R
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false; isLenient = true; encodeDefaults = true }

object Platform { const val ANDROID = "Android"; const val PC = "PC"; const val TV = "TV" }

/** What this device runs, read once at process start before any screen or background job asks. */
/** [lowEnd]: a low-RAM phone, under 4 GB, where Orion starts in Lite performance mode. */
object Device { @Volatile var isTv = false; @Volatile var lowEnd = false }

/** Android apps install everywhere; TV apps install natively too when Orion runs on a TV (beta). */
fun AppItem.installsHere() = platform == Platform.ANDROID || (platform == Platform.TV && Device.isTv)

enum class SortOption(val label: String, @StringRes val labelRes: Int) {
    HOME("Home Page", R.string.sort_home_page), NEWEST("Recently Added", R.string.sort_recently_added), MOST_STARRED("Most Starred", R.string.sort_most_starred),
    MOST_DOWNLOADED("Most Downloaded", R.string.sort_most_downloaded), RECENTLY_UPDATED("Recently Updated", R.string.sort_recently_updated), NAME_ASC("Name (A-Z)", R.string.sort_name_az)
}

enum class OrbitSort(val label: String, @StringRes val labelRes: Int) {
    UPDATE_DATE("Update Date", R.string.orbit_sort_update_date),
    UPDATE_AVAILABLE("Updates First", R.string.orbit_sort_updates_first),
    DATE_ADDED("Date Added", R.string.orbit_sort_date_added),
    NAME("By Name", R.string.orbit_sort_by_name)
}

enum class Tab(val platform: String?) { ANDROID(Platform.ANDROID), PC(Platform.PC), TV(Platform.TV), ORBIT(null), SHIZU(null), MAGISK(null), MYAPPS(null), ABOUT(null), UPDATES(null) }

val STREAMS = listOf("Stable", "Beta", "Alpha", "Nightly")

@Serializable data class AppVariant(
    val arch: String = "",
    val url: String = "",
    val size: Long? = null,
    val name: String = "",
    val date: String = "",
    val id: Long? = null,
    /** Words of the app's own name that contain "tv" (for example "OwnTV"). They are part of the product name, not a TV build marker. */
    val product: String = "",
)

/** [tag]: the release tag it came from, used to fetch its release notes. [notes]: cleaned release notes when already bundled with the feed. [secondaryVariants]: valid APKs filtered out by listing keywords so users can still reveal them manually. */
@Serializable data class VersionOption(
    val type: String = "Stable",
    val version: String = "",
    val date: String = "",
    val variants: List<AppVariant> = emptyList(),
    val tag: String = "",
    val notes: String = "",
    val id: Long? = null,
    val versionCode: Long? = null,
    val secondaryVariants: List<AppVariant> = emptyList(),
)

@Serializable data class AppItem(
    val id: String = "",
    val name: String = "Unknown App",
    val description: String = "",
    val icon: String = "",
    val version: String = "Latest",
    val latestVersion: String = "Latest",
    val downloadUrl: String = "#",
    val variants: List<AppVariant> = emptyList(),
    val availableVersions: List<VersionOption> = emptyList(),
    val repoUrl: String? = null,
    val githubRepo: String? = null,
    val gitlabRepo: String? = null,
    val codebergRepo: String? = null,
    val gitlabDomain: String? = null,
    val releaseKeyword: String? = null,
    val packageName: String? = null,
    val category: String = "Utility",
    val tags: List<String> = emptyList(),
    val platform: String = Platform.ANDROID,
    val size: String = "",
    val author: String = "Unknown",
    val screenshots: List<String> = emptyList(),
    val officialSite: String? = null,
    val patches: List<String> = emptyList(),
    /** GitHub stars from the data branch's stars.json, null when unknown. */
    val stars: Int? = null,
    /** Times the release files were downloaded, from the host, when it reports a count. */
    val downloadCount: Long? = null,
    val shizukuUsage: String? = null,
    val releaseNotes: String? = null,
)

@Serializable data class SocialLinks(val github: String = "", val x: String = "", val discord: String = "", val coffee: String = "")
@Serializable data class DonationConfig(val kofiUrl: String? = null, val upiId: String? = null, val paypalUrl: String? = null)
@Serializable data class DevProfile(val name: String = "", val image: String? = null, val bio: String = "")
@Serializable data class FAQItem(val question: String = "", val answer: String = "", val icon: String = "")
@Serializable data class Notice(val id: String = "", val title: String = "", val message: String = "", val show: Boolean = false)
@Serializable data class PillConfig(val id: String? = null, val label: String? = null, val appId: String? = null, val tone: String? = null)
@Serializable data class ModuleBundleConfig(val id: String = "", val title: String = "", val description: String? = null, val appIds: List<String> = emptyList(), val color: String? = null, val badge: String? = null, val icon: String? = null, val monogram: String? = null)
@Serializable data class ModuleConfig(
    val id: String = "", val type: String = "", val title: String = "", val subtitle: String? = null, val platform: String? = null,
    val insertAfterCategory: Double? = null, val animation: String? = null, val appIds: List<String>? = null,
    val pills: List<PillConfig>? = null, val bundles: List<ModuleBundleConfig>? = null,
)

@Serializable data class StoreConfig(
    val appsJsonUrl: String = "",
    val mirrorJsonUrl: String? = null,
    val maintenanceMode: Boolean = false,
    val maintenanceMessage: String? = null,
    val announcement: String? = null,
    val notice: Notice? = null,
    val minStoreVersion: String? = null,
    val latestStoreVersion: String? = null,
    val storeDownloadUrl: String? = null,
    val socials: SocialLinks? = null,
    val donation: DonationConfig? = null,
    val devProfile: DevProfile? = null,
    val faqs: List<FAQItem>? = null,
    val supportEmail: String? = null,
    val easterEggUrl: String? = null,
    val leaderboardUrl: String? = null,
    val storefrontModules: List<ModuleConfig>? = null,
    /** Orion's own beta channel, published as GitHub pre-releases: same package, same signature, opt-in only. */
    val storeBeta: StoreBetaConfig? = null,
    val changelog: String? = null,
    val enableRebuildDateCheck: Boolean = true,
)

/** Beta build of Orion itself. `enabled = false` hides the toggle without shipping an app update. */
@Serializable data class StoreBetaConfig(
    val enabled: Boolean = true,
    val latestVersion: String = "",
    val downloadUrl: String = "",
    val notesUrl: String? = null,
    val changelog: String? = null,
)

@Serializable data class LeaderboardEntry(val username: String = "", val xp: Long = 0, val level: Int = 0, val title: String = "", val `class`: String = "Hybrid", val avatar_url: String = "", val rank: Int? = null)

data class BundleItem(val id: String, val title: String, val description: String, val appIds: List<String>, val apps: List<AppItem> = emptyList(), val color: String? = null, val badge: String? = null, val icon: String? = null, val monogram: String? = null)
data class CategoryCard(val id: String, val label: String, val icon: String, val count: Int, val accent: String, val gradient: List<String>)

enum class CollectionType { HERO, SWIMLANE, BUNDLE, RECOMMENDATION_BUNDLES, CATEGORY_CARDS, SORTED_GRID, RANKED }

data class StoreCollection(
    val id: String, val title: String, val type: CollectionType, val subtitle: String? = null, val filter: String? = null,
    val animation: String? = null, val apps: List<AppItem> = emptyList(), val bundles: List<BundleItem> = emptyList(),
    val categoryCards: List<CategoryCard> = emptyList(), val totalAppCount: Int? = null,
)

object Defaults {
    const val CACHE_VERSION = "v1_6"
    const val NETWORK_TIMEOUT_MS = 8000L
    const val RELEASES_API = "https://api.github.com/repos/RookieEnough/Orion-Store/releases?per_page=8"
    const val MIRROR_JSON = "https://raw.githubusercontent.com/RookieEnough/Orion-Data/data/mirror.json"
    /** owner/repo (lowercase) to GitHub stars, built by the mirror workflow so the app never spends API calls on it. */
    const val STARS_JSON = "https://raw.githubusercontent.com/RookieEnough/Orion-Data/data/stars.json"
    /** GitHub first, then GitLab, Codeberg, and JSDelivr mirrors for networks blocking or throttling a host. */
    val CONFIG_URLS = listOf(
        "https://raw.githubusercontent.com/RookieEnough/Orion-Data/main/config.json",
        "https://gitlab.com/Grininja/orion-data/-/raw/main/config.json",
        "https://codeberg.org/RookieZ/Orion-Data/raw/branch/main/config.json",
        "https://cdn.jsdelivr.net/gh/RookieEnough/Orion-Data@main/config.json",
    )
    /**
     * The tiered data plane. Release history is no longer one monolithic mirror.json:
     * it is one small bucket per repository, fetched on demand.
     */
    const val DATA_BASE = "https://raw.githubusercontent.com/RookieEnough/Orion-Data/data/"
    /**
     * apps.json as the build publishes it: `version` and `size` already resolved from the
     * release data, so a card is complete without downloading the mirror. Same JSON shape
     * as apps.json on `main`; that file stays the human-edited source.
     */
    val APPS_URLS = listOf(
        "https://raw.githubusercontent.com/RookieEnough/Orion-Data/data/apps.json",
        "https://gitlab.com/Grininja/orion-data/-/raw/data/apps.json",
        "https://codeberg.org/RookieZ/Orion-Data/raw/branch/data/apps.json",
        "https://cdn.jsdelivr.net/gh/RookieEnough/Orion-Data@data/apps.json",
    )
    val MIRROR_URLS = listOf(
        "https://raw.githubusercontent.com/RookieEnough/Orion-Data/data/mirror.json",
        "https://gitlab.com/Grininja/orion-data/-/raw/data/mirror.json",
        "https://codeberg.org/RookieZ/Orion-Data/raw/branch/data/mirror.json",
        "https://cdn.jsdelivr.net/gh/RookieEnough/Orion-Data@data/mirror.json",
    )
    val MIRROR_LABELS = listOf("GitHub", "GitLab", "Codeberg", "JSDelivr")
    val MICROG_DEPENDENT_APPS = setOf("youtube-revanced", "yt-music-revanced", "google-photos-revanced")
    const val MICROG_INFO_URL = "https://github.com/microg/GmsCore/wiki"
    /** The last release under the old package name. The catalog keeps only the newest dozen, so it is opened on GitHub. */
    const val MICROG_OLD_URL = "https://github.com/MorpheApp/MicroG-RE/releases/tag/7.6.2"
    val DEV_SOCIALS = SocialLinks("https://github.com/RookieEnough", "https://x.com/_Rookie_Z", "https://discord.com/invite/CrM6y4ujnq", "https://www.buymeacoffee.com/rookiez")
    val DONATION = DonationConfig("https://ko-fi.com/rookie_z", "rookiez@ptyes", "paypal.me/RookieEnough")
    val DEV_PROFILE = DevProfile("RookieZ", "https://i.pinimg.com/originals/12/79/48/127948a3253396796874286570740594.jpg", "Building the open web, one commit at a time. No ads, no tracking, just code.")
    const val SUPPORT_EMAIL = "orionstoredev@gmail.com"
    const val EASTER_EGG = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
    const val SELF_PACKAGE = "com.orion.store"
    const val UNITY_GAME_ID = "5996387"
    val PACKAGE_SUFFIXES = listOf(
        ".preview", ".debug", ".test", ".beta", ".canary", ".dev", ".alpha", ".nightly", ".staging", ".release",
        ".prerelease", ".pre", ".rc", ".fdroid", ".foss", ".libre", ".github", ".insider", ".snapshot", ".next",
        ".edge", ".experimental", ".unstable",
    )
    val FONTS = listOf(
        "spaceGrotesk" to "Space Grotesk", "googleSansFlex" to "Google Sans Flex", "inter" to "Inter", "poppins" to "Poppins", "manrope" to "Manrope", "outfit" to "Outfit",
        "dmSans" to "DM Sans", "plusJakartaSans" to "Plus Jakarta Sans", "rubik" to "Rubik", "nunitoSans" to "Nunito Sans",
        "publicSans" to "Public Sans", "systemDefault" to "System Default",
    )
    val PTR_CHARACTERS = listOf("cat", "dog", "pokeball", "shield", "owl", "robot", "ghost", "kitty", "bunny", "batman")
    val FAQS = listOf(
        FAQItem("Why do scanner apps say Orion has trackers?", "Scanner apps like AppManager flag the Unity Ads SDK inside Orion. That SDK exists for exactly one feature: the optional ad-watching in the About tab (Fuel the Code), where watching ads supports me and earns you XP and unlocks badges. No analytics, no data mining, no data selling. The app is open source so anyone can verify it, and ads are 100% optional with nothing running in the background.", "fa-magnifying-glass"),
        FAQItem("Is Orion Store safe?", "Absolutely. Orion Store is completely open-source. This means our code is public on GitHub for anyone to audit. We believe in transparency: no hidden trackers, no data mining, just a clean gateway to apps.", "fa-shield-cat"),
        FAQItem("Are apps on Orion safe?", "Yes. I personally review and mod them using tools available on their official repositories to ensure they are safe, functional, and privacy-respecting before they land here.", "fa-check-double"),
        FAQItem("Are ReVanced builds safe?", "Yes. These builds are automated via GitHub Actions bots, not manually patched. They use the official ReVanced CLI and patches on APKs sourced from APKMirror, Uptodown, and APKPure. The process runs daily at 6 AM. The entire build pipeline is transparent and open-source: https://github.com/RookieEnough/Revanced-AutoBuilds", "fa-robot"),
        FAQItem("Installation failed?", "If you see 'App not installed' or 'Package conflicts', it's likely a signature mismatch. You cannot install a modded app over the original Play Store version or a different mod. Uninstall the existing app first, then install the one from Orion.", "fa-file-signature"),
        FAQItem("Download not working?", "Don't panic! Just head to the app's detail page and click the 'Report' icon (⚠️) in the top right corner. It will pre-fill an email so I can fix it ASAP.", "fa-bug"),
        FAQItem("Will there be more apps?", "Yes, if there'll be more interesting apps to add on. As long as I find open-source or useful tools that deserve a spotlight, the library will keep growing.", "fa-layer-group"),
        FAQItem("How can I support?", "By donation through ko-fi. Code fuels the store, but coffee fuels the dev! You can find the link in the socials section.", "fa-heart"),
        FAQItem("Is there any hidden easter egg?", "Where the Architect stares, the secret sleeps.\n\nCount the legs of a spider. Count the vertices of a cube.\n\nStrike the Visage that many times.\n\nThe Golden Truth awaits those who know the rules... and so do I.", "fa-user-secret"),
    )
}
