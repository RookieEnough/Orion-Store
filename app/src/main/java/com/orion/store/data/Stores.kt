package com.orion.store.data

import androidx.core.util.AtomicFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.io.File
import java.util.Calendar
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max

const val CURRENT_REBUILD_TRACKING_VERSION = 1

@Serializable
data class MonthlyWrappedStats(
    val month: String,
    val xpEarned: Long = 0,
    val adsWatched: Int = 0,
    val appsDownloaded: Int = 0,
    val downloadedAppIds: List<String> = emptyList(),
    val appsSubmitted: Int = 0,
    val appChangesSubmitted: Int = 0,
    val unlockedBadges: List<String> = emptyList(),
) {
    val hasActivity: Boolean
        get() = xpEarned > 0 || adsWatched > 0 || appsDownloaded > 0 || appsSubmitted > 0 || appChangesSubmitted > 0 || unlockedBadges.isNotEmpty()
}

/** Retention for the Wrapped history. Every month is serialised with the whole Settings blob on every change, so the history
 *  has to stay bounded: two years of months, the newest ids per month (for the unique-download count) and the recent months
 *  already acknowledged. Nobody downloads 500 distinct apps in a month, so the cap never changes a real count. */
private const val WRAPPED_MONTHS_KEPT = 24
private const val WRAPPED_DOWNLOAD_IDS_KEPT = 500
private const val WRAPPED_SEEN_KEPT = 24
private const val WRAPPED_WINDOW_DAYS = 7
fun yearMonthKey(now: Long): String {
    val c = Calendar.getInstance().apply { timeInMillis = now }
    return "%04d-%02d".format(Locale.US, c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1)
}

fun previousMonthKey(monthKey: String): String? {
    val parts = monthKey.split('-'); if (parts.size != 2) return null
    val y = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull()?.takeIf { it in 1..12 } ?: return null
    return if (m == 1) "%04d-%02d".format(Locale.US, y - 1, 12) else "%04d-%02d".format(Locale.US, y, m - 1)
}

@Serializable data class CleanupEntry(val fileName: String, val timestamp: Long)
@Serializable data class CustomFont(val id: String, val name: String, val fileName: String, val mimeType: String, val path: String, val addedAt: Long)
@Serializable data class LibraryEntry(val status: String, val fileName: String? = null, val version: String? = null, val downloadedAt: Long, val installedAt: Long? = null, val lastSeenAt: Long)
/** Browse state per platform tab. The search query is session-only and never written to disk, so a cold
 *  start lands on home instead of stale search results; category, sort and favorites are preferences and persist. */
@Serializable data class TabViewState(@Transient val query: String = "", val category: String = "All", val sort: SortOption = SortOption.NEWEST, val filterFavorites: Boolean = false)
/** What Orion installed: version, offered catalog version, per-file release date, Android lastUpdateTime, owning appId, disambiguated variantKey, and base APK size. */
@Serializable data class InstalledBuild(
    val versionName: String,
    val offered: String = "",
    val releaseDate: String = "",
    val lastUpdateTime: Long = 0L,
    val sourceAppId: String = "",
    val variantKey: String = "",
    val apkSize: Long = 0L,
    /** When Orion started downloading this build. A file uploaded before that is the one that was downloaded, never a newer rebuild. */
    val downloadedAtMs: Long = 0L,
)
@Serializable data class PendingBuildInstall(
    val packageName: String,
    val appId: String,
    val expectedVersionName: String = "",
    val targetReleaseDate: String = "",
    val variantKey: String = "",
    val downloadedApkSize: Long = 0L,
    val previousLastUpdateTime: Long = 0L,
    val startedAtMs: Long = 0L,
    val isSilent: Boolean = false,
    val downloadedAtMs: Long = 0L,
)
@Serializable data class DownloadTargetMeta(
    val appId: String,
    val expectedVersionName: String = "",
    val targetReleaseDate: String = "",
    val variantKey: String = "",
    val expectedApkSize: Long = 0L,
    val downloadedAtMs: Long = 0L,
)
@Serializable data class IgnoredUpdate(val type: String, val timestamp: Long? = null, val version: String? = null)
@Serializable data class UserProfile(val name: String, val avatarId: String? = null, val avatarUrl: String? = null, val createdAt: Long = 0)
@Serializable data class CustomBundle(val id: String, val title: String, val description: String, val icon: String, val appIds: List<String>, val createdAt: Long = 0, val submittedAt: Long? = null)
@Serializable data class AutoResult(val appId: String, val name: String, val version: String, val ok: Boolean, val error: String? = null, val at: Long)
/** A palette from the palette maker: seed colors as ARGB. A null secondary or tertiary is derived from the primary. */
@Serializable data class CustomPalette(val id: String, val name: String, val primary: Int, val secondary: Int? = null, val tertiary: Int? = null, val style: String = "balanced")
@Serializable data class ForcedSnapshot(val schemaVersion: Int = 1, val targetVersion: String, val downloadFileName: String, val status: String, val downloadCompleted: Boolean, val exported: Boolean)

/** The choices for [Settings.maxDownloads]. A large file uses four connections, so ten downloads already open forty. */
val MAX_DOWNLOADS = 1..10

