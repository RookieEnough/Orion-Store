package com.orion.store.platform

import android.accessibilityservice.AccessibilityService
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.orion.store.OrionActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.ArrayDeque

/**
 * Automatic cache clearing across the phone via AccessibilityService + system-wide overlay.
 *
 * Android gives no non-system/non-root app permission to wipe another app's private cache directly, so
 * the safe user-space path is automating Settings -> App info -> Storage -> Clear cache one app at a
 * time while displaying an accessibility overlay window (`TYPE_ACCESSIBILITY_OVERLAY`) over Settings so
 * accidental touches cannot interfere.
 *
 * Strict safety guarantees:
 *  - Only acts while explicitly started from Sweep (`state.value.running == true`).
 *  - Only inspects recognized Settings / App Details packages; all other windows are ignored.
 *  - Explicitly refuses to click "Clear data", "Clear storage", "Clear all data", "Manage space",
 *    "Uninstall", or "Force stop". Only Clear cache (and safe cache confirmation dialogs) can be clicked.
 */
object CacheCleaner {

    enum class Phase {
        IDLE,
        OPENING_APP_INFO,
        FINDING_STORAGE,
        OPENING_STORAGE,
        FINDING_CACHE_BTN,
        CLICKING_CLEAR_CACHE,
        CONFIRMING_DIALOG,
        ALREADY_EMPTY,
        DONE,
    }

    data class Target(val pkg: String, val label: String = pkg, val cacheBytes: Long = 0L)

    data class ProgressState(
        val running: Boolean = false,
        val total: Int = 0,
        val done: Int = 0,
        val cleared: Int = 0,
        val skipped: Int = 0,
        val freedBytes: Long = 0L,
        val currentPkg: String? = null,
        val currentLabel: String? = null,
        val currentCacheBytes: Long = 0L,
        val phase: Phase = Phase.IDLE,
        val detail: String = "",
    ) {
        val progress: Float get() = if (total <= 0) 0f else done.toFloat() / total
    }

    private enum class ClearOutcome { CLEARED, ALREADY_EMPTY, SKIPPED }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(ProgressState())
    val state: StateFlow<ProgressState> = _state.asStateFlow()

    // Convenience accessors kept aligned with ProgressState for callers outside Compose.
    val running: Boolean get() = _state.value.running
    val total: Int get() = _state.value.total
    val done: Int get() = _state.value.done
    val cleared: Int get() = _state.value.cleared
    val skipped: Int get() = _state.value.skipped
    val freedBytes: Long get() = _state.value.freedBytes
    val currentPkg: String? get() = _state.value.currentPkg

    fun progress(): Float = _state.value.progress

    private var job: Job? = null
    private var appCtx: Context? = null
    private var service: CacheCleanerService? = null
    private var overlay: CacheCleanerOverlay? = null
    private val events = MutableSharedFlow<Unit>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Reported cache byte size when Settings already disabled Clear cache; avoids re-queuing un-clearable baseline until it grows. */
    private val nonClearableBaseline = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun isEligible(pkg: String, cacheBytes: Long): Boolean {
        val base = nonClearableBaseline[pkg] ?: return true
        return cacheBytes > base + 128L * 1024L
    }

    private var cacheLabels: List<String> = emptyList()
    private var storageLabels: List<String> = emptyList()
    private var confirmLabels: List<String> = emptyList()
    private var forbiddenLabels: List<String> = emptyList()

    /** Settings and OEM App Details packages that host "Clear cache". */
    internal val SETTINGS_PKGS = setOf(
        "com.android.settings",
        "com.miui.securitycenter",
        "com.oplus.appdetail",
        "com.coloros.appdetail",
        "com.huawei.systemmanager",
        "com.iqoo.secure",
        "com.vivo.permissionmanager",
    )

    private val FORBIDDEN_FALLBACKS = listOf(
        "clear data", "clear all data", "clear storage", "clear user data",
        "delete data", "manage space", "manage storage", "uninstall", "force stop",
    )

    private val CACHE_BTN_FALLBACKS = listOf(
        "clear cache", "clean cache", "delete cache", "empty cache",
    )

    private val STORAGE_ROW_FALLBACKS = listOf(
        "storage & cache", "storage and cache", "storage usage", "storage space", "storage & memory", "storage",
    )

    internal fun attach(s: CacheCleanerService) {
        service = s
        overlay?.hide()
        overlay = CacheCleanerOverlay(s)
        if (_state.value.running) overlay?.show()
    }

