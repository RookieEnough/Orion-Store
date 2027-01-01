package com.orion.store.ui

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import java.util.concurrent.Executors
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.net.toUri
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.orion.store.OrionActivity
import com.orion.store.R
import com.orion.store.AutoUpdate
import com.orion.store.data.*
import com.orion.store.platform.OrionSounds
import com.orion.store.platform.SoundEvent
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import com.orion.store.platform.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import java.io.File

const val STORE_VERSION = com.orion.store.BuildConfig.VERSION_NAME // single source: versionName in app/build.gradle.kts

/** A cold start writes the catalog several times (disk cache, network, every prefetch batch). Each write used to rebuild
 *  every platform's storefront and list from scratch, which is what kept 4-5 Dispatchers.Default threads busy under the
 *  first frames. `collectLatest` cancels this wait, so a burst of writes collapses into a single derivation. */
private const val CATALOG_COALESCE_MS = 120L

/** Delay before an Orbit refresh starts fetching: lets a tab switch or an app page finish composing first. */
private const val ORBIT_REFRESH_START_DELAY_MS = 450L

/** Beat between painting the catalog from disk and starting the network load, so the first screen settles first. */
private const val CATALOG_LOAD_BEAT_MS = 300L

enum class H { LIGHT, MEDIUM, HEAVY, SELECTION, SUCCESS, WARNING, ERROR }
private val HAPTICS = mapOf(
    H.SELECTION to (longArrayOf(0, 30) to intArrayOf(0, 120)), H.LIGHT to (longArrayOf(0, 50) to intArrayOf(0, 110)),
    H.MEDIUM to (longArrayOf(0, 43) to intArrayOf(0, 180)), H.HEAVY to (longArrayOf(0, 60) to intArrayOf(0, 255)),
    H.SUCCESS to (longArrayOf(0, 35, 65, 21) to intArrayOf(0, 250, 0, 180)), H.WARNING to (longArrayOf(0, 30, 40, 30) to intArrayOf(0, 255, 0, 255)),
    H.ERROR to (longArrayOf(0, 27, 45, 50) to intArrayOf(0, 120, 0, 250)),
)
enum class Overlay { SETTINGS, RELEASE_NOTES, FAQ, SUBMISSION, AD_DONATION, CUSTOM_BUNDLE, PROFILE_STATS, NOTICE, TUTORIAL, GUIDE, AI, DOWNLOADS, WRAPPED }

val FORCED_GUARD = setOf("mobile_data_confirm", "scanning", "scan_complete", "installing", "install_failed", "export_ready", "byok_required", "ready_to_scan_or_install")
val FORCED_TEST_PROGRESS = mapOf("checking" to 8, "downloading" to 64, "download_failed" to 32, "scanning" to 72, "installing" to 96)
val FORCED_TEST_TEXT = mapOf(
    "checking" to R.string.gate_checking_newest, "mobile_data_confirm" to R.string.gate_mobile_data_confirm,
    "downloading" to R.string.gate_downloading_update,
    "download_failed" to R.string.gate_download_interrupted, "ready_to_scan_or_install" to R.string.gate_update_ready,
    "byok_required" to R.string.gate_byok_required, "scanning" to R.string.gate_scanning_apk,
)

/** Process-wide persisted stores (zustand persist equivalents). */
object Store {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lateinit var settings: Persisted<Settings>; lateinit var data: Persisted<DataState>
    var hadPriorInstall = false; private set
    var bootRecorded = false
    fun init(ctx: Context) {
        if (::settings.isInitialized) return
        val settingsFile = File(ctx.filesDir, "settings.json")
        val dataFile = File(ctx.filesDir, "data.json")
        hadPriorInstall = settingsFile.exists() || dataFile.exists()
        settings = Persisted(settingsFile, Settings.serializer(), Settings(), scope)
        data = Persisted(dataFile, DataState.serializer(), DataState(), scope)
    }
    fun flush() { if (::settings.isInitialized) scope.launch { runCatching { settings.save(); data.save() } } }
}

fun shouldShowDoubleDockGuide(s: Settings): Boolean =
    !s.doubleDockGuideSeen && s.dock2Enabled && s.activeDocks().second.isNotEmpty() &&
        if (s.doubleDockFreshInstall) s.doubleDockBootCount >= 5 else s.doubleDockBootCount >= 1

fun Tab.key() = if (platform != null) name.lowercase() else "android"
fun Tab.targetPlatform() = platform ?: Platform.ANDROID
private val PLATFORM_TABS = Tab.entries.filter { it.platform != null }

fun startupDestination(s: Settings, isTv: Boolean = Device.isTv): Pair<Tab, Int> {
    val (d1, d2) = s.activeDocks()
    fun tabOf(key: String) = Tab.entries.firstOrNull { it.name.equals(key, ignoreCase = true) }
    if (s.dock2Enabled && s.defaultDock == 2) {
        val d2Tab = d2.firstOrNull { it != "about" && it !in s.hiddenTabs }?.let(::tabOf)
        if (d2Tab != null) return d2Tab to 1
    }
    if (isTv && "tv" !in s.hiddenTabs) {
        val dock = if (s.dock2Enabled && "tv" in d2) 1 else 0
        return Tab.TV to dock
    }
    val d1Tab = d1.firstOrNull { it == "about" || it !in s.hiddenTabs }?.let(::tabOf) ?: Tab.ANDROID
    return d1Tab to 0
}

/** Port of App.tsx orchestration: catalog load, downloads, installs, verification, forced update, toasts, startup janitor. */
class MainViewModel(app: Application) : AndroidViewModel(app) {
    private var resCtx: Context = com.orion.store.Lang.localizedContext(app)
    private val ctx: Context get() = resCtx
    var localeVersion by mutableIntStateOf(0)
        private set
    private var lastLocaleSig: String = com.orion.store.Lang.configSignature(app)

    fun syncLocale(sourceCtx: Context) {
        val app = getApplication<Application>()
        val tag = com.orion.store.Lang.tag(sourceCtx)
        val sig = com.orion.store.Lang.configSignature(sourceCtx, tag)
        if (sig == lastLocaleSig) return
        lastLocaleSig = sig
        resCtx = if (tag.isNotEmpty()) {
            com.orion.store.Lang.localizedContext(app, tag)
        } else {
            val cfg = android.content.res.Configuration(app.resources.configuration)
            cfg.setLocales(sourceCtx.resources.configuration.locales)
            app.createConfigurationContext(cfg)
        }
        localeVersion++
    }

    fun onLocaleChanged(tag: String) {
        val app = getApplication<Application>()
        val norm = if (tag.isEmpty()) "" else com.orion.store.Lang.normalize(tag)
        val next = com.orion.store.Lang.localizedContext(app, norm)
        val sig = com.orion.store.Lang.configSignature(next, norm)
        lastLocaleSig = sig
        resCtx = next
        localeVersion++
    }
    val tracker = AppTracker(app)
    private val repo = Repository(app)
    init { Store.init(app); Downloads.init(app, Store.settings.value.forcedStoreUpdate?.downloadFileName) }
    val settings = Store.settings.flow
    val data = Store.data.flow
    val s: Settings get() = Store.settings.value
    val d: DataState get() = Store.data.value
    fun set(fn: (Settings) -> Settings) = Store.settings.update(fn)
    fun upd(fn: (DataState) -> DataState) = Store.data.update(fn)
    private fun now() = System.currentTimeMillis()

    private val initialDest = startupDestination(Store.settings.value)
    /** Home tab: TV devices open on the TV catalog, or the user's configured default dock tab. */
    val homeTab get() = startupDestination(s).first
    var tab by mutableStateOf(initialDest.first)
    var config by mutableStateOf<StoreConfig?>(null)
    var mirrorSource by mutableStateOf("")
    var devStatus by mutableStateOf("idle"); var devError by mutableStateOf<String?>(null)
    var loading by mutableStateOf(true); var refreshing by mutableStateOf(false)
    /** Every platform tab is precomputed off the main thread, so switching tabs only swaps references. */
    private var visibleBy by mutableStateOf<Map<String, List<AppItem>>>(emptyMap())
    private var fronts by mutableStateOf<Map<String, Pair<List<StoreCollection>, List<String>>>>(emptyMap())
    val visible get() = visibleBy[tab.targetPlatform()].orEmpty()
    val collections get() = fronts[tab.targetPlatform()]?.first.orEmpty()
    val filterCats get() = fronts[tab.targetPlatform()]?.second.orEmpty()
    /** Both the list and the storefront sections must be in, or modern home shows the quick updates lane alone before the rest lands. */
    val tabReady get() = tab.targetPlatform().let { it in visibleBy && it in fronts }
    var lookup by mutableStateOf<Map<String, AppItem>>(emptyMap())
    var orbitTwins by mutableStateOf<Map<String, AppItem>>(emptyMap())
    var updates by mutableStateOf<List<AppItem>>(emptyList())
    /** The version each update row installs, resolved when the row was decided so the label can never disagree with it. */
    var updateOffers by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var libraryUpdates by mutableStateOf<List<AppItem>>(emptyList())
        private set
    private var libraryUpdatesByPlatform: Map<String, List<AppItem>> = emptyMap()
    fun storeUpdatesFor(platform: String): List<AppItem> = libraryUpdatesByPlatform[platform].orEmpty()
    var selectedApp by mutableStateOf<AppItem?>(null); var selectedBundle by mutableStateOf<BundleItem?>(null)
    var vtTarget by mutableStateOf<AppItem?>(null); var changeRequest by mutableStateOf(false)
    val overlays = mutableStateListOf<Overlay>()
    var settingsMenu by mutableStateOf("none")
    var profileView by mutableStateOf("profile"); var badgeIndex by mutableStateOf<Int?>(null)
    var wrappedMonth by mutableStateOf<String?>(null)
    var wrappedPreviewStats by mutableStateOf<MonthlyWrappedStats?>(null)
    var installingId by mutableStateOf<String?>(null); var scanningId by mutableStateOf<String?>(null)
    var expandedView by mutableStateOf<String?>(null); var expandedApps by mutableStateOf<List<AppItem>>(emptyList())
    private var returnToExpanded: String? = null
    var showAllSorted by mutableStateOf(false); var viewAllApps by mutableStateOf<List<AppItem>?>(null)
    var cleanupPill by mutableStateOf(false)
    var bypassMaintenance by mutableStateOf(false)
    var startupReady by mutableStateOf(false)
    // Declared before init: on a fresh install the migration callback fires synchronously from init
    var migratedFromWeb by mutableStateOf(false)
    val ai = AiSession()
    var submissionCooldown by mutableStateOf<String?>(null)
    val snackbar = SnackbarHostState()

    var fStatus by mutableStateOf("inactive"); var fText by mutableStateOf(""); var fError by mutableStateOf("")
    var fProgress by mutableIntStateOf(0); var fExportPath by mutableStateOf(""); var fBypassed by mutableStateOf(false)
    var fTotalBytes by mutableLongStateOf(0L); var fDownloadedBytes by mutableLongStateOf(0L)
    var fChangelog by mutableStateOf(""); var fChangelogLoading by mutableStateOf(false)
    var searchFocusTick by mutableIntStateOf(0); var orbitAddRequest by mutableIntStateOf(0)
    var dockSearchOpen by mutableStateOf(false)
    var fResult by mutableStateOf<VtResult?>(null); var storeUpdateAvailable by mutableStateOf(false)
    var forcedTest by mutableStateOf<String?>(null)
    val forcedVt = VtScan(tracker, "__orion_store_self_update__", ctx.getString(R.string.vm_orion_store), app.packageName, s.virusTotalApiKey)
    private var forcedUrl = ""; private var forcedMetaVersion = ""; private var pendingScanAfterKey = false; private var forcedJob: Job? = null; private var forcedMetaJob: Job? = null; private var forcedMobileApproved = false

    private val expectations = mutableMapOf<String, InstallExpectation>()
    private val reconcileMutex = kotlinx.coroutines.sync.Mutex()
    private val initializing = mutableSetOf<String>()
    private val resolvedInSession = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val libraryUpstreamResolved = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val upstreamRepoResults = java.util.concurrent.ConcurrentHashMap<String, List<CatalogProcessor.Release>>()
    private val upstreamRepoChecked = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val orbitResolvedInSession = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val orbitPreCheckedInSession = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var forceWarmAfterManualRefresh = false
    private var lastSavedCatalogApps: List<AppItem>? = null
    private var lastSavedCatalogConfig: StoreConfig? = null
    private var lastSavedCatalogSource: String? = null
    private val upstreamCacheReady: Job
    private var saveCacheJob: Job? = null
    private var warmJob: Job? = null
    private var upstreamHydrateJob: Job? = null
    var resolvingVersionId by mutableStateOf<String?>(null)
    private var lastAnnouncedUpdateIds: Set<String>? = null
    /** Held back until this session has a freshly loaded catalog, so the update list never starts with rows that then vanish. */
    private val updatesArmedFlow = MutableStateFlow(false)
    /** Bumped when session freshness sets change without altering catalog structure, keeping `freshIds` evaluation reactive. */
    private val freshSessionTick = MutableStateFlow(0)
    /** Repos whose release data was actually fetched from the host this session (never a mirror bucket or a cached mark). */
    private val liveRepoKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Bumped only when data was confirmed (upstream pass, Orbit refresh, rebuild verdict). The updates lane publishes on
     *  this, never on mirror or package churn. */
    private val confirmTick = MutableStateFlow(0)
    private var lastPublishedConfirm = -1
    private var lastPublishedInstalled: Pair<Map<String, String>, Map<String, InstalledBuild>>? = null
    /** Live download percentages held outside Persisted DataState so progress ticks never recompose unrelated screens or serialize JSON. */
    val dlProgress = mutableStateMapOf<String, Float>()
    /** Downloads waiting for a free slot, by app id. */
    val dlQueued = mutableStateSetOf<String>()
    private var pendingRetry: Pair<AppItem, String>? = null
    private var pendingDeepLink: (() -> Unit)? = null
    private var loadGen = 0; private var syncJob: Job? = null; private var cleaning = false
    private var devClicks = 0; private var eggClicks = 0

    var shizuCache by mutableStateOf<ShizuCache?>(null)
    var shizuLoading by mutableStateOf(false)
    var shizuRefreshing by mutableStateOf(false)
    var shizuError by mutableStateOf<String?>(null)
    var relayPrepared by mutableStateOf<RelayPrepared?>(null)
        private set
    var shizukuRunning by mutableStateOf(false)
        private set
    var magiskCache by mutableStateOf<MagiskCache?>(null)
    var magiskLoading by mutableStateOf(false)
    var magiskRefreshing by mutableStateOf(false)
    var magiskError by mutableStateOf<String?>(null)
    var installedMagisk by mutableStateOf<Map<String, InstalledMagiskModule>>(emptyMap())
    var installedPackagesMap by mutableStateOf<Map<String, PkgInfo>>(emptyMap())
    var flashingId by mutableStateOf<String?>(null)
    /** A downloaded root module waiting for the user's yes. Modules run as root, so none is flashed without asking. */
    data class FlashAsk(val app: AppItem, val file: String, val module: MagiskRepo.ZipModule)
    /** A list, because "Update all" can reach several modules. They are asked about one at a time. */
    var flashAsk by mutableStateOf<List<FlashAsk>>(emptyList())
    var orbitQuery by mutableStateOf("")
    var orbitRefreshing by mutableStateOf(false)
    /** An add request from outside (an obtainium:// link): the Orbit tab opens its add sheet with these entries. */
    var orbitIncoming by mutableStateOf<List<OrbitApp>?>(null)
    var orbitShareAsk by mutableStateOf(false)
    /** Why an app was refused from Orbit, shown until the user taps OK. */
    var orbitRefusal by mutableStateOf<String?>(null)
    /** Set when the reminder's Share button should open that app's share sheet. */
    var orbitShareFocus by mutableStateOf<String?>(null)
    var resolvingExternalId by mutableStateOf<String?>(null)
    private var resolveExternalToken = 0
    private val externalApps = java.util.concurrent.ConcurrentHashMap<String, AppItem>()
    private val resolvedExternalCache = java.util.concurrent.ConcurrentHashMap<String, AppItem>()
    val resolvedShizuDetailCache = java.util.concurrent.ConcurrentHashMap<String, ShizuAppDetail>()
    var shizuDetailVersion by mutableIntStateOf(0)
        private set
    private val prefetchedShizuSlugs = java.util.Collections.synchronizedSet(HashSet<String>())
    fun findAnyApp(id: String) = lookup[id] ?: allApps().firstOrNull { it.id == id } ?: externalApps[id]

    fun allApps() = d.apps + d.importedApps + orbitItems()

    /** Orbit entries as store items. Only entries that changed are built again. */
    private val orbitCache = OrbitItemCache()
    fun orbitItem(o: OrbitApp): AppItem = orbitCache.item(o, s)
    fun orbitItems(): List<AppItem> = orbitCache.items(d.orbit, s).list
    fun orbitItemsById(): Map<String, AppItem> = orbitCache.items(d.orbit, s).byId
    val tabState get() = d.tab(tab.key())
    val effectiveSort get() = displaySort(s.storeLayout, tabState)
    var pcOsFilter by mutableStateOf("All")

    fun pkgInfoFor(app: AppItem): PkgInfo? = pkgInfoForApp(app, s, installedPackagesMap)