@Serializable data class Settings(
    val theme: String = "light",
    val palette: String = "orion",
    val appFont: String = "spaceGrotesk",
    val fontScale: Float = 1f,
    val customFonts: List<CustomFont> = emptyList(),
    val customPalettes: List<CustomPalette> = emptyList(),
    val storeLayout: String = "modern",
    val isOled: Boolean = false,
    /** Which dark theme ("dark", "dusk", "oled") applies when [theme] is "system" and Android is in dark mode. */
    val systemDarkTheme: String = "dark",
    val materialYouEnabled: Boolean = false,
    val hiddenTabs: List<String> = emptyList(),
    val virusTotalApiKey: String = "",
    val skipVtModWarnings: Boolean = false,
    val postponedStoreUpdateUntil: Long = 0L,
    val postponedStoreUpdateFromVersion: String = "",
    val autoUpdateEnabled: Boolean = false,
    /** Which apps auto-update covers: "library" (My Apps only), "orbit" (Orbit only), or "both". */
    val autoUpdateScope: String = "both",
    /** With auto-update on, the background job also installs what it downloads, even while Orion is closed. */
    val autoInstall: Boolean = false,
    /** Background update results not yet shown; the next app start reports them, then clears the list. */
    val autoLog: List<AutoResult> = emptyList(),
    /** Anti-farming: reward times in the last 24 hours, and today's game XP (keyed by epoch day). */
    val adStamps: List<Long> = emptyList(), val gameXpDay: Long = 0, val gameXpToday: Long = 0,
    val wifiOnly: Boolean = false,
    /** Background auto-update waits for Wi-Fi. Downloads the user starts still follow [wifiOnly]. */
    val autoWifiOnly: Boolean = false,
    /** Apps left out of automatic updates. A manual Update still works. */
    val autoSkip: Set<String> = emptySet(),
    /** Orion Library: Beta, Alpha and Nightly builds are hidden wherever a stable release exists; overrides per-app channels while on. */
    val stableOnly: Boolean = true,
    /** Orion Store: automatically prefer newer pre-release builds (Beta, Alpha, Nightly) when available. */
    val includePreReleases: Boolean = false,
    /** Orbit: include pre-releases globally for all Orbit apps in addition to each entry's own pre-release setting. */
    val orbitIncludePre: Boolean = false,
    /** How Orbit entries are sorted on the Orbit tab. */
    val orbitSort: OrbitSort = OrbitSort.UPDATE_DATE,
    val deleteApk: Boolean = false,
    val useShizuku: Boolean = false,
    /** Silent installs and uninstalls through Dhizuku's shared device owner. */
    val useDhizuku: Boolean = false,
    /** Root or Shizuku installs open a sheet of pm install options first; [installFlags] are the ones picked last time. */
    val installOptions: Boolean = false, val installFlags: List<String> = emptyList(),
    /** Install silent Shizuku/Root packages only for the active foreground Android user, skipping Work Profile and secondary users. */
    val installCurrentUserOnly: Boolean = true,
    /** Launcher icon and dock style, see [APP_ICONS] and [DOCKS]. */
    val appIcon: String = "default", val navDock: String = "pill",
    /** Where navigation sits on tablets, foldables and TVs: the side rail, or the phone dock at the bottom or top. */
    val wideNav: String = "rail",
    /** Ads counted toward each locked icon or dock, from zero for everyone: only ads watched while [unlockTarget] is set count. */
    val unlockProgress: Map<String, Int> = emptyMap(), val unlockTarget: String? = null,
    /** Run every privileged action (installs, Guardian) through `su` instead of Shizuku or wireless ADB. */
    val rootMode: Boolean = false,
    /** Root installs ask Android 14+ to make other stores get consent before updating apps Orion installed. */
    val updateLock: Boolean = false,
    /** Settings hub layout: quick tile ids (null = default set) and category order (empty = default). */
    val quickTiles: List<String>? = null,
    val settingsOrder: List<String> = emptyList(),
    /** Auto backup of the identity to a user-picked document (any cloud app's provider). Every = off, day, week or month. */
    val cloudBackupUri: String = "", val cloudBackupEvery: String = "off", val lastCloudBackup: Long = 0,
    /** Install through Orion's built-in wireless ADB (shell user), skipping the 24-hour unverified-app wait. */
    val directInstall: Boolean = false,
    /** What to do when direct install has no Wi-Fi: "" = ask each time, "installer" = use Android's installer. */
    val offWifiInstall: String = "",
    val installerPreference: String = "system",
    val installerPackage: String = "",
    val installerLabel: String = "",
    val disableAnimations: Boolean = false,
    /** auto, lite, balanced or boost. Auto is Lite on low-end phones, Balanced elsewhere. */
    val perfMode: String = "auto",
    val compactMode: Boolean = false,
    /** Classic rows show a two-line "About this app" preview that expands in place. */
    val showAppAbout: Boolean = false,
    val bottomNavScale: Float = .85f,
    val highRefreshRate: Boolean = true,
    /** Status bar hidden while Orion is open; a swipe from the top peeks it. */
    val immersive: Boolean = true,
    val pullToRefreshCharacter: String = "morph",
    val hapticEnabled: Boolean = true,
    val glassEffect: Boolean = true,
    val isDevUnlocked: Boolean = false,
    val isLegend: Boolean = false,
    val isContributor: Boolean = false,
    val adWatchCount: Int = 0,
    /** Highest Fuel the Code chapter the pilot has been told about; drives the one-time "new mission" notice. */
    val questChapterSeen: Int = 1,
    /** Pilot card back: strokes as "x,y x,y|..." in 0..1 pad space, plus the chosen ink. */
    val pilotSignature: String = "", val signatureInk: Int = 0,
    /** One-time flags for the 2.0 native switch: web data carried over, welcome shown. */
    val webMigrated: Boolean = false, val seenNativeWelcome: Boolean = false,
    val submissionCount: Int = 0,
    /** How many Orbit apps were saved the last time the library-share reminder was answered. It comes back every five more. */
    val orbitSharePromptAt: Int = 0,
    /** The first-visit note on Orbit. It stays until Hide or Keep is tapped, then never comes back. */
    val seenOrbitHello: Boolean = false,
    val changeRequestCount: Int = 0,
    val lastSubmissionTime: Long = 0,
    val lastLeaderboardSubmissionTime: Long = 0,
    /** XP on the leaderboard after the last upload; a joined pilot re-uploads by itself once a day when it grew. */
    val leaderboardXp: Long = 0,
    /** The occasional support reminder after installs: when it last showed, and the user's "don't ask again". */
    val lastDonateNudge: Long = 0, val donateNudgeOff: Boolean = false,
    val useRemoteJson: Boolean = true,
    val loadLocalData: Boolean = false,
    val githubToken: String = "",
    /** Personal tokens for Orbit. GitHub is the same value as [githubToken], shared with Developer tools. */
    val gitlabToken: String = "",
    val codebergToken: String = "",
    /** Per-repository / owner-scoped token overrides for Orbit (normalized repo/owner -> token). */
    val repoTokens: Map<String, String> = emptyMap(),
    /** Days a new Orbit release waits before it is offered. 0 offers it the day it appears. */
    val orbitMinAgeDays: Int = 0,
    /** How many downloads run at once, Orbit or not. The others wait for their turn. */
    val maxDownloads: Int = 3,
    /** How often Orion looks for updates in the background, in minutes. 0 looks only while Orion is open. */
    val checkEveryMin: Int = 360,
    val forcedStoreUpdate: ForcedSnapshot? = null,
    val installedVersions: Map<String, String> = emptyMap(),
    val lastRemoteVersions: Map<String, String> = emptyMap(),
    val appStreams: Map<String, String> = emptyMap(),
    val installedBuilds: Map<String, InstalledBuild> = emptyMap(),
    /** Confirmed patched-rebuild verdicts, kept across launches so a Morphe-style rebuild is on screen from the first frame. */
    val rebuildVerdicts: Map<String, RebuildVerdict> = emptyMap(),
    val resolvedPackageNames: Map<String, String> = emptyMap(),
    val packageOwners: Map<String, String> = emptyMap(),
    /** Remote kill switch cached from StoreConfig; disabling skips same-version rebuild date checks without mutating saved receipts. */
    val enableRebuildDateCheck: Boolean = true,
    /** Incremented only when a hotfix requires resetting rebuild tracking fields across upgrades. */
    /** Which listing an app was installed from, keyed by normalized package: `shizu:…` for a Relay install, the catalog id
     *  otherwise. Stored so the decision never has to be re-derived (and re-guessed) after the fact. */
    val installProvenance: Map<String, String> = emptyMap(),
    /** Catalog apps handed off to Orbit: Orbit entry id to catalog id. The sync leaves the install with the Orbit entry, and
     *  removing that entry gives it back to the catalog one. */
    val orbitHandOffs: Map<String, String> = emptyMap(),
    /** Which release wrote the on-disk caches; a mismatch drops them once (see CacheJanitor). */
    val cacheFormat: Int = 0,
    val storedRebuildTrackingVersion: Int = 0,
    val ignoredUpdates: Map<String, IgnoredUpdate> = emptyMap(),
    /** Catalog app IDs hidden from Store browsing and update prompts. */
    val hiddenApps: Set<String> = emptySet(),
    /** Per-app manage choice (false = out of My Apps and updates); apps without one follow [skipOtherStores]. */
    val appManage: Map<String, Boolean> = emptyMap(),
    val skipOtherStores: Boolean = false,
    /** Installer package of each installed catalog app, from the last package sync ("" = none recorded). */
    val installSources: Map<String, String> = emptyMap(),
    /** My Apps filter pill order (enum names); missing ones follow in default order. */
    val myAppsFilters: List<String> = emptyList(),
    val hasSeenModernUITutorial: Boolean = false,
    val userProfile: UserProfile? = null,
    val customBundles: List<CustomBundle> = emptyList(),
    val removedBundleApps: Map<String, List<String>> = emptyMap(),
    val extraBundleApps: Map<String, List<String>> = emptyMap(),
    val gameXP: Long = 0,
    val dinoHighScore: Long = 0,
    val unlockedBadges: List<String> = emptyList(),
    val showcasedBadges: List<String> = emptyList(),
    val localMaintenanceMode: Boolean = false,
    val monthlyWrapped: Map<String, MonthlyWrappedStats> = emptyMap(),
    val wrappedSnapshotInitialized: Boolean = false,
    val wrappedSnapshotBadges: List<String> = emptyList(),
    val wrappedLastPromptedMonth: String = "",
    val wrappedSeenMonths: List<String> = emptyList(),
    /** Developer option: keep the Wrapped entry on screen outside its recap window. */
    val wrappedAlwaysVisible: Boolean = false,
    val hiddenInstallers: List<String> = emptyList(),
    val seenFlags: Set<String> = emptySet(),
    val devConfigEnabled: Boolean = false,
    val devConfigUrl: String = "",
    /** Sweep: clear an app's cache as soon as its page opens. Off by default, and needs Shizuku or root. */
    val autoCleanCache: Boolean = false,
    /** Orion AI: the button on store tabs, chat sounds, and the provider in use. Keys stay on this device and only go to their own provider. */
    val aiButton: Boolean = true,
    val aiSounds: Boolean = true,
    /** Follow Orion's own pre-releases. Off by default: beta builds are allowed to be buggy. */
    val storeBeta: Boolean = false,
    val soundEnabled: Boolean = true,
    val soundRespectSilent: Boolean = false,    val soundVolume: Float = 0.7f,
    val soundClick: Boolean = true,
    val soundDialTick: Boolean = true,
    val soundDockSwitch: Boolean = true,
    val soundPullRefresh: Boolean = true,
    val soundSearch: Boolean = true,
    val soundScreenshot: Boolean = true,
    val soundWishlist: Boolean = true,
    val soundDownloadStart: Boolean = true,
    val soundDownloadEnd: Boolean = true,
    val soundUpdateAvailable: Boolean = true,
    val soundAppInstall: Boolean = true,
    val soundInstallBlocked: Boolean = true,
    val soundOrbitAdd: Boolean = true,
    val soundAppSubmit: Boolean = true,
    val soundLeaderboard: Boolean = true,
    val soundApkDelete: Boolean = true,
    val soundUninstall: Boolean = true,
    val soundVolumeAdjust: Boolean = true,
    val soundRecommendedScroll: Boolean = true,
    val soundCardRowScroll: Boolean = true,
    val doubleDockBootCount: Int = 0,
    val doubleDockFreshInstall: Boolean = false,
    val doubleDockGuideSeen: Boolean = false,
    val aiProvider: String = "gemini",
    val aiKeys: Map<String, String> = emptyMap(),
    val aiModels: Map<String, String> = emptyMap(),
    val aiBaseUrl: String = "",
    /** The on-device model in use, and where the user dragged the AI star (fractions of the screen, -1 = default spot). */
    val aiLocalModel: String = "",
    val aiFabX: Float = -1f, val aiFabY: Float = -1f,
    @Transient val coinFlipHintCount: Int = 0,
    /** The sideloading-protection shield in the header, on whenever the phone has the developer-verification component. Off only from Orion Xtra. */
    val verifierBadge: Boolean = true,
    /** Opt-in: set verifier_default_response=1 when securing so timed-out verification checks allow installs. */
    val verifierAllowOnTimeout: Boolean = false,
    /** Opt-in: silently re-apply sideloading protection when root/Shizuku is ready and a Play/system update turns verification back on. */
    val verifierAutoReprotect: Boolean = false,
    /** Lock the first variant the user picks (or the auto-detected best match); skip the picker on future downloads unless the preferred variant is unavailable. */
    val lockVariant: Boolean = false,
    /** The architecture string the user last chose or was auto-detected, e.g. "ARM64". Empty = not set yet. */
    val preferredVariant: String = "",
    /** Second swipeable dock (pill: swipe up, classic bar: swipe left), default dock on launch (1 or 2), and per-dock tab assignments ("about"/Dev always locked to Dock 1). */
    val dock2Enabled: Boolean = true,
    val defaultDock: Int = 1,
    val dock1Tabs: List<String> = emptyList(),
    val dock2Tabs: List<String> = emptyList(),
    /** How the two docks are drawn: stacked puts the parked dock behind the front one, flat shows only the front dock. */
    val dockStyle: String = "stacked",
    /** Optional single circle shortcut after the dock ("none", "search", "submit", "downloads", "orbit_add", "settings", "profile"). */
    val dockAction: String = "none",
    /** Optional Back arrow icon in the top bar of app detail pages. System/gesture back always works either way. */
    val showDetailBackArrow: Boolean = false,
) {
    companion object {
        val DEFAULT_DOCK1_TABS = listOf("android", "pc", "tv", "about")
        val DEFAULT_DOCK2_TABS = listOf("orbit", "myapps", "shizu", "magisk")
        val CONFIGURABLE_DOCK_TABS = listOf("android", "pc", "tv", "orbit", "shizu", "magisk", "myapps")
        val SYSTEM_DARK_THEMES = listOf("dark", "dusk", "oled")
        val AUTO_UPDATE_SCOPES = listOf("both", "library", "orbit")
        val DOCK_ACTIONS = listOf("none", "search", "submit", "downloads", "orbit_add", "settings", "profile")
    }
    fun effectiveTheme(systemDark: Boolean): String = when {
        theme == "system" && !isOled -> if (systemDark) systemDarkTheme.takeIf { it in SYSTEM_DARK_THEMES } ?: "dark" else "light"
        isOled -> "oled"
        else -> theme
    }
    fun effectiveOled(systemDark: Boolean): Boolean = effectiveTheme(systemDark) == "oled"
    fun withDockAction(id: String): Settings = copy(dockAction = if (id in DOCK_ACTIONS) id else "none")
    fun toggleHiddenTab(tab: String): Settings {
        val k = tab.lowercase()
        if (k == "about") return this
        val next = if (k in hiddenTabs) hiddenTabs - k else hiddenTabs + k
        return if (listOf("android", "pc", "tv").none { it !in next }) this else copy(hiddenTabs = next)
    }
    fun resolvedDocks(): Pair<List<String>, List<String>> {
        val allowed = CONFIGURABLE_DOCK_TABS.toSet()
        val d1Saved = dock1Tabs.map { it.lowercase() }.filter { it in allowed }.distinct()
        val d2Saved = dock2Tabs.map { it.lowercase() }.filter { it in allowed && it !in d1Saved }.distinct()
        val unassigned = CONFIGURABLE_DOCK_TABS.filter { it !in d1Saved && it !in d2Saved }
        val d1 = (d1Saved + unassigned.filter { it in DEFAULT_DOCK1_TABS }).distinct() + "about"
        val d2 = (d2Saved + unassigned.filter { it in DEFAULT_DOCK2_TABS }).distinct()
        return d1 to d2
    }
    /** Docks as shown on screen. With the second dock off, its tabs fold into Dock 1 while the saved split stays untouched. */
    fun activeDocks(): Pair<List<String>, List<String>> {
        val (d1, d2) = resolvedDocks()
        if (dock2Enabled) return d1 to d2
        return (d1.filter { it != "about" } + d2 + "about").distinct() to emptyList()
    }
    fun moveTabToDock(tabKey: String, dock: Int): Settings {
        val k = tabKey.lowercase()
        if (k == "about" || k !in CONFIGURABLE_DOCK_TABS) return this
        val (d1, d2) = resolvedDocks()
        val c1 = d1.filter { it != "about" && it != k }
        val c2 = d2.filter { it != "about" && it != k }
        return if (dock <= 1) copy(dock1Tabs = c1 + k, dock2Tabs = c2) else copy(dock1Tabs = c1, dock2Tabs = c2 + k)
    }
    fun resetDocks() = copy(dock2Enabled = true, defaultDock = 1, dock1Tabs = emptyList(), dock2Tabs = emptyList())
    fun withInstaller(pref: String, pkg: String = "", label: String = "") =
        copy(installerPreference = pref, installerPackage = if (pref == "package") pkg else "", installerLabel = if (pref == "package") label else "")
    val perf get() = if (perfMode == "auto") (if (Device.lowEnd) "lite" else "balanced") else perfMode
    /** Endless decorative motion (turning shapes, pulses, hero auto-advance, tilt) stops in Lite and with animations off. */
    val calm get() = disableAnimations || perf == "lite"
    fun streamOf(id: String) = if (stableOnly && !Orbit.owns(id)) "Stable" else appStreams[id] ?: "Stable"
    /** Resolves the channel for an [OrbitApp], preserving the user's pre-release track (explicit or installed) only while pre-releases are enabled. */
    fun orbitStreamOf(o: OrbitApp): String {
        val allowPre = o.includePre || orbitIncludePre
        if (!allowPre) return "Stable"
        appStreams[o.id]?.takeIf { it != "Stable" }?.let { return it }
        installedVersions[o.id]?.let { CatalogProcessor.detectStream("", it, false) }?.takeIf { it != "Stable" }?.let { return it }
        return "Stable"
    }
    /** Resolves the active channel for [app], honoring [stableOnly] for Orion Library, per-app pins, installed pre-release builds, and global Store/Orbit pre-release flags. */
    fun streamFor(app: AppItem): String {
        if (stableOnly && !Orbit.owns(app.id)) return "Stable"
        val allowPre = if (Orbit.owns(app.id)) {
            orbitIncludePre || (app.availableVersions.firstOrNull { it.version == app.latestVersion }?.type?.let { it != "Stable" } == true) ||
                (app.availableVersions.isNotEmpty() && app.availableVersions.all { it.type != "Stable" })
        } else includePreReleases
        val inst = installedVersions[app.id]
        if (!allowPre) {
            if (Orbit.owns(app.id)) {
                return app.availableVersions.firstOrNull { it.type == "Stable" }?.type
                    ?: appStreams[app.id]?.takeIf { app.availableVersions.any { v -> v.type == it } }
                    ?: "Stable"
            }
            appStreams[app.id]?.takeIf { app.availableVersions.any { v -> v.type == it } }?.let { return it }
            if (!inst.isNullOrEmpty()) {
                val instStream = installedAs(app, inst, installedBuilds[app.id])?.type?.takeIf { it != "Stable" }
                    ?: CatalogProcessor.detectStream("", inst, false).takeIf { it != "Stable" }
                if (instStream != null && app.availableVersions.any { it.type == instStream }) return instStream
            }
            return "Stable"
        }
        appStreams[app.id]?.takeIf { it != "Stable" && app.availableVersions.any { v -> v.type == it } }?.let { return it }
        if (!inst.isNullOrEmpty()) {
            val instStream = installedAs(app, inst, installedBuilds[app.id])?.type?.takeIf { it != "Stable" }
                ?: CatalogProcessor.detectStream("", inst, false).takeIf { it != "Stable" }
            if (instStream != null && app.availableVersions.any { it.type == instStream }) return instStream
        }
        if (app.availableVersions.isEmpty()) return "Stable"
        return newestVersionOption(app.availableVersions)?.type ?: "Stable"
    }
    fun hideInstaller(pkg: String) = if (pkg in hiddenInstallers) this else copy(hiddenInstallers = hiddenInstallers + pkg)
    fun incrementCoinFlipHint() = copy(coinFlipHintCount = minOf(3, coinFlipHintCount + 1))
    fun withPtrCharacter(c: String) = copy(pullToRefreshCharacter = if (c == "pikachu") "pokeball" else c)
    fun ensureWrappedBaseline(): Settings =
        if (wrappedSnapshotInitialized) this else copy(wrappedSnapshotInitialized = true, wrappedSnapshotBadges = allUnlockedBadges(this))

    private fun withMonthlyWrapped(
        prev: Settings,
        now: Long,
        xpDelta: Long = 0,
        adsDelta: Int = 0,
        downloadedAppId: String? = null,
        submittedDelta: Int = 0,
        changesDelta: Int = 0,
    ): Settings {
        val month = yearMonthKey(now)
        val baseline = if (prev.wrappedSnapshotInitialized) prev.wrappedSnapshotBadges else allUnlockedBadges(prev)
        val current = allUnlockedBadges(this)
        val newlyUnlocked = current.filter { it !in baseline }
        val nextSnapshot = if (prev.wrappedSnapshotInitialized) (baseline + newlyUnlocked).distinct() else current
        val prevStats = monthlyWrapped[month] ?: MonthlyWrappedStats(month)
        val newDownload = downloadedAppId != null && downloadedAppId !in prevStats.downloadedAppIds
        val updatedStats = prevStats.copy(
            xpEarned = max(0L, prevStats.xpEarned + max(0L, xpDelta)),
            adsWatched = max(0, prevStats.adsWatched + adsDelta),
            appsDownloaded = max(0, prevStats.appsDownloaded + if (newDownload) 1 else 0),
            downloadedAppIds = if (newDownload) prevStats.downloadedAppIds + downloadedAppId else prevStats.downloadedAppIds,
            appsSubmitted = max(0, prevStats.appsSubmitted + submittedDelta),
            appChangesSubmitted = max(0, prevStats.appChangesSubmitted + changesDelta),
            unlockedBadges = (prevStats.unlockedBadges + newlyUnlocked).distinct(),
        )
        val withMonth = if (updatedStats.hasActivity) {
            monthlyWrapped + (month to updatedStats.copy(downloadedAppIds = updatedStats.downloadedAppIds.takeLast(WRAPPED_DOWNLOAD_IDS_KEPT)))
        } else monthlyWrapped
        val kept = if (withMonth.size > WRAPPED_MONTHS_KEPT) withMonth.entries.sortedByDescending { it.key }
            .take(WRAPPED_MONTHS_KEPT).associate { it.key to it.value } else withMonth
        return copy(
            monthlyWrapped = kept,
            wrappedSnapshotInitialized = true,
            wrappedSnapshotBadges = nextSnapshot,
        )
    }

    fun withDevUnlocked(v: Boolean, now: Long = System.currentTimeMillis()) =
        copy(isDevUnlocked = v, localMaintenanceMode = if (v) localMaintenanceMode else false).withMonthlyWrapped(this, now)

    fun unlockLegend(now: Long = System.currentTimeMillis()) =
        copy(isLegend = true).withMonthlyWrapped(this, now)

    /** Null when an ad may pay out now, else the user-facing reason it can't. */
    fun adBlockReason(now: Long): String? {
        val recent = adStamps.filter { now - it < Xp.DAY_MS }
        return when {
            recent.size >= Xp.AD_DAILY -> "You've fueled the code ${Xp.AD_DAILY} times today. Come back tomorrow, pilot."
            recent.any { now - it < Xp.AD_GAP_MS } -> "Catch your breath. The next mission opens in a few seconds."
            else -> null
        }
    }
    fun incrementAdWatch(now: Long): Settings {
        if (adBlockReason(now) != null) return this
        val n = adWatchCount + 1
        val t = unlockTarget; val need = (APP_ICONS + DOCKS).firstOrNull { it.id == t }?.ads ?: 0; val got = (unlockProgress[t] ?: 0) + 1
        val beforeCosmeticXp = COSMETIC_BADGES.count { (_, set) -> set.all { it.unlocked(this) } } * Xp.COSMETIC.toLong()
        val next = copy(adWatchCount = n, isContributor = isContributor || n >= 3, isLegend = isLegend || n >= 25, adStamps = adStamps.filter { now - it < Xp.DAY_MS } + now,
            unlockProgress = if (t != null && need > 0) unlockProgress + (t to minOf(got, need)) else unlockProgress, unlockTarget = t.takeIf { need > 0 && got < need })
        val afterCosmeticXp = COSMETIC_BADGES.count { (_, set) -> set.all { it.unlocked(next) } } * Xp.COSMETIC.toLong()
        val xpGain = Xp.AD.toLong() + max(0L, afterCosmeticXp - beforeCosmeticXp)
        return next.withMonthlyWrapped(this, now, xpDelta = xpGain, adsDelta = 1)
    }
    fun registerSubmission(now: Long, isApp: Boolean = true) =
        copy(submissionCount = submissionCount + 1, lastSubmissionTime = now)
            .withMonthlyWrapped(this, now, xpDelta = Xp.SUBMISSION.toLong(), submittedDelta = if (isApp) 1 else 0)
    fun registerChangeRequest(now: Long) =
        copy(changeRequestCount = changeRequestCount + 1, submissionCount = submissionCount + 1, lastSubmissionTime = now)
            .withMonthlyWrapped(this, now, xpDelta = Xp.SUBMISSION.toLong(), changesDelta = 1)
    fun withSubmissionCount(c: Double) = copy(submissionCount = if (c.isFinite()) max(0.0, floor(c)).toInt() else 0)
    fun ignoreUpdate(id: String, type: String, version: String?, now: Long) = copy(ignoredUpdates = ignoredUpdates + (id to IgnoredUpdate(type, now, version)))
    fun hideApp(id: String) = copy(hiddenApps = hiddenApps + id)
    fun unhideApp(id: String) = copy(hiddenApps = hiddenApps - id)
    /** Stores an override only when it differs from what the store filter would decide. */
    fun withManaged(id: String, on: Boolean) = copy(appManage = appManage - id).let { if (isManaged(id, it) == on) it else it.copy(appManage = appManage + (id to on)) }
    fun withProfile(p: UserProfile?, now: Long) = copy(userProfile = p?.copy(createdAt = userProfile?.createdAt ?: now))
    fun removeCustomFont(id: String) = copy(customFonts = customFonts.filterNot { it.id == id }, appFont = if (appFont == "custom:$id") "spaceGrotesk" else appFont)
    fun toggleBundleAppRemoval(bundleId: String, appId: String): Settings {
        val cur = removedBundleApps[bundleId].orEmpty()
        return copy(removedBundleApps = removedBundleApps + (bundleId to if (appId in cur) cur - appId else cur + appId))
    }
    fun addAppToBundle(bundleId: String, appId: String): Settings {
        val cur = extraBundleApps[bundleId].orEmpty()
        return if (appId in cur) this else copy(extraBundleApps = extraBundleApps + (bundleId to cur + appId))
    }
    fun removeAppFromBundleExtras(bundleId: String, appId: String) = copy(extraBundleApps = extraBundleApps + (bundleId to extraBundleApps[bundleId].orEmpty() - appId))
    fun resetBundle(bundleId: String) = copy(removedBundleApps = removedBundleApps - bundleId, extraBundleApps = extraBundleApps - bundleId)
    /** Max 50 per run and [Xp.GAME_DAILY] per day, so the mini game can't be ground into the leaderboard. */
    fun addGameXP(amount: Double, now: Long): Settings {
        val day = now / Xp.DAY_MS; val today = if (gameXpDay == day) gameXpToday else 0
        val safe = minOf(if (amount.isFinite()) floor(amount.coerceIn(0.0, 50.0)).toLong() else 0, Xp.GAME_DAILY - today).coerceAtLeast(0)
        val next = copy(gameXP = max(0, gameXP + safe), gameXpDay = day, gameXpToday = today + safe)
        return if (safe > 0) next.withMonthlyWrapped(this, now, xpDelta = safe) else next
    }
    fun updateDinoHighScore(score: Long) = copy(dinoHighScore = max(dinoHighScore, max(0, score)))
    fun unlockBadge(id: String, now: Long = System.currentTimeMillis()) =
        if (id in unlockedBadges) this else copy(unlockedBadges = unlockedBadges + id).withMonthlyWrapped(this, now)
    fun recordMonthlyDownload(appId: String, newInLibrary: Boolean, now: Long): Settings =
        withMonthlyWrapped(this, now, xpDelta = if (newInLibrary) Xp.APP.toLong() else 0L, downloadedAppId = appId)
    fun wrappedMonths(): List<String> = monthlyWrapped.values.filter { it.hasActivity }.map { it.month }.sortedDescending()

    /** Wrapped is a recap of the month that just ended, not a permanent fixture: its entry belongs on screen for the first
     *  [WRAPPED_WINDOW_DAYS] days of a month whose predecessor had activity, and never after that. The developer option
     *  keeps it visible on demand for testing. */
    fun wrappedEntryVisible(now: Long): Boolean {
        if (wrappedAlwaysVisible) return true
        val day = Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.DAY_OF_MONTH)
        if (day > WRAPPED_WINDOW_DAYS) return false
        val prev = previousMonthKey(yearMonthKey(now)) ?: return false
        return monthlyWrapped[prev]?.hasActivity == true
    }
    fun wrappedMonthToPrompt(now: Long): String? {
        // Outside the recap week the entry is gone, so the prompt is too.
        if (!wrappedEntryVisible(now) && !wrappedAlwaysVisible) return null
        val prev = previousMonthKey(yearMonthKey(now)) ?: return null
        if (prev in wrappedSeenMonths || wrappedLastPromptedMonth == prev) return null
        return prev.takeIf { monthlyWrapped[it]?.hasActivity == true }
    }
    fun markWrappedPrompted(month: String): Settings = copy(wrappedLastPromptedMonth = month)
    fun markWrappedSeen(month: String): Settings = copy(
        wrappedLastPromptedMonth = if (wrappedLastPromptedMonth.isBlank()) month else wrappedLastPromptedMonth,
        wrappedSeenMonths = if (month in wrappedSeenMonths) wrappedSeenMonths else (wrappedSeenMonths + month).sorted().takeLast(WRAPPED_SEEN_KEPT),
    )
    /** Only marks completed past months as seen so peeking at the current in-progress month never suppresses its end-of-month popup. */
    fun markCompletedWrappedSeen(month: String, now: Long): Settings =
        if (month < yearMonthKey(now)) markWrappedSeen(month) else this
    fun toggleShowcasedBadge(id: String) = when {
        id in showcasedBadges -> copy(showcasedBadges = showcasedBadges - id)
        showcasedBadges.size >= 3 -> this
        else -> copy(showcasedBadges = showcasedBadges + id)
    }
    fun resetRebuildTracking(): Settings = copy(
        installedBuilds = installedBuilds.mapValues { (_, b) ->
            b.copy(releaseDate = "", lastUpdateTime = 0L, sourceAppId = "", variantKey = "", apkSize = 0L, downloadedAtMs = 0L)
        },
        storedRebuildTrackingVersion = CURRENT_REBUILD_TRACKING_VERSION,
    )
    fun setShowcasedBadgeAt(index: Int, id: String): Settings {
        if (index !in 0..2 || showcasedBadges.getOrNull(index) == id || id in showcasedBadges) return this
        val next = showcasedBadges.toMutableList()
        if (index >= next.size) { if (next.size < 3) next += id } else next[index] = id
        return copy(showcasedBadges = next.take(3))
    }
}