    internal fun detach(s: CacheCleanerService) {
        if (service === s) {
            overlay?.hide()
            overlay = null
            service = null
            if (_state.value.running) stop()
        }
    }

    internal fun onSettingsEvent() {
        events.tryEmit(Unit)
    }

    /** True once the user has switched the service on in Settings > Accessibility. */
    fun enabled(ctx: Context): Boolean = runCatching {
        val enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = "${ctx.packageName}/${CacheCleanerService::class.java.name}"
        enabled.split(':').any { it.equals(me, ignoreCase = true) }
    }.getOrDefault(false)

    /** True while the system has the service bound, i.e. a run can actually start. */
    fun ready(): Boolean = service != null

    fun accessibilityIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun resolveLabels(ctx: Context) {
        val cache = LinkedHashSet<String>()
        val storage = LinkedHashSet<String>()
        val confirm = LinkedHashSet<String>()
        val forbidden = LinkedHashSet<String>()

        for (pkg in SETTINGS_PKGS) {
            runCatching {
                val res = ctx.packageManager.getResourcesForApplication(pkg)
                for (id in listOf("clear_cache_btn_text", "clear_cache", "clear_cache_button", "cache_delete", "app_manager_clear_cache", "storage_clear_cache", "clean_cache")) {
                    val r = res.getIdentifier(id, "string", pkg)
                    if (r != 0) cache += res.getString(r)
                }
                for (id in listOf("storage_label", "storage_settings_title", "storage_settings", "app_storage", "storage_title", "storage_use", "storage_and_cache", "storage_space")) {
                    val r = res.getIdentifier(id, "string", pkg)
                    if (r != 0) storage += res.getString(r)
                }
                for (id in listOf("clear_user_data_text", "clear_data", "clear_all_data", "manage_space_text", "uninstall_text", "force_stop")) {
                    val r = res.getIdentifier(id, "string", pkg)
                    if (r != 0) forbidden += res.getString(r)
                }
            }
        }
        runCatching { confirm += ctx.getString(android.R.string.ok) }

        cache += CACHE_BTN_FALLBACKS
        storage += STORAGE_ROW_FALLBACKS
        confirm += listOf("OK", "Clear", "Clear cache", "Clean")
        forbidden += FORBIDDEN_FALLBACKS

        cacheLabels = cache.map { norm(it) }.filter { it.isNotEmpty() }.distinct()
        storageLabels = storage.map { norm(it) }.filter { it.isNotEmpty() }.distinct()
        confirmLabels = confirm.map { norm(it) }.filter { it.isNotEmpty() }.distinct()
        forbiddenLabels = forbidden.map { norm(it) }.filter { it.isNotEmpty() }.distinct()
    }

    private fun norm(s: CharSequence?): String = s?.toString()?.trim()?.trimEnd(':', ' ')?.lowercase().orEmpty()

    fun start(ctx: Context, packages: List<String>) {
        val pm = ctx.packageManager
        val targets = packages.distinct().map { pkg ->
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            Target(pkg, label, 0L)
        }
        startTargets(ctx, targets)
    }