    private val pkgReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val pkg = intent.data?.schemeSpecificPart?.let(::normalizePackageName).orEmpty()
            if (action == Intent.ACTION_PACKAGE_REMOVED || action == Intent.ACTION_PACKAGE_FULLY_REMOVED) {
                val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                if (!replacing && pkg.isNotEmpty()) {
                    viewModelScope.launch { onPackageRemoved(pkg) }
                }
                return
            }
            // An install can land while the verification window is still open, in which case this broadcast used to be
            // dropped and nothing synced again: the app was installed but stayed "not installed" until it was opened.
            onPackageInstalled(pkg)
        }
    }

    /** The package list and the installer both lag a completed install a little. Sync the whole list, and the app that
     *  owns [pkg] specifically, a few times so the install is recorded no matter which finishes first. */
    private fun onPackageInstalled(pkg: String) {
        if (installingId == null && scanningId == null) refreshInstalledNow()
        viewModelScope.launch {
            repeat(3) { attempt ->
                delay(if (attempt == 0) 1200L else 2500L)
                runCatching { syncInstalledApps() }
                if (pkg.isNotEmpty()) {
                    val owner = runCatching {
                        installedUniverse().firstOrNull {
                            normalizePackageName(it.packageName) == pkg || normalizePackageName(s.resolvedPackageNames[it.id]) == pkg
                        }
                    }.getOrNull()
                    if (owner != null) runCatching { syncApp(owner) }
                }
            }
        }
    }

    init {
        // 2.0: carry the web build's profile, badges and settings over, once. The flag is written before the read starts, so a
        // throwaway WebView that gets reaped mid-flight cannot leave every later cold start re-running the carry-over.
        if (!s.webMigrated) { set { it.copy(webMigrated = true) }; WebMigration.read(ctx, ::migrateWeb) }
        // Keep the on-disk caches honest across updates: an older build's caches are dropped once, and oversized HTTP/image
        // caches are trimmed, so nobody has to clear Orion's cache by hand to get a fresh, fast install.
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { com.orion.store.platform.CacheJanitor.maintain(ctx, s.cacheFormat) { f -> set { it.copy(cacheFormat = f) } } }
        }
        recordDoubleDockBoot()
        // Versioned rebuild tracking migration: 0 -> 1 preserves 3.5.4 records for in-place lastUpdateTime stamping; future bumps (1 -> 2) reset rebuild fields cleanly.
        when {
            s.storedRebuildTrackingVersion in 1 until CURRENT_REBUILD_TRACKING_VERSION -> {
                set { it.resetRebuildTracking() }
                upd { it.copy(pendingBuildInstalls = emptyMap()) }
            }
            s.storedRebuildTrackingVersion < CURRENT_REBUILD_TRACKING_VERSION -> {
                set { it.copy(storedRebuildTrackingVersion = CURRENT_REBUILD_TRACKING_VERSION) }
            }
        }
        // 2.2.5: the dock starts compact. A dock still on the old 100% default moves over once; a size picked after that stays put.
        if (flag("dock") == null) set { st -> st.copy(bottomNavScale = if (st.bottomNavScale == 1f) .85f else st.bottomNavScale, seenFlags = st.seenFlags + "dock=compact") }
        // 2.2.5: "About this app" previews start off; rows that never had the switch touched follow the new default once
        if (flag("about") == null) set { st -> st.copy(showAppAbout = false, seenFlags = st.seenFlags + "about=off") }
        // 3.5.5: Orion Library defaults to Stable releases only once for users who had not enabled pre-releases
        if (flag("stableOnly") == null) set { st ->
            if (!st.includePreReleases) st.copy(stableOnly = true, seenFlags = st.seenFlags + "stableOnly=on")
            else st.copy(stableOnly = false, seenFlags = st.seenFlags + "stableOnly=off")
        } else if (s.includePreReleases && s.stableOnly) {
            set { st -> st.copy(stableOnly = false) }
        }
        set { it.ensureWrappedBaseline() }
        // Tier badges follow the shared level, whichever XP source pushed it over
        viewModelScope.launch {
            combine(settings.map { Xp.total(it, 0) }.distinctUntilChanged(), data.map { it.appLibrary.size }.distinctUntilChanged()) { _, size -> Xp.level(Xp.total(s, size)) }.distinctUntilChanged().collect { lvl ->
                TIER_BADGES.filter { lvl >= it.first && it.second !in s.unlockedBadges }.forEach { (_, b) -> set { it.unlockBadge(b) } }
            }
        }
        viewModelScope.launch { settings.map { it.rootMode }.distinctUntilChanged().collect { tracker.root = it } }
        viewModelScope.launch { settings.map { Triple(it.checkEveryMin, it.wifiOnly, it.autoWifiOnly) }.distinctUntilChanged().collect { AutoUpdate.schedule(ctx, s) } }
        viewModelScope.launch { settings.map { listOf(it.githubToken, it.gitlabToken, it.codebergToken, it.repoTokens) }.distinctUntilChanged().collect { AssetAuth.arm(s, d.orbit) } }
        viewModelScope.launch { data.map { it.orbit }.distinctUntilChanged().collect { AssetAuth.arm(s, it) } }
        var finishedAtBoot = emptyList<Pair<String, Boolean>>()
        val bootNow = now()
        upd { st ->
            val completed = mutableListOf<Pair<String, Boolean>>()
            val next = st.persistedDownloads.entries.fold(st.copy(activeDownloads = st.persistedDownloads)) { acc, (id, v) ->
                val f = v.substringAfter('|')
                if (Downloads.status(f).status == DlStatus.SUCCESSFUL) {
                    completed += id to (id !in acc.appLibrary)
                    acc.completeDownload(id, f, bootNow)
                } else acc.cancelDownload(id)
            }
            finishedAtBoot = completed
            next
        }
        if (finishedAtBoot.isNotEmpty()) {
            set { st -> finishedAtBoot.fold(st) { acc, (id, isNew) -> acc.recordMonthlyDownload(id, isNew, bootNow) } }
        }
        viewModelScope.launch { settings.map { it.maxDownloads }.distinctUntilChanged().collect { Downloads.limit = it } }
        viewModelScope.launch { Downloads.state.collect(::onDownloads) }
        val catalog = data.map { it.apps to it.importedApps }.distinctUntilChanged()
        val hiddenIds = settings.map { it.hiddenApps }.distinctUntilChanged()
        viewModelScope.launch {
            combine(catalog, snapshotFlow { config?.storefrontModules }, snapshotFlow { localeVersion }, hiddenIds) { (appsList, impList), mods, _, hidden ->
                Triple(appsList to impList, mods.orEmpty(), hidden)
            }.collectLatest { (pair, mods, hidden) ->
                val (appsList, impList) = pair
                if (appsList.isEmpty() && impList.isEmpty()) { fronts = emptyMap(); return@collectLatest }
                delay(CATALOG_COALESCE_MS)
                val locCtx = resCtx
                val (f, l) = withContext(Dispatchers.Default) {
                    val all = appsList + impList
                    val visibleAll = if (hidden.isEmpty()) all else all.filter { it.id !in hidden }
                    val computedFronts = PLATFORM_TABS.associate { t ->
                        t.targetPlatform().let { p ->
                            p to (CatalogProcessor.storefront(visibleAll, p, mods, ctx = locCtx) to availableFilterCategories(visibleAll.filter { it.platform == p }))
                        }
                    }
                    computedFronts to (all.associateBy { it.id } + orbitItemsById())
                }
                fronts = f; lookup = l
                if (!warmed && f.isNotEmpty()) { warmed = true; warmStorefront(f) }
                pendingDeepLink?.takeIf { lookup.isNotEmpty() }?.let { pendingDeepLink = null; it() }
            }
        }
        // Keep Orbit -> Catalog library twin index precomputed off the main thread without tab-switch resets
        viewModelScope.launch {
            combine(data.map { it.apps }.distinctUntilChanged(), data.map { it.orbit }.distinctUntilChanged()) { apps, orbit -> apps to orbit }
                .map { (apps, orbit) -> Orbit.findTwins(orbit, apps) }
                .flowOn(Dispatchers.Default)
                .distinctUntilChanged()
                .collect { orbitTwins = it }
        }
        viewModelScope.launch {
            combine(catalog, data.map { it.tabs }.distinctUntilChanged(), settings.map { it.storeLayout }.distinctUntilChanged(), hiddenIds, snapshotFlow { pcOsFilter }) { pair, tabs, layout, hidden, os ->
                listOf(pair, tabs, layout, hidden, os)
            }
                // Search results include the Relay catalog, so they have to refresh when it finishes loading too.
                .combine(snapshotFlow { shizuCache }) { args, _ -> args }
                .collectLatest { args ->
                @Suppress("UNCHECKED_CAST") val pair = args[0] as Pair<List<AppItem>, List<AppItem>>
                @Suppress("UNCHECKED_CAST") val tabs = args[1] as Map<String, TabViewState>
                val layout = args[2] as String
                @Suppress("UNCHECKED_CAST") val hidden = args[3] as Set<String>
                val os = args[4] as String
                // An empty catalog is "not loaded yet": leaving the map empty keeps tabReady false, so tabs show the skeleton instead of an empty state.
                if (pair.first.isEmpty() && pair.second.isEmpty()) { visibleBy = emptyMap(); return@collectLatest }
                delay(CATALOG_COALESCE_MS)
                if (tabs.values.any { it.query.isNotEmpty() }) delay(150)
                visibleBy = withContext(Dispatchers.Default) {
                    val all = pair.first + pair.second
                    val visibleAll = if (hidden.isEmpty()) all else all.filter { it.id !in hidden }
                    // Relay-only apps live in their own catalog, so a search in the Apps tab used to answer "no apps found" for
                    // them. They join the pool only while a query is typed, and only when the catalog does not already carry
                    // the same app (by id or package), which keeps one row per app and the storefront itself catalog-only.
                    val searching = tabs.values.any { it.query.isNotBlank() }
                    val relay = if (!searching) emptyList() else {
                        val haveIds = visibleAll.mapTo(HashSet()) { it.id }
                        val havePkgs = visibleAll.mapNotNullTo(HashSet()) { a -> normalizePackageName(a.packageName).takeIf { it.isNotEmpty() } }
                        relayItems().filter { r ->
                            val k = normalizePackageName(r.packageName)
                            r.id !in hidden && r.id !in haveIds && (k.isEmpty() || k !in havePkgs)
                        }
                    }
                    PLATFORM_TABS.associate { t ->
                        val ts = tabs[t.key()] ?: TabViewState(); val p = t.targetPlatform()
                        val pool = (visibleAll + relay).filter { it.platform == p && (p != Platform.PC || matchesPcOs(it, os)) }
                        p to CatalogProcessor.search(ts.query, ts.category, displaySort(layout, ts), pool)
                    }
                }
            }
        }
        viewModelScope.launch {
            combine(
                snapshotFlow { shizuCache },
                snapshotFlow { shizuDetailVersion },
                snapshotFlow { installedPackagesMap },
                settings.map { it.customBundles }.distinctUntilChanged(),
                snapshotFlow { localeVersion },
            ) { cache, _, pkgs, _, _ -> cache to pkgs }
                .collectLatest { (cache, pkgs) ->
                    if (cache == null) { relayPrepared = null; return@collectLatest }
                    val details = resolvedShizuDetailCache.toMap()
                    val bundles = s.customBundles
                    val locCtx = resCtx
                    val prep = withContext(Dispatchers.Default) {
                        ShizuRepo.prepareRelay(locCtx, cache, pkgs, details, bundles)
                    }
                    relayPrepared = prep
                    if (!relayIconsWarmed && prep.homeCols.isNotEmpty()) {
                        relayIconsWarmed = true
                        warmRelayIcons(prep)
                    }
                }
        }
        viewModelScope.launch {
            // Orbit apps update like catalog ones, unless paused, respecting each app's minAgeDays and channel; run off main thread
            combine(
                settings.distinctUntilChanged { a, b ->
                    a.installedVersions == b.installedVersions && a.appStreams == b.appStreams && a.installedBuilds == b.installedBuilds &&
                        a.installSources == b.installSources && a.enableRebuildDateCheck == b.enableRebuildDateCheck &&
                        a.ignoredUpdates == b.ignoredUpdates && a.hiddenApps == b.hiddenApps && a.appManage == b.appManage &&
                        a.skipOtherStores == b.skipOtherStores && a.stableOnly == b.stableOnly && a.includePreReleases == b.includePreReleases &&
                        a.orbitIncludePre == b.orbitIncludePre && a.orbitMinAgeDays == b.orbitMinAgeDays &&
                        a.autoUpdateEnabled == b.autoUpdateEnabled && a.autoUpdateScope == b.autoUpdateScope && a.wifiOnly == b.wifiOnly && a.autoWifiOnly == b.autoWifiOnly && a.autoSkip == b.autoSkip
                },
                data.map { Triple(it.apps, it.importedApps, it.orbit) }.distinctUntilChanged(),
                snapshotFlow { installedPackagesMap },
                updatesArmedFlow,
                freshSessionTick,
            ) { st, (apps, imp, orbit), pkgMap, armed, _ ->
                if (!armed) return@combine Triple(emptyList(), emptyList(), Triple(st.autoUpdateEnabled, st.wifiOnly, st.autoWifiOnly))
                val installedLib = (apps + imp).filter { it.id in st.installedVersions && it.id !in st.hiddenApps && TRACK_ONLY_TAG !in it.tags }
                val orbitItems = orbit.filter { !it.paused }.map { orbitCache.item(it, st) }
                // Apps installed from Relay were never checked for updates because they never reached this list.
                val relayTracked = relayItems().filter { !st.installedVersions[it.id].isNullOrEmpty() && it.id !in st.hiddenApps }
                val (arch, abis) = tracker.deviceArch()
                // A same-version rebuild (patched builds like Morphe/ReVanced) is decided once, from the upstream pass, and
                // published from those verdicts: recomputing it from whatever version list happens to be in state made rows
                // flash when a screen re-warmed its cards. Mirror-only data never produces a verdict.
                val libU = availableUpdates(installedLib, st, now(), pkgMap, arch, abis, st.rebuildVerdicts)
                val allU = availableUpdates((installedLib + relayTracked).distinctBy { it.id } + orbitItems, st, now(), pkgMap, arch, abis, st.rebuildVerdicts)
                Triple(allU, libU, Triple(st.autoUpdateEnabled, st.wifiOnly, st.autoWifiOnly))
            }.flowOn(Dispatchers.Default).distinctUntilChanged().collect { (u, libU, _) ->
                if (!updatesArmedFlow.value) {
                    if (updates.isNotEmpty()) updates = emptyList()
                    if (libraryUpdates.isNotEmpty()) { libraryUpdates = emptyList(); libraryUpdatesByPlatform = emptyMap() }
                    return@collect
                }
                // Publish only when the answer can actually have changed: a confirmation landed (upstream pass, Orbit
                // refresh, patched-rebuild verdicts) or the installed set changed. Everything else — a card warming its
                // bucket, a package info refresh, a tab switch re-deriving the storefront — is churn, and publishing it is
                // what made patched-rebuild rows flash on screen and then disappear.
                val installedSnapshot = s.installedVersions to s.installedBuilds
                val confirmed = confirmTick.value
                val authoritative = confirmed != lastPublishedConfirm || installedSnapshot != lastPublishedInstalled || lastPublishedConfirm < 0
                if (!authoritative) return@collect
                lastPublishedConfirm = confirmed
                lastPublishedInstalled = installedSnapshot
                val curIds = u.map { it.id }.toSet()
                // Carry the version each row will install, decided here with the same settings this list was built from.
                val offers = u.associate { a -> a.id to offeredUpdateVersion(a, s) }
                if (updateOffers != offers) updateOffers = offers
                val prevIds = lastAnnouncedUpdateIds
                lastAnnouncedUpdateIds = curIds
                if (updates != u) updates = u
                if (libraryUpdates != libU) {
                    libraryUpdates = libU
                    libraryUpdatesByPlatform = libU.filter { !Orbit.owns(it.id) }.groupBy { it.platform }
                }
                if (startupReady && prevIds != null && (curIds - prevIds).isNotEmpty()) sound(SoundEvent.UPDATE_AVAILABLE)
                val mobileOk = onWifi() || (!s.wifiOnly && !s.autoWifiOnly)
                if (s.autoUpdateEnabled && mobileOk) filterAutoUpdateApps(u, s.autoUpdateScope).filter { it.installsHere() && it.id !in s.autoSkip && it.id !in d.activeDownloads && it.id !in d.readyToInstall && it.id !in initializing }.forEach { download(it, auto = true) }
            }
        }
        viewModelScope.launch {
            data.map { it.pendingCleanup.size }.distinctUntilChanged().collectLatest { n -> cleanupPill = n > 0; if (n > 0 && s.deleteApk) { delay(10_000); cleanupPill = false } }
        }
        viewModelScope.launch { while (true) { submissionCooldown = cooldown(); delay(60_000) } }
        // Orbit entries join the lookup as they or release-stream settings change, once the catalog has filled it
        viewModelScope.launch {
            combine(
                data.map { it.orbit }.distinctUntilChanged(),
                settings.map { listOf(it.orbitMinAgeDays, it.orbitIncludePre, it.appStreams, it.installedVersions) }.distinctUntilChanged()
            ) { _, _ -> }.collect {
                // Rebuilding the whole catalog lookup is thousands of map nodes: do it off the UI thread, an Orbit refresh
                // lands here while its spinner is on screen. The items are built even before there is a lookup to join, so
                // the Orbit tab finds them ready.
                val items = withContext(Dispatchers.Default) { orbitItemsById() }
                if (lookup.isNotEmpty()) {
                    val merged = withContext(Dispatchers.Default) { lookup.filterKeys { !Orbit.owns(it) } + items }
                    lookup = merged
                }
            }
        }
        // Direct upstream sync when global Orbit pre-release flag toggles (Settings or Quick Tile)
        viewModelScope.launch {
            settings.map { it.orbitIncludePre }.distinctUntilChanged().drop(1).collect {
                orbitResolvedInSession.clear()
                orbitPreCheckedInSession.clear()
                if (d.orbit.isNotEmpty()) orbitRefresh(force = true)
            }
        }
        // Direct upstream sync when Orion Library pre-release settings change
        viewModelScope.launch {
            settings.map { it.includePreReleases to it.stableOnly }.distinctUntilChanged().drop(1).collect { (_, stable) ->
                if (!stable) {
                    libraryUpstreamResolved.clear()
                    upstreamRepoChecked.clear()
                    upstreamHydrateJob?.cancel()
                    upstreamHydrateJob = launch { hydrateInstalled(allowUpstream = true, concurrency = 3, forceUpstream = true) }
                    selectedApp?.takeIf { !Orbit.owns(it.id) && !it.id.startsWith("shizu:") && !it.id.startsWith("magisk:") && appRepo(it) != null && it.id !in libraryUpstreamResolved }?.let { sel ->
                        launch {
                            resolvingVersionId = sel.id
                            try {
                                val resolved = resolveReleases(sel, allowUpstream = true) ?: return@launch
                                if (applyResolved(mapOf(resolved.id to resolved), fromUpstream = true)) scheduleCacheSave()
                            } finally {
                                if (resolvingVersionId == sel.id) resolvingVersionId = null
                            }
                        }
                    }
                }
            }
        }
        // Stagger background sync & ETag cache hydration so the first 3-5s of cold launch stays free for frames & touch.
        // The heavy resolvers (bucket prefetch, Relay catalog, Orbit/Library upstream re-check) start after the first screen
        // and initial gestures settle.
        upstreamCacheReady = viewModelScope.launch(Dispatchers.IO) { Orbit.initUpstreamCache(app.filesDir) }
        viewModelScope.launch { delay(3800); maybeRefreshOrbit(minAgeMs = 5 * 60_000L) }
        viewModelScope.launch { delay(4500); backfillOrbitPackages() }
        popups()
        loadApps(false)
        startup()
        viewModelScope.launch { delay(4200); ensureShizuLoaded(fromBackground = true) }
        // A load that never finishes (no network, no disk cache) must not leave the update list empty forever.
        viewModelScope.launch { delay(12_000); updatesArmedFlow.value = true }
        ContextCompat.registerReceiver(
            ctx,
            pkgReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    override fun onCleared() {
        super.onCleared()
        Store.flush()
        runCatching { ctx.unregisterReceiver(pkgReceiver) }
    }

    // region feedback
    private val vib: Vibrator by lazy {
        if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(android.os.VibratorManager::class.java).defaultVibrator else ctx.getSystemService(Vibrator::class.java)
    }
    private val vibExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "orion-haptic").apply { isDaemon = true }
    }
    @Volatile
    private var lastVibAt = 0L

    /** Explicit-amplitude waveforms, the same ones the web build played through Capacitor Haptics. Predefined effects and
     *  view haptic constants are skipped: some actuators and skins (and a disabled system touch-feedback setting) silence them. */
    fun sound(e: SoundEvent) = OrionSounds.play(s, e)

    fun haptic(h: H, click: Boolean = true) {
        if (click && (h == H.SELECTION || h == H.LIGHT)) sound(SoundEvent.CLICK)
        if (!s.hapticEnabled) return
        val now = SystemClock.elapsedRealtime()
        if ((h == H.SELECTION || h == H.LIGHT) && now - lastVibAt < 40L) return
        lastVibAt = now
        val (t, a) = HAPTICS.getValue(h)
        val buzz = {
            runCatching { if (Build.VERSION.SDK_INT >= 26) vib.vibrate(VibrationEffect.createWaveform(t, a, -1)) else @Suppress("DEPRECATION") vib.vibrate(t.sum()) }
            Unit
        }
        if ("robolectric".equals(Build.FINGERPRINT, ignoreCase = true)) buzz() else vibExec.execute(buzz)
    }
    fun hapticStr(k: String) = haptic(when (k) { "success" -> H.SUCCESS; "warning" -> H.WARNING; "error" -> H.ERROR; else -> H.LIGHT })

    private var toastJob: Job? = null
    fun toast(msg: String, ms: Long = 3000, action: String? = null, onAction: () -> Unit = {}) {
        toastJob?.cancel(); snackbar.currentSnackbarData?.dismiss()
        toastJob = viewModelScope.launch {
            withTimeoutOrNull(ms) { if (snackbar.showSnackbar(msg, action, withDismissAction = action == null, duration = SnackbarDuration.Indefinite) == SnackbarResult.ActionPerformed) onAction() }
            snackbar.currentSnackbarData?.dismiss()
        }
    }
    fun error(msg: String) = toast(msg, 6000)
    fun installToast(app: AppItem, file: String) {
        // The app page already shows Install. A snackbar there covers that button.
        if (selectedApp?.id == app.id) return
        toast(ctx.getString(R.string.vm_is_ready_to_install, app.name), 6000, ctx.getString(R.string.vm_install)) { installFile(app, file) }
    }
    // endregion

    // region startup
    private fun startup() = viewModelScope.launch {
        withContext(Dispatchers.IO) {
            val nm = NotificationManagerCompat.from(ctx)
            nm.createNotificationChannel(NotificationChannelCompat.Builder("orion_updates", NotificationManagerCompat.IMPORTANCE_DEFAULT).setName(ctx.getString(R.string.autoupdate_orion_updates)).build())
            nm.createNotificationChannel(NotificationChannelCompat.Builder("orion_cleanup", NotificationManagerCompat.IMPORTANCE_HIGH).setName(ctx.getString(R.string.vm_cleanup)).build())
            DownloadService.ensureChannel(ctx)
        }
        delay(1800); startupReady = true
        delay(1400)
        val now = now(); val del = d.pendingCleanup.filter { (_, e) -> s.deleteApk || now - e.timestamp > ONE_WEEK_MS }
        if (del.isEmpty()) return@launch
        val n = del.count { (id, e) -> purgeApk(id, e.fileName) }
        if (n > 0) queue { toast(ctx.getString(R.string.vm_janitor_cleaned_files, n)) }
    }

    private fun migrateWeb(st: String?, dt: String?) {
        val keep = s
        val imported = st?.let { webSettingsImport(it, keep) }?.takeIf { it !== keep }
        // forcedStoreUpdate points at a web-era APK; the welcome flag belongs to this build
        set { (imported ?: it).copy(webMigrated = true, seenNativeWelcome = it.seenNativeWelcome, forcedStoreUpdate = it.forcedStoreUpdate) }
        dt?.let { runCatching { json.parseToJsonElement(it).jsonObject["state"]?.jsonObject }.getOrNull() }?.let { d ->
            val fav = runCatching { json.decodeFromJsonElement<List<String>>(d["favorites"]!!) }.getOrNull()
            val lib = runCatching { json.decodeFromJsonElement<Map<String, LibraryEntry>>(d["appLibrary"]!!) }.getOrNull()
            upd { it.copy(favorites = fav ?: it.favorites, appLibrary = lib.orEmpty() + it.appLibrary) }
        }
        migratedFromWeb = imported != null
    }

    // Automatic popups (welcome, background update report, notice, Try New UI, tour, announcement, toasts) take turns:
    // each waits until nothing else holds the screen, shows, and holds its turn until the user closes it. One at a time, never on
    // the forced update or maintenance screens, never over an open app, sheet or Settings.
    var welcomeOpen by mutableStateOf(false); var announceNow by mutableStateOf(false)
    var tour by mutableStateOf(false); var donateOpen by mutableStateOf(false); var guidePrompt by mutableStateOf(false)
    var doubleDockPrompt by mutableStateOf(false)
    /** Interactive dock coach: dim screen, arrow at the dock, finished only by switching docks. */
    var dockCoach by mutableStateOf(false)
    fun dismissDoubleDockGuide(openInterface: Boolean = false) {
        doubleDockPrompt = false
        set { it.copy(doubleDockGuideSeen = true) }
        if (openInterface) { haptic(H.SELECTION); openSettings("interface") }
    }
    private fun recordDoubleDockBoot() {
        if (Store.bootRecorded || s.doubleDockGuideSeen) return
        Store.bootRecorded = true
        val pkgUpgraded = runCatching {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            pi.lastUpdateTime - pi.firstInstallTime > 60_000L
        }.getOrDefault(false)
        set { st ->
            if (st.doubleDockBootCount == 0) {
                val existingUser = Store.hadPriorInstall || pkgUpgraded || st.seenNativeWelcome ||
                    st.hasSeenModernUITutorial || st.webMigrated || st.seenFlags.isNotEmpty() || d.apps.isNotEmpty() || d.appLibrary.isNotEmpty() || d.orbit.isNotEmpty()
                st.copy(doubleDockBootCount = 1, doubleDockFreshInstall = !existingUser)
            } else {
                st.copy(doubleDockBootCount = st.doubleDockBootCount + 1)
            }
        }
    }
    /** Sideloading protection popup, one step at a time: intro / protected / working / failed / setup. [verifierState] is the phone's
     *  component, read again on every resume, and drives the header shield. */
    var verifierPrompt by mutableStateOf(false); var verifierStep by mutableStateOf("intro"); var verifierError by mutableStateOf("")
    var verifierState by mutableStateOf(Verifier.State.ABSENT); var verifierReverting by mutableStateOf(false)
    var verifierReport by mutableStateOf<Verifier.Report?>(null); var verifierDriftAlert by mutableStateOf(false)
    var verifierChecking by mutableStateOf(false)
    /** Wireless debugging setup opened from the popup; the popup comes back once it closes paired. */
    var verifierSetup by mutableStateOf(false)
    /** Developer test run: "done" or "failed" plays that outcome without running a single command or touching the seen flag. */
    var verifierFake by mutableStateOf<String?>(null)
    fun testVerifier(outcome: String) { verifierFake = outcome; verifierStep = "intro"; verifierError = ""; verifierPrompt = true }
    fun refreshVerifier() {
        val st = Verifier.state(ctx)
        verifierState = st
        val drifted = Verifier.hasDrift(st, flag("verifier") == "secured")
        verifierDriftAlert = drifted
        if (drifted && s.verifierAutoReprotect && tracker.elevatedReady() && verifierStep != "working") {
            runVerifier(revert = false, silent = true)
        }
    }
    /** The popup on the step that fits the phone: Secure me while verification is on, Protected once it is off or replaced with a placeholder. */
    fun openVerifier() {
        refreshVerifier()
        if (verifierState == Verifier.State.ABSENT && flag("verifier") != "secured") { toast(ctx.getString(R.string.vm_no_developer_verification)); return }
        verifierFake = null; verifierError = ""; verifierReverting = false
        verifierStep = if (verifierState == Verifier.State.ACTIVE) "intro" else "protected"
        verifierPrompt = true
        if (tracker.elevatedReady() || (WirelessAdb.supported && (s.directInstall || WirelessAdb.paired(ctx)))) {
            inspectVerifier()
        }
    }

    /** Opens Android's official Developer Options screen where Google's "Allow apps from unverified developers" flow lives. */
    fun openDeveloperOptions() {
        val i = Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }.onFailure {
            runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    /** Read-only live audit of the verifier package, overlay, users, global hooks, and Samsung Auto Blocker. */
    fun inspectVerifier() = viewModelScope.launch {
        if (verifierChecking) return@launch
        verifierChecking = true
        try {
            val sh = runCatching { verifierShell() }.getOrNull()
            if (sh == null) {
                verifierReport = Verifier.Report(
                    state = Verifier.state(ctx),
                    home = Verifier.Home.NONE,
                    overlayHome = Verifier.Home.NONE,
                    overlayEnabled = false,
                    users = listOf(0),
                    globals = emptyList(),
                    samsungAutoBlocker = Verifier.samsungAutoBlockerPresent(ctx),
                )
                return@launch
            }
            verifierReport = withContext(Dispatchers.IO) { readVerifierReport(sh, s.verifierAllowOnTimeout) }
        } finally {
            verifierChecking = false
        }
    }

    private suspend fun readVerifierReport(sh: suspend (String) -> String, allowOnTimeout: Boolean): Verifier.Report {
        suspend fun q(cmd: String) = runCatching { sh(cmd) }.getOrDefault("")
        val pkgDump = q("dumpsys package ${Verifier.PKG}")
        val overlayDump = q("dumpsys package ${Verifier.OVERLAY}")
        val users = Verifier.parseUsers(q("pm list users"))
        val checks = Verifier.activeGlobals(allowOnTimeout).map { (k, expected) ->
            val v = q("settings get global $k").trim().ifEmpty { "null" }
            Verifier.GlobalCheck(k, v, expected, v == expected)
        }
        return Verifier.Report(
            state = Verifier.state(ctx),
            home = Verifier.home(pkgDump),
            overlayHome = Verifier.home(overlayDump),
            overlayEnabled = Verifier.parseEnabled(overlayDump) == true,
            users = users,
            globals = checks,
            samsungAutoBlocker = Verifier.samsungAutoBlockerPresent(ctx),
            versionName = Verifier.parseVersionName(pkgDump),
        )
    }
    private val turns = kotlinx.coroutines.sync.Mutex()
    private val screenFree get() = startupReady && !forcedBlocking && forcedTest == null && !((config?.maintenanceMode == true || s.localMaintenanceMode) && !bypassMaintenance) &&
        overlays.isEmpty() && selectedApp == null && selectedBundle == null && vtTarget == null && autoReport == null && !welcomeOpen && !announceNow && !donateOpen && !donateNudge && !guidePrompt && !doubleDockPrompt && !verifierPrompt && !verifierSetup &&
        snackbar.currentSnackbarData == null
    // Polls every 400 ms: the gate mixes Compose state with the settings StateFlow. One boolean read, so it costs nothing
    private suspend fun untilFree() { while (!screenFree) delay(400) }
    /** Shows [show] on a free screen after a short breather, then waits for it to be closed before the next popup gets a turn. */
    private suspend fun takeTurn(show: () -> Unit) = turns.withLock { untilFree(); delay(1200); untilFree(); show(); delay(500); untilFree() }
    private fun queue(show: () -> Unit) { viewModelScope.launch { takeTurn(show) } }

    private fun popups() = viewModelScope.launch {
        while (!startupReady) delay(200)
        val onboarding = SessionPopupBudget()
        if (!s.seenNativeWelcome && onboarding.tryConsume()) takeTurn { welcomeOpen = true }
        // The coach replaces the passive dialog: it points at the dock and ends only when the user actually switches.
        if (shouldShowDoubleDockGuide(s) && onboarding.tryConsume()) takeTurn { dockCoach = true }
        autoReportTurn()
        // Offered once by itself; after that the header shield opens it
        refreshVerifier()
        if (flag("verifier") == null && verifierState == Verifier.State.ACTIVE && onboarding.tryConsume()) takeTurn { openVerifier() }
        withTimeoutOrNull(15_000) { while (loading || config == null) delay(300) }
        config?.notice?.takeIf { it.show && it.id != flag("notice") }?.let { takeTurn { open(Overlay.NOTICE) } }
        if (d.apps.isNotEmpty() && !s.hasSeenModernUITutorial && s.storeLayout == "classic" && onboarding.tryConsume()) takeTurn { tour = false; open(Overlay.TUTORIAL) }
        if (d.apps.isNotEmpty() && flag("tour") == null && onboarding.tryConsume()) takeTurn { tour = true; open(Overlay.TUTORIAL) }
        // The monthly recap opens by itself once the month has ended: it is the one popup that does not compete for the
        // single onboarding slot, because a recap that never appears is worse than a stacked one. Marked seen on open, so it
        // shows exactly once per month, and only inside the recap week (wrappedMonthToPrompt already checks the window).
        s.wrappedMonthToPrompt(now())?.let { month ->
            takeTurn {
                openWrapped(month, fromPrompt = true)
                set { it.markWrappedSeen(month) }
            }
        }
        // 2.2.0 brought Know Orion: every pilot hears about it once
        if (flag("guide") == null && onboarding.tryConsume()) takeTurn { guidePrompt = true }
        // The megaphone lives in the store tabs' search bar, so wait for one of those to be on screen
        if (config?.announcement?.isNotBlank() == true && !announcementDismissed() && onboarding.tryConsume()) { while (tab.platform == null) delay(400); takeTurn { announceNow = true } }
    }

    fun finishWelcome() { set { it.copy(seenNativeWelcome = true) }; welcomeOpen = false }

    /** Root or a granted Shizuku first, then built-in wireless ADB, whose shell user is enough for every command. Null when none is set up,
     *  so the popup can offer the setup instead of failing. A route that is set up but not answering throws its own reason. */
    private suspend fun verifierShell(): (suspend (String) -> String)? {
        if (tracker.elevatedReady()) return { tracker.runPrivileged(it) }
        if (s.useShizuku && runCatching { tracker.requestElevated() }.isSuccess && tracker.elevatedReady()) return { tracker.runPrivileged(it) }
        if (!WirelessAdb.supported || !(s.directInstall || WirelessAdb.paired(ctx))) return null
        WirelessAdb.connect(ctx)
        return { WirelessAdb.shell(ctx, it) }
    }

    /** Runs the change one command at a time, reads back every layer, and trusts only the phone's actual state. */
    private fun runVerifier(revert: Boolean, silent: Boolean = false) = viewModelScope.launch {
        if (!silent) { verifierReverting = revert; verifierStep = "working"; verifierError = "" }
        verifierFake?.let { f ->
            delay(2200)
            if (f == "done") { verifierStep = if (revert) "intro" else "protected"; haptic(H.SUCCESS) }
            else { verifierError = ctx.getString(R.string.vm_verifier_test_refused); verifierStep = "failed"; haptic(H.ERROR) }
            return@launch
        }
        val sh = try { verifierShell() } catch (e: Exception) {
            if (!silent) {
                verifierError = (e as? NativeError)?.message ?: e.message ?: ctx.getString(R.string.vm_wireless_debugging_didnt_answer)
                verifierStep = "failed"; haptic(H.ERROR)
            }
            return@launch
        } ?: run {
            if (!silent) { verifierStep = "setup"; haptic(H.LIGHT) }
            return@launch
        }
        val log = StringBuilder()
        suspend fun run(cmd: String) = runCatching { sh(cmd) }.getOrElse { it.message.orEmpty() }.also { log.appendLine(it) }
        val allowOnTimeout = s.verifierAllowOnTimeout
        val report = withContext(Dispatchers.IO) {
            val users = Verifier.parseUsers(run("pm list users"))
            if (!revert) {
                // Save original values once (using key:value encoding so future keys never shift Revert indices).
                val existingPrev = Verifier.decodePrev(flag("verifierPrev"))
                if (existingPrev.isEmpty()) {
                    val captured = (Verifier.GLOBALS + Verifier.TIMEOUT_ALLOW).associate { (k, _) ->
                        k to (run("settings get global $k").trim().takeIf { it.matches(Regex("-?\\d+")) } ?: "null")
                    }
                    setFlag("verifierPrev", Verifier.encodePrev(captured))
                } else if (flag("verifierPrev")?.contains(':') != true) {
                    // Upgrade legacy positional `v0|v1|v2` backup in place and capture any newly added keys before overwriting them.
                    val upgraded = existingPrev.toMutableMap()
                    (Verifier.GLOBALS + Verifier.TIMEOUT_ALLOW).forEach { (k, _) ->
                        if (k !in upgraded) upgraded[k] = run("settings get global $k").trim().takeIf { it.matches(Regex("-?\\d+")) } ?: "null"
                    }
                    setFlag("verifierPrev", Verifier.encodePrev(upgraded))
                }
                val pkgDump = run("dumpsys package ${Verifier.PKG}")
                val overlayDump = run("dumpsys package ${Verifier.OVERLAY}")
                log.appendLine("verifier home: ${Verifier.home(pkgDump).name.lowercase()} users=${users.joinToString(",")}")
                Verifier.secureSteps(pkgDump, overlayDump, users, allowOnTimeout).forEach { run(it) }
            } else {
                val prev = Verifier.decodePrev(flag("verifierPrev"))
                Verifier.restoreSteps(users, prev).forEach { run(it) }
            }
            readVerifierReport(sh, allowOnTimeout)
        }
        verifierReport = report
        verifierState = Verifier.state(ctx)
        val ok = if (revert) verifierState == Verifier.State.ACTIVE else verifierState != Verifier.State.ACTIVE
        if (ok) {
            verifierDriftAlert = false
            if (revert) {
                set { st -> st.copy(seenFlags = st.seenFlags.filterNot { it.startsWith("verifierPrev=") }.toSet()) }
                if (!silent) toast(ctx.getString(R.string.vm_developer_verification_back_on))
            }
            setFlag("verifier", if (revert) "seen" else "secured")
            if (!silent) { verifierStep = if (revert) "intro" else "protected"; haptic(H.SUCCESS) }
        } else if (!silent) {
            val why = Verifier.refusal(log.toString())
            verifierError = (if (why != null) ctx.getString(R.string.vm_android_refused_change, why) else if (revert) ctx.getString(R.string.vm_android_kept_verification_off) else ctx.getString(R.string.vm_phone_kept_verification_on)) +
                if (!revert && !s.rootMode) ctx.getString(R.string.vm_root_can_get_through) else ""
            verifierStep = "failed"; haptic(H.ERROR)
        }
    }

    fun secureDevice() = runVerifier(false)
    fun revertVerifier() = runVerifier(true)

    /** Closing never hides protection: the header shield stays and opens this popup again. */
    fun finishVerifier() { if (verifierFake == null && flag("verifier") == null) setFlag("verifier", "seen"); verifierFake = null; verifierPrompt = false; verifierStep = "intro"; verifierError = "" }
    fun setupForVerifier() { verifierPrompt = false; verifierSetup = true }
    fun verifierSetupClosed() { verifierSetup = false; if (s.directInstall) openVerifier() }
    fun dismissNotice() { config?.notice?.id?.let { setFlag("notice", it) }; overlays -= Overlay.NOTICE }

    fun flag(k: String) = s.seenFlags.firstOrNull { it.startsWith("$k=") }?.substringAfter('=')
    fun setFlag(k: String, v: String) = set { st -> st.copy(seenFlags = st.seenFlags.filterNot { it.startsWith("$k=") }.toSet() + "$k=$v") }
    fun announcementDismissed() = config?.announcement?.let { flag("announcement") == it.hashCode().toString() } ?: true
    fun dismissAnnouncement() = config?.announcement?.let { setFlag("announcement", it.hashCode().toString()) }

    private fun cooldown(): String? {
        val mins = maxOf(30, 180 - minOf(s.submissionCount * 15, 150))
        val left = s.lastSubmissionTime + mins * 60_000L - now()
        return if (s.lastSubmissionTime == 0L || left <= 0) null else "${left / 3_600_000}h ${(left / 60_000) % 60}m"
    }
    fun refreshCooldown() { submissionCooldown = cooldown() }

    fun onResume() {
        pendingRetry?.let { (a, f) -> if (tracker.canRequestInstalls()) { pendingRetry = null; viewModelScope.launch { delay(500); installFile(a, f) } } }
        // Always re-read the package list: an install completed while the app was in the background is exactly the case
        // where a stale "not installed" state used to stick.
        refreshInstalledNow()
        if (startupReady) maybeRefreshOrbit(minAgeMs = 5 * 60_000L)
        announceQuest(); cloudBackup(); reportAutoUpdates(); leaderboardSync()
        refreshVerifier() // the user may have flipped it in system Settings meanwhile
    }

    /** What the background updater did while Orion was closed: a quiet toast when all went well, a report when something needs the user. */
    var autoReport by mutableStateOf<List<AutoResult>?>(null)
    private var reporting = false
    private fun reportAutoUpdates() { if (startupReady) viewModelScope.launch { autoReportTurn() } }
    private suspend fun autoReportTurn() {
        if (reporting || s.autoLog.isEmpty()) return
        reporting = true
        takeTurn {
            val log = pruneAutoLog(s.autoLog, s, allApps())
            if (log != s.autoLog) set { it.copy(autoLog = log) }
            if (log.any { !it.ok }) autoReport = log
            else if (log.isNotEmpty()) { set { it.copy(autoLog = emptyList()) }; toast(if (log.size == 1) ctx.getString(R.string.vm_was_updated_in_the_background, log[0].name) else ctx.getString(R.string.vm_apps_were_updated_in_the_background, log.size)) }
        }
        reporting = false
    }
    fun dismissAutoReport() { autoReport = null; set { it.copy(autoLog = emptyList()) } }
    // endregion

    // region root + cloud backup
    /** Writes the identity to the user's cloud document once it is due. The identity only changes while Orion runs, so checking on every resume never misses a change. */
    private var cloudWarned = false
    fun cloudBackup(force: Boolean = false) = viewModelScope.launch {
        val st = s; val every = mapOf("day" to 1L, "week" to 7L, "month" to 30L)[st.cloudBackupEvery]?.times(86_400_000L)
        if (st.cloudBackupUri.isEmpty() || !force && (every == null || now() - st.lastCloudBackup < every)) return@launch
        runCatching {
            withContext(Dispatchers.IO) {
                val snapOrbit = d.orbit; val snapFavs = d.favorites
                val raw = identityExport(st, snapFavs, now(), snapOrbit, packOrbitIcons(ctx, snapOrbit))
                ctx.contentResolver.openOutputStream(st.cloudBackupUri.toUri(), "wt")!!.use { it.write(raw.toByteArray()) }
            }
        }
            .onSuccess { set { it.copy(lastCloudBackup = now()) }; if (force) { toast(ctx.getString(R.string.vm_identity_backed_up)); haptic(H.SUCCESS) } }
            .onFailure { if (force) error(ctx.getString(R.string.vm_cloud_backup_failed_pick_the_backup)) else if (!cloudWarned) { cloudWarned = true; queue { error(ctx.getString(R.string.vm_cloud_backup_failed_pick_the_backup)) } } }
    }

    /** Keeps a joined pilot's Hall of Fame entry current without the Fame Gate: at most every 2 days, and only after a level up, so the relay's free quota lasts. */
    private fun leaderboardSync() = viewModelScope.launch {
        val st = s; val p = st.userProfile ?: return@launch; val t = now()
        if (st.lastLeaderboardSubmissionTime == 0L || t - st.lastLeaderboardSubmissionTime < 2 * Xp.DAY_MS) return@launch
        val xp = Xp.total(st, d.appLibrary.size)
        if (Xp.level(xp) <= Xp.level(st.leaderboardXp) || !(st.adWatchCount >= 5 || st.isContributor) || !Xp.plausible(st, t)) return@launch
        val url = p.avatarUrl?.ifEmpty { null } ?: CHARACTERS.firstOrNull { it.id == p.avatarId }?.url ?: return@launch
        if (runCatching { postLeaderboard(st, xp, p.name, url, t) }.getOrNull()?.first in 200..299) set { it.copy(lastLeaderboardSubmissionTime = t, leaderboardXp = xp) }
    }

    /** Root: makes Orion the installer of catalog apps installed from elsewhere, so their updates land silently here. */
    fun adoptApps() = viewModelScope.launch {
        val owned = s.resolvedPackageNames.filterKeys { it in s.installedVersions }.values
        val foreign = withContext(Dispatchers.IO) { tracker.foreignInstalls(owned) }
        if (foreign.isEmpty()) { toast(ctx.getString(R.string.vm_orion_already_updates_every_catalog_app)); return@launch }
        toast(ctx.getString(R.string.vm_adopting_apps, foreign.size), 60_000)
        val failed = foreign.keys.count { runCatching { tracker.adopt(it) }.isFailure }
        haptic(if (failed == 0) H.SUCCESS else H.WARNING)
        toast(if (failed == 0) ctx.getString(R.string.vm_orion_now_updates_more_apps, foreign.size) else ctx.getString(R.string.vm_adopted_failed_signature_or_split_mismatch, foreign.size - failed, failed), 6000)
    }

    fun trimCaches() = viewModelScope.launch {
        runCatching { tracker.trimCaches() }.onSuccess { toast(ctx.getString(R.string.vm_app_caches_cleared)); haptic(H.SUCCESS) }.onFailure { error(it.message ?: ctx.getString(R.string.vm_trim_failed)) }
    }
    // endregion

    // region catalog
    fun loadApps(manual: Boolean) = viewModelScope.launch {
        if (manual) {
            if (refreshing) return@launch
            refreshing = true; haptic(H.LIGHT); forceWarmAfterManualRefresh = true; resolvedInSession.clear(); libraryUpstreamResolved.clear(); upstreamRepoChecked.clear(); upstreamRepoResults.clear(); liveRepoKeys.clear(); orbitPreCheckedInSession.clear(); repo.invalidateBuckets()
            if (d.orbit.isNotEmpty()) orbitRefresh()
        }
        if (d.apps.isEmpty()) loading = true
        val gen = ++loadGen; val st = s; var primary = false
        if (!manual && d.apps.isEmpty()) launch {
            val c = withContext(Dispatchers.IO) { repo.cached() }
            if (primary || gen != loadGen) return@launch
            if (c != null && c.apps.isNotEmpty()) {
                if (config == null) {
                    config = c.config
                    c.config?.let { cfg -> set { if (it.enableRebuildDateCheck == cfg.enableRebuildDateCheck) it else it.copy(enableRebuildDateCheck = cfg.enableRebuildDateCheck) } }
                }
                if (mirrorSource.isEmpty()) mirrorSource = c.source
                lastSavedCatalogApps = c.apps; lastSavedCatalogConfig = c.config; lastSavedCatalogSource = c.source
                upd { it.copy(apps = c.apps) }; loading = false; scheduleInstalledSync()
                // The catalog on screen is enough to show the Updates lane on the first frame. Rows that need upstream
                // confirmation (patched rebuilds) stay out of it on their own, per app.
                updatesArmedFlow.value = true
            } else if ((st.devConfigEnabled || st.useRemoteJson) && st.loadLocalData) {
                val e = withContext(Dispatchers.IO) { runCatching { repo.embeddedApps() }.getOrNull() } ?: return@launch
                if (!primary && gen == loadGen) process(e, null)
            }
        }
        try {
            // The catalog that just painted from disk is on screen by now; give that first composition the CPU to itself
            // before the network payload is processed. The 1876-app pass is the heaviest thing a launch does.
            if (!manual) delay(CATALOG_LOAD_BEAT_MS)
            devStatus = if (st.devConfigEnabled) "loading" else "idle"; devError = null
            val r = repo.loadCatalog(st, manual, withMirror = false)
            if (r.config != null) {
                config = r.config
                set { if (it.enableRebuildDateCheck == r.config.enableRebuildDateCheck) it else it.copy(enableRebuildDateCheck = r.config.enableRebuildDateCheck) }
                evaluateStoreUpdate(r.config)
                if (st.devConfigEnabled) devStatus = "loaded"
            } else clearConfigState()
            r.devError?.let { devStatus = "error"; devError = it }
            mirrorSource = r.source; primary = true
            // The embedded fallback is older than any catalog already on screen
            process(if (r.config == null && d.apps.isNotEmpty()) null else r.rawApps, r.mirror, r.stars)
            if (d.apps.isEmpty()) {
                val c = withContext(Dispatchers.IO) { repo.cached() }
                if (c != null && c.apps.isNotEmpty()) {
                    if (config == null) config = c.config
                    if (mirrorSource.isEmpty()) mirrorSource = c.source
                    lastSavedCatalogApps = c.apps; lastSavedCatalogConfig = c.config; lastSavedCatalogSource = c.source
                    upd { it.copy(apps = c.apps) }
                    scheduleInstalledSync()
                }
            }
            if (r.config != null && d.apps.isNotEmpty() && (r.rawApps as? kotlinx.serialization.json.JsonArray)?.isNotEmpty() == true) scheduleCacheSave()
            // Fast shard resolution for installed apps runs asynchronously after paint; upstream ETag/GraphQL sync runs once launch settles.
            launch {
                if (!manual) delay(650)
                hydrateInstalled(allowUpstream = false, concurrency = 6)
                if (!manual) delay(4200)
                upstreamHydrateJob?.cancel()
                upstreamHydrateJob = launch {
                    hydrateInstalled(allowUpstream = true, concurrency = if (manual) 3 else 2, forceUpstream = manual)
                }
            }
            launch {
                if (!manual) delay(3200) else delay(800)
                prefetchTopBuckets()
            }
        } catch (e: Exception) {
            if (d.apps.isEmpty()) {
                val c = withContext(Dispatchers.IO) { repo.cached() }
                if (c != null && c.apps.isNotEmpty()) {
                    if (config == null) config = c.config
                    if (mirrorSource.isEmpty()) mirrorSource = c.source
                    upd { it.copy(apps = c.apps) }
                    scheduleInstalledSync()
                } else {
                    error(ctx.getString(R.string.vm_failed_to_load_apps)); clearConfigState(); if (st.devConfigEnabled) { devStatus = "error"; devError = e.message ?: ctx.getString(R.string.vm_failed_to_load_developer_config) }; haptic(H.ERROR)
                }
            }
            loading = false; refreshing = false
        }
        // From here the session has seen a freshly loaded (or attempted) catalog, not just the one on disk.
        updatesArmedFlow.value = true
    }

    private suspend fun process(raw: JsonElement?, mirror: Map<String, List<CatalogProcessor.Release>>?, stars: Map<String, Int>? = null) {
        // A load that brought no catalog (null or empty array) keeps what is on screen rather than emptying the store
        if (CatalogProcessor.shouldKeepExistingCatalog(raw, d.apps.size)) { loading = false; refreshing = false; scheduleInstalledSync(); return }
        val m = mirror.orEmpty(); val imported = d.importedApps; val old = allApps()
        // Without a mirror, apps keep their last known releases from disk while hydrateInstalled refreshes installed apps asynchronously.
        val (apps, imp) = withContext(Dispatchers.Default) {
            val a = CatalogProcessor.process(raw, m); val i = imported.map { CatalogProcessor.processItem(it, m) }
            val (a0, i0) = (if (m.isEmpty()) CatalogProcessor.carryVersions(a, old) to CatalogProcessor.carryVersions(i, old) else a to i)
                .let { (x, y) -> CatalogProcessor.withStars(x, stars, old) to CatalogProcessor.withStars(y, stars, old) }
            if (a0.isEmpty() && d.apps.isNotEmpty()) return@withContext emptyList<AppItem>() to emptyList()
            if (m.isEmpty()) {
                val installed = s.installedVersions.keys
                val oldMap = old.filter { it.availableVersions.isNotEmpty() }.associateBy { it.id }
                val mergedApps = a0.map { item ->
                    val base = if (item.availableVersions.isEmpty() && item.id in installed) {
                        oldMap[item.id]?.let { p -> CatalogProcessor.keepReleaseState(item, p) } ?: item
                    } else item
                    CatalogProcessor.preserveFresherStreams(base, oldMap[item.id])
                }
                val mergedImp = i0.map { item ->
                    val base = if (item.availableVersions.isEmpty() && item.id in installed) {
                        oldMap[item.id]?.let { p -> CatalogProcessor.keepReleaseState(item, p) } ?: item
                    } else item
                    CatalogProcessor.preserveFresherStreams(base, oldMap[item.id])
                }
                mergedApps to mergedImp
            } else a0 to i0
        }
        if (apps.isEmpty() && d.apps.isNotEmpty()) { loading = false; refreshing = false; scheduleInstalledSync(); return }
        if (apps != d.apps || imp != d.importedApps) upd { it.copy(apps = apps, importedApps = imp) }
        loading = false; refreshing = false; scheduleInstalledSync()
    }

    private fun scheduleCacheSave(delayMs: Long = 5000L) {
        val cfg = config ?: return
        if (d.apps.isEmpty()) return
        val src = mirrorSource
        saveCacheJob?.cancel()
        saveCacheJob = viewModelScope.launch {
            delay(delayMs)
            val appsSnap = d.apps
            if (appsSnap.isEmpty()) return@launch
            if (appsSnap === lastSavedCatalogApps && cfg == lastSavedCatalogConfig && src == lastSavedCatalogSource) return@launch
            val snap = CatalogCache(appsSnap, cfg, src)
            withContext(Dispatchers.IO) { runCatching { repo.saveCache(snap) } }
            lastSavedCatalogApps = appsSnap; lastSavedCatalogConfig = cfg; lastSavedCatalogSource = src
        }
    }

    private suspend fun resolveBatch(targets: List<AppItem>, concurrency: Int = 10, allowUpstream: Boolean = false): Map<String, AppItem> {
        if (targets.isEmpty()) return emptyMap()
        val gate = kotlinx.coroutines.sync.Semaphore(concurrency)
        return withContext(Dispatchers.IO) {
            kotlinx.coroutines.coroutineScope {
                targets.map { app ->
                    async { gate.withPermit { runCatching { resolveReleases(app, allowUpstream = allowUpstream) }.getOrNull() } }
                }.awaitAll().filterNotNull().associateBy { it.id }
            }
        }
    }

    private fun upstreamRepoKey(r: RepoSource): String =
        "${r.provider}:${r.domain?.ifBlank { null } ?: r.provider}:${r.repoPath.lowercase()}"

    /**
     * Fills in download URLs and version lists for installed Library apps from Tier-3 shards,
     * optionally followed by a repo-deduplicated GraphQL/ETag upstream sync for instant updates.
     */
    private suspend fun hydrateInstalled(allowUpstream: Boolean = false, concurrency: Int = 10, forceUpstream: Boolean = false) {
        val installed = s.installedVersions.keys
        if (installed.isEmpty()) return
        val eligible = allApps().filter {
            it.id in installed && !Orbit.owns(it.id) && !it.id.startsWith("shizu:") && !it.id.startsWith("magisk:") && appRepo(it) != null
        }
        if (eligible.isEmpty()) return
        if (!allowUpstream) {
            val shardTargets = eligible.filter { it.availableVersions.isEmpty() || it.id !in resolvedInSession }
            if (shardTargets.isEmpty()) return
            val resolved = resolveBatch(shardTargets, concurrency = concurrency, allowUpstream = false)
            if (applyResolved(resolved, fromUpstream = false)) scheduleCacheSave()
            else if (resolved.isNotEmpty()) freshSessionTick.update { it + 1 }
            return
        }
        upstreamCacheReady.join()
        val tNow = now()
        val cooldownMs = if (forceUpstream) 0L else 5 * 60_000L
        var markedFromCache = false
        val targets = eligible.filter { app ->
            val key = appRepo(app)?.let(::upstreamRepoKey) ?: return@filter false
            val lastChecked = maxOf(upstreamRepoChecked[key] ?: 0L, Orbit.lastUpstreamCheckAt("lib:$key"))
            // Patched rebuilds keep one version name forever, so their update row is decided purely by release dates: they
            // always take a live check instead of trusting a "checked recently" mark, or a stale date would flash a row.
            val needsLiveCheck = isPatchedBuildApp(app)
            if (!forceUpstream && !needsLiveCheck && lastChecked > 0L && (tNow - lastChecked) < cooldownMs) {
                upstreamRepoChecked.putIfAbsent(key, lastChecked)
                if (libraryUpstreamResolved.add(app.id)) markedFromCache = true
                false
            } else {
                forceUpstream || needsLiveCheck || app.id !in libraryUpstreamResolved || (tNow - lastChecked) >= cooldownMs
            }
        }
        if (markedFromCache) freshSessionTick.update { it + 1 }
        if (targets.isEmpty()) return

        val repoByKey = LinkedHashMap<String, RepoSource>()
        targets.forEach { app -> appRepo(app)?.let { r -> repoByKey.putIfAbsent(upstreamRepoKey(r), r) } }

        val shardsByRepo = java.util.concurrent.ConcurrentHashMap<String, List<CatalogProcessor.Release>>()
        withContext(Dispatchers.IO) {
            val shardGate = kotlinx.coroutines.sync.Semaphore(6)
            kotlinx.coroutines.coroutineScope {
                repoByKey.entries.map { (k, r) ->
                    async {
                        shardGate.withPermit {
                            shardsByRepo[k] = runCatching { repo.releasesFor(r.repoPath) }.getOrDefault(emptyList())
                        }
                    }
                }.awaitAll()
            }
        }

        val tokens = s.orbitTokens()
        val ghEntries = repoByKey.entries.filter { it.value.provider == "github" }
        if (ghEntries.isNotEmpty()) {
            val knownTagsByRepo = ghEntries.associate { (k, r) ->
                r.repoPath.lowercase() to shardsByRepo[k].orEmpty().mapTo(HashSet()) { it.tag.trim().lowercase() }
            }
            val batch = runCatching {
                Orbit.fetchMissingGithubBatch(ghEntries.map { it.value.repoPath }, allowZip = false, knownTagsByRepo, tokens, concurrency = concurrency)
            }.getOrDefault(emptyMap())
            val checkedAt = now()
            ghEntries.forEach { (k, r) ->
                val (ok, live) = batch[r.repoPath.lowercase()] ?: return@forEach
                if (ok) {
                    upstreamRepoChecked[k] = checkedAt
                    upstreamRepoResults[k] = live
                    Orbit.markUpstreamChecked("lib:$k", checkedAt)
                    liveRepoKeys += k
                }
            }
        }

        val otherEntries = repoByKey.entries.filter { it.value.provider != "github" }
        if (otherEntries.isNotEmpty()) {
            val gate = kotlinx.coroutines.sync.Semaphore(concurrency.coerceIn(1, 3))
            val firstAppByRepo = targets.associateBy { upstreamRepoKey(appRepo(it)!!) }
            withContext(Dispatchers.IO) {
                kotlinx.coroutines.coroutineScope {
                    otherEntries.map { (k, r) ->
                        async {
                            gate.withPermit {
                                val app = firstAppByRepo[k] ?: return@withPermit
                                val repoUrl = when (r.provider) {
                                    "gitlab" -> "https://${r.domain?.ifBlank { null } ?: "gitlab.com"}/${r.repoPath}"
                                    else -> "https://${r.domain?.ifBlank { null } ?: "codeberg.org"}/${r.repoPath}"
                                }
                                val probe = OrbitApp(id = app.id, url = repoUrl, packageName = app.packageName, apkFilter = app.releaseKeyword.orEmpty(), includePre = true)
                                val attempt = runCatching { Orbit.fetchRawReleases(probe, tokens) }
                                if (attempt.isSuccess) {
                                    val checkedAt = now()
                                    upstreamRepoChecked[k] = checkedAt
                                    upstreamRepoResults[k] = attempt.getOrDefault(emptyList())
                                    Orbit.markUpstreamChecked("lib:$k", checkedAt)
                                    liveRepoKeys += k
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
        }

        val resolved = withContext(Dispatchers.Default) {
            val out = LinkedHashMap<String, AppItem>(targets.size)
            val reposToProcess = LinkedHashMap<String, Pair<RepoSource, List<CatalogProcessor.Release>>>()
            for (app in targets) {
                val r = appRepo(app) ?: continue
                val key = upstreamRepoKey(r)
                val shard = shardsByRepo[key].orEmpty()
                val live = upstreamRepoResults[key]
                val ok = upstreamRepoChecked.containsKey(key)
                val releases = if (!live.isNullOrEmpty()) CatalogProcessor.mergeReleases(live, shard) else shard
                if (releases.isEmpty()) continue
                reposToProcess.putIfAbsent(key, r to releases)
                val keyed = (CatalogProcessor.mirrorKeys(app) + r.repoPath.lowercase()).distinct().associateWith { releases }
                val processed = CatalogProcessor.processItem(app, keyed)
                if (processed.availableVersions.isEmpty()) continue
                if (ok) libraryUpstreamResolved += app.id
                val mergedItem = if (ok) processed else CatalogProcessor.preserveFresherStreams(processed, app)
                resolvedInSession += mergedItem.id
                out[app.id] = mergedItem
            }
            // Fan out shared-repo releases (e.g. community-builds, Morphe-AutoBuilds) to uninstalled siblings at zero extra network cost.
            if (reposToProcess.isNotEmpty()) {
                for (sib in allApps()) {
                    if (sib.id in out || sib.availableVersions.isNotEmpty() || Orbit.owns(sib.id) || sib.id.startsWith("shizu:") || sib.id.startsWith("magisk:")) continue
                    val r = appRepo(sib) ?: continue
                    val key = upstreamRepoKey(r)
                    val (_, releases) = reposToProcess[key] ?: continue
                    val keyed = (CatalogProcessor.mirrorKeys(sib) + r.repoPath.lowercase()).distinct().associateWith { releases }
                    val processed = CatalogProcessor.processItem(sib, keyed)
                    if (processed.availableVersions.isEmpty()) continue
                    if (upstreamRepoChecked.containsKey(key)) libraryUpstreamResolved += sib.id
                    resolvedInSession += sib.id
                    out[sib.id] = processed
                }
            }
            out
        }
        if (applyResolved(resolved, fromUpstream = true)) scheduleCacheSave()
    }

    /** Warms Tier-3 buckets in parallel for storefront apps missing release versions so Detail opens with variants ready. */
    private suspend fun prefetchTopBuckets() {
        val manualWarm = forceWarmAfterManualRefresh
        forceWarmAfterManualRefresh = false
        val emptyCatalog = d.apps.none { it.availableVersions.isNotEmpty() }
        val limit = if (manualWarm || emptyCatalog) 48 else 24
        val visible = fronts.values.flatMap { it.first }.take(8).flatMap { it.apps.take(6) }
        val patchedMissing = allApps().filter { isPatchedBuildApp(it) && it.availableVersions.isEmpty() }
        val candidates = (visible + patchedMissing + allApps())
            .asSequence()
            .filter {
                !Orbit.owns(it.id) &&
                    (it.availableVersions.isEmpty() || (manualWarm && it.id !in resolvedInSession)) &&
                    !it.id.startsWith("shizu:") &&
                    !it.id.startsWith("magisk:") &&
                    appRepo(it) != null
            }
            .distinctBy { it.id }
            .take(limit)
            .toList()
        if (candidates.isEmpty()) return
        val resolved = resolveBatch(candidates, concurrency = 6)
        if (applyResolved(resolved)) scheduleCacheSave()
    }

    /** Pre-warms Tier-3 releases in the background only for visible cards whose versions are not cached yet. */
    fun warmApps(visible: List<AppItem>) {
        val candidates = visible
            .asSequence()
            .filter { !Orbit.owns(it.id) && it.availableVersions.isEmpty() && it.id !in resolvedInSession && !it.id.startsWith("shizu:") && !it.id.startsWith("magisk:") && appRepo(it) != null }
            .distinctBy { it.id }
            .take(12)
            .toList()
        if (candidates.isEmpty()) return
        warmJob?.cancel()
        warmJob = viewModelScope.launch {
            delay(400)
            val resolved = resolveBatch(candidates, concurrency = 6)
            applyResolved(resolved)
        }
    }

    /** Resolves an app's direct release URL on demand when Inspect or Download starts before Detail finished loading. */
    suspend fun ensureReleaseUrl(app: AppItem): String? {
        inspectUrl(app)?.let { return it }
        if (Orbit.owns(app.id)) {
            val refreshed = orbitRefreshSingle(app.id) ?: return null
            return inspectUrl(refreshed)
        }
        if (app.id.startsWith("shizu:") || app.id.startsWith("magisk:") || appRepo(app) == null) return null
        if (s.stableOnly) return resolveNow(app)?.let(::inspectUrl)
        val resolved = resolveReleases(app, allowUpstream = true) ?: return null
        applyResolved(mapOf(resolved.id to resolved), fromUpstream = true)
        return inspectUrl(resolved)
    }

    /** Applies an already-fetched shared repository release list to sibling Library apps (zero extra network calls). */
    private suspend fun fanOutRepoReleases(app: AppItem, releases: List<CatalogProcessor.Release>, fromUpstream: Boolean) {
        if (releases.isEmpty()) return
        val r = appRepo(app) ?: return
        val key = upstreamRepoKey(r)
        val siblings = withContext(Dispatchers.Default) {
            allApps().filter { sib ->
                sib.id != app.id &&
                    !Orbit.owns(sib.id) &&
                    !sib.id.startsWith("shizu:") &&
                    !sib.id.startsWith("magisk:") &&
                    (sib.availableVersions.isEmpty() || fromUpstream) &&
                    appRepo(sib)?.let(::upstreamRepoKey) == key
            }.mapNotNull { sib ->
                val keyed = (CatalogProcessor.mirrorKeys(sib) + r.repoPath.lowercase()).distinct().associateWith { releases }
                val processed = CatalogProcessor.processItem(sib, keyed)
                if (processed.availableVersions.isEmpty()) null else {
                    if (fromUpstream) libraryUpstreamResolved += sib.id
                    resolvedInSession += sib.id
                    sib.id to processed
                }
            }.toMap()
        }
        if (siblings.isNotEmpty()) applyResolved(siblings, fromUpstream = fromUpstream)
    }

    /** Checks the repo host directly when Orion Library needs fresh releases and caches the repo-level result across shared apps.
     *  When [fast] is true, GitLab skips paginated `package_files` enrichment so the Download button appears immediately. */
    private suspend fun fetchLibraryUpstreamIfNeeded(
        app: AppItem,
        shardReleases: List<CatalogProcessor.Release>,
        appMissingFromShard: Boolean = false,
        fast: Boolean = false,
    ): Pair<Boolean, List<CatalogProcessor.Release>> {
        val r = appRepo(app) ?: return false to shardReleases
        val key = upstreamRepoKey(r)
        val cachedLive = upstreamRepoResults[key]
        if (cachedLive != null && (now() - (upstreamRepoChecked[key] ?: 0L)) < 2 * 60_000L) {
            val mergedCached = if (cachedLive.isEmpty()) shardReleases else CatalogProcessor.mergeReleases(cachedLive, shardReleases)
            if (!appMissingFromShard || withContext(Dispatchers.Default) { CatalogProcessor.listsApp(app, mergedCached) }) {
                return true to mergedCached
            }
        }
        val tokens = s.orbitTokens()
        if (r.provider == "github") {
            val shardTags = if (appMissingFromShard) emptySet() else shardReleases.mapTo(HashSet()) { it.tag.trim().lowercase() }
            val (ok, missing) = Orbit.fetchMissingGithubReleases(r.repoPath, allowZip = false, knownTags = shardTags, tokens = tokens)
            if (ok) {
                upstreamRepoChecked[key] = now()
                upstreamRepoResults[key] = if (cachedLive.isNullOrEmpty()) missing else CatalogProcessor.mergeReleases(missing, cachedLive)
                liveRepoKeys += key
            }
            return ok to if (missing.isEmpty()) shardReleases else CatalogProcessor.mergeReleases(missing, shardReleases)
        }
        val repoUrl = when (r.provider) {
            "gitlab" -> "https://${r.domain?.ifBlank { null } ?: "gitlab.com"}/${r.repoPath}"
            else -> "https://${r.domain?.ifBlank { null } ?: "codeberg.org"}/${r.repoPath}"
        }
        val probe = OrbitApp(id = app.id, url = repoUrl, packageName = app.packageName, apkFilter = app.releaseKeyword.orEmpty(), includePre = true)
        val attempt = runCatching { Orbit.fetchRawReleases(probe, tokens, enrichGeneric = !fast) }
        val live = attempt.getOrDefault(emptyList())
        val isEnriched = !fast || r.provider != "gitlab"
        if (attempt.isSuccess && isEnriched) {
            upstreamRepoChecked[key] = now()
            upstreamRepoResults[key] = live
            liveRepoKeys += key
        }
        return (attempt.isSuccess && isEnriched) to if (live.isEmpty()) shardReleases else CatalogProcessor.mergeReleases(live, shardReleases)
    }

    /**
     * Fetch one app's repository release history from tier 3 (and upstream when requested or when the shard lacks releases)
     * and run it through [CatalogProcessor.processItem], keeping all version / architecture / stream logic in one place.
     */
    private suspend fun resolveReleases(
        app: AppItem,
        allowUpstream: Boolean = false,
        forceUpstream: Boolean = false,
        appMissingFromShard: Boolean = false,
        prefetchedShard: List<CatalogProcessor.Release>? = null,
        fast: Boolean = false,
    ): AppItem? {
        val repoPath = appRepo(app)?.repoPath ?: return null
        val shardReleases = prefetchedShard ?: runCatching { repo.releasesFor(repoPath) }.getOrDefault(emptyList())
        val checkUpstream = forceUpstream || allowUpstream && (!s.stableOnly || shardReleases.isEmpty() || refreshing) && app.id !in libraryUpstreamResolved
        val (upstreamOk, releases) = if (checkUpstream) fetchLibraryUpstreamIfNeeded(app, shardReleases, appMissingFromShard = appMissingFromShard, fast = fast) else (false to shardReleases)
        if (releases.isEmpty()) return null
        val keyed = (CatalogProcessor.mirrorKeys(app) + repoPath.lowercase()).distinct().associateWith { releases }
        val resolved = withContext(Dispatchers.Default) { CatalogProcessor.processItem(app, keyed) }
        if (resolved.availableVersions.isEmpty()) return null
        if (upstreamOk) libraryUpstreamResolved += app.id
        val finalItem = if (upstreamOk) resolved else CatalogProcessor.preserveFresherStreams(resolved, findAnyApp(app.id))
        if (!fast || upstreamOk) resolvedInSession += finalItem.id
        if (checkUpstream && releases.isNotEmpty()) fanOutRepoReleases(app, releases, fromUpstream = upstreamOk)
        return finalItem
    }

    /** Resolves and applies one app the user just opened or asked to download. The catalog answers when it lists the app; when it
     *  does not, the repository host is asked directly, or the page would claim there is no link for an app that is there (#417).
     *  When [fast] is true, GitLab returns APK links from `/releases` immediately without blocking on paginated `package_files`. */
    private suspend fun resolveNow(app: AppItem, fast: Boolean = false): AppItem? {
        val path = appRepo(app)?.repoPath ?: return null
        val shard = runCatching { repo.releasesFor(path) }.getOrDefault(emptyList())
        val missing = (app.availableVersions.isEmpty() || app.id !in libraryUpstreamResolved) &&
            withContext(Dispatchers.Default) { !CatalogProcessor.listsApp(app, shard) }
        val resolved = resolveReleases(app, forceUpstream = missing, appMissingFromShard = missing, prefetchedShard = shard, fast = fast) ?: return null
        applyResolved(mapOf(resolved.id to resolved), fromUpstream = missing && app.id in libraryUpstreamResolved)
        return resolved
    }

    /** Merges freshly resolved apps back into the visible state without allowing shard-only passes to downgrade upstream pre-releases. Returns true if state changed. */
    private fun applyResolved(resolved: Map<String, AppItem>, fromUpstream: Boolean = false): Boolean {
        if (resolved.isEmpty()) return false
        fun mergeItem(cur: AppItem): AppItem {
            val next = resolved[cur.id] ?: return cur
            // Mirror data must never replace an app this session already confirmed upstream: a stale mirror release date
            // flipped patched rebuilds into "update" rows while a screen warmed its cards again (switching tabs and back).
            if (!fromUpstream && cur.id in libraryUpstreamResolved) return cur
            return if (fromUpstream) next else CatalogProcessor.preserveFresherStreams(next, cur)
        }
        var changed = false
        upd { st ->
            var localChanged = false
            val nextApps = st.apps.map { cur -> mergeItem(cur).also { if (it != cur) localChanged = true } }
            val nextImp = st.importedApps.map { cur -> mergeItem(cur).also { if (it != cur) localChanged = true } }
            changed = localChanged
            if (!localChanged) st else st.copy(apps = nextApps, importedApps = nextImp)
        }
        selectedApp?.let { cur ->
            resolved[cur.id]?.let { next ->
                val merged = if (fromUpstream || cur.id !in libraryUpstreamResolved) {
                    if (fromUpstream) next else CatalogProcessor.preserveFresherStreams(next, cur)
                } else cur
                if (merged != cur) selectedApp = merged
            }
        }
        // Upstream data is the only thing allowed to decide a patched-rebuild row.
        if (fromUpstream) {
            recordRebuildVerdicts(resolved.values)
            confirmTick.update { it + 1 }
        }
        freshSessionTick.update { it + 1 }
        return changed
    }

    /** Records the rebuild verdict for each of [items] from data that was just confirmed against the upstream source.
     *  Only a live fetch may decide one: a mirror bucket's release dates lag a CI rebuild, and a verdict taken from them is
     *  what made patched-rebuild rows appear for a few seconds and then disappear. Verdicts are persisted with the settings,
     *  so on the next launch the row is already there instead of surfacing once the live pass lands. */
    private fun recordRebuildVerdicts(items: Collection<AppItem>) {
        if (items.isEmpty()) return
        val st = s
        val next = HashMap<String, RebuildVerdict>(st.rebuildVerdicts)
        for (a in items) {
            val inst = st.installedVersions[a.id]
            val live = Orbit.owns(a.id) || (appRepo(a)?.let(::upstreamRepoKey)?.let { it in liveRepoKeys } == true)
            if (inst.isNullOrEmpty() || !isPatchedBuildApp(a) || !live) { next.remove(a.id); continue }
            val build = st.installedBuilds[a.id]
            next[a.id] = RebuildVerdict(inst, installedBuildStamp(build), hasAvailableUpdateForSettings(a, st, inst, installedPackagesMap))
        }
        if (next == st.rebuildVerdicts) return
        set { it.copy(rebuildVerdicts = next) }
        freshSessionTick.update { it + 1 }
        confirmTick.update { it + 1 }
    }

    /** True when this app really has an update, judged exactly like the Updates list (patched rebuilds included).
     *  App pages use this instead of the raw check so a page can never claim an update the lane would not show. */
    fun hasConfirmedUpdate(app: AppItem): Boolean {
        val st = s
        return availableUpdates(listOf(app), st, now(), installedPackagesMap, tracker.deviceArch().first, tracker.deviceArch().second, st.rebuildVerdicts).isNotEmpty()
    }

    fun reload() { if (!refreshing) loadApps(true) }
    // endregion

    // region forced store update
    private fun clearSnap() { if (s.forcedStoreUpdate != null) set { it.copy(forcedStoreUpdate = null) } }
    private fun snap(fn: (ForcedSnapshot) -> ForcedSnapshot) = set { st -> st.copy(forcedStoreUpdate = st.forcedStoreUpdate?.let(fn)) }

    private fun clearConfigState() {
        if (fStatus in FORCED_GUARD) return
        config = null; storeUpdateAvailable = false; forcedUrl = ""; forcedMobileApproved = false; fStatus = "inactive"; fText = ""; fExportPath = ""; fResult = null; clearSnap()
    }

    /** Opt in or out of Orion's own pre-releases, and re-check immediately so the answer is visible at once. */
    fun setBetaChannel(on: Boolean) {
        if (s.storeBeta == on) return
        set { it.copy(storeBeta = on) }
        haptic(H.SELECTION)
        config?.let(::evaluateStoreUpdate)
        toast(ctx.getString(if (on) R.string.settings_beta_on else R.string.settings_beta_off))
    }

    private fun evaluateStoreUpdate(c: StoreConfig) {
        if (fStatus == "mobile_data_confirm") {
            c.storeDownloadUrl?.ifEmpty { null }?.let { forcedUrl = it }
            if (!onMobileData() && forcedUrl.isNotEmpty()) forcedConfirmMobileDownload()
            return
        }
        if (fStatus in FORCED_GUARD) { c.storeDownloadUrl?.ifEmpty { null }?.let { forcedUrl = it }; return }
        storeUpdateAvailable = false; forcedUrl = ""
        val stable = c.latestStoreVersion?.ifEmpty { null } ?: c.minStoreVersion?.ifEmpty { null }
        // Beta is opt-in and off by default: follow the pre-release only while it is actually newer than the advertised
        // stable build, so a short-lived beta never sends anyone backwards once stable catches up. A beta entry without its
        // own download link is ignored rather than falling back to the stable APK under a beta label.
        val betaBlock = c.storeBeta?.takeIf { it.enabled && it.downloadUrl.isNotBlank() }
        val beta = betaBlock?.latestVersion?.ifEmpty { null }
        val onBeta = s.storeBeta && beta != null && (stable == null || isStoreUpdateAvailable(stable, beta))
        val latest = if (onBeta) beta else stable
        if (latest == null || !isStoreUpdateAvailable(STORE_VERSION, latest)) {
            fBypassed = false; forcedMobileApproved = false; fStatus = "inactive"; fText = ""; clearSnap()
            if (s.postponedStoreUpdateUntil != 0L || s.postponedStoreUpdateFromVersion.isNotEmpty()) {
                set { it.copy(postponedStoreUpdateUntil = 0L, postponedStoreUpdateFromVersion = "") }
            }
            return
        }
        storeUpdateAvailable = true
        forcedUrl = if (onBeta) betaBlock?.downloadUrl.orEmpty() else c.storeDownloadUrl.orEmpty()
        if (forcedUrl.isEmpty()) { fStatus = "inactive"; clearSnap(); return }
        val configNotes = (if (onBeta) betaBlock?.changelog else c.changelog)?.takeIf { it.isNotBlank() }
        fetchStoreUpdateDetails(latest, forcedUrl, configNotes)
        if (isStoreUpdatePostponed(STORE_VERSION, c.minStoreVersion, s.postponedStoreUpdateUntil, now())) {
            fStatus = "inactive"; fText = ""; return
        }
        val cur = s.forcedStoreUpdate
        if (canResumeForcedUpdate(cur, STORE_VERSION, latest, c.minStoreVersion) && cur != null) {
            if (cur.downloadCompleted && Downloads.file(cur.downloadFileName)?.exists() != true) {
                fStatus = "download_failed"; fError = ctx.getString(R.string.vm_previously_downloaded_file_not_found_please); return
            }
            fStatus = if (cur.status == "export_ready") "export_ready".also { fExportPath = "" } else "ready_to_scan_or_install"
            fText = ctx.getString(R.string.vm_the_orion_update_is_already_downloaded); return
        }
        if (onMobileData() && !forcedMobileApproved) {
            set { it.copy(forcedStoreUpdate = ForcedSnapshot(targetVersion = latest, downloadFileName = forcedStoreFileName(latest), status = "mobile_data_confirm", downloadCompleted = false, exported = false)) }
            fStatus = "mobile_data_confirm"; fText = ctx.getString(R.string.vm_forced_mobile_confirm_v, latest); fError = ""
            return
        }
        set { it.copy(forcedStoreUpdate = ForcedSnapshot(targetVersion = latest, downloadFileName = forcedStoreFileName(latest), status = "downloading", downloadCompleted = false, exported = false)) }
        fStatus = "downloading"; fText = ctx.getString(R.string.vm_downloading_the_latest_orion_build); forcedDownload()
    }

    private fun fetchStoreUpdateDetails(target: String, url: String, configNotes: String?) {
        if (forcedMetaVersion != target) {
            forcedMetaVersion = target
            fTotalBytes = 0L
            fChangelog = ""
        }
        forcedMetaJob?.cancel()
        forcedMetaJob = viewModelScope.launch {
            if (fTotalBytes <= 0L) {
                val size = runCatching { Downloads.probeSize(url) }.getOrNull()
                if (size != null && size > 0L) fTotalBytes = size
            }
            if (!configNotes.isNullOrBlank()) {
                fChangelog = cleanNotes(configNotes)
                fChangelogLoading = false
                return@launch
            }
            if (fChangelog.isNotBlank()) return@launch
            fChangelogLoading = true
            val found = withContext(Dispatchers.IO) {
                val f = File(ctx.filesDir, "releases.json")
                fun extractRawBody(raw: String): String? = runCatching {
                    val arr = json.parseToJsonElement(raw) as? JsonArray ?: return@runCatching null
                    val targetClean = target.removePrefix("v").trim()
                    val match = arr.firstOrNull { el ->
                        val o = el.jsonObject
                        val tag = (o["tag_name"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.removePrefix("v")?.trim().orEmpty()
                        tag.equals(targetClean, ignoreCase = true)
                    } ?: arr.firstOrNull()
                    val body = (match?.jsonObject?.get("body") as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    cleanNotes(body).takeIf { it.isNotBlank() }
                }.getOrNull()
                val cached = runCatching { if (f.exists()) f.readText() else "" }.getOrDefault("")
                if (cached.isNotBlank() && System.currentTimeMillis() - f.lastModified() <= 30 * 60_000L) {
                    extractRawBody(cached)?.let { return@withContext it }
                }
                val live = runCatching {
                    Net.text(Defaults.RELEASES_API, mapOf("Accept" to "application/vnd.github+json"))
                }.getOrNull()
                if (!live.isNullOrBlank()) {
                    runCatching { f.writeText(live) }
                    extractRawBody(live)?.let { return@withContext it }
                }
                if (cached.isNotBlank()) extractRawBody(cached) else null
            }
            if (!found.isNullOrBlank()) fChangelog = found
            fChangelogLoading = false
        }
    }

    private fun forcedDownload() {
        forcedJob?.cancel()
        forcedJob = viewModelScope.launch {
            val name = s.forcedStoreUpdate?.downloadFileName ?: return@launch
            if (forcedUrl.isEmpty()) { fStatus = "download_failed"; fError = ctx.getString(R.string.vm_no_download_url_found_for_this); return@launch }
            fError = ""; fProgress = 0; fDownloadedBytes = 0L
            if (runCatching { Downloads.start(forcedUrl, name, urgent = true) }.isFailure) { fStatus = "download_failed"; fError = ctx.getString(R.string.vm_download_failed_check_your_connection_and); return@launch }
            sound(SoundEvent.DOWNLOAD_START)
            while (true) {
                delay(800)
                val dl = Downloads.status(name); fProgress = dl.progress
                fDownloadedBytes = dl.downloadedBytes
                if (dl.totalBytes > 0L) fTotalBytes = dl.totalBytes
                if (dl.status == DlStatus.RUNNING) continue
                Downloads.forget(name)
                if (dl.status == DlStatus.SUCCESSFUL) {
                    snap { it.copy(status = "ready_to_scan_or_install", downloadCompleted = true) }
                    fStatus = "ready_to_scan_or_install"; fText = ctx.getString(R.string.vm_download_complete); fProgress = 100; haptic(H.SUCCESS); sound(SoundEvent.DOWNLOAD_END)
                } else { fStatus = "download_failed"; fError = ctx.getString(R.string.vm_download_failed_check_your_connection_and); haptic(H.ERROR); sound(SoundEvent.INSTALL_BLOCKED) }
                return@launch
            }
        }
    }

    private fun forcedSnapshot(): ForcedSnapshot? = s.forcedStoreUpdate ?: (config?.latestStoreVersion?.ifEmpty { null } ?: config?.minStoreVersion?.ifEmpty { null })?.let { v ->
        ForcedSnapshot(targetVersion = v, downloadFileName = forcedStoreFileName(v), status = fStatus, downloadCompleted = Downloads.file(forcedStoreFileName(v))?.exists() == true, exported = false)
            .also { sn -> set { it.copy(forcedStoreUpdate = sn) } }
    }

    fun forcedConfirmMobileDownload() {
        forcedMobileApproved = true; fError = ""; fProgress = 0
        val latest = s.forcedStoreUpdate?.targetVersion ?: config?.latestStoreVersion?.ifEmpty { null } ?: config?.minStoreVersion?.ifEmpty { null } ?: return
        set { it.copy(forcedStoreUpdate = ForcedSnapshot(targetVersion = latest, downloadFileName = forcedStoreFileName(latest), status = "downloading", downloadCompleted = false, exported = false)) }
        fStatus = "downloading"; fText = ctx.getString(R.string.vm_downloading_the_latest_orion_build); forcedDownload()
    }

    fun forcedCheckWifi() {
        if (!onMobileData()) forcedConfirmMobileDownload()
        else { haptic(H.WARNING); toast(ctx.getString(R.string.vm_still_on_mobile_data)) }
    }

    fun forcedWaitForWifi() {
        if (!canPostponeStoreUpdate(STORE_VERSION, config?.minStoreVersion, s.postponedStoreUpdateFromVersion)) forcedCheckWifi()
        else { postponeStoreUpdate(); toast(ctx.getString(R.string.vm_orion_wait_wifi)) }
    }

    fun forcedRetryDownload() {
        if (onMobileData() && !forcedMobileApproved) {
            fError = ""; fStatus = "mobile_data_confirm"
            fText = ctx.getString(R.string.vm_forced_mobile_confirm_this)
            return
        }
        fError = ""; fProgress = 0; fResult = null
        snap { it.copy(status = "downloading", downloadCompleted = false) }
        fStatus = "downloading"; fText = ctx.getString(R.string.vm_retrying_download); forcedDownload()
    }

    fun forcedInstall() = viewModelScope.launch {
        val sn = forcedSnapshot() ?: run { fError = ctx.getString(R.string.vm_update_package_metadata_is_missing_retry); return@launch }
        fError = ""; fText = ctx.getString(R.string.vm_opening_installer)
        if (!tracker.canRequestInstalls()) { fError = ctx.getString(R.string.vm_grant_install_permission_then_tap_install); runCatching { ctx.startActivity(tracker.installSettingsIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; return@launch }
        fStatus = "installing"; snap { it.copy(status = "installing") }
        try {
            // Never root / Shizuku for Orion's own update: those routes stream the APK from Orion's process, which
            // Android kills when the package is replaced, so the install dies silently and no installer opens.
            // The system installer owns the session and survives the replacement.
            val pref = if (s.installerPreference == "package" && s.installerPackage == ctx.packageName) "system" else s.installerPreference
            tracker.install(sn.downloadFileName, pref, if (pref == "package") s.installerPackage else "")
            runCatching { tracker.deleteFile(sn.downloadFileName) }
            snap { it.copy(status = "installed") }; fStatus = "installed"; haptic(H.SUCCESS)
        } catch (e: Exception) {
            fStatus = "install_failed"; snap { it.copy(status = "install_failed") }
            fError = if (e.message?.contains("CANCELED") == true) ctx.getString(R.string.vm_install_cancelled_save_the_apk_to) else ctx.getString(R.string.vm_install_failed_save_the_apk_to)
            haptic(H.ERROR)
        }
    }

    fun forcedExport() = viewModelScope.launch {
        val sn = s.forcedStoreUpdate ?: return@launch
        if (sn.exported) return@launch
        try {
            fExportPath = tracker.exportFile(sn.downloadFileName)
            snap { it.copy(status = "install_failed", exported = true) }
            fError = ""; fText = ctx.getString(R.string.vm_saved_to_your_downloads_folder); haptic(H.SUCCESS)
        } catch (e: Exception) { fError = e.message ?: ctx.getString(R.string.vm_export_failed_try_again) }
    }

    fun forcedScan(key: String = s.virusTotalApiKey) {
        if (key.isBlank()) { pendingScanAfterKey = true; fStatus = "byok_required"; fText = ctx.getString(R.string.vm_add_your_virustotal_api_key_below); return }
        pendingScanAfterKey = false
        val sn = forcedSnapshot()
        val target = if (sn?.downloadCompleted == true) ScanTarget(ScanTargetType.DOWNLOADED_APK, ctx.getString(R.string.vm_downloaded_update), sn.downloadFileName) else ScanTarget(ScanTargetType.REMOTE_APK, ctx.getString(R.string.vm_update_package), forcedUrl)
        fStatus = "scanning"; fText = ctx.getString(R.string.vm_scanning_the_apk_with_virustotal); fError = ""
        viewModelScope.launch {
            val r = forcedVt.start(target, key, ::hapticStr)
            if (r != null) { fResult = r; fStatus = "scan_complete"; fText = ctx.getString(R.string.vm_scan_complete_install_whenever_you_are); snap { it.copy(status = "scan_complete") } }
            else { fStatus = "ready_to_scan_or_install"; fError = forcedVt.error.ifEmpty { ctx.getString(R.string.vm_scan_failed_try_again) } }
        }
    }

    fun forcedSaveKey(key: String) {
        val k = key.trim(); if (k.isEmpty()) return
        set { it.copy(virusTotalApiKey = k) }
        if (fStatus == "byok_required" || pendingScanAfterKey) forcedScan(k)
    }

    fun forcedByok() = openSettings("network")
    fun forcedReport() = (fResult ?: forcedVt.result)?.permalink?.let(tracker::open)
    fun forcedBypass() { fBypassed = true; fStatus = "inactive"; fText = ""; fResult = null }
    fun postponeStoreUpdate(days: Int = STORE_UPDATE_SNOOZE_DAYS) {
        if (!canPostponeStoreUpdate(STORE_VERSION, config?.minStoreVersion, s.postponedStoreUpdateFromVersion)) return
        set { it.copy(postponedStoreUpdateUntil = now() + days * Xp.DAY_MS, postponedStoreUpdateFromVersion = STORE_VERSION) }
        fBypassed = true; fStatus = "inactive"; fText = ""; fResult = null
        toast(ctx.getString(R.string.gate_postponed_toast, days))
    }

    val forcedBlocking get() = (fStatus != "inactive" || fResult != null || forcedVt.view == VtView.RESULTS || s.forcedStoreUpdate?.status == "scan_complete") && !fBypassed
    // endregion

    // region downloads
    fun onWifi() = ctx.getSystemService(ConnectivityManager::class.java).let { cm -> cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    fun onMobileData() = ctx.getSystemService(ConnectivityManager::class.java).let { cm ->
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork) ?: return@let false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun download(app: AppItem, url: String? = null, auto: Boolean = false, allowMobile: Boolean = false) {
        if (app.id.startsWith("shizu:") || app.id.startsWith("magisk:")) externalApps[app.id] = app
        if (Orbit.owns(app.id) && url == null && app.downloadUrl == "#" && app.availableVersions.isEmpty()) {
            if (!initializing.add(app.id)) return
            viewModelScope.launch {
                val resolved = orbitRefreshSingle(app.id)
                initializing.remove(app.id)
                if (resolved == null || (resolved.downloadUrl == "#" && resolved.availableVersions.isEmpty())) {
                    if (!auto) toast(ctx.getString(R.string.vm_no_downloadable_release, app.name))
                    return@launch
                }
                download(resolved, null, auto, allowMobile)
            }
            return
        }
        // The URL for an app that has never been opened lives in the release tier, not at boot.
        if (url == null && !Orbit.owns(app.id) && app.downloadUrl == "#" && app.availableVersions.isEmpty() && !app.id.startsWith("shizu:") && !app.id.startsWith("magisk:") && appRepo(app) != null) {
            if (!initializing.add(app.id)) return
            viewModelScope.launch {
                val resolved = resolveNow(app)
                initializing.remove(app.id)
                if (resolved == null) { if (!auto) toast(ctx.getString(R.string.vm_no_downloadable_release, app.name)); return@launch }
                download(resolved, null, auto, allowMobile)
            }
            return
        }
        d.readyToInstall[app.id]?.let { file ->
            if (Downloads.file(file)?.exists() == true) {
                if (!auto) installFile(app, file)
                return
            }
            upd { it.copy(readyToInstall = it.readyToInstall - app.id) }
        }
        if (app.id in d.activeDownloads) {
            val name = d.activeDownloads[app.id]?.substringAfter('|')
            if (name != null && Downloads.status(name).status == DlStatus.RUNNING) { if (!auto) selectedApp = app; return }
            cancelDownload(app.id)
        }
        if (!initializing.add(app.id)) return
        if (auto) autoIds += app.id
        if (s.directInstall && WirelessAdb.supported) WirelessAdb.warm(ctx)
        viewModelScope.launch {
            try {
                if (TRACK_ONLY_TAG in app.tags) { if (!auto) toast(ctx.getString(R.string.vm_track_only_toast, app.name)); return@launch }
                val stream = s.streamFor(app)
                val (rawArch, abis) = tracker.deviceArch()
                val resolvedTarget = resolveTargetVariant(app, stream, s.installedBuilds[app.id]?.variantKey, s, rawArch, abis, explicitUrl = url)
                val meta = downloadVersionMeta(app, url, stream)
                if (!auto && url == null && app.id !in d.readyToInstall) {
                    val local = s.installedVersions[app.id] ?: normalizePackageName(app.packageName).takeIf { it.isNotEmpty() }?.let { installedPackagesMap[it]?.version }
                    if (!local.isNullOrEmpty() && !hasAvailableUpdateForSettings(app, s, local, installedPackagesMap, rawArch, abis)) {
                        toast(ctx.getString(R.string.vm_already_on_phone, app.name)); return@launch
                    }
                }
                set { it.copy(appStreams = it.appStreams + (app.id to meta.second)) }
                val target = url ?: resolvedTarget.variant?.url ?: app.downloadUrl
                if (target.isEmpty() || target == "#") {
                    if (!auto) error(ctx.getString(R.string.vm_no_downloadable_release, app.name))
                    return@launch
                }
                if ((auto && (s.wifiOnly || s.autoWifiOnly) || !auto && s.wifiOnly && !allowMobile) && !onWifi()) {
                    if (!auto) { wifiAsk = app to url; haptic(H.WARNING) }
                    return@launch
                }
                val safe = sanitizeDownloadUrl(target)
                if (safe == "#") { if (!auto) { error(ctx.getString(R.string.vm_download_link_is_invalid_or_unsupported)); haptic(H.ERROR) }; return@launch }
                val std = safe.lowercase().let { it.endsWith(".apk") || it.endsWith(".xapk") || it.endsWith(".apkm") || it.endsWith(".apks") || it.endsWith(".exe") || it.endsWith(".zip") }
                if (!app.installsHere()) { if (!auto && (std || app.platform == Platform.PC || app.platform == Platform.TV)) tracker.open(safe); return@launch }
                if (!hasEnoughSpaceForDownload(Downloads.dir(), ctx.filesDir)) { if (!auto) error(ctx.getString(R.string.vm_not_enough_space_on_device)); return@launch }
                val resolved = runCatching { withContext(Dispatchers.IO) { Orbit.prepareDownload(safe) } }.getOrElse { e ->
                    if (!auto) error(if (e is HttpError && (e.code == 403 || e.code == 429)) ctx.getString(R.string.vm_rate_limited_by_the_host_try_later) else ctx.getString(R.string.vm_couldn_t_get_the_download_link))
                    return@launch
                }
                AssetAuth.arm(s, d.orbit)
                val appToken = d.orbit.firstOrNull { it.id == app.id }?.token.orEmpty()
                val authed = runCatching { withContext(Dispatchers.IO) { Orbit.privateDownloadUrl(resolved, s.orbitTokens(), appToken) } }.getOrDefault(resolved)
                // Preserve the asset file extension (.apks/.xapk/.apkm) when privateDownloadUrl rewrites to GitHub's extensionless API asset URL
                val file = apkFileName(app, meta.first, if (authed != resolved) resolved else authed)
                val targetMeta = DownloadTargetMeta(
                    appId = app.id,
                    expectedVersionName = meta.first,
                    targetReleaseDate = resolvedTarget.releaseDate,
                    variantKey = resolvedTarget.variantKey,
                    expectedApkSize = resolvedTarget.assetSize,
                    downloadedAtMs = now(),
                )
                // Record the active download and target metadata before starting IO so retries carry it intact without starting any TTL clock.
                upd { it.startDownload(app.id, file, file, targetMeta) }
                val started = runCatching { Downloads.start(authed, file) }.isSuccess
                if (!started) {
                    upd { it.failDownload(app.id) }
                    if (!auto) tracker.open(safe)
                    return@launch
                }
                haptic(H.MEDIUM); sound(SoundEvent.DOWNLOAD_START)
                onDownloads(Downloads.state.value)
            } finally { initializing -= app.id }
        }
    }

    private fun onDownloads(m: Map<String, Dl>) {
        d.activeDownloads.forEach { (id, v) ->
            val file = v.substringAfter('|'); val dl = m[file] ?: return@forEach
            when (dl.status) {
                DlStatus.RUNNING -> {
                    val p = dl.progress.toFloat()
                    if (dlProgress[id] != p) dlProgress[id] = p
                    if (dl.queued) dlQueued += id else dlQueued -= id
                    if (d.downloadStatus[id] != "RUNNING") upd { it.copy(downloadStatus = it.downloadStatus + (id to "RUNNING")) }
                }
                DlStatus.SUCCESSFUL -> { Downloads.forget(file); downloadComplete(id, true) }
                DlStatus.FAILED -> {
                    Downloads.forget(file)
                    if (dl.progress > 90 && Downloads.status(file).status == DlStatus.SUCCESSFUL) downloadComplete(id, true)
                    else { downloadComplete(id, false); error(ctx.getString(R.string.vm_download_failed_network_error)) }
                }
            }
        }
    }

    private fun finishTrackedDownload(id: String, file: String, t: Long) {
        var newInLibrary = false
        upd { cur ->
            newInLibrary = id !in cur.appLibrary
            cur.completeDownload(id, file, t)
        }
        set { it.recordMonthlyDownload(id, newInLibrary, t) }
    }

    private fun downloadComplete(id: String, ok: Boolean) {
        dlProgress.remove(id); dlQueued -= id
        if (ok) {
            val file = d.activeDownloads[id]?.substringAfter('|') ?: return
            finishTrackedDownload(id, file, now())
            findAnyApp(id)?.let { item ->
                if (file.endsWith(".zip", true)) installToast(item, file)
                else {
                    val queued = autoIds.remove(id) && s.autoInstall
                    val fromUpdateAll = updateAllIds.remove(id)
                    // "Silent install" is a promise: with a working elevated route the download installs itself instead of
                    // waiting for a tap (#339). Auto-update keeps using the same path.
                    val st = s
                    val silentRoute = (st.rootMode || st.useShizuku || st.useDhizuku) && runCatching { tracker.elevatedReady() }.getOrDefault(false)
                    when {
                        queued || fromUpdateAll -> autoInstall(item, file)
                        // A download the user started, with Beyond install on, asks for its switches first, as the setting
                        // promises ("before each install"). autoInstall hands over the saved switches, which skips that sheet.
                        silentRoute && st.installOptions && (st.rootMode || st.useShizuku) -> installFile(item, file)
                        silentRoute -> autoInstall(item, file)
                        else -> { installToast(item, file); notifyReady(item, file) }
                    }
                }
            }
        } else upd { it.failDownload(id) }
        haptic(if (ok) H.SUCCESS else H.ERROR)
        sound(if (ok) SoundEvent.DOWNLOAD_END else SoundEvent.INSTALL_BLOCKED)
    }

    /** Auto-updates the store downloaded while open (the background job steps aside then). */
    private val autoIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Downloads started by "Update all": they install when finished even if the auto-update setting is off. */
    private val updateAllIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun buildPendingForInstall(app: AppItem, pkg: String, file: String, isSilent: Boolean): PendingBuildInstall {
        val dlMeta = d.downloadTargets[app.id]
        val stream = s.streamFor(app)
        val meta = versionMetaFromFileName(app, file, stream)
        val (rawArch, abis) = tracker.deviceArch()
        val resolvedTarget = resolveTargetVariant(app, stream, dlMeta?.variantKey?.ifBlank { null } ?: s.installedBuilds[app.id]?.variantKey, s, rawArch, abis)
        val resolvedPkg = normalizePackageName(pkg.ifBlank { s.resolvedPackageNames[app.id] ?: app.packageName.orEmpty() })
        val preInfo = if (resolvedPkg.isNotEmpty()) tracker.freshPkgInfo(resolvedPkg) else PkgInfo(false)
        val dlSize = runCatching { tracker.singleApkSize(tracker.resolve(file)) }.getOrDefault(0L)
        return PendingBuildInstall(
            packageName = resolvedPkg,
            appId = app.id,
            expectedVersionName = dlMeta?.expectedVersionName?.ifBlank { null } ?: meta.first,
            targetReleaseDate = dlMeta?.targetReleaseDate?.ifBlank { null } ?: resolvedTarget.releaseDate,
            variantKey = dlMeta?.variantKey?.ifBlank { null } ?: resolvedTarget.variantKey,
            downloadedApkSize = dlSize,
            previousLastUpdateTime = if (preInfo.installed) preInfo.lastUpdateTime else 0L,
            startedAtMs = now(),
            isSilent = isSilent,
            downloadedAtMs = dlMeta?.downloadedAtMs ?: 0L,
        )
    }

    /** Install automatically for an update Orion downloaded while open: the silent routes through [installFile], otherwise the
     *  background job's no-prompt session. Whatever can't go silently stays ready with its notification. */
    private fun autoInstall(app: AppItem, file: String) = viewModelScope.launch {
        val st = s
        // Off Wi-Fi, wireless debugging cannot connect: leave it to the no-prompt session below instead of popping the system installer
        if (st.rootMode || st.useShizuku || st.useDhizuku || st.directInstall && WirelessAdb.supported && (WirelessAdb.connected || WirelessAdb.onWifi(ctx))) { installFile(app, file, opts = if (st.installOptions) st.installFlags else null); return@launch }
        val f = Downloads.file(file) ?: return@launch
        val pkg = withContext(Dispatchers.IO) { tracker.archivePackage(f) }
        if (pkg == null) {
            val err = ctx.getString(R.string.autoupdate_the_downloaded_file_is_not_a)
            notifyReady(app, file); toast(ctx.getString(R.string.vm_app_error, app.name, err), 6000, ctx.getString(R.string.vm_install)) { installFile(app, file) }
            return@launch
        }
        val pending = withContext(Dispatchers.IO) { buildPendingForInstall(app, pkg, file, isSilent = true) }
        upd { it.withPendingBuildInstall(pending) }
        Store.data.save()
        val err = AutoUpdate.install(ctx, tracker, st, f, pkg, app.name)
        if (err == null) {
            commitInstallImmediately(app, pkg, file, pending)
        } else {
            upd { it.copy(pendingBuildInstalls = it.pendingBuildInstalls - app.id) }
            notifyReady(app, file); toast(ctx.getString(R.string.vm_app_error, app.name, err), 6000, ctx.getString(R.string.vm_install)) { installFile(app, file) }
        }
    }

    private fun notifyReady(app: AppItem, file: String) = runCatching {
        val i = Intent(ctx, OrionActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra("appId", app.id).putExtra("fileName", file)
        NotificationManagerCompat.from(ctx).notify(app.id.hashCode(), NotificationCompat.Builder(ctx, "orion_updates").setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(ctx.getString(R.string.vm_download_complete_2)).setContentText(ctx.getString(R.string.vm_is_ready_to_install_2, app.name)).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(ctx, app.id.hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build())
    }

    /** Drops the "ready to install" reminder for [appId]. A finished install must not leave the notification behind in the shade. */
    private fun clearReadyNotification(appId: String) = runCatching { NotificationManagerCompat.from(ctx).cancel(appId.hashCode()) }

    /** Pilots who already beat Chapter 1 hear once that Chapter 2 is out; everyone else walks into it from the sheet. */
    private fun announceQuest() {
        val ch = questChapter(s.adWatchCount); if (ch <= s.questChapterSeen) return
        set { it.copy(questChapterSeen = ch) }
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) { queue { toast(ctx.getString(R.string.vm_new_mission_chapter_2_the_forkening), 8000, ctx.getString(R.string.vm_play)) { open(Overlay.AD_DONATION) } }; return }
        nm.createNotificationChannel(NotificationChannelCompat.Builder("orion_quest", NotificationManagerCompat.IMPORTANCE_DEFAULT).setName(ctx.getString(R.string.vm_fuel_the_code_missions)).build())
        val i = Intent(ctx, OrionActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra("open", "quest")
        runCatching {
            nm.notify(7320, NotificationCompat.Builder(ctx, "orion_quest").setSmallIcon(com.orion.store.R.drawable.ic_launcher_monochrome)
                .setContentTitle(ctx.getString(R.string.vm_new_mission_unlocked_the_forkening)).setAutoCancel(true)
                .setStyle(NotificationCompat.BigTextStyle().bigText(ctx.getString(R.string.vm_entropy_s_last_breath_split_orion)))
                .setContentText(ctx.getString(R.string.vm_chapter_2_of_fuel_the_code))
                .setContentIntent(PendingIntent.getActivity(ctx, 7320, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build())
        }
    }

    fun onNotificationIntent(i: Intent?) {
        if (i?.getStringExtra("open") == "quest") { i.removeExtra("open"); open(Overlay.AD_DONATION); return }
        val id = i?.getStringExtra("appId") ?: return; val file = i.getStringExtra("fileName")
        val app = findAnyApp(id) ?: return
        if (file != null && id !in d.pendingCleanup) upd { it.copy(readyToInstall = it.readyToInstall + (id to file)) }
        haptic(H.HEAVY); selectedApp = app
        i.removeExtra("appId")
    }

    fun cancelDownload(appId: String) {
        dlProgress.remove(appId); dlQueued -= appId
        d.activeDownloads[appId]?.substringAfter('|')?.let { runCatching { Downloads.cancel(it) } }
        upd { it.cancelDownload(appId) }
    }

    /** Drops active downloads and ready installs from the queue. Saved APKs stay on disk. */
    fun clearQueue() {
        d.activeDownloads.keys.toList().forEach { cancelDownload(it) }
        upd { it.copy(readyToInstall = emptyMap()) }
        installingId = null
        toast(ctx.getString(R.string.vm_queue_cleared))
    }

    private var shizuBundleCacheKey: Triple<ShizuCache?, Int, Map<String, AppItem>>? = null
    private fun shizuBundlePool(): Map<String, AppItem> {
        val sc = shizuCache
        val ver = shizuDetailVersion
        shizuBundleCacheKey?.let { if (it.first === sc && it.second == ver) return it.third }
        val pool = shizuItemsForBundles().associateBy { it.id }
        shizuBundleCacheKey = Triple(sc, ver, pool)
        return pool
    }

    fun resolveBundleApps(b: BundleItem): List<AppItem> {
        val st = s
        val removed = st.removedBundleApps[b.id].orEmpty()
        val extras = st.extraBundleApps[b.id].orEmpty()
        val isShizu = b.id.startsWith("shizu") || b.apps.any { it.id.startsWith("shizu:") } || extras.any { it.startsWith("shizu:") }
        val shizuPool = if (isShizu) shizuBundlePool() else emptyMap()
        return com.orion.store.data.resolveBundleApps(b.apps, removed, extras) { id ->
            lookup[id] ?: findAnyApp(id) ?: shizuPool[id]
        }
    }

    fun bundleDownload(b: BundleItem) = viewModelScope.launch {
        val st = s
        val apps = resolveBundleApps(b)
        if (apps.isEmpty()) return@launch
        haptic(H.MEDIUM)
        val eligible = apps.filter { st.installedVersions[it.id].isNullOrEmpty() }
        if (eligible.isEmpty()) { toast(ctx.getString(R.string.vm_all_apps_from_are_already_installed, b.title)); return@launch }
        toast(ctx.getString(R.string.vm_queueing_apps_from, eligible.size, b.title))
        var queued = 0; var skipped = apps.size - eligible.size
        val cats = shizuCache?.categories.orEmpty()
        for (a in eligible) {
            if (a.id in d.activeDownloads || a.id in d.readyToInstall || a.id in initializing) { skipped++; continue }
            val resolved = if (a.id.startsWith("shizu:") && a.variants.isEmpty()) {
                val slug = a.id.removePrefix("shizu:")
                resolvedExternalCache[a.id] ?: shizuCache?.apps?.firstOrNull { it.slug == slug }?.let { summary ->
                    runCatching {
                        val (det, res) = ShizuRepo.resolveDetailAndItem(summary, resolvedShizuDetailCache[slug], cats, st.orbitTokens())
                        if (det != null) { resolvedShizuDetailCache[slug] = det; shizuDetailVersion++ }
                        resolvedExternalCache[a.id] = res; externalApps[a.id] = res
                        res
                    }.getOrDefault(a)
                } ?: a
            } else a
            if (resolved.downloadUrl != "#" || resolved.variants.isNotEmpty()) {
                runCatching { download(resolved, auto = true); queued++ }
                delay(180)
            } else skipped++
        }
        if (queued > 0) { toast(ctx.getString(R.string.vm_queued_apps_from, queued, b.title, if (skipped > 0) ctx.getString(R.string.vm_skipped_suffix, skipped) else "") + "."); haptic(H.SUCCESS) }
        else toast(ctx.getString(R.string.vm_everything_in_is_already_queued_or, b.title))
    }

    fun batchCleanup() = viewModelScope.launch {
        if (cleaning) return@launch
        val ids = d.pendingCleanup.keys.toList(); if (ids.isEmpty()) return@launch
        cleaning = true; haptic(H.HEAVY)
        val ok = ids.filter { id -> d.pendingCleanup[id]?.let { purgeApk(id, it.fileName) } == true }
        if (ok.isNotEmpty()) { haptic(H.SUCCESS); sound(SoundEvent.APK_DELETE); toast(ctx.getString(R.string.vm_cleaned_files, ok.size)) }
        cleaning = false
    }
    // endregion

    // region install + verification
    /** An install that can't or didn't work, explained in a dialog: [uninstall] offers removing the blocking app, [retry] installing anyway,
     *  [microG] getting the MicroG package the build needs. */
    data class InstallIssue(val app: AppItem, val title: String, val text: String, val uninstall: String? = null, val retry: String? = null, val regular: Boolean = false, val microG: String? = null)
    /** Wireless debugging could not be used for an install: ask whether to use Android's installer. A dialog, because a toast renders under the app sheet.
     *  [noWifi] is the no-Wi-Fi case, where the choice can be remembered. */
    data class DirectFail(val app: AppItem, val file: String, val msg: String, val noWifi: Boolean = false)
    var directFailed by mutableStateOf<DirectFail?>(null)
    var installIssue by mutableStateOf<InstallIssue?>(null)
    /** Set when Wi-Fi only blocked a download the user just tapped. The dialog offers this one on mobile data. */
    var wifiAsk by mutableStateOf<Pair<AppItem, String?>?>(null)
    /** Developer page: the author, and the app page it was opened from (it closes once another app opens). */
    var devProfile by mutableStateOf<Pair<String, String?>?>(null)

    /** Beyond install: the APK waiting on the options sheet. */
    var installAsk by mutableStateOf<Pair<AppItem, String>?>(null)

    /** The file Inspect just downloaded becomes the one Install uses, so the build is not fetched a second time. */
    fun stageInspected(app: AppItem, file: File, url: String?) {
        val name = apkFileName(app, app.latestVersion, url)
        val dest = Downloads.file(name) ?: return
        if (file.absolutePath != dest.absolutePath) {
            file.copyTo(dest, overwrite = true)
            file.delete()
        }
        finishTrackedDownload(app.id, name, System.currentTimeMillis())
    }

    /** [opts]: pm install options picked on the options sheet, which always installs through root or Shizuku. */
    fun installFile(app0: AppItem, file: String, regular: Boolean = false, force: Boolean = false, opts: Collection<String>? = null): kotlinx.coroutines.Job = viewModelScope.launch {
        if (file.endsWith(".zip", true)) {
            askToFlash(app0, file)
            return@launch
        }
        val resolvedFile = withContext(Dispatchers.IO) { Downloads.file(file) }
        if (resolvedFile == null || !resolvedFile.exists()) {
            upd { it.copy(readyToInstall = it.readyToInstall - app0.id, pendingCleanup = it.pendingCleanup - app0.id).removeLibraryFile(app0.id, now()) }
            toast(ctx.getString(R.string.vm_apk_no_longer_cached))
            return@launch
        }
        // Show install progress immediately while inspecting the APK archive so users never double-tap during IO checks (#393).
        installingId = app0.id
        var handedOff = false
        try {
            val archivePkg = withContext(Dispatchers.IO) { runCatching { tracker.archivePackage(resolvedFile) }.getOrNull() }?.takeIf { it.isNotBlank() }
            // An Orbit app added by link learns its package from the first APK it downloads, so installs and updates can be tracked
            val app = if (Orbit.owns(app0.id) && app0.packageName.isNullOrBlank()) archivePkg
                ?.let { p -> upd { st -> st.copy(orbit = st.orbit.map { if (it.id == app0.id) it.copy(packageName = p) else it }) }; app0.copy(packageName = p) } ?: app0 else app0
            // Orion updating itself must never take a silent route: the elevated routes stream the APK from Orion's own
            // process, and Android kills that process when the package is replaced, so the install dies with it and no
            // installer ever opens. The system installer owns the session and survives Orion being replaced.
            val selfUpdate = normalizePackageName(app.packageName) == ctx.packageName ||
                normalizePackageName(archivePkg) == ctx.packageName
            if (opts == null && !regular && !selfUpdate && s.installOptions) { installAsk = app to file; return@launch }
            val k = normalizePackageName(app.packageName)
            val meta = versionMetaFromFileName(app, file, s.streamFor(app))
            // Direct install runs as the shell user (no 24-hour wait, no "unknown apps" permission). When adbd is unreachable the
            // user picks the regular installer explicitly (or chose it once for "no Wi-Fi"): silently falling back lands on the very
            // wait this setting exists to skip.
            val dhizuku = opts == null && !regular && !selfUpdate && !s.rootMode && s.useDhizuku
            val direct = opts == null && !regular && !selfUpdate && !dhizuku && !s.rootMode && s.directInstall && WirelessAdb.supported
            if (direct && !WirelessAdb.connected) {
                val err = runCatching { WirelessAdb.connect(ctx) }.exceptionOrNull()
                if (err != null) {
                    val noWifi = err is WirelessAdb.NoWifiError
                    // Without Wi-Fi the user decides (or decided earlier) between Wi-Fi and Android's installer; never a silent switch by default
                    if (noWifi && s.offWifiInstall == "installer") { handedOff = true; installFile(app, file, regular = true, force = force) }
                    else directFailed = DirectFail(app, file, err.message ?: ctx.getString(R.string.vm_wireless_debugging_unreachable), noWifi)
                    return@launch
                }
            }
            val shizuku = !selfUpdate && (opts != null || !regular && !direct && !dhizuku && (s.useShizuku || s.rootMode))
            if (!direct && !shizuku && !dhizuku) try {
                if (!tracker.canRequestInstalls()) {
                    error(ctx.getString(R.string.vm_please_allow_permission_and_return_here)); pendingRetry = app to file
                    ctx.startActivity(tracker.installSettingsIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return@launch
                }
            } catch (e: Exception) { error(ctx.getString(R.string.vm_permission_check_failed_cannot_install)); return@launch }
            // Every route (installer, Shizuku, root, adb) fails the same way on a signer clash, so say why before trying
            if (!force) withContext(Dispatchers.IO) { runCatching { tracker.clash(resolvedFile) }.getOrNull() }?.let { (pkg, c) ->
                val (t, x) = clashText(ctx, c, app.name); haptic(H.WARNING); sound(SoundEvent.INSTALL_BLOCKED)
                installIssue = InstallIssue(app, t, x, pkg.takeIf { c == Clash.INSTALLED }, file); return@launch
            }
            if (!force && "downgrade" !in opts.orEmpty()) withContext(Dispatchers.IO) { runCatching { tracker.downgradeOf(resolvedFile) }.getOrNull() }?.let { (pkg, codes) ->
                haptic(H.WARNING); sound(SoundEvent.INSTALL_BLOCKED)
                installIssue = InstallIssue(app, ctx.getString(R.string.vm_downgrade_title, app.name),
                    ctx.getString(R.string.vm_downgrade_body, codes.first, codes.second), pkg, file); return@launch
            }
            // A renamed package (or a build published under another id) installs beside the app, not over it: say so first.
            if (!force && k.isNotEmpty()) {
                val side = withContext(Dispatchers.IO) {
                    packageInstallsSideBySide(archivePkg, listOfNotNull(k, s.resolvedPackageNames[app.id])) { pkg ->
                        runCatching { tracker.freshPkgInfo(pkg).installed }.getOrDefault(false)
                    }
                }
                if (side != null && archivePkg != null) {
                    haptic(H.WARNING); sound(SoundEvent.INSTALL_BLOCKED)
                    installIssue = InstallIssue(app, ctx.getString(R.string.vm_other_package_title, app.name),
                        ctx.getString(R.string.vm_other_package_body, normalizePackageName(archivePkg), side), null, file); return@launch
                }
            }
            // MicroG 8 has a new package name, and each build only signs in through the one it was patched for
            if (!force) withContext(Dispatchers.IO) { tracker.missingMicroG(resolvedFile) }?.let { needed ->
                haptic(H.WARNING); sound(SoundEvent.INSTALL_BLOCKED)
                installIssue = InstallIssue(app, ctx.getString(R.string.vm_other_microg_title, app.name),
                    ctx.getString(if (needed == MICROG_NEW) R.string.vm_other_microg_new_body else R.string.vm_other_microg_old_body), retry = file, microG = needed); return@launch
            }
            haptic(H.HEAVY)
            if (meta.second.isNotEmpty()) set { it.copy(appStreams = it.appStreams + (app.id to meta.second)) }
            // The APK names its own package: a channel build (com.lagradost.cloudstream3.prerelease) is tracked under that name, not the catalog's
            if (k.isNotEmpty() && archivePkg != null && normalizePackageName(archivePkg) != k) {
                set { it.copy(resolvedPackageNames = it.resolvedPackageNames + (app.id to archivePkg)) }
            }
            val effectivePkg = normalizePackageName(archivePkg ?: s.resolvedPackageNames[app.id] ?: app.packageName)
            if (effectivePkg.isNotEmpty()) {
                expectations[effectivePkg] = InstallExpectation(app.id, meta.first)
                // Remember which listing this install belongs to: the Relay entry or the catalog one. Deriving it later from
                // version matching is what let the row drift back to the catalog page minutes after a Relay install.
                set { it.copy(installProvenance = it.installProvenance + (effectivePkg to app.id)) }
            }
            val isSilentInstall = direct || shizuku || dhizuku
            val pending = withContext(Dispatchers.IO) { buildPendingForInstall(app, effectivePkg, file, isSilentInstall) }
            upd { it.withPendingBuildInstall(pending) }
            Store.data.save()
            try {
                when {
                    dhizuku -> { DhizukuBridge.install(ctx, resolvedFile); toast(ctx.getString(R.string.vm_installed_via_dhizuku)) }
                    direct -> { WirelessAdb.install(ctx, resolvedFile); toast(ctx.getString(R.string.vm_installed_instantly)) }
                    shizuku -> {
                        val effectiveOpts = com.orion.store.data.effectiveInstallOptions(opts ?: if (s.installOptions) s.installFlags else null, s.installCurrentUserOnly)
                        // Shizuku stopped or was never started: hand the file to the package installer instead of failing (#311).
                        if (!s.rootMode && !runCatching { tracker.elevatedReady() }.getOrDefault(false)) {
                            toast(ctx.getString(R.string.vm_shizuku_not_running_using_installer))
                            tracker.install(file, s.installerPreference, if (s.installerPreference == "package") s.installerPackage else "")
                        } else {
                            tracker.installShizuku(file, s.updateLock, effectiveOpts)
                            toast(if (s.rootMode) ctx.getString(R.string.vm_installed_with_root) else ctx.getString(R.string.vm_installed_via_shizuku))
                        }
                    }
                    else -> { val pref = if (s.installerPreference == "package" && s.installerPackage == ctx.packageName) "system" else s.installerPreference; tracker.install(file, pref, if (pref == "package") s.installerPackage else ""); snackbar.currentSnackbarData?.dismiss() }
                }
                handedOff = true
                if (isSilentInstall) commitInstallImmediately(app, effectivePkg, file, pending) else beginVerify(app, pending, file)
            } catch (e: Exception) {
                val msg = e.message ?: e.toString()
                if (!direct && !shizuku && !dhizuku && ("INSTALL_CANCELED" in msg || "INSTALL_FAILED" in msg) && "INSTALL_FAILED_UPDATE_INCOMPATIBLE" !in msg && "INSTALL_PARSE_FAILED" !in msg && !isActionableInstallFailure(msg)) { handedOff = true; beginVerify(app, pending, file); return@launch }
                scanningId = null; expectations -= effectivePkg
                upd { it.copy(pendingBuildInstalls = it.pendingBuildInstalls - app.id) }
                if ("CORRUPT" in msg || "PARSE_ERROR" in msg) deleteReadyFile(app, file)
                val signer = listOf("UPDATE_INCOMPATIBLE", "signatures do not match").any { it in msg }
                val dropped = msg.contains("stream closed", true) || msg.contains("broken pipe", true)
                if (dropped && direct) {
                    val status = runCatching { com.orion.store.platform.SessionInstall.commit(ctx, listOf(resolvedFile), app.packageName, true) }.getOrNull()?.first
                    if (status == android.content.pm.PackageInstaller.STATUS_SUCCESS || status == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) {
                        val interactivePending = pending.copy(isSilent = false, startedAtMs = now())
                        upd { it.withPendingBuildInstall(interactivePending) }
                        handedOff = true; beginVerify(app, interactivePending, file); return@launch
                    }
                }
                val (t, x) = installFailureText(ctx, msg, app.name); haptic(H.ERROR); sound(SoundEvent.INSTALL_BLOCKED)
                installIssue = InstallIssue(app, t, x, (s.resolvedPackageNames[app.id] ?: app.packageName)?.takeIf { signer && it.isNotBlank() },
                    retry = file.takeIf { dropped }, regular = dropped)
            }
        } finally {
            if (!handedOff && installingId == app0.id) installingId = null
        }
    }

    private suspend fun finalizeVerifiedInstall(app: AppItem, pkgKey: String, file: String?, rec: ReconcileResult) {
        val ver = rec.build.versionName
        set { st ->
            st.copy(
                installedVersions = if (ver.isNotEmpty()) st.installedVersions + (app.id to ver) else st.installedVersions,
                lastRemoteVersions = if (ver.isNotEmpty()) st.lastRemoteVersions + (app.id to ver) else st.lastRemoteVersions,
                installedBuilds = st.installedBuilds + (app.id to rec.build),
                packageOwners = if (pkgKey.isNotEmpty()) st.packageOwners + (pkgKey to app.id) else st.packageOwners,
                installProvenance = if (pkgKey.isNotEmpty()) st.installProvenance + (pkgKey to app.id) else st.installProvenance,
                installSources = st.installSources + (app.id to tracker.installerOf(pkgKey)),
                // Installing from the catalog page again takes the app back from Orbit
                orbitHandOffs = st.orbitHandOffs.filterValues { it != app.id },
                resolvedPackageNames = if (pkgKey.isNotEmpty()) st.resolvedPackageNames + (app.id to pkgKey) else st.resolvedPackageNames,
            )
        }
        expectations -= pkgKey
        val targetFile = file ?: d.readyToInstall[app.id]
        upd { st ->
            val cleared = if (pkgKey.isNotEmpty()) st.clearPendingForPackage(pkgKey) else st.copy(pendingBuildInstalls = st.pendingBuildInstalls - app.id)
            if (targetFile != null) {
                cleared.recordInstalled(app.id, ver, targetFile, now()).copy(
                    readyToInstall = cleared.readyToInstall - app.id,
                    pendingCleanup = if (app.id in cleared.pendingCleanup) cleared.pendingCleanup else cleared.pendingCleanup + (app.id to CleanupEntry(targetFile, now())),
                )
            } else {
                cleared.recordInstalled(app.id, ver, null, now()).copy(readyToInstall = cleared.readyToInstall - app.id)
            }
        }
        if (targetFile != null && s.deleteApk && purgeApk(app.id, targetFile)) toast(ctx.getString(R.string.vm_installed_apk_deleted))
        clearReadyNotification(app.id)
        Store.settings.save(); Store.data.save()
        sound(SoundEvent.APP_INSTALL)
        refreshInstalledPackagesMap()
        scanningId = null; installingId = null; maybeNudgeDonate()
        // The package list can still lag the completed install by a moment; confirm it so the row never stays "Install".
        onPackageInstalled(pkgKey)
    }

    private suspend fun commitInstallImmediately(app: AppItem, pkgKey: String, file: String, pending: PendingBuildInstall) {
        installingId = null; scanningId = app.id
        reconcileMutex.withLock {
            val freshPkg = if (pkgKey.isNotEmpty()) withContext(Dispatchers.IO) { tracker.freshPkgInfo(pkgKey) } else PkgInfo(false)
            val instSrc = if (pkgKey.isNotEmpty()) withContext(Dispatchers.IO) { tracker.installerOf(pkgKey) } else ""
            if (freshPkg.installed) {
                val rec = reconcileInstalledBuild(
                    appId = app.id,
                    freshVersion = freshPkg.version,
                    freshLastUpdateTime = freshPkg.lastUpdateTime,
                    freshApkSize = freshPkg.baseApkSize,
                    freshIsSplit = freshPkg.isSplit,
                    installerPkg = instSrc,
                    existing = s.installedBuilds[app.id],
                    pendingForPackage = listOf(pending),
                    now = now(),
                    preferredAppId = app.id,
                    fallbackOffered = pending.expectedVersionName,
                )
                if (rec.matchedPending && rec.ownerAppId == app.id) {
                    finalizeVerifiedInstall(app, pkgKey, file, rec)
                    return
                }
            }
        }
        verify(app, pending, file)
    }

    private fun beginVerify(app: AppItem, pending: PendingBuildInstall, file: String) {
        installingId = null; scanningId = app.id
        viewModelScope.launch { verify(app, pending, file) }
    }

    private suspend fun verify(app: AppItem, pending: PendingBuildInstall, file: String) {
        val pkgKey = pending.packageName.ifEmpty { normalizePackageName(s.resolvedPackageNames[app.id] ?: app.packageName) }
        val exp = pending.expectedVersionName
        val max = if (exp.isNotEmpty() && isComparableVersion(exp)) 12 else 8; val t0 = now()
        // A full installed-apps sync holds the reconcile mutex for its whole scan, which can take seconds; waiting behind it
        // is what left a Relay install out of My Apps until a manual pull-to-refresh. The package being present with a fresh
        // install time is proof enough to record it, and this path needs no mutex: one PackageManager read, one atomic write.
        if (pkgKey.isNotEmpty()) repeat(6) { attempt ->
            delay(if (attempt == 0) 300L else 700L)
            val fresh = withContext(Dispatchers.IO) { runCatching { tracker.freshPkgInfo(pkgKey) }.getOrNull() } ?: return@repeat
            if (!fresh.installed || fresh.lastUpdateTime <= 0L || fresh.lastUpdateTime < t0 - 180_000L) return@repeat
            val instSrc = withContext(Dispatchers.IO) { runCatching { tracker.installerOf(pkgKey) }.getOrDefault("") }
            val rec = reconcileInstalledBuild(
                appId = app.id, freshVersion = fresh.version, freshLastUpdateTime = fresh.lastUpdateTime,
                freshApkSize = fresh.baseApkSize, freshIsSplit = fresh.isSplit, installerPkg = instSrc,
                existing = s.installedBuilds[app.id], pendingForPackage = listOf(d.pendingBuildInstalls[app.id] ?: pending),
                now = now(), preferredAppId = app.id, fallbackOffered = exp,
            )
            finalizeVerifiedInstall(app, pkgKey, file, rec)
            return
        }
        repeat(max) {
            // First probe lands quickly: an install usually commits within a few hundred milliseconds, and the row should not
            // wait a full second (or the whole loop) to appear — that is what made Relay installs take 5-10s in My Apps.
            delay(if (it == 0) 350L else 1000L)
            var matchedRec: ReconcileResult? = null
            reconcileMutex.withLock {
                val freshPkg = if (pkgKey.isNotEmpty()) withContext(Dispatchers.IO) { tracker.freshPkgInfo(pkgKey) } else PkgInfo(false)
                val instSrc = if (pkgKey.isNotEmpty()) withContext(Dispatchers.IO) { tracker.installerOf(pkgKey) } else ""
                val livePending = d.pendingBuildInstalls[app.id] ?: pending
                // A package whose own update time falls inside this verification window was installed by us, whatever the
                // receipt says: Relay listings carry no comparable version, so an exact match was never going to arrive.
                val freshInstall = freshPkg.installed && freshPkg.lastUpdateTime > 0L && freshPkg.lastUpdateTime >= t0 - 180_000L
                if (freshPkg.installed) {
                    val rec = reconcileInstalledBuild(
                        appId = app.id,
                        freshVersion = freshPkg.version,
                        freshLastUpdateTime = freshPkg.lastUpdateTime,
                        freshApkSize = freshPkg.baseApkSize,
                        freshIsSplit = freshPkg.isSplit,
                        installerPkg = instSrc,
                        existing = s.installedBuilds[app.id],
                        pendingForPackage = listOf(livePending),
                        now = now(),
                        preferredAppId = app.id,
                        fallbackOffered = exp,
                    )
                    if ((rec.matchedPending && rec.ownerAppId == app.id) || freshInstall) {
                        matchedRec = rec
                    }
                }
            }
            val rec = matchedRec
            if (rec != null) {
                delay(maxOf(0, 250L - (now() - t0)))
                finalizeVerifiedInstall(app, pkgKey, file, rec)
                return
            }
        }
        // The receipt never matched, but the package is on the phone: an OEM installer that reports a different version
        // name, a split bundle whose base APK sizes cannot be compared, or a session whose result never arrived. An
        // installed app must be recorded regardless of whether the receipt lines up.
        val fallbackRec = withContext(Dispatchers.IO) {
            val pkg = if (pkgKey.isNotEmpty()) runCatching { tracker.freshPkgInfo(pkgKey) }.getOrNull() else null
            if (pkg?.installed == true) {
                reconcileInstalledBuild(
                    appId = app.id, freshVersion = pkg.version, freshLastUpdateTime = pkg.lastUpdateTime,
                    freshApkSize = pkg.baseApkSize, freshIsSplit = pkg.isSplit, installerPkg = "", existing = s.installedBuilds[app.id],
                    pendingForPackage = emptyList(), now = now(), preferredAppId = app.id, fallbackOffered = exp,
                )
            } else null
        }
        if (fallbackRec != null) {
            finalizeVerifiedInstall(app, pkgKey, file, fallbackRec)
            return
        }
        expectations -= pkgKey; scanningId = null; delay(2200); syncInstalledApps(); onPackageInstalled(pkgKey)
    }

    /** Groups apps sharing a package, probes candidates, and assigns the install to exactly one owner. */
    private suspend fun syncTargets(targets: List<AppItem>): Map<String, Pair<Boolean, String>> {
        val st = s; val all = installedUniverse()
        val (groups, cand, info) = withContext(Dispatchers.Default) {
            val byPkg = all.filter { !it.packageName.isNullOrBlank() }.groupBy { normalizePackageName(it.packageName) }
            val groups = LinkedHashMap<String, List<AppItem>>()
            targets.forEach { a -> val k = normalizePackageName(a.packageName); if (k.isNotEmpty() && k !in groups) groups[k] = byPkg[k] ?: listOf(a) }
            val installed = if (groups.size > 5 || targets.any { st.resolvedPackageNames[it.id] == null }) tracker.installedInfos() else null
            if (installed != null) installedPackagesMap = installed
            val declared = byPkg.keys
            val cand = groups.mapValues { (k, g) ->
                val excluded = declared - k
                g.flatMap { packageCandidates(it, st.resolvedPackageNames[it.id], installed?.keys.orEmpty(), excluded) }.distinct()
            }
            val allCand = cand.values.flatten().toSet()
            Triple(groups, cand, when { groups.isEmpty() -> emptyMap(); installed != null -> allCand.associateWith { installed[it] ?: PkgInfo(false) }; else -> tracker.appInfos(allCand) })
        }
        if (groups.isEmpty()) return emptyMap()
        val matchedPkgs = cand.values.flatten().filter { info[it]?.installed == true }.distinct()
        val (src, detailedInfo) = withContext(Dispatchers.IO) {
            val sources = matchedPkgs.associateWith(tracker::installerOf)
            val detailed = matchedPkgs.associateWith(tracker::freshPkgInfo)
            sources to detailed
        }
        if (detailedInfo.isNotEmpty()) installedPackagesMap = installedPackagesMap + detailedInfo
        val orbitIds = Store.data.value.orbit.mapTo(HashSet()) { it.id }
        val handedOff = st.orbitHandOffs.filterKeys { it in orbitIds }.values.toSet()
        val resolvedInfo = info.mapValues { (k, v) -> detailedInfo[k] ?: v }
        val ver = st.installedVersions.toMutableMap(); val res = st.resolvedPackageNames.toMutableMap(); val own = st.packageOwners.toMutableMap()
        val from = st.installSources.toMutableMap()
        val stale = mutableSetOf<String>(); val out = mutableMapOf<String, Pair<Boolean, String>>()
        groups.forEach { (k, g) ->
            val hit = cand.getValue(k).firstOrNull { resolvedInfo[it]?.installed == true }; val v = hit?.let { resolvedInfo.getValue(it).version }.orEmpty()
            val owner = hit?.let {
                // The listing the user downloaded from keeps the record (Relay vs catalog).
                val preferred = d.appLibrary.keys + d.readyToInstall.keys
                resolveOwnedAppId(g, k, v, st, expectations[k], preferred)
            }
            if (hit == null) {
                // A pending install keeps the package its APK named, so a sync while the installer is open does not forget it
                own -= k; g.forEach { ver -= it.id; from -= it.id; if (expectations[k]?.appId != it.id) res -= it.id; out[it.id] = false to ""; if (st.lastRemoteVersions[it.id] != null) stale += it.id }
            } else {
                // Keep the owner already recorded when two variants share a package and this pass cannot pick one
                val kept = owner ?: own[k]?.takeIf { id -> g.any { it.id == id } }
                if (kept != null) own[k] = kept else own -= k
                g.forEach { app ->
                    // An app handed off to Orbit stays with its Orbit entry, even when the two name different packages
                    val show = app.id !in handedOff && (app.id == kept || Orbit.owns(app.id) || (kept == null && app.id in st.installedVersions))
                    if (show) { ver[app.id] = v; res[app.id] = hit; from[app.id] = src[hit].orEmpty(); out[app.id] = true to v }
                    else { ver -= app.id; from -= app.id; if (expectations[k]?.appId != app.id) res -= app.id; out[app.id] = false to "" }
                }
            }
        }
        // An Orbit entry can name a different package than the library variant that is actually installed (no-icon MicroG, for one)
        if (targets.size > 5 || targets.any { Orbit.owns(it.id) && out[it.id]?.first != true }) {
            val orbitScope = if (targets.size > 5) null else targets.mapTo(HashSet()) { it.id }
            val orbitList = Store.data.value.orbit.filter { orbitScope == null || it.id in orbitScope }
            if (orbitList.isNotEmpty()) {
                val twins = withContext(Dispatchers.Default) { Orbit.findTwins(orbitList, all) }
                orbitList.forEach { o ->
                    if (out[o.id]?.first == true) return@forEach
                    val twin = twins[o.id] ?: return@forEach
                    val twinPkg = normalizePackageName(res[twin.id] ?: twin.packageName)
                    val v = ver[twin.id]?.takeIf { it.isNotEmpty() }
                        ?: twinPkg.takeIf { it.isNotEmpty() }?.let { pkg ->
                            (installedPackagesMap[pkg] ?: info[pkg])?.takeIf { it.installed }?.version
                        }
                        ?: return@forEach
                    ver[o.id] = v
                    val resolvedTwinPkg = res[twin.id] ?: twinPkg.ifEmpty { null }
                    if (!resolvedTwinPkg.isNullOrBlank()) res[o.id] = resolvedTwinPkg
                    from[twin.id]?.let { from[o.id] = it }
                    out[o.id] = true to v
                }
            }
        }
        if (ver != st.installedVersions || res != st.resolvedPackageNames || own != st.packageOwners || from != st.installSources || stale.isNotEmpty()) {
            set { it.copy(installedVersions = ver, resolvedPackageNames = res, packageOwners = own, installSources = from, lastRemoteVersions = it.lastRemoteVersions - stale) }
        }
        return out
    }

    /**
     * An Orbit entry added by link has no package name until an APK of it has been read, and this
     * sync drops entries without one. Also heals existing multi-flavor entries whose stored flavor
     * package isn't installed on-device when the catalog twin or release APK reveals the installed ID.
     */
    private suspend fun backfillOrbitPackages() = withContext(Dispatchers.IO) {
        val orbitNow = Store.data.value.orbit
        if (orbitNow.isEmpty()) return@withContext
        upstreamCacheReady.join()
        val installed = installedPackagesMap.takeIf { it.isNotEmpty() } ?: tracker.installedInfos().orEmpty()
        val appsSnap = Store.data.value.apps + Store.data.value.importedApps
        val twins = if (appsSnap.isNotEmpty()) Orbit.findTwins(orbitNow, appsSnap) else emptyMap()
        val targets = orbitNow.filter { o ->
            o.packageName.isNullOrBlank() || installed[normalizePackageName(o.packageName)]?.installed != true
        }
        if (targets.isEmpty()) return@withContext
        val tokRe = Regex("""[a-z0-9]{4,}""")
        val learned = mutableMapOf<String, String>()
        val probeNeeded = mutableListOf<Triple<OrbitApp, String, String>>()
        targets.forEach { o ->
            val twinPkg = twins[o.id]?.let { t ->
                normalizePackageName(s.resolvedPackageNames[t.id] ?: t.packageName)
            }?.takeIf { it.isNotEmpty() && installed[it]?.installed == true }
            if (twinPkg != null && !twinPkg.equals(o.packageName, ignoreCase = true)) {
                learned[o.id] = twinPkg
                return@forEach
            }
            val local = Store.data.value.appLibrary[o.id]?.fileName
                ?.let { f -> runCatching { tracker.archivePackage(tracker.resolve(f)) }.getOrNull() }
                ?.takeIf { it.isNotBlank() && '.' in it }
            if (local != null && !local.equals(o.packageName, ignoreCase = true) &&
                (o.packageName.isNullOrBlank() || installed[normalizePackageName(local)]?.installed == true)
            ) {
                learned[o.id] = local
                return@forEach
            }
            val probeUrl = o.versions.firstOrNull()?.variants?.let { vars ->
                vars.firstOrNull(::isInstallableVariant)?.url ?: vars.firstOrNull()?.url
            }.orEmpty()
            if (probeUrl.isNotEmpty()) {
                val probeKey = "probe:${o.id}:${probeUrl.hashCode()}"
                if (o.packageName.isNullOrBlank() || Orbit.lastUpstreamCheckAt(probeKey) == 0L) {
                    probeNeeded += Triple(o, probeUrl, probeKey)
                }
            }
        }
        if (probeNeeded.isNotEmpty()) {
            val needLabelTokens = probeNeeded.any { (o, _, _) -> !o.packageName.isNullOrBlank() }
            val installedTokens by lazy(LazyThreadSafetyMode.NONE) {
                if (!needLabelTokens) emptySet()
                else {
                    val pkgTokens = installed.keys.flatMap { it.split('.') }.filter { it.length >= 4 }
                    val labelTokens = tracker.installedPackages().flatMap { (label, _) -> tokRe.findAll(label.lowercase()).map { it.value } }
                    (pkgTokens + labelTokens).toSet()
                }
            }
            probeNeeded.forEach { (o, probeUrl, probeKey) ->
                val nameTokens = tokRe.findAll(o.name.lowercase()).map { it.value }.toList()
                val shouldProbe = o.packageName.isNullOrBlank() || nameTokens.any { it in installedTokens }
                val pkg = if (shouldProbe) com.orion.store.platform.OrbitApkProbe.packageOf(probeUrl) else null
                Orbit.markUpstreamChecked(probeKey, now())
                if (pkg != null && !pkg.equals(o.packageName, ignoreCase = true) &&
                    (o.packageName.isNullOrBlank() || installed[normalizePackageName(pkg)]?.installed == true)
                ) {
                    learned[o.id] = pkg
                }
            }
        }
        if (learned.isEmpty()) return@withContext
        upd { st -> st.copy(orbit = st.orbit.map { o -> learned[o.id]?.let { o.copy(packageName = it) } ?: o }) }
        scheduleInstalledSync()
    }

    private suspend fun onPackageRemoved(pkgKey: String) = reconcileMutex.withLock {
        val dropIds = s.installedBuilds.keys.filter { id ->
            normalizePackageName(s.resolvedPackageNames[id] ?: lookup[id]?.packageName) == pkgKey || s.packageOwners[pkgKey] == id
        } + s.installedVersions.keys.filter { id ->
            normalizePackageName(s.resolvedPackageNames[id] ?: lookup[id]?.packageName) == pkgKey
        }
        val dropSet = dropIds.toSet()
        set { st ->
            st.copy(
                installedVersions = st.installedVersions - dropSet,
                installedBuilds = st.installedBuilds - dropSet,
                resolvedPackageNames = st.resolvedPackageNames - dropSet,
                installSources = st.installSources - dropSet,
                packageOwners = st.packageOwners - pkgKey,
            )
        }
        upd { it.clearPendingForPackage(pkgKey) }
        installedPackagesMap = installedPackagesMap - pkgKey
        expectations -= pkgKey
    }

    fun resetBuildTracking() {
        set { it.resetRebuildTracking() }
        upd { it.copy(pendingBuildInstalls = emptyMap()) }
        refreshInstalledNow()
        haptic(H.SUCCESS)
        toast(ctx.getString(R.string.vm_build_tracking_reset))
    }

    private suspend fun syncInstalledApps() = reconcileMutex.withLock {
        val all = installedUniverse().filter { !it.packageName.isNullOrBlank() }; if (all.isEmpty()) return@withLock
        val r = syncTargets(all); val now = now(); val d0 = d; val st0 = s
        val installed = mutableListOf<Triple<String, String, String?>>(); val doneReady = mutableSetOf<String>(); val cleanup = mutableMapOf<String, CleanupEntry>()
        val remote = mutableMapOf<String, String>(); val owners = mutableMapOf<String, String>()
        val builds = mutableMapOf<String, InstalledBuild>()
        val committedPkgs = mutableSetOf<String>()
        all.forEach { a ->
            val (inst, v) = r[a.id] ?: (false to ""); val file = d0.readyToInstall[a.id]
            if (inst && installingId != a.id) installed += Triple(a.id, v, file ?: d0.appLibrary[a.id]?.fileName)
            if (!inst || installingId == a.id) return@forEach
            // Installed outside Orion's verified flow (system installer, shade tap): drop the ready reminder still showing.
            if (a.id in d0.readyToInstall) clearReadyNotification(a.id)

            val hitPkg = normalizePackageName(st0.resolvedPackageNames[a.id] ?: a.packageName)
            val pkgInfo = if (hitPkg.isNotEmpty()) installedPackagesMap[hitPkg] ?: withContext(Dispatchers.IO) { tracker.freshPkgInfo(hitPkg) } else PkgInfo(false)
            val installerPkg = st0.installSources[a.id] ?: if (hitPkg.isNotEmpty()) withContext(Dispatchers.IO) { tracker.installerOf(hitPkg) } else ""
            val meta = file?.let { versionMetaFromFileName(a, it, st0.streamFor(a)) }
                ?: d0.pendingCleanup[a.id]?.fileName?.let { versionMetaFromFileName(a, it, st0.streamFor(a)) }
            // The offer recorded for this build must name the build that is on the phone. `preferredVersion` names the
            // newest build on the active channel, which on a pre-release channel is a preview ahead of a stable install.
            val fallbackOffered = meta?.first
                ?: a.availableVersions.firstOrNull { compareVersions(it.displayVersion(), v) == 0 }?.displayVersion()
                ?: preferredVersion(a, st0.streamFor(a))
            val pendingForPkg = d0.pendingBuildInstalls.values.filter { normalizePackageName(it.packageName) == hitPkg }

            val rec = reconcileInstalledBuild(
                appId = a.id,
                freshVersion = v,
                freshLastUpdateTime = pkgInfo.lastUpdateTime,
                freshApkSize = pkgInfo.baseApkSize,
                freshIsSplit = pkgInfo.isSplit,
                installerPkg = installerPkg,
                existing = st0.installedBuilds[a.id],
                pendingForPackage = pendingForPkg,
                now = now,
                fallbackOffered = fallbackOffered,
            )
            builds[a.id] = rec.build
            if (rec.matchedPending) {
                committedPkgs += hitPkg
                if (rec.ownerAppId == a.id) {
                    owners[hitPkg] = a.id
                    expectations -= hitPkg
                    if (file != null) {
                        doneReady += a.id
                        if (a.id !in d0.pendingCleanup) cleanup[a.id] = CleanupEntry(file, now)
                    }
                }
            }
            if (v.isNotEmpty() && (rec.matchedPending || fallbackOffered.isEmpty() || !isComparableVersion(fallbackOffered) || compareVersions(v, fallbackOffered) >= 0)) {
                remote[a.id] = v
            }
        }
        val expiredIds = d0.pendingBuildInstalls.filterValues { p ->
            val ttl = if (p.isSilent) 15 * 60_000L else 2 * 60 * 60_000L
            now - p.startedAtMs !in 0L..ttl || normalizePackageName(p.packageName) in committedPkgs
        }.keys
        upd { st ->
            installed.fold(st) { acc, (id, v, f) -> acc.recordInstalled(id, v, f, now) }
                .copy(readyToInstall = st.readyToInstall - doneReady, pendingCleanup = st.pendingCleanup + cleanup, pendingBuildInstalls = st.pendingBuildInstalls - expiredIds)
        }
        if (s.deleteApk) cleanup.forEach { (id, e) -> purgeApk(id, e.fileName) }
        if (remote.isNotEmpty() || owners.isNotEmpty() || builds.isNotEmpty()) set {
            it.copy(
                lastRemoteVersions = it.lastRemoteVersions + remote,
                packageOwners = it.packageOwners + owners,
                installedBuilds = it.installedBuilds + builds,
            )
        }
    }

    /** The support reminder: never before 3 apps, at most once every 10 days, and then only on a 1 in 3 chance per install, so it stays rare and unpredictable. */
    var donateNudge by mutableStateOf(false)
    private fun maybeNudgeDonate() {
        val st = s
        if (st.donateNudgeOff || d.appLibrary.size < 3 || now() - st.lastDonateNudge < 10 * Xp.DAY_MS || kotlin.random.Random.nextInt(3) != 0) return
        set { it.copy(lastDonateNudge = now()) }
        queue { donateNudge = true }
    }

    fun refreshInstalledNow() {
        syncJob?.cancel()
        syncJob = viewModelScope.launch { runCatching { syncInstalledApps() } }
    }

    fun scheduleInstalledSync() { if (syncJob?.isActive == true) return; syncJob = viewModelScope.launch { delay(900); runCatching { syncInstalledApps() } } }

    fun syncApp(app: AppItem) = viewModelScope.launch {
        if (app.packageName.isNullOrBlank()) return@launch
        val inst = runCatching { syncTargets(listOf(app))[app.id]?.first == true }.getOrDefault(true)
        if (!inst && s.lastRemoteVersions[app.id] != null) set { it.copy(lastRemoteVersions = it.lastRemoteVersions - app.id) }
    }

    /** Applies a launcher icon or dock style; a locked one points to Fuel the Code instead. */
    fun pickCosmetic(c: Cosmetic, icon: Boolean) {
        if (!c.unlocked(s)) {
            haptic(H.WARNING)
            set { it.copy(unlockTarget = c.id) }
            toast(ctx.getString(R.string.vm_ads_count_toward, c.label, c.progress(s), c.ads), 5000, ctx.getString(R.string.vm_fuel_up)) { open(Overlay.AD_DONATION) }
            return
        }
        haptic(H.SELECTION)
        if (!icon) { set { it.copy(navDock = c.id) }; return }
        if (runCatching { tracker.setLauncherIcon(c.id) }.isFailure) { error(ctx.getString(R.string.vm_could_not_change_app_icon)); return }
        set { it.copy(appIcon = c.id) }; toast(ctx.getString(R.string.vm_icon_changed))
    }

    /** Asked before a silent root or Shizuku uninstall; the system prompt asks on its own. */
    var uninstallAsk by mutableStateOf<AppItem?>(null)

    /** Removes an installed catalog app without leaving Orion: silently with root or Shizuku once confirmed, otherwise through Android's prompt. */
    fun uninstall(app: AppItem, confirmed: Boolean = false) = viewModelScope.launch {
        val pkg = (s.resolvedPackageNames[app.id] ?: app.packageName)?.takeIf { it.isNotBlank() } ?: return@launch
        val dhizuku = s.useDhizuku && !s.rootMode && DhizukuBridge.granted(ctx)
        val elevated = dhizuku || (s.useShizuku || s.rootMode) && tracker.elevatedReady()
        if (elevated && !confirmed) { uninstallAsk = app; haptic(H.WARNING); return@launch }
        haptic(H.MEDIUM)
        if (removeApp(app, pkg, dhizuku, elevated)) { toast(ctx.getString(R.string.vm_app_uninstalled, app.name)); haptic(H.SUCCESS); sound(SoundEvent.APP_UNINSTALL) }
    }

    /** Uninstalls a conflicting foreign-store package after user confirmation, then downloads [app] cleanly. */
    fun switchToBuild(app: AppItem) = viewModelScope.launch {
        val pkg = (s.resolvedPackageNames[app.id] ?: app.packageName)?.takeIf { it.isNotBlank() } ?: return@launch
        val dhizuku = s.useDhizuku && !s.rootMode && DhizukuBridge.granted(ctx)
        val elevated = dhizuku || (s.useShizuku || s.rootMode) && tracker.elevatedReady()
        haptic(H.MEDIUM)
        if (removeApp(app, pkg, dhizuku, elevated)) {
            onPackageRemoved(normalizePackageName(pkg))
            download(app)
        }
    }

    private suspend fun removeApp(app: AppItem, pkg: String, dhizuku: Boolean, elevated: Boolean): Boolean {
        val err = runCatching { when { dhizuku -> DhizukuBridge.uninstall(ctx, pkg); elevated -> tracker.uninstallSilent(pkg); else -> tracker.uninstallPrompt(pkg) } }.exceptionOrNull()
        if (err != null) { error(err.message ?: ctx.getString(R.string.vm_uninstall_failed)); return false }
        delay(300)
        if (withContext(Dispatchers.IO) { tracker.appInfo(pkg).installed }) return false
        syncApp(app).join(); return true
    }

    /** Several apps from My Apps, one after another: silent with root, Shizuku or Dhizuku, otherwise one system prompt each. */
    var uninstallManyAsk by mutableStateOf<List<AppItem>?>(null)
    fun uninstallMany(apps: List<AppItem>) = viewModelScope.launch {
        val dhizuku = s.useDhizuku && !s.rootMode && DhizukuBridge.granted(ctx)
        val elevated = dhizuku || (s.useShizuku || s.rootMode) && tracker.elevatedReady()
        haptic(H.MEDIUM)
        val done = apps.count { a -> (s.resolvedPackageNames[a.id] ?: a.packageName)?.takeIf { it.isNotBlank() }?.let { removeApp(a, it, dhizuku, elevated) } == true }
        if (done > 0) { toast(if (done == 1) ctx.getString(R.string.vm_one_app_uninstalled) else ctx.getString(R.string.vm_apps_uninstalled, done)); haptic(H.SUCCESS); sound(SoundEvent.APP_UNINSTALL) }
    }

    /** "Update all" from any screen, on every install route. Downloaded updates are installed one at a time (so the system
     *  installer confirms them in turn instead of every tap racing the previous one), the rest are downloaded first. Before
     *  this, the button filtered out anything already downloaded and did nothing at all once the files were on the phone. */
    fun updateAllNow(apps: List<AppItem>) {
        val plan = com.orion.store.data.planUpdateAll(apps, d.readyToInstall.keys, d.activeDownloads.keys)
        if (plan.install.isEmpty() && plan.download.isEmpty()) return
        haptic(H.HEAVY)
        viewModelScope.launch {
            val queued = plan.install
            plan.download.forEach { updateAllIds += it.id; download(it, auto = true) }
            if (queued.isEmpty()) return@launch
            toast(ctx.getString(R.string.vm_updating_apps, queued.size))
            for (app in queued) {
                val file = d.readyToInstall[app.id] ?: continue
                installFile(app, file, opts = if (s.installOptions) s.installFlags else null).join()
                // Let the previous install settle (verification included) before opening the installer for the next one.
                withTimeoutOrNull(120_000) { while (scanningId != null || installingId != null || flashingId != null || flashAsk.isNotEmpty()) delay(400) }
                delay(600)
            }
            toast(ctx.getString(R.string.vm_all_updates_completed)); haptic(H.SUCCESS)
        }
    }
    fun batchInstall() = viewModelScope.launch {
        if (!s.useShizuku && !s.useDhizuku && !s.directInstall && !s.rootMode) return@launch
        val ready = d.readyToInstall; if (ready.isEmpty()) return@launch
        haptic(H.HEAVY); toast(ctx.getString(R.string.vm_updating_apps, ready.size))
        for ((id, f) in ready) { lookup[id]?.let { installFile(it, f, opts = if (s.installOptions) s.installFlags else null).join(); delay(1000) } }
        toast(ctx.getString(R.string.vm_all_updates_completed)); haptic(H.SUCCESS)
    }

    fun exportApk(app: AppItem, file: String) = viewModelScope.launch {
        haptic(H.SELECTION)
        try { tracker.exportFile(file); toast(ctx.getString(R.string.vm_exported_to_downloads)); haptic(H.SUCCESS); upd { it.copy(pendingCleanup = it.pendingCleanup - app.id) } }
        catch (e: Exception) { error(e.message ?: ctx.getString(R.string.vm_export_failed)) }
    }

    /** Deletes a downloaded APK and forgets it everywhere it is tracked (ready, pending cleanup, library), so no screen offers it again.
     *  Every delete path goes through here; clearing only some of these maps is what kept "Delete APK" coming back. */
    fun purgeApk(appId: String, file: String?): Boolean {
        if (file != null && runCatching { tracker.deleteFile(file) }.isFailure) return false
        upd { it.copy(pendingCleanup = it.pendingCleanup - appId, readyToInstall = it.readyToInstall - appId).removeLibraryFile(appId, now()) }
        return true
    }

    fun deleteReadyFile(app: AppItem, file: String) {
        if (!purgeApk(app.id, file)) return
        expectations -= normalizePackageName(app.packageName)
        set { it.copy(lastRemoteVersions = it.lastRemoteVersions - app.id) }
        haptic(H.SUCCESS); sound(SoundEvent.APK_DELETE)
    }

    fun deleteLibraryApk(app: AppItem) {
        val file = d.readyToInstall[app.id] ?: d.pendingCleanup[app.id]?.fileName ?: d.appLibrary[app.id]?.fileName
        if (!purgeApk(app.id, file)) { error(ctx.getString(R.string.vm_apk_could_not_be_deleted)); return }
        if (file != null) { set { it.copy(lastRemoteVersions = it.lastRemoteVersions - app.id) }; haptic(H.SUCCESS); sound(SoundEvent.APK_DELETE) }
    }
    // endregion

    // region navigation + browse
    var openFrom by mutableStateOf<String?>(null)
    /** Floating dock visibility (hides while scrolling down); the scroll-to-top button rides just above it. */
    var navShown by mutableStateOf(true)
    var activeDock by mutableIntStateOf(initialDest.second)
    var libraryQuery by mutableStateOf("")
    var shizuQuery by mutableStateOf("")
    var magiskQuery by mutableStateOf("")
    fun selectApp(app: AppItem, from: String? = null) {
        if (app.id.startsWith("shizu:") && app.variants.isEmpty() && resolvingExternalId != app.id) {
            shizuCache?.apps?.firstOrNull { "shizu:${it.slug}" == app.id }?.let {
                openRelayApp(it, from ?: "list"); return
            }
        }
        if (app.id.startsWith("magisk:") && app.variants.isEmpty() && resolvingExternalId != app.id) {
            magiskCache?.modules?.firstOrNull { "magisk:${it.id}" == app.id }?.let {
                openMagiskModule(it, from ?: "list"); return
            }
        }
        showSelectedApp(app, from)
    }

    private fun showSelectedApp(app: AppItem, from: String? = null) {
        val current = findAnyApp(app.id)?.takeIf { it.availableVersions.size >= app.availableVersions.size || it.id in resolvedInSession } ?: app
        openFrom = from
        selectedApp = current
        // Sweep's optional auto-clean: cache only, never data, and only when the user asked for it.
        current.packageName?.takeIf { it.isNotBlank() }?.let { pkg ->
            if (s.autoCleanCache) viewModelScope.launch(Dispatchers.IO) { runCatching { tracker.clearAppCache(pkg) } }
        }
        prefetchShots(current.screenshots.drop(2))
        if (!current.packageName.isNullOrBlank()) {
            viewModelScope.launch(Dispatchers.Default) {
                delay(350)
                syncApp(current)
            }
        }
        // Orbit entries always refresh directly from their upstream source, never from Orion-Data's batch mirror.
        if (Orbit.owns(current.id)) {
            val entry = d.orbit.firstOrNull { it.id == current.id }
            val stale = entry?.let { now() - it.checkedAt > 60_000L } ?: true
            val missingPre = (s.orbitIncludePre || entry?.includePre == true) && current.availableVersions.none { it.type != "Stable" } && current.id !in orbitPreCheckedInSession
            if (current.id !in orbitResolvedInSession || stale || missingPre) viewModelScope.launch {
                resolvingVersionId = current.id
                try { orbitRefreshSingle(current.id) } finally { if (resolvingVersionId == current.id) resolvingVersionId = null }
            }
        } else if (!current.id.startsWith("shizu:") && !current.id.startsWith("magisk:") && appRepo(current) != null &&
            (current.availableVersions.isEmpty() || current.id !in resolvedInSession || (!s.stableOnly && current.id !in libraryUpstreamResolved))) viewModelScope.launch {
            val needsFastPaint = current.availableVersions.isEmpty()
            if (needsFastPaint) resolvingVersionId = current.id
            var didChange = false
            try {
                if (current.availableVersions.isEmpty() || current.id !in resolvedInSession) {
                    val before = findAnyApp(current.id)
                    resolveNow(current, fast = needsFastPaint)
                    if (findAnyApp(current.id) != before) didChange = true
                }
            } finally {
                if (resolvingVersionId == current.id) resolvingVersionId = null
            }
            val latestCur = findAnyApp(current.id) ?: selectedApp?.takeIf { it.id == current.id } ?: current
            if (!s.stableOnly && current.id !in libraryUpstreamResolved) {
                resolveReleases(latestCur, allowUpstream = true, fast = false)?.let { resolved ->
                    if (applyResolved(mapOf(resolved.id to resolved), fromUpstream = true)) didChange = true
                }
            }
            if (didChange) scheduleCacheSave()
        }
    }

    /** Pulls screenshots into Coil's disk cache ahead of time, so they paint from disk instead of the network. The tiny decode keeps it cheap;
     *  the real request misses memory (different size) but hits disk. Same URL builder as Shot, so the cache keys match. */
    private fun prefetchShots(urls: List<String>) {
        val loader = ctx.imageLoader
        urls.forEach { loader.enqueue(ImageRequest.Builder(ctx).data(optimizedImageUrl(it, null, 720)).size(32).memoryCachePolicy(CachePolicy.DISABLED).build()) }
    }

    private var warmed = false
    private var relayIconsWarmed = false
    /** After the first screen has had the network to itself: the first screenful of icons of every tab goes into the memory cache
     *  (from disk only on metered networks), so the first switch to PC or TV doesn't decode a whole page at once. Hero and
     *  first-lane screenshots follow on unmetered networks. */
    private fun warmStorefront(f: Map<String, Pair<List<StoreCollection>, List<String>>>) = viewModelScope.launch {
        delay(4000)
        val perf = s.perf
        val metered = runCatching { ctx.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered }.getOrDefault(true)
        val loader = ctx.imageLoader
        if (perf == "lite" || Device.lowEnd) {
            val cur = tab.key()
            val front = f[cur]?.first.orEmpty()
            (front.take(2).flatMap { it.apps.take(4) } + visibleBy[cur].orEmpty().take(6))
                .mapNotNull { it.icon.takeIf(String::isNotEmpty) }.distinct().take(10).forEach { icon ->
                    loader.enqueue(ImageRequest.Builder(ctx).data(optimizedImageUrl(icon, 256, 256)).size(160)
                        .networkCachePolicy(CachePolicy.DISABLED).build())
                }
            return@launch
        }
        val activeTab = tab.key()
        f[activeTab]?.let { front ->
            (front.first.take(3).flatMap { it.apps.take(6) } + visibleBy[activeTab].orEmpty().take(10))
                .mapNotNull { it.icon.takeIf(String::isNotEmpty) }.distinct().take(24).forEach { icon ->
                    loader.enqueue(ImageRequest.Builder(ctx).data(optimizedImageUrl(icon, 256, 256)).size(160)
                        .networkCachePolicy(if (metered) CachePolicy.DISABLED else CachePolicy.ENABLED).build())
                }
        }
        if (metered) return@launch
        prefetchShots(f[activeTab]?.first.orEmpty().filter { it.type == CollectionType.HERO }.flatMap { c -> c.apps.take(2).flatMap { it.screenshots.take(1) } }.distinct())
    }

    /** Preloads top Relay (Shizuku Store) icons into Coil memory cache off the UI transition path. */
    private fun warmRelayIcons(prep: RelayPrepared) = viewModelScope.launch {
        delay(2000)
        val metered = runCatching { ctx.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered }.getOrDefault(true)
        val loader = ctx.imageLoader
        val policy = if (s.perf == "lite" || metered) CachePolicy.DISABLED else CachePolicy.ENABLED
        val limit = if (s.perf == "lite") 8 else 14
        prep.homeCols.take(3).flatMap { it.apps.take(6) }
            .mapNotNull { it.icon.takeIf(String::isNotEmpty) }
            .distinct()
            .take(limit)
            .forEach { icon ->
                loader.enqueue(ImageRequest.Builder(ctx).data(optimizedImageUrl(icon, 256, 256)).size(160)
                    .networkCachePolicy(policy).build())
            }
    }
    private fun openById(id: String, miss: String = ctx.getString(R.string.vm_not_found)) { lookup[id]?.let { selectApp(it) } ?: toast(ctx.getString(R.string.vm_app, id, miss)) }
    fun navigateToApp(id: String) = openById(id)
    fun navigateFromSettings(id: String) { overlays -= Overlay.SETTINGS; viewModelScope.launch { delay(100); openById(id) } }

    fun deepLink(uri: Uri?) {
        // Directory and README "Add to Obtainium" links can open in Orion too: they land in Orbit
        if (uri?.scheme == "obtainium") {
            when (uri.host?.lowercase()) {
                "open" -> obtainiumOpen(uri.getQueryParameter("id").orEmpty())
                "refresh" -> obtainiumRefresh(uri.getQueryParameter("id"))
                else -> Orbit.parseImport(uri.toString(), now()).takeIf { it.isNotEmpty() }?.let { orbitIncoming = it; tab = Tab.ORBIT }
            }
            return
        }
        if (uri?.scheme != "orionstore") return
        val seg = (listOfNotNull(uri.host) + uri.pathSegments).filter { it.isNotEmpty() }
        if (seg.getOrNull(0) == "settings") { openSettings(seg.getOrNull(1) ?: "none"); return }
        if (seg.getOrNull(0) != "app" || seg.getOrNull(1) == null) return
        val id = Uri.decode(seg[1])
        whenLoaded { openById(id, ctx.getString(R.string.vm_not_found_in_orion_store)) }
    }

    /** obtainium://open?id=<package>: the page of an app already in Orbit. */
    private fun obtainiumOpen(id: String) {
        val entry = Orbit.entriesFor(d.orbit, id, s.resolvedPackageNames).firstOrNull()
        if (entry == null) { toast(ctx.getString(R.string.vm_app, id, ctx.getString(R.string.vm_not_found))); return }
        tab = Tab.ORBIT; selectApp(orbitItem(entry))
    }

    /** obtainium://refresh checks everything in Orbit for updates, obtainium://refresh?id=<package> one app. */
    private fun obtainiumRefresh(id: String?) {
        // A check of everything that is already running is left to finish instead of starting over
        if (id == null) { tab = Tab.ORBIT; if (d.orbit.isNotEmpty()) orbitRefresh(force = false); return }
        val ids = Orbit.entriesFor(d.orbit, id, s.resolvedPackageNames).map { it.id }.toSet()
        if (ids.isEmpty()) { toast(ctx.getString(R.string.vm_app, id, ctx.getString(R.string.vm_not_found))); return }
        tab = Tab.ORBIT; orbitRefresh(ids)
    }

    /** Routes shared links from Android's share sheet to a matching app page or Orbit's Add flow. */
    fun handleSharedText(raw: String) {
        val url = Regex("""(?:https?://|orionstore://|obtainium://)\S+""", RegexOption.IGNORE_CASE)
            .find(raw.trim())?.value?.trimEnd('.', ',', ';', '!', '?', ')', '>', ']') ?: run {
                toast(ctx.getString(R.string.vm_shared_link_not_recognized)); return
            }
        val u = url.toUri()
        if (u.scheme == "orionstore" || u.scheme == "obtainium") { deepLink(u); return }
        // Obtainium redirect wrappers carry an explicit Orbit import target and do not need the catalog loaded first (#418).
        if (Orbit.carriesObtainiumLink(url)) {
            Orbit.parseImport(url, now()).takeIf { it.isNotEmpty() }?.let { orbitIncoming = it; tab = Tab.ORBIT; return }
        }
        whenLoaded {
            val badgeId = u.takeIf { it.host.orEmpty().contains("rookieenough.github.io", true) && "/Orion-Data/app" in it.path.orEmpty() }
                ?.getQueryParameter("id")?.takeIf { it.isNotBlank() }
            if (badgeId != null) { openById(badgeId, ctx.getString(R.string.vm_not_found_in_orion_store)); return@whenLoaded }
            val clean = url.trimEnd('/').removeSuffix(".git")
            val match = allApps().firstOrNull { a ->
                listOfNotNull(sourceRepoUrl(a), a.repoUrl, a.downloadUrl, a.officialSite)
                    .any { it.isNotBlank() && it != "#" && it.trimEnd('/').removeSuffix(".git").equals(clean, true) }
            }
            if (match != null) selectApp(match)
            else Orbit.parseImport(url, now()).takeIf { it.isNotEmpty() }?.let { orbitIncoming = it; tab = Tab.ORBIT }
                ?: toast(ctx.getString(R.string.vm_shared_link_not_recognized))
        }
    }

    /** "App details in store" from system App info. Prefers the catalog entry that installed it: forks can share a package name. */
    fun showAppInfo(pkg: String) = whenLoaded {
        val k = normalizePackageName(pkg)
        val id = s.packageOwners[k]?.takeIf { it in lookup }
            ?: allApps().firstOrNull { normalizePackageName(s.resolvedPackageNames[it.id] ?: it.packageName) == k }?.id
        if (id != null) openById(id) else toast(ctx.getString(R.string.vm_this_app_isn_t_in_orion))
    }

    private fun whenLoaded(open: () -> Unit) { if (lookup.isEmpty()) pendingDeepLink = open else open() }

    /** Any APK on the phone, opened on the installer sheet. */
    fun pickApk() = viewModelScope.launch {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
            "application/vnd.android.package-archive", "application/octet-stream", "application/zip", "application/x-zip-compressed", "application/xapk", "application/vnd.apkm"))
        val u = com.orion.store.platform.ResultHost.run(pick).second?.data ?: return@launch
        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, u, ctx, ApkInstallActivity::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** The download queue opens as a sheet over the current screen, not as a Settings page. */
    fun openSettings(menu: String = "none") { if (menu == "queue") return open(Overlay.DOWNLOADS); settingsMenu = menu; if (Overlay.SETTINGS !in overlays) overlays += Overlay.SETTINGS }
    fun open(o: Overlay) { if (o !in overlays) overlays += o }
    fun close(o: Overlay) { overlays -= o; if (o == Overlay.PROFILE_STATS) badgeIndex = null }
    fun openWrapped(monthKey: String? = null, fromPrompt: Boolean = false, sampleIfEmpty: Boolean = false) {
        val t = now()
        val chosen = monthKey ?: s.wrappedMonths().firstOrNull() ?: yearMonthKey(t)
        val existing = s.monthlyWrapped[chosen]
        wrappedMonth = chosen
        wrappedPreviewStats = if (sampleIfEmpty && existing?.hasActivity != true) {
            val sampleApps = allApps().take(4).map { it.id }
            MonthlyWrappedStats(
                month = chosen,
                xpEarned = 680L,
                adsWatched = 9,
                appsDownloaded = maxOf(1, sampleApps.size),
                downloadedAppIds = sampleApps,
                appsSubmitted = 2,
                appChangesSubmitted = 1,
                unlockedBadges = listOf("Backer", "Supernova", "Dino Rookie"),
            )
        } else null
        if (fromPrompt) set { it.markWrappedPrompted(chosen) }
        doubleDockPrompt = false
        guidePrompt = false
        close(Overlay.PROFILE_STATS)
        open(Overlay.WRAPPED)
    }
    fun closeWrapped() {
        val m = wrappedMonth
        if (m != null && wrappedPreviewStats == null) set { it.markCompletedWrappedSeen(m, now()) }
        wrappedPreviewStats = null
        close(Overlay.WRAPPED)
    }

    // region Orbit
    fun orbitRefuse(msg: String) { if (orbitRefusal != msg) { orbitRefusal = msg; haptic(H.WARNING) } }

    private fun considerSharePrompt() {
        val n = d.orbit.size
        if (n >= 5 && n - s.orbitSharePromptAt >= 5) orbitShareAsk = true
    }
    fun laterOrbitShare() { orbitShareAsk = false; set { it.copy(orbitSharePromptAt = d.orbit.size) } }
    fun shareFromPrompt() {
        orbitShareAsk = false
        set { it.copy(orbitSharePromptAt = d.orbit.size) }
        val git = setOf(OrbitSource.GITHUB, OrbitSource.GITLAB, OrbitSource.CODEBERG)
        orbitShareFocus = d.orbit.firstOrNull { !it.published && Orbit.sourceOf(it.url) in git }?.id ?: d.orbit.firstOrNull { !it.published }?.id
    }

    fun addCatalogToOrbit(app: AppItem) {
        Orbit.findForCatalog(d.orbit, app)?.let { toast(ctx.getString(R.string.orbit_name_already_in_orbit, app.name)); return }
        val baseEntry = Orbit.fromCatalogApp(app, now()) ?: run { toast(ctx.getString(R.string.vm_has_no_trackable_source, app.name)); return }
        val entry = if (app.id.startsWith("magisk:")) baseEntry.copy(apkFilter = "\\.zip$", assetMode = "zip") else baseEntry
        Orbit.refused(entry.url, entry.name, entry.packageName.orEmpty(), entry.author)?.let { orbitRefuse(it); return }
        orbitSave(entry); haptic(H.SUCCESS); toast(ctx.getString(R.string.vm_added_to_orbit, entry.name.ifBlank { app.name }))
        viewModelScope.launch {
            val probed = runCatching { orbitProbe(entry.url, entry) }.getOrNull() ?: return@launch
            if (d.orbit.none { it.id == entry.id }) return@launch
            Orbit.refused(probed.url, probed.name, probed.packageName.orEmpty(), probed.author)?.let {
                orbitRemove(entry.id); orbitRefuse(it); return@launch
            }
            upd { st -> st.copy(orbit = st.orbit.map { if (it.id == entry.id) it.copy(
                name = it.name.ifBlank { probed.name }, author = it.author.ifBlank { probed.author }, about = it.about.ifBlank { probed.about },
                icon = it.icon.ifBlank { probed.icon }, packageName = it.packageName ?: probed.packageName, screenshots = it.screenshots.ifEmpty { probed.screenshots },
                versions = probed.versions.ifEmpty { it.versions }, downloads = maxOf(it.downloads, probed.downloads), checkedAt = probed.checkedAt, error = probed.error,
            ) else it }) }
        }
    }

    /** Creates (or reuses) an Orbit entry for an already-installed catalog app and transfers tracking ownership without reinstalling. */
    fun handOffCatalogToOrbit(app: AppItem) {
        val existing = Orbit.findForCatalog(d.orbit, app)
        val entry = existing ?: run {
            val baseEntry = Orbit.fromCatalogApp(app, now()) ?: run { toast(ctx.getString(R.string.vm_has_no_trackable_source, app.name)); return }
            val created = if (app.id.startsWith("magisk:")) baseEntry.copy(apkFilter = "\\.zip$", assetMode = "zip") else {
                val (arch, abis) = tracker.deviceArch()
                Orbit.keepFlavor(baseEntry, app, s.streamFor(app), s.installedBuilds[app.id], pkgInfoFor(app)?.baseApkSize ?: 0L, s, arch, abis)
            }
            Orbit.refused(created.url, created.name, created.packageName.orEmpty(), created.author)?.let { orbitRefuse(it); return }
            orbitSave(created)
            created
        }
        // An entry added by link may not know its package yet, and without one it could not take the install over
        if (entry.packageName.isNullOrBlank() && !app.packageName.isNullOrBlank())
            upd { st -> st.copy(orbit = st.orbit.map { if (it.id == entry.id) it.copy(packageName = app.packageName) else it }) }
        set { transferCatalogOwnership(it, app.id, entry.id, app.packageName) }
        scheduleInstalledSync()
        haptic(H.SUCCESS)
        toast(ctx.getString(R.string.vm_handed_off_to_orbit, entry.name.ifBlank { app.name }))
        if (existing == null) viewModelScope.launch {
            val probed = runCatching { orbitProbe(entry.url, entry) }.getOrNull() ?: return@launch
            if (d.orbit.none { it.id == entry.id }) return@launch
            Orbit.refused(probed.url, probed.name, probed.packageName.orEmpty(), probed.author)?.let {
                orbitRemove(entry.id)
                orbitRefuse(it)
                return@launch
            }
            upd { st -> st.copy(orbit = st.orbit.map { if (it.id == entry.id) it.copy(
                name = it.name.ifBlank { probed.name }, author = it.author.ifBlank { probed.author }, about = it.about.ifBlank { probed.about },
                icon = it.icon.ifBlank { probed.icon }, packageName = it.packageName ?: probed.packageName, screenshots = it.screenshots.ifEmpty { probed.screenshots },
                versions = probed.versions.ifEmpty { it.versions }, downloads = maxOf(it.downloads, probed.downloads), checkedAt = probed.checkedAt, error = probed.error,
            ) else it }) }
        }
    }

    fun onIdentityRestored(hasOrbit: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { pruneOrbitIcons() }
        AssetAuth.arm(s, d.orbit)
        scheduleInstalledSync()
        if (hasOrbit && d.orbit.isNotEmpty()) orbitRefresh()
    }

    /**
     * Pins an Orbit entry to an installed package by hand. This is the deterministic last resort for
     * a source whose package cannot be read from the network or from a saved APK, so the entry can
     * still be tracked and updated instead of silently never reporting a release.
     */
    fun orbitLinkPackage(id: String, pkg: String) {
        val clean = normalizePackageName(pkg)
        if (clean.isEmpty() || '.' !in clean) return
        upd { st -> st.copy(orbit = st.orbit.map { if (it.id == id) it.copy(packageName = clean, error = null) else it }) }
        scheduleInstalledSync()
    }

    /** Installed apps for the link picker, off the main thread: a package query is not cheap. */
    suspend fun installedPackagesOffMain(): List<Pair<String, String>> =
        withContext(Dispatchers.IO) { tracker.installedPackages() }

    fun orbitSave(o: OrbitApp) {
        val adding = d.orbit.none { it.id == o.id }
        if (adding) Orbit.refused(o.url, o.name, o.packageName.orEmpty(), o.author)?.let { orbitRefuse(it); return }
        upd { st -> st.copy(orbit = if (st.orbit.any { it.id == o.id }) st.orbit.map { if (it.id == o.id) o else it } else st.orbit + o) }
        viewModelScope.launch(Dispatchers.IO) { pruneOrbitIcons() }
        if (adding) {
            sound(SoundEvent.ORBIT_ADD)
            considerSharePrompt()
            viewModelScope.launch {
                val twin = orbitTwins[o.id] ?: withContext(Dispatchers.Default) { d.apps.firstOrNull { Orbit.sameCatalog(o, it) } }
                if (twin != null) toast(ctx.getString(R.string.vm_also_in_library_toast, o.name.ifBlank { ctx.getString(R.string.vm_this_app) }))
            }
        }
        scheduleInstalledSync()
    }
    fun orbitRemove(id: String) = orbitRemoveMany(listOf(id))

    /** The catalog app behind each of these Orbit entries that was handed off, to give the install back to. Hand offs made before
     *  they were recorded are known by the marks they left: the Orbit entry managed by choice, the catalog one not (#396). */
    private fun handOffsOf(ids: Set<String>): List<Pair<String, AppItem>> {
        val st = s
        val marked = ids.filter { it in st.orbitHandOffs || st.appManage[it] == true }
        if (marked.isEmpty()) return emptyList()
        val apps = installedUniverse().filter { !Orbit.owns(it.id) }
        return marked.mapNotNull { id ->
            val app = st.orbitHandOffs[id]?.let { cat -> apps.firstOrNull { it.id == cat } ?: AppItem(id = cat) }
                ?: d.orbit.firstOrNull { it.id == id }?.let { o -> apps.firstOrNull { st.appManage[it.id] == false && Orbit.sameCatalog(o, it) } }
            app?.let { id to it }
        }
    }

    /** Removes several Orbit entries in one state change (#327): picking a few hundred and deleting them one by one was the
     *  only option, and each removal rewrote the whole list and pruned icons again. */
    fun orbitRemoveMany(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val drop = ids.toSet()
        val handedBack = handOffsOf(drop)
        upd { st -> st.copy(orbit = st.orbit.filter { it.id !in drop }) }
        if (handedBack.isNotEmpty()) {
            set { st -> handedBack.fold(st) { acc, (orbitId, a) -> restoreCatalogOwnership(acc, a.id, orbitId, a.packageName) } }
            scheduleInstalledSync()
        }
        viewModelScope.launch(Dispatchers.IO) { pruneOrbitIcons() }
        haptic(H.MEDIUM)
    }

    fun toggleOrbitPre() {
        val next = !s.orbitIncludePre
        orbitResolvedInSession.clear()
        orbitPreCheckedInSession.clear()
        set { it.copy(orbitIncludePre = next) }
        Store.flush()
        haptic(H.SELECTION)
        selectedApp?.let { sel ->
            if (Orbit.owns(sel.id)) orbitItems().firstOrNull { it.id == sel.id }?.let { selectedApp = it }
        }
    }

    /** Copies a user-picked local image into app storage so Orbit icons survive URI grant expiration. */
    suspend fun importOrbitIcon(uri: Uri): String? = withContext(Dispatchers.IO) {
        val len = ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        if (len > 10L * 1024 * 1024) { error(ctx.getString(R.string.vm_choose_image_under_10mb)); return@withContext null }
        val mime = ctx.contentResolver.getType(uri)?.lowercase().orEmpty()
        val ext = when {
            "png" in mime -> "png"
            "webp" in mime -> "webp"
            "gif" in mime -> "gif"
            else -> "jpg"
        }
        val dir = java.io.File(ctx.filesDir, "orbit_icons").apply { mkdirs() }
        val tmp = java.io.File(dir, "tmp_${System.currentTimeMillis()}.$ext")
        val copied = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                var total = 0L
                val buf = ByteArray(8192)
                tmp.outputStream().use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > 10L * 1024 * 1024) throw IllegalStateException("too big")
                        out.write(buf, 0, n)
                    }
                }
                total > 0
            } ?: false
        }.getOrDefault(false)
        if (!copied) {
            tmp.delete(); error(ctx.getString(R.string.vm_could_not_read_image)); return@withContext null
        }
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(tmp.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
            tmp.delete(); error(ctx.getString(R.string.vm_choose_supported_image)); return@withContext null
        }
        val dest = java.io.File(dir, "icon_${System.currentTimeMillis()}_${(1000..9999).random()}.$ext")
        if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
        dest.toURI().toString()
    }

    private fun pruneOrbitIcons(list: List<OrbitApp> = d.orbit) {
        val dir = java.io.File(ctx.filesDir, "orbit_icons").takeIf { it.isDirectory } ?: return
        val used = list.map { it.icon.trim() }.filter { it.isNotEmpty() }.toSet()
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith("tmp_")) return@forEach
            if (f.toURI().toString() !in used && f.absolutePath !in used) f.delete()
        }
    }

    suspend fun orbitProbe(url: String, base: OrbitApp? = null) =
        withContext(Dispatchers.IO) { Orbit.probe(url, s.orbitTokens(), now(), base, s.orbitIncludePre) }

    private var orbitRefreshJob: Job? = null
    private var orbitRefreshGen = 0

    fun maybeRefreshOrbit(minAgeMs: Long = 5 * 60_000L, forcePreCheck: Boolean = false) {
        if (orbitRefreshing || d.orbit.isEmpty()) return
        if (!upstreamCacheReady.isCompleted) {
            viewModelScope.launch {
                upstreamCacheReady.join()
                maybeRefreshOrbit(minAgeMs, forcePreCheck)
            }
            return
        }
        val t = now()
        val staleIds = d.orbit.filter {
            if (it.paused) return@filter false
            val effectiveCheckedAt = maxOf(it.checkedAt, Orbit.lastUpstreamCheckAt("orbit:${it.id}"))
            val emptyOrDue = it.versions.isEmpty() || (t - effectiveCheckedAt) >= minAgeMs
            val retryErrorDue = it.error != null && (t - effectiveCheckedAt) >= maxOf(minAgeMs, 2 * 60_000L)
            val missingPre = forcePreCheck && (s.orbitIncludePre || it.includePre) &&
                it.versions.none { v -> v.type != "Stable" } && it.id !in orbitPreCheckedInSession
            emptyOrDue || retryErrorDue || missingPre
        }.map { it.id }.toSet()
        if (staleIds.isNotEmpty()) orbitRefresh(staleIds, force = false)
    }

    /** Direct single-app check straight against the Orbit entry's original upstream source. */
    private suspend fun orbitRefreshSingle(id: String): AppItem? {
        upstreamCacheReady.join()
        val cur = d.orbit.firstOrNull { it.id == id } ?: return null
        val checkedPre = s.orbitIncludePre || cur.includePre
        val fresh = withContext(Dispatchers.IO) {
            runCatching { Orbit.refresh(cur, s.orbitTokens(), now(), s.orbitIncludePre) }.getOrNull()
        } ?: return null
        Orbit.markUpstreamChecked("orbit:${cur.id}", fresh.checkedAt)
        var updatedEntry: OrbitApp? = null
        var materiallyChanged = false
        upd { st ->
            materiallyChanged = false
            val nextOrbit = st.orbit.map { existing ->
                if (existing.id != id) existing
                else if (existing.url == fresh.url && existing.apkFilter == fresh.apkFilter && existing.versionRegex == fresh.versionRegex &&
                    existing.releaseFilter == fresh.releaseFilter && existing.includePre == fresh.includePre && existing.verifyLatestTag == fresh.verifyLatestTag &&
                    existing.token == fresh.token) {
                    val merged = existing.copy(
                        name = existing.name.ifBlank { fresh.name },
                        author = existing.author.ifBlank { fresh.author },
                        icon = existing.icon.ifBlank { fresh.icon },
                        about = existing.about.ifBlank { fresh.about },
                        packageName = existing.packageName ?: fresh.packageName,
                        screenshots = existing.screenshots.ifEmpty { fresh.screenshots },
                        versions = fresh.versions,
                        downloads = maxOf(existing.downloads, fresh.downloads),
                        checkedAt = fresh.checkedAt,
                        error = fresh.error,
                    )
                    val changed = merged.copy(checkedAt = existing.checkedAt) != existing
                    if (changed) materiallyChanged = true
                    updatedEntry = if (changed) merged else existing
                    if (changed) merged else existing
                } else existing
            }
            if (materiallyChanged) st.copy(orbit = nextOrbit) else st
        }
        val finalEntry = updatedEntry ?: cur
        if (finalEntry.error == null) {
            orbitResolvedInSession += id
            if (checkedPre) orbitPreCheckedInSession += id
            freshSessionTick.update { it + 1 }
            confirmTick.update { it + 1 }
        } else orbitResolvedInSession -= id
        val item = orbitItem(finalEntry)
        if (finalEntry.error == null) recordRebuildVerdicts(listOf(item))
        if (selectedApp?.id == id) selectedApp = item
        return item
    }

    /** Checks every source (or [ids]) again and keeps what the user edited meanwhile: only versions, downloads, time and errors are taken over. */
    fun orbitRefresh(ids: Set<String>? = null, force: Boolean = true): Job {
        if (orbitRefreshing && !force) return orbitRefreshJob ?: Job().apply { complete() }
        if (orbitRefreshing && ids != null) return viewModelScope.launch { ids.forEach { orbitRefreshSingle(it) } }
        if (force) orbitRefreshJob?.cancel()
        val gen = ++orbitRefreshGen
        val job = viewModelScope.launch {
            orbitRefreshing = true
            if (ids == null) orbitResolvedInSession.clear() else orbitResolvedInSession.removeAll(ids)
            try {
                upstreamCacheReady.join()
                // Opening Orbit starts a refresh of tracked entries. Let tab transition finish first so frames stay smooth.
                delay(ORBIT_REFRESH_START_DELAY_MS)
                val targetList = d.orbit.filter { ids == null || it.id in ids }
                val fresh = withContext(Dispatchers.IO) {
                    Orbit.refreshAll(targetList, s.orbitTokens(), now(), s.orbitIncludePre)
                }.associateBy { it.id }
                val updatedEntries = mutableMapOf<String, OrbitApp>()
                var materiallyChanged = false
                // Comparing every release of every entry and building the new items is too much for one frame
                withContext(Dispatchers.Default) {
                    upd { st ->
                        materiallyChanged = false
                        updatedEntries.clear()
                        val nextOrbit = st.orbit.map { cur ->
                            fresh[cur.id]?.let(cur::withCheck)?.let { merged ->
                                Orbit.markUpstreamChecked("orbit:${cur.id}", merged.checkedAt)
                                val changed = merged.copy(checkedAt = cur.checkedAt) != cur
                                if (changed) materiallyChanged = true
                                val out = if (changed) merged else cur
                                updatedEntries[cur.id] = out
                                out
                            } ?: cur
                        }
                        if (materiallyChanged) st.copy(orbit = nextOrbit) else st
                    }
                }
                if (materiallyChanged) Store.flush()
                orbitResolvedInSession.addAll(updatedEntries.values.filter { it.error == null }.map { it.id })
                if (s.orbitIncludePre) orbitPreCheckedInSession.addAll(updatedEntries.values.filter { it.error == null }.map { it.id })
                val confirmed = withContext(Dispatchers.Default) { updatedEntries.values.filter { it.error == null }.map(::orbitItem) }
                recordRebuildVerdicts(confirmed)
                freshSessionTick.update { it + 1 }
                confirmTick.update { it + 1 }
                selectedApp?.let { sel ->
                    updatedEntries[sel.id]?.let { entry ->
                        selectedApp = orbitItem(entry)
                    }
                }
            } finally {
                if (orbitRefreshGen == gen) orbitRefreshing = false
            }
        }
        orbitRefreshJob = job
        return job
    }

    /** Imported entries land at once, then fill in their details and releases in the background. */
    fun orbitImport(list: List<OrbitApp>) = viewModelScope.launch {
        val incoming = list.distinctBy { it.id }
        // A repo can carry several Obtainium apps; an existing entry is the same app only when source, package and filters match
        // (older entries have URL-only ids, so id equality alone is not enough).
        val fresh = incoming.filter { inc -> d.orbit.none { Orbit.sameEntry(it, inc) } }
        val incompleteExisting = d.orbit.filter {
            !it.paused && incoming.any { inc -> Orbit.sameEntry(it, inc) } &&
                (it.icon.isBlank() || it.about.isBlank() || it.versions.none { v -> v.notes.isNotBlank() })
        }.map { it.id }.toSet()
        val blocked = fresh.mapNotNull { Orbit.refused(it.url, it.name, it.packageName.orEmpty(), it.author) }.distinct()
        val ok = fresh.filter { Orbit.refused(it.url, it.name, it.packageName.orEmpty(), it.author) == null }
        if (blocked.isNotEmpty()) orbitRefuse(blocked.joinToString("\n\n"))
        if (ok.isEmpty()) {
            if (incompleteExisting.isNotEmpty()) orbitRefresh(incompleteExisting, force = true)
            if (blocked.isEmpty()) toast(ctx.getString(R.string.vm_everything_already_in_orbit))
            return@launch
        }
        upd { st -> st.copy(orbit = st.orbit + ok) }; haptic(H.SUCCESS); sound(SoundEvent.ORBIT_ADD); toast(if (ok.size == 1) ctx.getString(R.string.vm_joined_orbit_single, ok[0].name.ifBlank { ctx.getString(R.string.vm_one_app) }) else ctx.getString(R.string.vm_joined_orbit_many, ok.size))
        considerSharePrompt()
        val globalPre = s.orbitIncludePre
        // Every write redraws the Orbit tab and saves the whole list, so finished entries are written together: twelve at a
        // time, or what there is after two seconds on a slow connection.
        val added = ok.associateBy { it.id }
        val ready = mutableMapOf<String, OrbitApp>(); val refused = mutableSetOf<String>()
        var writtenAt = android.os.SystemClock.elapsedRealtime()
        fun write() {
            if (ready.isEmpty() && refused.isEmpty()) return
            val keep = ready.toMap(); val drop = refused.toSet()
            ready.clear(); refused.clear(); writtenAt = android.os.SystemClock.elapsedRealtime()
            upd { st -> st.copy(orbit = st.orbit.mapNotNull { cur ->
                when {
                    cur.id in drop -> null
                    // Edited while its source was being read: keep the edit
                    cur != added[cur.id] -> keep[cur.id]?.let(cur::withCheck) ?: cur
                    else -> keep[cur.id] ?: cur
                }
            }) }
        }
        ok.chunked(3).forEach { batch ->
            val done = batch.map { o -> async(Dispatchers.IO) { runCatching { Orbit.probe(o.url, s.orbitTokens(), now(), o, globalPre) }.getOrDefault(o) } }.awaitAll()
            val drop = done.filter { Orbit.refused(it.url, it.name, it.packageName.orEmpty(), it.author) != null }
            if (drop.isNotEmpty()) orbitRefuse(drop.mapNotNull { Orbit.refused(it.url, it.name, it.packageName.orEmpty(), it.author) }.distinct().joinToString("\n\n"))
            refused += drop.map { it.id }
            done.forEach { if (it.id !in refused) ready[it.id] = it }
            if (ready.size + refused.size >= 12 || android.os.SystemClock.elapsedRealtime() - writtenAt >= 2000) write()
        }
        write()
        scheduleInstalledSync()
    }

    fun refreshInstalledPackagesMap() = viewModelScope.launch {
        val m = withContext(Dispatchers.IO) { tracker.installedInfos() }
        if (m != null) installedPackagesMap = m
    }

    private val installChecks = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** A row that believes an app is not installed asks PackageManager itself, throttled per app. Broadcasts, install
     *  receipts and package-info snapshots can each miss an install — a backgrounded process on Android 11+, an OEM
     *  installer that reports a different version name, a split bundle — and a row must not stay wrong because of it.
     *  Only apps Orion has ever downloaded or installed are checked, so a plain catalog tile costs nothing. When an install
     *  is still plausibly in flight, the check retries on its own instead of waiting for the next recomposition. */
    fun checkInstalledLater(app: AppItem) {
        if (!s.installedVersions[app.id].isNullOrEmpty()) return
        val d0 = d
        val pending = app.id in d0.pendingBuildInstalls || app.id in d0.readyToInstall
        val everTouched = pending || app.id in d0.appLibrary || app.id in d0.pendingCleanup || app.id in s.installedBuilds
        if (!everTouched) return
        val t = now()
        if (t - (installChecks[app.id] ?: 0L) < 5_000L) return
        if (installChecks.size > 400) installChecks.clear()
        installChecks[app.id] = t
        viewModelScope.launch(Dispatchers.IO) {
            repeat(if (pending) 4 else 1) { attempt ->
                if (attempt > 0) delay(2_500L)
                val pkgs = packageCandidates(app, s.resolvedPackageNames[app.id])
                if (pkgs.isEmpty()) return@launch
                val hit = pkgs.any { runCatching { tracker.appInfo(it).installed }.getOrDefault(false) }
                if (hit) {
                    // The phone has it: record it through the normal sync instead of a second, parallel code path.
                    withContext(Dispatchers.Main) { runCatching { syncInstalledApps() } }
                    return@launch
                }
            }
        }
    }

    fun allExternalCatalogApps(): List<AppItem> {
        val cats = shizuCache?.categories.orEmpty()
        val relay = shizuCache?.apps.orEmpty().map { ShizuRepo.toAppItem(it, resolvedShizuDetailCache[it.slug], cats) }
        val magisk = magiskCache?.modules.orEmpty().map { it.toAppItem() }
        return (resolvedExternalCache.values + relay + magisk).distinctBy { it.id }
    }

    fun openRelayApp(summary: ShizuAppSummary, from: String = "relay") {
        val cats = shizuCache?.categories.orEmpty()
        val id = "shizu:${summary.slug}"
        val cached = resolvedExternalCache[id]
        val initial = cached ?: relayPrepared?.itemsBySlug?.get(summary.slug) ?: ShizuRepo.toAppItem(summary, resolvedShizuDetailCache[summary.slug], cats)
        externalApps[id] = initial
        showSelectedApp(initial, from)
        if (cached != null && cached.variants.isNotEmpty()) return
        val token = ++resolveExternalToken
        resolvingExternalId = id
        viewModelScope.launch {
            try {
                val (det, resolved) = ShizuRepo.resolveDetailAndItem(summary, resolvedShizuDetailCache[summary.slug], cats, s.orbitTokens())
                if (det != null) { resolvedShizuDetailCache[summary.slug] = det; shizuDetailVersion++ }
                resolvedExternalCache[id] = resolved
                externalApps[id] = resolved
                if (selectedApp?.id == id) selectedApp = resolved
            } finally {
                if (resolveExternalToken == token && resolvingExternalId == id) resolvingExternalId = null
            }
        }
    }

    fun downloadRelay(summary: ShizuAppSummary) {
        val cats = shizuCache?.categories.orEmpty()
        val id = "shizu:${summary.slug}"
        val cached = resolvedExternalCache[id]
        if (cached != null && cached.downloadUrl != "#") {
            externalApps[id] = cached
            download(cached)
            return
        }
        val token = ++resolveExternalToken
        resolvingExternalId = id
        viewModelScope.launch {
            val (det, resolved) = try {
                ShizuRepo.resolveDetailAndItem(summary, resolvedShizuDetailCache[summary.slug], cats, s.orbitTokens())
            } finally {
                if (resolveExternalToken == token && resolvingExternalId == id) resolvingExternalId = null
            }
            if (det != null) { resolvedShizuDetailCache[summary.slug] = det; shizuDetailVersion++ }
            resolvedExternalCache[id] = resolved
            externalApps[id] = resolved
            if (resolved.downloadUrl != "#" || resolved.variants.isNotEmpty()) download(resolved)
            else error(ctx.getString(R.string.vm_relay_no_direct_apk, summary.name))
        }
    }

    fun openMagiskModule(m: MagiskModule, from: String = "magisk") {
        val id = "magisk:${m.id}"
        val cached = resolvedExternalCache[id]
        val initial = cached ?: m.toAppItem()
        externalApps[id] = initial
        showSelectedApp(initial, from)
        if (cached != null && cached.variants.isNotEmpty() && cached.downloadUrl.lowercase().substringBefore('?').endsWith(".zip")) return
        val token = ++resolveExternalToken
        resolvingExternalId = id
        viewModelScope.launch {
            try {
                val (_, resolved) = MagiskRepo.resolveModuleItem(m, s.orbitTokens())
                resolvedExternalCache[id] = resolved
                externalApps[id] = resolved
                if (selectedApp?.id == id) selectedApp = resolved
            } finally {
                if (resolveExternalToken == token && resolvingExternalId == id) resolvingExternalId = null
            }
        }
    }

    fun downloadMagisk(m: MagiskModule) {
        val id = "magisk:${m.id}"
        val direct = resolvedExternalCache[id] ?: m.toAppItem()
        if (direct.downloadUrl.lowercase().substringBefore('?').endsWith(".zip")) {
            externalApps[id] = direct
            download(direct)
            return
        }
        val token = ++resolveExternalToken
        resolvingExternalId = id
        viewModelScope.launch {
            val resolved = try {
                MagiskRepo.resolveModuleItem(m, s.orbitTokens()).second
            } finally {
                if (resolveExternalToken == token && resolvingExternalId == id) resolvingExternalId = null
            }
            resolvedExternalCache[id] = resolved
            externalApps[id] = resolved
            if (resolved.downloadUrl != "#" || resolved.variants.isNotEmpty()) download(resolved)
            else openMagiskModule(m, "magisk")
        }
    }

    fun shizuItemsForBundles(): List<AppItem> {
        val prep = relayPrepared
        val cats = shizuCache?.categories.orEmpty()
        return (prep?.apps ?: shizuCache?.apps.orEmpty().filterNot(ShizuRepo::isAppStoreApp))
            .map { resolvedExternalCache["shizu:${it.slug}"] ?: prep?.itemsBySlug?.get(it.slug) ?: ShizuRepo.toAppItem(it, resolvedShizuDetailCache[it.slug], cats) }
    }

    private var relayMemoKey: List<Any?> = emptyList()
    private var relayMemoValue: List<AppItem> = emptyList()

    /** The Relay catalog as store items, rebuilt only when its data or a detail fetch changes. */
    @Synchronized fun relayItems(): List<AppItem> {
        val key = listOf(shizuCache, shizuDetailVersion, relayPrepared, resolvedExternalCache.size)
        if (key != relayMemoKey) {
            relayMemoKey = key
            relayMemoValue = if (shizuCache == null && relayPrepared == null) emptyList() else shizuItemsForBundles()
        }
        return relayMemoValue
    }

    /** Installed state and update checks work from this list: the catalog, Orbit, and the Relay catalog that used to live on its own. */
    fun installedUniverse(): List<AppItem> = (allApps() + relayItems()).distinctBy { it.id }

    /** Everything My Apps can list: the catalog, Orbit, and the Relay catalog as one set. */
    fun myAppsUniverse(): List<AppItem> {
        // Two signals, because the row is hidden when it carries no record at all: `installed` is the recorded install, and
        // `touched` covers a downloaded file or a ready APK. Whichever listing has them is the one My Apps shows, so an app
        // installed from Relay keeps both its row and its own page.
        val d0 = d
        val touched = HashSet<String>(d0.appLibrary.size + d0.readyToInstall.size + d0.pendingCleanup.size + 8)
        touched += d0.appLibrary.keys; touched += d0.readyToInstall.keys; touched += d0.pendingCleanup.keys
        touched += s.installedVersions.keys
        return mergeCatalogTwins(allApps(), relayItems(), s.installedVersions.keys, touched, s.installProvenance)
    }

    fun prefetchShizuHeroDetails(slugs: List<String>) {
        val todo = slugs.distinct().take(5).filter { !resolvedShizuDetailCache.containsKey(it) && prefetchedShizuSlugs.add(it) }
        if (todo.isEmpty()) return
        viewModelScope.launch {
            var changed = false
            todo.forEach { slug ->
                val det = runCatching { withTimeoutOrNull(4500L) { ShizuRepo.fetchDetail(slug) } }.getOrNull()
                if (det != null) {
                    resolvedShizuDetailCache[slug] = det
                    changed = true
                }
            }
            if (changed) shizuDetailVersion++
        }
    }

    private var shizuCacheInitJob: Job? = null

    fun refreshShizukuRunning() = viewModelScope.launch {
        shizukuRunning = withContext(Dispatchers.IO) { tracker.shizukuRunning() }
    }

    fun ensureShizuLoaded(fromBackground: Boolean = false) {
        refreshShizukuRunning()
        val current = shizuCache
        if (current != null) {
            if (!fromBackground && now() - current.fetchedAt > 30 * 60_000L && !shizuRefreshing) refreshShizu(force = false)
            return
        }
        if (shizuCacheInitJob?.isActive == true) {
            if (!fromBackground && !shizuLoading) shizuLoading = true
            return
        }
        if (!fromBackground) shizuLoading = true
        shizuCacheInitJob = viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) { ShizuRepo.loadCached(ctx) }
            if (cached != null && cached.apps.isNotEmpty() && shizuCache == null) {
                shizuCache = cached
                shizuLoading = false
            }
            val stale = cached == null || cached.apps.isEmpty() || now() - cached.fetchedAt > 30 * 60_000L
            if (stale) refreshShizu(force = false)
            else shizuLoading = false
        }
    }

    fun refreshShizu(force: Boolean = true) = viewModelScope.launch {
        if (shizuRefreshing) return@launch
        if (force) shizuRefreshing = true else if (shizuCache == null) shizuLoading = true
        shizuError = null
        try {
            val fresh = ShizuRepo.syncAll(ctx, noStore = force)
            if (fresh.apps.isNotEmpty()) shizuCache = fresh
            else if (shizuCache == null) shizuError = ctx.getString(R.string.vm_relay_empty_catalog)
        } catch (e: Exception) {
            if (shizuCache == null) shizuError = e.message ?: ctx.getString(R.string.vm_relay_load_failed)
            else toast(ctx.getString(R.string.vm_relay_refresh_failed))
        } finally {
            shizuLoading = false; shizuRefreshing = false
        }
    }

    fun addRelayToOrbit(summary: ShizuAppSummary, detail: ShizuAppDetail? = null) {
        val cats = shizuCache?.categories.orEmpty()
        val cachedDetail = detail ?: resolvedShizuDetailCache[summary.slug]
        val preItem = ShizuRepo.toAppItem(summary, cachedDetail, cats)
        Orbit.findForCatalog(d.orbit, preItem)?.let { toast(ctx.getString(R.string.orbit_name_already_in_orbit, summary.name)); return }

        fun saveFrom(d0: ShizuAppDetail?) {
            val item = ShizuRepo.toAppItem(summary, d0, cats)
            Orbit.findForCatalog(d.orbit, item)?.let { toast(ctx.getString(R.string.orbit_name_already_in_orbit, summary.name)); return }
            val trackUrl = ShizuRepo.trackUrl(summary, d0) ?: run { toast(ctx.getString(R.string.vm_relay_no_trackable_url, summary.name)); return }
            val entry = Orbit.fromCatalogApp(item.copy(repoUrl = trackUrl), now())
                ?: OrbitApp(id = Orbit.idFor(trackUrl), url = trackUrl, name = d0?.name ?: summary.name, author = d0?.authorName ?: summary.authorName.orEmpty(), icon = ShizuRepo.iconUrl(d0?.iconHash ?: summary.iconHash), about = d0?.description ?: summary.description, packageName = d0?.packageName ?: summary.packageName, addedAt = now())
            Orbit.refused(entry.url, entry.name, entry.packageName.orEmpty(), entry.author)?.let { orbitRefuse(it); return }
            orbitSave(entry); haptic(H.SUCCESS); toast(ctx.getString(R.string.vm_added_to_orbit, entry.name.ifBlank { summary.name }))
            viewModelScope.launch {
                val probed = runCatching { orbitProbe(entry.url, entry) }.getOrNull() ?: return@launch
                if (d.orbit.none { it.id == entry.id }) return@launch
                upd { st -> st.copy(orbit = st.orbit.map { if (it.id == entry.id) it.copy(versions = probed.versions.ifEmpty { it.versions }, downloads = maxOf(it.downloads, probed.downloads), checkedAt = probed.checkedAt, error = probed.error) else it }) }
            }
        }

        if (cachedDetail != null || ShizuRepo.trackUrl(summary, null) != null) {
            saveFrom(cachedDetail)
            return
        }
        viewModelScope.launch {
            val fetched = runCatching { ShizuRepo.fetchDetail(summary.slug) }.getOrNull()?.also {
                resolvedShizuDetailCache[summary.slug] = it
                shizuDetailVersion++
            }
            saveFrom(fetched)
        }
    }

    fun ensureMagiskLoaded() {
        if (magiskCache == null && !magiskLoading) {
            val cached = MagiskRepo.loadCached(ctx)
            if (cached != null && cached.modules.isNotEmpty()) magiskCache = cached
            val missingAllSizes = cached != null && cached.modules.isNotEmpty() && cached.modules.all { it.size == null }
            val stale = cached == null || missingAllSizes || now() - cached.fetchedAt > 30 * 60_000L
            if (stale) refreshMagisk(force = false)
        }
        if (s.rootMode) refreshInstalledMagisk()
    }

    fun refreshMagisk(force: Boolean = true) = viewModelScope.launch {
        if (magiskRefreshing) return@launch
        if (force) magiskRefreshing = true else if (magiskCache == null) magiskLoading = true
        magiskError = null
        try {
            val fresh = MagiskRepo.syncAll(ctx, noStore = force)
            if (fresh.modules.isNotEmpty()) magiskCache = fresh
            else if (magiskCache == null) magiskError = ctx.getString(R.string.vm_magisk_empty_catalog)
            if (s.rootMode) installedMagisk = MagiskRepo.probeInstalledModules()
        } catch (e: Exception) {
            if (magiskCache == null) magiskError = e.message ?: ctx.getString(R.string.vm_magisk_load_failed)
            else toast(ctx.getString(R.string.vm_magisk_refresh_failed))
        } finally {
            magiskLoading = false; magiskRefreshing = false
        }
    }

    fun refreshInstalledMagisk() = viewModelScope.launch {
        if (s.rootMode) installedMagisk = MagiskRepo.probeInstalledModules()
        else installedMagisk = emptyMap()
    }

    fun flashMagiskZip(app: AppItem, fileName: String) = viewModelScope.launch {
        askToFlash(app, fileName)
    }

    /** Checks that the file is a root module, then asks. [confirmFlash] does the flashing. */
    private suspend fun askToFlash(app: AppItem, fileName: String) {
        if (!s.rootMode) {
            toast(ctx.getString(R.string.vm_magisk_enable_root_hint), 5000, ctx.getString(R.string.detail_export_zip)) {
                exportApk(app, fileName)
            }
            return
        }
        val f = Downloads.file(fileName)
        if (f == null || !f.exists()) { error(ctx.getString(R.string.vm_magisk_zip_missing)); return }
        val module = withContext(Dispatchers.IO) { MagiskRepo.moduleInZip(f) }
        if (module == null) {
            haptic(H.WARNING); sound(SoundEvent.INSTALL_BLOCKED)
            installIssue = InstallIssue(app, ctx.getString(R.string.magisk_not_a_module_title), ctx.getString(R.string.magisk_not_a_module_body, app.name))
            return
        }
        flashAsk = flashAsk.filterNot { it.app.id == app.id } + FlashAsk(app, fileName, module)
    }

    fun dismissFlash(ask: FlashAsk) { flashAsk = flashAsk - ask }

    fun confirmFlash(ask: FlashAsk) = viewModelScope.launch {
        val (app, fileName) = ask
        dismissFlash(ask)
        val f = Downloads.file(fileName)
        if (f == null || !f.exists()) { error(ctx.getString(R.string.vm_magisk_zip_missing)); return@launch }
        flashingId = app.id; haptic(H.HEAVY)
        val res = MagiskRepo.flashModuleZip(ctx, f)
        flashingId = null
        res.onSuccess { msg ->
            haptic(H.SUCCESS); sound(SoundEvent.APP_INSTALL)
            upd { st -> st.recordInstalled(app.id, app.latestVersion, fileName, now()).copy(readyToInstall = st.readyToInstall - app.id) }
            refreshInstalledMagisk()
            toast("${app.name}: $msg", 7000)
        }.onFailure { e ->
            haptic(H.ERROR); sound(SoundEvent.INSTALL_BLOCKED)
            error(e.message ?: ctx.getString(R.string.vm_magisk_flash_failed))
        }
    }

    fun removeMagiskModule(m: MagiskModule) = viewModelScope.launch {
        if (!s.rootMode) { toast(ctx.getString(R.string.vm_magisk_root_required_remove)); return@launch }
        MagiskRepo.toggleRemoveModule(ctx, m.id).onSuccess { msg ->
            haptic(H.SUCCESS); sound(SoundEvent.APP_UNINSTALL)
            toast("${m.displayName}: $msg")
            refreshInstalledMagisk()
        }.onFailure { e -> error(e.message ?: ctx.getString(R.string.vm_magisk_remove_failed)) }
    }

    fun addMagiskToOrbit(m: MagiskModule) {
        val item = m.toAppItem()
        Orbit.findForCatalog(d.orbit, item)?.let { toast(ctx.getString(R.string.orbit_name_already_in_orbit, m.displayName)); return }
        val entry = m.toOrbitApp(now()) ?: run { toast(ctx.getString(R.string.vm_magisk_no_trackable_url, m.displayName)); return }
        orbitSave(entry); haptic(H.SUCCESS); toast(ctx.getString(R.string.vm_added_to_orbit, entry.name))
        viewModelScope.launch {
            val probed = runCatching { orbitProbe(entry.url, entry) }.getOrNull() ?: return@launch
            if (d.orbit.none { it.id == entry.id }) return@launch
            upd { st -> st.copy(orbit = st.orbit.map { if (it.id == entry.id) it.copy(versions = probed.versions.ifEmpty { it.versions }, downloads = maxOf(it.downloads, probed.downloads), checkedAt = probed.checkedAt, error = probed.error) else it }) }
        }
    }

    /** Shares an Orbit app with everyone: opens the same ready GitHub issue the submission form makes, and counts as a contribution. */
    fun orbitPublish(o: OrbitApp) {
        val body = pretty.encodeToString(kotlinx.serialization.json.JsonArray.serializer(), kotlinx.serialization.json.JsonArray(listOf(Orbit.catalogJson(o))))
        tracker.open(submissionIssueUrl(body, 1, o.name, STORE_VERSION))
        set { it.registerSubmission(now()) }
        upd { st -> st.copy(orbit = st.orbit.map { if (it.id == o.id) it.copy(published = true) else it }) }
        haptic(H.SUCCESS); sound(SoundEvent.APP_SUBMIT)
    }
    // endregion

    fun magiskModuleFor(appId: String): MagiskModule? {
        val raw = appId.removePrefix("magisk:")
        return magiskCache?.modules?.firstOrNull { it.id == raw }
    }

    fun dismissDockCoach() {
        if (!dockCoach) return
        dockCoach = false
        set { it.copy(doubleDockGuideSeen = true) }
    }

    fun switchDock(target: Int, fromBar: Boolean = false) {
        val next = target.coerceIn(0, 1)
        if (!s.dock2Enabled && next == 1) return
        if (activeDock != next) {
            activeDock = next
            val firstKey = firstTabKeyForDock(s, next)
            val firstTab = firstKey?.let { key -> Tab.entries.firstOrNull { it.name.equals(key, ignoreCase = true) } }
            if (firstTab != null && firstTab != tab) {
                val was = tab
                val carried = if (was.platform != null && firstTab.platform != null) tabState.query else ""
                tab = firstTab
                if (carried.isNotEmpty()) tabUpd { it.copy(query = carried) }
                if (firstTab == Tab.SHIZU) ensureShizuLoaded()
                if (firstTab == Tab.ORBIT) maybeRefreshOrbit(minAgeMs = 2 * 60_000L)
                if (firstTab.platform != null) followTab()
            }
            haptic(H.SELECTION, click = false)
            sound(if (fromBar) SoundEvent.DOCK_SWIPE_LEFT else SoundEvent.DOCK_SWIPE_UP)
            if (dockCoach) { dismissDockCoach(); haptic(H.SUCCESS) }
        }
    }

    fun navTo(t: Tab) {
        val k = t.name.lowercase()
        if (t != Tab.ABOUT && k in s.hiddenTabs) return
        val (_, d2) = s.activeDocks()
        if (t != Tab.ABOUT && k in d2 && !s.dock2Enabled) return
        haptic(H.LIGHT); val was = tab; val carried = if (was.platform != null && t.platform != null && t != was) tabState.query else ""
        tab = t
        // What was typed in the search box follows the user to the other store tab, so a search made on one tab can be
        // repeated on another without retyping.
        if (carried.isNotEmpty()) tabUpd { it.copy(query = carried) }
        activeDock = if (t != Tab.ABOUT && k in d2) 1 else 0
        if (t == Tab.SHIZU) ensureShizuLoaded()
        if (t == Tab.ORBIT) maybeRefreshOrbit(minAgeMs = 2 * 60_000L)
        if (t != was && t.platform != null) followTab()
    }

    /** New & Updated and the show-all lists are shared by the store tabs, so switching platforms refills them for the new one
     *  (New & Updated stays open, now with PC or TV apps). A collection's own list has no twin on another platform: back to its home. */
    private fun followTab() {
        when {
            expandedView == "new_updated" -> platformApps().reversed().take(18).let { if (it.isEmpty()) clearExpanded() else expandedApps = it }
            showAllSorted && viewAllApps != null -> if (returnToExpanded == "new_updated") viewAllApps = platformApps().reversed() else { clearExpanded(); returnToExpanded = null }
        }
    }

    fun toggleTheme() {
        val next = when { s.theme == "system" -> "light"; s.theme == "light" -> "dusk"; s.theme == "dusk" -> "dark"; s.isOled -> "system"; else -> "oled" }
        set { it.copy(theme = next, isOled = next == "oled") }; haptic(H.MEDIUM)
    }

    fun titleClick() {
        if (s.isDevUnlocked) { toast(ctx.getString(R.string.vm_already_a_developer)); return }
        devClicks++; val left = 7 - devClicks
        if (left in 1..4) { toast(ctx.getString(R.string.vm_you_are_steps_away_from_being, left)); haptic(H.LIGHT) }
        if (devClicks >= 7) { set { it.withDevUnlocked(true) }; toast(ctx.getString(R.string.vm_you_are_now_a_developer)); haptic(H.SUCCESS); devClicks = 0 }
    }

    fun profileClick(view: String? = null, index: Int? = null) {
        if (view == "badges") { profileView = "badges"; badgeIndex = index; open(Overlay.PROFILE_STATS); haptic(H.LIGHT); return }
        badgeIndex = null
        if (++eggClicks >= 7) {
            // The egg only unlocks its badge: counting it as an ad watch made 7 taps worth 40 XP, endlessly.
            tracker.open(config?.easterEggUrl ?: Defaults.EASTER_EGG); eggClicks = 0
            set { it.unlockLegend() }; haptic(H.SUCCESS)
        } else haptic(H.LIGHT)
    }
    fun openProfileStats() { profileView = "profile"; badgeIndex = null; open(Overlay.PROFILE_STATS) }

    private fun clearExpanded() { expandedView = null; expandedApps = emptyList(); viewAllApps = null; showAllSorted = false }
    private fun tabUpd(fn: (TabViewState) -> TabViewState) { upd { it.withTab(tab.key(), fn) }; refreshVisible() }

    /** Category, sort and favorites taps recompute the current tab right here, so the next frame already shows the new list.
     *  Waiting on the background pass showed the old list (or home) for a beat and then shuffled it. Typing stays debounced off-thread. */
    private fun refreshVisible() {
        val ts = tabState; val all = allApps()
        if (ts.query.isNotEmpty() || all.isEmpty()) return
        val p = tab.targetPlatform(); val hidden = s.hiddenApps; val os = pcOsFilter
        visibleBy = visibleBy + (p to CatalogProcessor.search("", ts.category, displaySort(s.storeLayout, ts), all.filter { it.platform == p && it.id !in hidden && (p != Platform.PC || matchesPcOs(it, os)) }))
    }

    fun filterPcOs(os: String) { pcOsFilter = os; refreshVisible() }

    fun restoreBrowse() { clearExpanded(); pcOsFilter = "All"; tabUpd { it.copy(query = "", category = "All", filterFavorites = false, sort = SortOption.NEWEST) } }
    fun search(q: String) { clearExpanded(); returnToExpanded = null; tabUpd { it.copy(query = q) } }
    fun filterCategory(c: String) { clearExpanded(); tabUpd { it.copy(category = c) } }
    fun categoryNavigate(c: String) {
        haptic(H.SELECTION); clearExpanded(); returnToExpanded = null
        tabUpd { it.copy(category = c, sort = if (it.sort == SortOption.HOME) SortOption.NEWEST else it.sort) }
    }
    fun openMusicCategory() {
        navTo(Tab.ANDROID)
        clearExpanded(); returnToExpanded = null
        tabUpd { it.copy(query = "", category = "Music", sort = if (it.sort == SortOption.HOME) SortOption.NEWEST else it.sort) }
    }
    fun sort(o: SortOption) {
        clearExpanded()
        if (s.storeLayout == "modern" && o == SortOption.HOME) { restoreBrowse(); return }
        tabUpd { it.copy(sort = o) }
    }
    fun toggleFavorites() { haptic(H.SELECTION); tabUpd { it.copy(filterFavorites = !it.filterFavorites) } }
    fun toggleFavorite(id: String) {
        val adding = id !in d.favorites
        haptic(H.LIGHT, click = !adding)
        if (adding) sound(SoundEvent.WISHLIST_ADD)
        upd { it.toggleFavorite(id) }
    }
    fun showAll() { expandedView = null; expandedApps = emptyList(); returnToExpanded = null; viewAllApps = null; showAllSorted = true }

    private fun platformApps() = allApps().filter { it.platform == tab.targetPlatform() && it.id !in s.hiddenApps && (tab.targetPlatform() != Platform.PC || matchesPcOs(it, pcOsFilter)) }
    fun showCollectionAll(c: StoreCollection) {
        if (c.id == "new_updated") {
            val list = platformApps().reversed().take(18)
            if (list.isEmpty()) { expandedView = null; expandedApps = emptyList(); viewAllApps = null; showAllSorted = true; tabUpd { it.copy(sort = SortOption.NEWEST) }; return }
            showAllSorted = false; viewAllApps = null; expandedView = "new_updated"; expandedApps = list; return
        }
        expandedView = null; expandedApps = emptyList()
        viewAllApps = if (c.id == "updates-available") storeUpdatesFor(tab.targetPlatform()) else c.apps
        showAllSorted = true
    }
    fun expandedMore() { returnToExpanded = expandedView; expandedView = null; viewAllApps = platformApps().reversed(); showAllSorted = true; tabUpd { it.copy(sort = SortOption.NEWEST) } }

    private var favCache: Triple<List<AppItem>, List<String>, List<AppItem>>? = null
    /** Favorites-filtered list is reused while the tab list and favorites are unchanged, so recompositions skip the filter and keep a stable reference. */
    fun visibleForTab(): List<AppItem> {
        val v = visible
        if (!tabState.filterFavorites) return v
        val fav = d.favorites
        favCache?.let { (cv, cf, out) -> if (cv === v && cf === fav) return out }
        return fav.toSet().let { f -> v.filter { it.id in f } }.also { favCache = Triple(v, fav, it) }
    }
    fun classicApps() = if (showAllSorted) viewAllApps ?: visibleForTab() else visibleForTab()
    fun showModernHome() = s.storeLayout == "modern" && isModernHome(tabState)

    private val modernColsByTab = HashMap<String, Pair<List<Any?>, List<StoreCollection>>>()
    fun modernCollections(): List<StoreCollection> {
        if (showAllSorted || !showModernHome()) return emptyList()
        val sort = effectiveSort
        val p = tab.targetPlatform()
        val vis = visibleForTab()
        val cols = collections
        val updatesForP = storeUpdatesFor(p)
        val bundles = s.customBundles
        val ctxNow = resCtx
        val key = listOf(tab, sort, cols, updatesForP, bundles, vis, ctxNow, d.apps, lookup, s.removedBundleApps, s.extraBundleApps)
        // Kept per tab and sort, so coming back to a tab reuses the home it already built instead of assembling it again
        // while the switch is being felt.
        val cacheId = tab.key() + "|" + sort.name
        modernColsByTab[cacheId]?.let { (k, v) -> if (k == key) return v }
        val result = if (sort != SortOption.HOME) {
            sortedModernCollections(vis, sort, ctx = ctxNow)
        } else {
            val withUpdates = injectAfterHero(cols, if (tab == Tab.ANDROID || tab == Tab.TV && Device.isTv) updatesCollection(updatesForP, ctxNow) else null)
            if (bundles.isEmpty()) withUpdates
            else {
                val local = bundles.map { cb ->
                    val resolved = cb.appIds.mapNotNull { id -> (lookup[id] ?: findAnyApp(id))?.takeIf { it.platform == p } }
                    BundleItem(cb.id, cb.title, cb.description, cb.appIds, resolved, badge = ctx.getString(R.string.vm_local), icon = cb.icon)
                }.filter { resolveBundleApps(it).any { app -> app.platform == p } }
                if (local.isEmpty()) withUpdates
                else {
                    val idx = withUpdates.indexOfFirst { it.type == CollectionType.RECOMMENDATION_BUNDLES }
                    if (idx == -1) injectAfterHero(withUpdates, StoreCollection("recommendation_bundles_local", ctx.getString(R.string.vm_recommended_app_bundles), CollectionType.RECOMMENDATION_BUNDLES, ctx.getString(R.string.vm_curated_picks_for_your_platform), bundles = local))
                    else withUpdates.toMutableList().also { l -> val t = l[idx]; val ids = t.bundles.map { it.id }.toSet(); l[idx] = t.copy(bundles = t.bundles + local.filter { it.id !in ids }) }
                }
            }
        }
        modernColsByTab[cacheId] = key to result
        if (modernColsByTab.size > 6) modernColsByTab.keys.filter { it != cacheId }.forEach { modernColsByTab.remove(it) }
        return result
    }

    fun canResetBrowse() = expandedView != null || if (s.storeLayout == "modern") effectiveSort != SortOption.HOME
        else tabState.let { it.category != "All" || it.query.isNotEmpty() || it.filterFavorites || it.sort != SortOption.NEWEST }
    val sortControl get() = effectiveSort.let { if (s.storeLayout == "modern" && it == SortOption.HOME) SortOption.NEWEST else it }

    /** Hardware back for non-sheet state, in App.tsx handleBack order. Returns false when the activity should finish. */
    fun back(): Boolean {
        when {
            forcedBlocking && forcedTest == null -> return false
            forcedTest != null -> forcedTest = null
            expandedView != null -> { expandedView = null; expandedApps = emptyList() }
            showAllSorted -> {
                showAllSorted = false; viewAllApps = null
                if (returnToExpanded == "new_updated") { expandedView = "new_updated"; expandedApps = platformApps().reversed().take(18); returnToExpanded = null }
            }
            canResetBrowse() && tab.platform != null -> restoreBrowse()
            tab != homeTab -> tab = homeTab
            else -> return false
        }
        return true
    }
    // endregion
}