@Serializable data class DataState(
    @Transient val apps: List<AppItem> = emptyList(),
    val importedApps: List<AppItem> = emptyList(),
    /** Apps the user tracks themselves in Orbit, straight from their sources. */
    val orbit: List<OrbitApp> = emptyList(),
    val tabs: Map<String, TabViewState> = mapOf("android" to TabViewState(), "pc" to TabViewState(), "tv" to TabViewState()),
    @Transient val activeDownloads: Map<String, String> = emptyMap(),
    @Transient val downloadProgress: Map<String, Float> = emptyMap(),
    @Transient val downloadStatus: Map<String, String> = emptyMap(),
    val persistedDownloads: Map<String, String> = emptyMap(),
    val readyToInstall: Map<String, String> = emptyMap(),
    val pendingCleanup: Map<String, CleanupEntry> = emptyMap(),
    val appLibrary: Map<String, LibraryEntry> = emptyMap(),
    val favorites: List<String> = emptyList(),
    /** Target metadata carried on download tasks across retries until installer handoff. */
    val downloadTargets: Map<String, DownloadTargetMeta> = emptyMap(),
    /** In-flight installer handoffs keyed by appId, surviving System Installer / out-of-process completion. */
    val pendingBuildInstalls: Map<String, PendingBuildInstall> = emptyMap(),
) {
    fun tab(t: String) = tabs[t] ?: TabViewState()
    fun withTab(t: String, fn: (TabViewState) -> TabViewState) = copy(tabs = tabs + (t to fn(tab(t))))
    fun startDownload(id: String, dlId: String, file: String, target: DownloadTargetMeta? = null) = copy(
        activeDownloads = activeDownloads + (id to "$dlId|$file"), persistedDownloads = persistedDownloads + (id to "$dlId|$file"),
        downloadStatus = downloadStatus + (id to "PENDING"), readyToInstall = readyToInstall - id,
        downloadTargets = if (target != null) downloadTargets + (id to target) else downloadTargets,
    )
    fun updateDownload(id: String, progress: Float, status: String) = copy(downloadProgress = downloadProgress + (id to progress), downloadStatus = downloadStatus + (id to status))
    fun completeDownload(id: String, file: String, now: Long): DataState {
        val prev = appLibrary[id]
        return copy(
            activeDownloads = activeDownloads - id, persistedDownloads = persistedDownloads - id, downloadProgress = downloadProgress - id, downloadStatus = downloadStatus - id,
            readyToInstall = readyToInstall + (id to file),
            appLibrary = appLibrary + (id to LibraryEntry("downloaded", file, prev?.version, prev?.downloadedAt ?: now, prev?.installedAt, now)),
        )
    }
    fun failDownload(id: String) = copy(activeDownloads = activeDownloads - id, persistedDownloads = persistedDownloads - id, downloadProgress = downloadProgress - id, downloadStatus = downloadStatus - id)
    fun cancelDownload(id: String) = copy(activeDownloads = activeDownloads - id, persistedDownloads = persistedDownloads - id, downloadProgress = downloadProgress - id, downloadStatus = downloadStatus - id, downloadTargets = downloadTargets - id)
    fun recordInstalled(id: String, version: String?, file: String?, now: Long): DataState {
        val prev = appLibrary[id]
        return copy(downloadTargets = downloadTargets - id, appLibrary = appLibrary + (id to LibraryEntry("installed", file?.ifEmpty { null } ?: prev?.fileName, version?.ifEmpty { null } ?: prev?.version, prev?.downloadedAt ?: now, prev?.installedAt ?: now, now)))
    }
    fun withPendingBuildInstall(p: PendingBuildInstall) = copy(pendingBuildInstalls = pendingBuildInstalls + (p.appId to p))
    fun clearPendingForPackage(pkg: String): DataState {
        val k = normalizePackageName(pkg)
        if (k.isEmpty()) return this
        val next = pendingBuildInstalls.filterValues { normalizePackageName(it.packageName) != k }
        return if (next.size == pendingBuildInstalls.size) this else copy(pendingBuildInstalls = next)
    }
    fun removeLibraryFile(id: String, now: Long) = appLibrary[id]?.let { copy(appLibrary = appLibrary + (id to it.copy(fileName = null, lastSeenAt = now))) } ?: this
    fun toggleFavorite(id: String) = copy(favorites = if (id in favorites) favorites - id else favorites + id)
}

class Persisted<T>(file: File, private val serializer: KSerializer<T>, default: T, scope: CoroutineScope) {
    private val atomic = AtomicFile(file)
    val flow = MutableStateFlow(runCatching { json.decodeFromString(serializer, atomic.readFully().decodeToString()) }.getOrDefault(default))
    val value: T get() = flow.value
    fun update(fn: (T) -> T) = flow.update(fn)

    /** Writes now. Background jobs call this before finishing: the process may die before the debounced write lands. */
    fun save(state: T = value) = synchronized(atomic) {
        val text = json.encodeToString(serializer, state)
        // Transient-only changes (download progress ticks) serialize the same; skip rewriting an identical file
        if (text == written) return@synchronized
        val out = atomic.startWrite()
        runCatching { out.write(text.toByteArray()); atomic.finishWrite(out); written = text }.onFailure { atomic.failWrite(out) }
    }
    private var written: String? = null

    init {
        @OptIn(FlowPreview::class)
        scope.launch(Dispatchers.IO) { flow.drop(1).debounce(250).collect { save(it) } }
    }
}