    fun startTargets(ctx: Context, targets: List<Target>) {
        val cleaned = targets
            .filter { it.pkg.isNotBlank() && it.pkg != ctx.packageName }
            .distinctBy { it.pkg }
        if (_state.value.running || cleaned.isEmpty()) return
        val svc = service ?: return
        val app = ctx.applicationContext
        appCtx = app
        resolveLabels(app)

        _state.value = ProgressState(
            running = true,
            total = cleaned.size,
            done = 0,
            cleared = 0,
            skipped = 0,
            freedBytes = 0L,
            currentPkg = cleaned.first().pkg,
            currentLabel = cleaned.first().label,
            currentCacheBytes = cleaned.first().cacheBytes,
            phase = Phase.OPENING_APP_INFO,
            detail = "",
        )
        overlay?.show()

        job = scope.launch {
            var clearedCount = 0
            var skippedCount = 0
            var totalFreed = 0L
            try {
                cleaned.forEachIndexed { index, target ->
                    if (!_state.value.running) return@launch
                    _state.value = _state.value.copy(
                        currentPkg = target.pkg,
                        currentLabel = target.label,
                        currentCacheBytes = target.cacheBytes,
                        phase = Phase.OPENING_APP_INFO,
                        detail = target.label,
                    )

                    val outcome = clearOne(app, svc, target)
                    when (outcome) {
                        ClearOutcome.CLEARED -> {
                            clearedCount++
                            val freedForApp = measureFreed(app, target)
                            totalFreed += freedForApp
                        }
                        ClearOutcome.ALREADY_EMPTY, ClearOutcome.SKIPPED -> {
                            skippedCount++
                            if (target.cacheBytes > 0L) nonClearableBaseline[target.pkg] = target.cacheBytes
                        }
                    }

                    _state.value = _state.value.copy(
                        done = index + 1,
                        cleared = clearedCount,
                        skipped = skippedCount,
                        freedBytes = totalFreed,
                    )
                    delay(140)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                withContext(NonCancellable) {
                    _state.value = _state.value.copy(
                        running = false,
                        currentPkg = null,
                        currentLabel = null,
                        currentCacheBytes = 0L,
                        phase = Phase.DONE,
                    )
                    overlay?.hide()
                    bringOrionToFront(app, svc)
                }
            }
        }
    }

    fun stop() {
        val wasRunning = _state.value.running
        _state.value = _state.value.copy(
            running = false,
            currentPkg = null,
            currentLabel = null,
            currentCacheBytes = 0L,
            phase = Phase.IDLE,
        )
        overlay?.hide()
        job?.cancel()
        job = null
        if (wasRunning) {
            appCtx?.let { bringOrionToFront(it, service) }
        }
    }

    private fun bringOrionToFront(app: Context, svc: CacheCleanerService?) {
        val launched = runCatching {
            app.startActivity(
                Intent(app, OrionActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                ),
            )
            true
        }.getOrDefault(false)
        if (!launched) {
            runCatching { svc?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
        }
    }

    private suspend fun awaitEvent(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { events.first() }
    }

    /** Retrieves the active Settings window tree even while our overlay window is visible above it. */
    private fun settingsRoot(svc: CacheCleanerService): AccessibilityNodeInfo? {
        runCatching { svc.rootInActiveWindow }.getOrNull()?.let { r ->
            if (r.packageName?.toString() in SETTINGS_PKGS) return r
        }
        return runCatching {
            svc.windows
                .firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName?.toString() in SETTINGS_PKGS }
                ?.root
        }.getOrNull()
    }

    /** Breadth-first walk with a hard cap so a cyclic or huge Settings tree can never stall. */
    private fun findNode(root: AccessibilityNodeInfo?, pred: (AccessibilityNodeInfo, String) -> Boolean): AccessibilityNodeInfo? {
        if (root == null) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 700) {
            val n = queue.poll() ?: continue
            visited++
            val label = norm(n.text).ifEmpty { norm(n.contentDescription) }
            if (label.isNotEmpty() && pred(n, label)) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    private fun findScrollable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 400) {
            val n = queue.poll() ?: continue
            visited++
            if (n.isScrollable && n.isEnabled) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    /** Finds the clickable ancestor for a label node, returning it even if disabled so disabled state can be detected. */
    private fun clickableAncestor(n0: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = n0
        var depth = 0
        while (n != null && depth < 6) {
            if (n.isClickable) return n
            n = n.parent
            depth++
        }
        return null
    }

    private fun isForbidden(label: String): Boolean =
        forbiddenLabels.any { label == it || label.contains(it) }

    private fun isCacheButton(label: String): Boolean {
        if (label.length >= 42 || isForbidden(label) || label.contains("storage")) return false
        return cacheLabels.any { label == it } ||
            (label.contains("cache") && (label.contains("clear") || label.contains("clean") || label.contains("delete") || label.contains("empty")))
    }

    private fun isStorageRow(label: String): Boolean {
        if (label.length >= 45 || isForbidden(label)) return false
        return storageLabels.any { label == it } ||
            (label.contains("storage") && !label.contains("internal") && !label.contains("external") && !label.contains("used"))
    }

    private fun isConfirmButton(label: String): Boolean {
        if (label.length >= 28 || isForbidden(label)) return false
        return confirmLabels.any { label == it } || isCacheButton(label)
    }

    private fun updatePhase(phase: Phase, detail: String = "") {
        _state.value = _state.value.copy(phase = phase, detail = detail)
    }

    /**
     * Automates one app: open App info, find Storage (scrolling if off-screen), tap Clear cache (or exit
     * immediately if Clear cache is already disabled), and confirm OEM dialogs if prompted.
     */
    private suspend fun clearOne(ctx: Context, svc: CacheCleanerService, target: Target): ClearOutcome {
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${target.pkg}"))
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                    ),
            )
        }.onFailure { return ClearOutcome.SKIPPED }

        // Give Settings time to transition onto this package's screen instead of reading the prior app's tree.
        awaitEvent(320)
        delay(120)

        var openedStorage = false
        var scrollCount = 0

        repeat(18) {
            if (!_state.value.running) return ClearOutcome.SKIPPED
            val root = settingsRoot(svc)
            if (root == null) {
                awaitEvent(200)
                return@repeat
            }

            updatePhase(Phase.FINDING_CACHE_BTN)
            val cacheNode = findNode(root) { _, label -> isCacheButton(label) }
            if (cacheNode != null) {
                val clickTarget = clickableAncestor(cacheNode)
                if (clickTarget != null && clickTarget.isEnabled && cacheNode.isEnabled) {
                    updatePhase(Phase.CLICKING_CLEAR_CACHE)
                    val clicked = runCatching { clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                    if (clicked) {
                        awaitEvent(260)
                        // Check once if the OEM showed a confirmation AlertDialog (e.g. MIUI/ColorOS/EMUI).
                        val afterRoot = settingsRoot(svc)
                        val dialogBtn = findNode(afterRoot) { node, label ->
                            node !== cacheNode && isConfirmButton(label) && clickableAncestor(node)?.let { it.isEnabled && it !== clickTarget } == true
                        }
                        if (dialogBtn != null) {
                            clickableAncestor(dialogBtn)?.let { confirmTarget ->
                                updatePhase(Phase.CONFIRMING_DIALOG)
                                runCatching { confirmTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                                awaitEvent(260)
                            }
                        }
                        // Wait briefly for Settings to finish clearing and disable the button before switching activities.
                        repeat(3) {
                            val btn = findNode(settingsRoot(svc)) { _, label -> isCacheButton(label) }
                            val stillActive = btn != null && btn.isEnabled && clickableAncestor(btn)?.isEnabled == true
                            if (!stillActive) return ClearOutcome.CLEARED
                            awaitEvent(200)
                        }
                        return ClearOutcome.CLEARED
                    }
                } else {
                    // The "Clear cache" button is already visible and disabled -> cache is 0 B; move on immediately.
                    updatePhase(Phase.ALREADY_EMPTY)
                    delay(80)
                    return ClearOutcome.ALREADY_EMPTY
                }
            }

            if (!openedStorage) {
                updatePhase(Phase.FINDING_STORAGE)
                val storageNode = findNode(root) { _, label -> isStorageRow(label) }
                val storageTarget = storageNode?.let(::clickableAncestor)
                if (storageTarget != null && storageTarget.isEnabled) {
                    updatePhase(Phase.OPENING_STORAGE)
                    if (runCatching { storageTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                        openedStorage = true
                        scrollCount = 0
                        awaitEvent(300)
                        delay(120)
                        return@repeat
                    }
                }
            }

            if (scrollCount < 3) {
                val scroller = findScrollable(root)
                if (scroller != null && runCatching { scroller.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }.getOrDefault(false)) {
                    scrollCount++
                    awaitEvent(240)
                    return@repeat
                }
            }

            awaitEvent(220)
        }
        return ClearOutcome.SKIPPED
    }

    @Suppress("DEPRECATION")
    private suspend fun measureFreed(ctx: Context, target: Target): Long = withContext(Dispatchers.IO) {
        if (target.cacheBytes <= 0L) return@withContext 0L
        if (Build.VERSION.SDK_INT < 26 || !Sweep.usageAccess(ctx)) return@withContext target.cacheBytes
        runCatching {
            val stats = ctx.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
            val storage = ctx.getSystemService(Context.STORAGE_SERVICE) as StorageManager
            val uuid = storage.getUuidForPath(Environment.getDataDirectory())
            val after = stats.queryStatsForPackage(uuid, target.pkg, Process.myUserHandle()).cacheBytes
            if (after > 0L) nonClearableBaseline[target.pkg] = after else nonClearableBaseline.remove(target.pkg)
            val diff = target.cacheBytes - after
            if (diff > 0L) diff else target.cacheBytes
        }.getOrDefault(target.cacheBytes)
    }
}

/**
 * AccessibilityService host for [CacheCleaner]. Displays a full-screen `TYPE_ACCESSIBILITY_OVERLAY`
 * via [CacheCleanerOverlay] while automation is running, and forwards Settings window events.
 */
class CacheCleanerService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        CacheCleaner.attach(this)
    }

    override fun onDestroy() {
        CacheCleaner.detach(this)
        super.onDestroy()
    }

    override fun onInterrupt() {
        CacheCleaner.stop()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!CacheCleaner.running) return
        val pkg = event?.packageName?.toString() ?: return
        if (pkg !in CacheCleaner.SETTINGS_PKGS) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> CacheCleaner.onSettingsEvent()
        }
    }
}
