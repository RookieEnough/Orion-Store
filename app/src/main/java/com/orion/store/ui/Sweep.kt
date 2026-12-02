package com.orion.store.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.orion.store.R
import com.orion.store.platform.CacheCleaner
import com.orion.store.platform.Sweep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Settings entry for Sweep. Unlike a plain feature tile this one carries the number worth knowing
 * at a glance, so the tile itself answers "how much room do I have" without opening anything.
 */
@Composable
fun SweepTile(modifier: Modifier = Modifier, onClick: () -> Unit) {
    val (bg, fg) = tonal(SkyC)
    val volume by produceState(Sweep.lastVolume ?: Sweep.Volume(0L, 0L)) {
        value = withContext(Dispatchers.IO) { Sweep.volume() }
    }
    Column(modifier.springClick(RoundedCornerShape(28.dp), onClick = onClick).background(bg).padding(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Blob(Sym.CleaningServices, SkyC, 52, MaterialShapes.Clover4Leaf)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_sweep), style = MaterialTheme.typography.titleMediumEmphasized, color = fg)
                Text(
                    stringResource(R.string.settings_sweep_desc),
                    style = MaterialTheme.typography.bodySmall, color = fg.copy(.72f),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.settings_sweep_free, sweepSize(volume.free)), style = MaterialTheme.typography.labelLarge, color = fg)
            Text(stringResource(R.string.sweep_used, sweepSize(volume.used)), style = MaterialTheme.typography.labelSmall, color = fg.copy(.7f))
        }
        Spacer(Modifier.height(8.dp))
        // The same wavy line the store uses for an in-flight download, static so Settings stays idle when resting.
        LinearWavyProgressIndicator(
            { volume.fraction.coerceIn(0f, 1f) },
            Modifier.fillMaxWidth(),
            color = fg,
            trackColor = fg.copy(.2f),
            waveSpeed = 8.dp,
        )
    }
}

/**
 * Sweep: Orion's storage view, in two modes that answer two different questions.
 *
 *  - **Reclaim** is about space that is *ours*: the volume, Orion's own caches, and folders left behind
 *    by apps that were uninstalled.
 *  - **Junk** is the SystemCleaner: files nobody wants but that no app will remove for you. Each bucket
 *    opens its own list, where individual items can be kept before anything is deleted.
 *
 * Everything that needs elevated access is grouped into one section at the bottom, so the order of the
 * page never changes shape depending on whether Shizuku happens to be running.
 */
@Composable
fun SweepSheet(vm: MainViewModel, onDismiss: () -> Unit) = OrionSheet(onDismiss) {
    val ctx = LocalContext.current
    val toast = rememberSheetToast()
    val scope = rememberCoroutineScope()

    var mode by rememberSaveable { mutableStateOf("reclaim") }
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    val freshCached = remember {
        Sweep.lastReport?.takeIf { System.currentTimeMillis() - Sweep.lastScanAt < 45_000L }
    }
    var busy by remember { mutableStateOf(freshCached == null) }
    var failure by remember { mutableStateOf("") }

    var report by remember { mutableStateOf<Sweep.Report?>(freshCached) }
    var junk by remember { mutableStateOf<List<Sweep.Junk>?>(null) }
    var picked by remember { mutableStateOf(Sweep.JunkKind.entries.toSet()) }
    /** Paths the user chose to keep. Everything not in here is what a clean removes. */
    var kept by remember { mutableStateOf(setOf<String>()) }
    var keptOrphans by remember { mutableStateOf(setOf<String>()) }
    var keptApps by remember { mutableStateOf(setOf<String>()) }

    var elevated by remember { mutableStateOf(vm.tracker.root) }
    var allFiles by remember { mutableStateOf(Sweep.allFiles(ctx)) }
    var usage by remember { mutableStateOf(Sweep.usageAccess(ctx)) }
    var accEnabled by remember { mutableStateOf(CacheCleaner.enabled(ctx)) }
    val cleanState by CacheCleaner.state.collectAsState()
    var wasAutoRunning by remember { mutableStateOf(false) }

    suspend fun loadReclaim() {
        busy = true; failure = ""
        try {
            report = Sweep.scan(ctx)
            allFiles = Sweep.allFiles(ctx); usage = Sweep.usageAccess(ctx)
        } catch (e: Exception) {
            failure = e.message ?: ""
        } finally {
            busy = false
        }
    }

    suspend fun loadJunk() {
        busy = true; failure = ""
        try {
            val shared = Sweep.scanJunk(ctx).buckets
            val traces = if (elevated) {
                Sweep.scanTraces(vm.tracker).let { if (it.isEmpty()) emptyList() else listOf(Sweep.Junk(Sweep.JunkKind.TRACES, it)) }
            } else emptyList()
            junk = shared + traces
            allFiles = Sweep.allFiles(ctx)
        } catch (e: Exception) {
            failure = e.message ?: ""
        } finally {
            busy = false
        }
    }

    fun clean() = scope.launch {
        val r = report ?: return@launch
        val deleteOrphansList = r.orphans.filter { it.path !in keptOrphans }
        busy = true
        try {
            val freed = Sweep.cleanCache(ctx) + Sweep.deleteOrphans(deleteOrphansList, ctx)
            vm.haptic(H.SUCCESS)
            toast.show(ctx.getString(R.string.sweep_clean_done, sweepSize(freed)))
            loadReclaim()
        } catch (e: Exception) {
            vm.haptic(H.ERROR); toast.show(e.message ?: ctx.getString(R.string.sweep_error), true)
        } finally {
            busy = false
        }
    }

    fun cleanJunkNow() = scope.launch {
        val all = junk ?: return@launch
        if (detail != null) return@launch
        val sel = all.filter { it.kind in picked }.map { j ->
            Sweep.Junk(j.kind, j.items.filter { it.path !in kept })
        }.filter { it.items.isNotEmpty() }
        if (sel.isEmpty()) return@launch
        busy = true
        try {
            val sharedFreed = Sweep.cleanJunk(sel)
            val traceFreed = if (sel.any { it.kind == Sweep.JunkKind.TRACES }) Sweep.cleanTraces(vm.tracker) else 0L
            vm.haptic(H.SUCCESS)
            toast.show(ctx.getString(R.string.sweep_junk_clean_done, sweepSize(sharedFreed + traceFreed)))
            kept = emptySet()
            loadJunk()
        } catch (e: Exception) {
            vm.haptic(H.ERROR); toast.show(e.message ?: ctx.getString(R.string.sweep_error), true)
        } finally {
            busy = false
        }
    }

    fun trim() = scope.launch {
        busy = true
        try {
            vm.tracker.trimCaches()
            vm.haptic(H.SUCCESS)
            toast.show(ctx.getString(R.string.sweep_trim_done))
            loadReclaim()
        } catch (e: Exception) {
            vm.haptic(H.ERROR); toast.show(e.message ?: ctx.getString(R.string.sweep_error), true)
        } finally {
            busy = false
        }
    }

    fun go(intent: Intent?) {
        if (intent == null) return
        runCatching { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    suspend fun refreshFlagsAndRescanIfNeeded() {
        val (f, u, acc, elev) = withContext(Dispatchers.IO) {
            listOf(Sweep.allFiles(ctx), Sweep.usageAccess(ctx), CacheCleaner.enabled(ctx), vm.tracker.elevatedReady())
        }
        val permsChanged = f != allFiles || u != usage
        allFiles = f
        usage = u
        accEnabled = acc
        elevated = elev
        if (permsChanged) {
            Sweep.invalidateReportCache()
            if (mode == "reclaim") loadReclaim() else loadJunk()
        }
    }

    LaunchedEffect(Unit) {
        elevated = withContext(Dispatchers.IO) { vm.tracker.elevatedReady() }
        if (report == null) loadReclaim()
    }

    LaunchedEffect(cleanState.running) {
        if (cleanState.running) {
            wasAutoRunning = true
        } else if (wasAutoRunning) {
            wasAutoRunning = false
            val summaryCleared = cleanState.cleared
            val summaryTotal = cleanState.total
            val summaryFreed = cleanState.freedBytes
            if (summaryTotal > 0) {
                vm.haptic(if (summaryCleared > 0) H.SUCCESS else H.SELECTION)
                toast.show(ctx.getString(R.string.sweep_auto_run_summary, summaryCleared, summaryTotal, sweepSize(summaryFreed)))
            }
            // Wait briefly for Android StorageStatsManager to flush cleared cache stats before rescanning.
            delay(750)
            Sweep.invalidateReportCache()
            loadReclaim()
        }
    }

    // Re-check permissions only when returning from system Settings instead of polling Binder on the main thread.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch { refreshFlagsAndRescanIfNeeded() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Junk is only measured when its mode is opened, and again if elevated access arrives afterwards
    // (the system traces need it). Without this the tab has no data at all.
    LaunchedEffect(mode, elevated) {
        if (mode == "junk" && junk == null) loadJunk()
    }

    SheetToastHost(toast)
    SheetTitle(stringResource(R.string.sweep_title), Sym.CleaningServices, stringResource(R.string.sweep_sub))

    if (detail == "orphans") {
        val currentOrphans = report?.orphans.orEmpty()
        OrphanReviewScreen(
            orphans = currentOrphans,
            kept = keptOrphans,
            busy = busy,
            onToggle = { p -> keptOrphans = if (p in keptOrphans) keptOrphans - p else keptOrphans + p },
            onBack = { detail = null },
            onDelete = { live ->
                detail = null
                scope.launch {
                    busy = true
                    try {
                        val freedNow = Sweep.deleteOrphans(live, ctx)
                        vm.haptic(H.SUCCESS)
                        toast.show(ctx.getString(R.string.sweep_clean_done, sweepSize(freedNow)))
                        loadReclaim()
                    } catch (e: Exception) {
                        vm.haptic(H.ERROR); toast.show(e.message ?: ctx.getString(R.string.sweep_error), true)
                    } finally {
                        busy = false
                    }
                }
            },
        )
        return@OrionSheet
    }

    if (detail == "app_caches") {
        val cachedApps = remember(report) {
            report?.apps
                ?.filter { it.launchable && it.cache >= Sweep.MIN_CLEARABLE_CACHE_BYTES && CacheCleaner.isEligible(it.pkg, it.cache) }
                .orEmpty()
                .sortedByDescending { it.cache }
        }
        AppCacheReviewScreen(
            apps = cachedApps,
            excluded = keptApps,
            elevated = elevated,
            busy = busy,
            onToggle = { p -> keptApps = if (p in keptApps) keptApps - p else keptApps + p },
            onBack = { detail = null },
            onClearOne = { app ->
                scope.launch {
                    if (elevated) {
                        busy = true
                        try {
                            val freedOne = vm.tracker.clearAppCache(app.pkg)
                            vm.haptic(H.SUCCESS)
                            toast.show(ctx.getString(R.string.sweep_app_clean_done, sweepSize(if (freedOne > 0L) freedOne else app.cache)))
                            loadReclaim()
                        } catch (e: Exception) {
                            vm.haptic(H.ERROR); toast.show(e.message ?: ctx.getString(R.string.sweep_error), true)
                        } finally {
                            busy = false
                        }
                    } else if (CacheCleaner.ready()) {
                        detail = null
                        CacheCleaner.startTargets(ctx, listOf(CacheCleaner.Target(app.pkg, app.label, app.cache)))
                        vm.haptic(H.SUCCESS)
                    } else {
                        toast.show(ctx.getString(R.string.sweep_auto_all_enable), true)
                    }
                }
            },
        )
        return@OrionSheet
    }

    val bucket = detail?.let { id -> junk?.firstOrNull { it.kind.name == id } }

    if (bucket != null) {
        ReviewScreen(
            bucket = bucket,
            kept = kept,
            busy = busy,
            onToggle = { p -> kept = if (p in kept) kept - p else kept + p },
            onBack = { detail = null },
            onDelete = { live ->
                detail = null
                scope.launch {
                    busy = true
                    try {
                        val freedNow = Sweep.cleanJunk(listOf(Sweep.Junk(bucket.kind, live)))
                        vm.haptic(H.SUCCESS)
                        toast.show(ctx.getString(R.string.sweep_junk_clean_done, sweepSize(freedNow)))
                        loadJunk()
                    } catch (e: Exception) {
                        vm.haptic(H.ERROR); toast.show(e.message ?: ctx.getString(R.string.sweep_error), true)
                    } finally {
                        busy = false
                    }
                }
            },
        )
        return@OrionSheet
    }

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ModeChip(stringResource(R.string.sweep_mode_reclaim), mode == "reclaim", rowShape(0, 2), Modifier.weight(1f)) { mode = "reclaim" }
        ModeChip(stringResource(R.string.sweep_mode_junk), mode == "junk", rowShape(1, 2), Modifier.weight(1f)) { mode = "junk" }
    }

    val r = report
    val activeOrphans = remember(r, keptOrphans) { r?.orphans?.filter { it.path !in keptOrphans }.orEmpty() }
    val orphanBytes = remember(activeOrphans) { activeOrphans.sumOf { it.bytes } }
    val effectiveReclaimable = (r?.ownCache ?: 0L) + orphanBytes
    val cachedApps = remember(r) {
        r?.apps
            ?.filter { it.launchable && it.cache >= Sweep.MIN_CLEARABLE_CACHE_BYTES && CacheCleaner.isEligible(it.pkg, it.cache) }
            .orEmpty()
            .sortedByDescending { it.cache }
    }
    val clearableBytes = remember(cachedApps) { cachedApps.sumOf { it.cache } }
    val clearableTargets = remember(cachedApps, keptApps, ctx.packageName) {
        cachedApps
            .filter { it.pkg != ctx.packageName && it.pkg !in keptApps }
            .map { CacheCleaner.Target(it.pkg, it.label, it.cache) }
    }
    val clearableTargetBytes = remember(clearableTargets) { clearableTargets.sumOf { it.cacheBytes } }
    val junkList = junk
    val junkSelected = remember(junkList, picked, kept) {
        junkList?.filter { it.kind in picked }?.map { j ->
            Sweep.Junk(j.kind, j.items.filter { it.path !in kept })
        }?.filter { it.items.isNotEmpty() }.orEmpty()
    }
    val junkSelectedBytes = remember(junkSelected) { junkSelected.sumOf { it.bytes } }
    val junkSelectedCount = remember(junkSelected) { junkSelected.sumOf { it.items.size } }
    val junkTotalBytes = remember(junkList) { junkList?.sumOf { it.bytes } ?: 0L }

    Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (mode == "reclaim") {
                when {
                    r == null && busy -> item("reclaim_loading") { SweepLoading(stringResource(R.string.sweep_scanning)) }
                    r == null -> item("reclaim_failed") { SweepFailed(failure) { scope.launch { loadReclaim() } } }
                    else -> {
                        item("reclaim_hero") { SweepHero(r, effectiveReclaimable) }

                        if (!allFiles) item("reclaim_all_files") {
                            SweepNotice(
                                Sym.Folder, stringResource(R.string.sweep_blocked_title), stringResource(R.string.sweep_blocked_sub),
                                stringResource(R.string.sweep_blocked_btn),
                            ) { go(vm.tracker.universalStorageIntent()) }
                        }

                        if (!usage) item("reclaim_usage") {
                            SweepNotice(
                                Sym.Shield, stringResource(R.string.sweep_usage_title), stringResource(R.string.sweep_usage_sub),
                                stringResource(R.string.sweep_usage_btn),
                            ) { go(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                        }

                        item("reclaim_section_title") { SectionTitle(stringResource(R.string.sweep_reclaimable)) }
                        val two = r.orphans.isNotEmpty()
                        item("reclaim_own_cache") {
                            GroupItem(0, if (two) 2 else 1) {
                                SweepRow(Sym.DeleteSweep, stringResource(R.string.sweep_orion_cache), stringResource(R.string.sweep_orion_cache_sub), sweepSize(r.ownCache), SkyC)
                            }
                        }
                        if (two) {
                            item("reclaim_orphans_summary") {
                                GroupItem(1, 2) {
                                    SweepRow(
                                        Sym.Folder, stringResource(R.string.sweep_orphans), stringResource(R.string.sweep_orphans_sub),
                                        sweepSize(orphanBytes), Caution,
                                    )
                                }
                            }
                            val shown = r.orphans.take(5)
                            itemsIndexed(shown, key = { _, o -> "orphan_${o.path}" }) { i, o ->
                                val keptHere = o.path in keptOrphans
                                GroupItem(i, shown.size, selected = keptHere) {
                                    SweepRow(
                                        Sym.Folder,
                                        o.pkg,
                                        if (keptHere) stringResource(R.string.sweep_kept) else "",
                                        sweepSize(o.bytes),
                                        if (keptHere) MaterialTheme.colorScheme.primary else Caution,
                                    )
                                }
                            }
                            item("reclaim_orphans_more") {
                                TextButton({ detail = "orphans" }, Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.sweep_orphans_review, r.orphans.size))
                                }
                            }
                        }

                        if (usage) {
                            item("reclaim_app_caches_title") {
                                SectionTitle(
                                    stringResource(R.string.sweep_app_caches),
                                    subtitle = if (clearableBytes > 0) "${sweepSize(clearableBytes)} · ${stringResource(R.string.sweep_app_caches_sub)}" else stringResource(R.string.sweep_app_caches_sub),
                                )
                            }
                            val top = cachedApps.take(6)
                            if (top.isEmpty()) {
                                item("reclaim_no_app_cache") {
                                    Text(
                                        stringResource(R.string.sweep_no_app_cache),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 8.dp),
                                    )
                                }
                            } else {
                                itemsIndexed(top, key = { _, a -> "app_${a.pkg}" }) { i, a ->
                                    val excluded = a.pkg in keptApps
                                    GroupItem(i, top.size, selected = excluded) {
                                        SweepRow(
                                            Sym.Android,
                                            a.label,
                                            if (excluded) stringResource(R.string.sweep_excluded) else stringResource(R.string.sweep_app_total, sweepSize(a.total)),
                                            sweepSize(a.cache),
                                            if (excluded) MaterialTheme.colorScheme.primary else Green,
                                        )
                                    }
                                }
                                item("reclaim_app_caches_more") {
                                    TextButton({ detail = "app_caches" }, Modifier.fillMaxWidth()) {
                                        Text(stringResource(R.string.sweep_app_caches_review, cachedApps.size))
                                    }
                                }
                            }
                        }

                        item("reclaim_clean_cta") {
                            Column {
                                Spacer(Modifier.height(4.dp))
                                CtaButton(
                                    text = stringResource(R.string.sweep_clean, sweepSize(effectiveReclaimable)),
                                    onClick = { clean() },
                                    icon = Sym.DeleteSweep,
                                    enabled = effectiveReclaimable > 0,
                                    loading = busy,
                                )
                            }
                        }

                        item("reclaim_elevated_title") {
                            SectionTitle(
                                stringResource(R.string.sweep_needs_shizuku),
                                subtitle = stringResource(R.string.sweep_needs_shizuku_sub),
                            )
                        }
                        item("reclaim_elevated") {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                ElevatedSection(
                                    vm = vm,
                                    elevated = elevated,
                                    accOn = accEnabled,
                                    cleanState = cleanState,
                                    clearableCount = clearableTargets.size,
                                    clearableBytes = clearableTargetBytes,
                                    onTrim = { trim() },
                                    onRequestAccess = { plan ->
                                        scope.launch {
                                            try {
                                                vm.tracker.requestElevated()
                                                elevated = withContext(Dispatchers.IO) { vm.tracker.elevatedReady() }
                                                if (elevated) plan() else toast.show(ctx.getString(R.string.sweep_auto_needs_shizuku), true)
                                            } catch (e: Exception) {
                                                vm.haptic(H.ERROR)
                                                toast.show(e.message ?: ctx.getString(R.string.sweep_auto_needs_shizuku), true)
                                            }
                                        }
                                    },
                                    onOpenAccessibility = { go(CacheCleaner.accessibilityIntent()) },
                                    onStartAuto = {
                                        when {
                                            !usage -> toast.show(ctx.getString(R.string.sweep_usage_title), true)
                                            clearableTargets.isEmpty() -> toast.show(ctx.getString(R.string.sweep_auto_no_clearable_cache), true)
                                            !CacheCleaner.ready() -> toast.show(ctx.getString(R.string.sweep_auto_all_enable), true)
                                            else -> { CacheCleaner.startTargets(ctx, clearableTargets); vm.haptic(H.SUCCESS) }
                                        }
                                    },
                                )
                            }
                        }

                        item("reclaim_rescan") {
                            TextButton({ scope.launch { Sweep.invalidateReportCache(); loadReclaim() } }, Modifier.fillMaxWidth(), enabled = !busy) {
                                Icon(Sym.Refresh, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.sweep_rescan))
                            }
                        }
                    }
                }
            } else {
                when {
                    junkList == null && busy -> item("junk_loading") { SweepLoading(stringResource(R.string.sweep_junk_scanning)) }
                    junkList == null -> item("junk_failed") { SweepFailed(failure) { scope.launch { loadJunk() } } }
                    junkList.isEmpty() -> item("junk_empty") {
                        EmptyState(
                            Sym.CheckCircle, stringResource(R.string.sweep_junk_none),
                            stringResource(R.string.sweep_junk_none_sub), Modifier.fillMaxWidth(),
                        )
                    }
                    else -> {
                        item("junk_hero") { JunkHero(junkSelectedBytes, junkTotalBytes, junkSelectedCount) }
                        if (!allFiles) item("junk_all_files") {
                            SweepNotice(
                                Sym.Folder, stringResource(R.string.sweep_blocked_title), stringResource(R.string.sweep_blocked_sub),
                                stringResource(R.string.sweep_blocked_btn),
                            ) { go(vm.tracker.universalStorageIntent()) }
                        }

                        item("junk_title") { SectionTitle(stringResource(R.string.sweep_junk_select), subtitle = stringResource(R.string.sweep_junk_scope)) }

                        itemsIndexed(junkList, key = { _, j -> "junk_${j.kind.name}" }) { i, j ->
                            val on = j.kind in picked
                            GroupItem(i, junkList.size, selected = on) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(junkIcon(j.kind), null, Modifier.size(22.dp), tint = junkTint(j.kind))
                                    Spacer(Modifier.width(14.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            stringResource(junkName(j.kind)), style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            stringResource(R.string.sweep_junk_line, j.items.size, sweepSize(j.bytes)),
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Checkbox(on, { picked = if (on) picked - j.kind else picked + j.kind })
                                    TextButton({ detail = j.kind.name }) { Text(stringResource(R.string.sweep_review, j.items.size)) }
                                }
                            }
                        }

                        if (!elevated) item("junk_traces") {
                            SweepNotice(
                                Sym.Bolt, stringResource(R.string.sweep_junk_traces),
                                stringResource(R.string.sweep_junk_need_elevated), null, null,
                            )
                        }

                        item("junk_clean_cta") {
                            Column {
                                Spacer(Modifier.height(4.dp))
                                CtaButton(
                                    text = stringResource(R.string.sweep_junk_clean, sweepSize(junkSelectedBytes)),
                                    onClick = { cleanJunkNow() },
                                    icon = Sym.CleaningServices,
                                    enabled = junkSelected.isNotEmpty(),
                                    loading = busy,
                                )
                            }
                        }

                        item("junk_rescan") {
                            TextButton({ scope.launch { loadJunk() } }, Modifier.fillMaxWidth(), enabled = !busy) {
                                Icon(Sym.Refresh, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.sweep_rescan))
                            }
                        }
                    }
                }
            }
        }

        // In-sheet fallback while Orion is visible (the primary overlay renders globally over Settings).
        if (cleanState.running) AutoCleanOverlay(cleanState = cleanState, onStop = { CacheCleaner.stop(); vm.haptic(H.SELECTION) })
    }
}

/**
 * In-sheet progress fallback for an automatic run while Orion is still in front.
 */
@Composable
private fun AutoCleanOverlay(cleanState: CacheCleaner.ProgressState, onStop: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    val target = cleanState.progress.coerceIn(0f, 1f)
    val shown by animateFloatAsState(
        target,
        spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessLow),
        label = "autoClean",
    )
    val pct = (shown * 100f).toInt().coerceIn(0, 100)
    val left = (cleanState.total - cleanState.done).coerceAtLeast(0)

    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .68f)), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(30.dp), color = cs.surfaceContainerHigh, modifier = Modifier.padding(24.dp).widthIn(max = 340.dp)) {
            Column(
                Modifier.padding(horizontal = 24.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    CircularWavyProgressIndicator(
                        { shown },
                        Modifier.size(140.dp),
                        color = cs.primary,
                        trackColor = cs.surfaceContainerHighest,
                        waveSpeed = 8.dp,
                    )
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("$pct%", style = ty.headlineMediumEmphasized)
                        Text(
                            stringResource(R.string.sweep_auto_left, left, cleanState.total),
                            style = ty.labelSmall,
                            color = cs.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                Text(stringResource(R.string.sweep_auto_working), style = ty.titleSmall)
                Text(
                    cleanState.currentLabel ?: cleanState.currentPkg.orEmpty(),
                    style = ty.bodySmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 220.dp),
                    textAlign = TextAlign.Center,
                )
                Button(
                    onClick = onStop,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = cs.errorContainer, contentColor = cs.onErrorContainer),
                ) {
                    Icon(Sym.Close, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.sweep_auto_cancel))
                }
            }
        }
    }
}

/**
 * Everything that needs elevated access, kept together so the page has one predictable shape: trim every
 * cache, clear an app's cache on open, and the automatic whole-phone pass.
 */
@Composable
private fun ElevatedSection(
    vm: MainViewModel,
    elevated: Boolean,
    accOn: Boolean,
    cleanState: CacheCleaner.ProgressState,
    clearableCount: Int,
    clearableBytes: Long,
    onTrim: () -> Unit,
    onRequestAccess: ((() -> Unit) -> Unit),
    onOpenAccessibility: () -> Unit,
    onStartAuto: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val running = cleanState.running
    val finished = cleanState.cleared
    val totalRun = cleanState.total

    // 1. Trim every cache at once.
    GroupItem(0, 3) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Sym.CleaningServices, null, Modifier.size(22.dp), tint = cs.primary)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.sweep_trim), style = MaterialTheme.typography.titleSmall, maxLines = 1)
                Text(
                    stringResource(R.string.sweep_trim_sub),
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            TextButton({ if (elevated) onTrim() else onRequestAccess(onTrim) }) {
                Text(stringResource(if (elevated) R.string.sweep_auto_all_start else R.string.sweep_usage_btn))
            }
        }
    }

    // 2. Clear an app's cache when its page opens.
    GroupItem(1, 3) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Sym.DeleteSweep, null, Modifier.size(22.dp), tint = cs.primary)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.sweep_auto_clean), style = MaterialTheme.typography.titleSmall, maxLines = 1)
                Text(
                    stringResource(R.string.sweep_auto_clean_sub),
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            Switch(
                checked = vm.s.autoCleanCache,
                onCheckedChange = { on ->
                    vm.haptic(H.SELECTION)
                    if (!on) vm.set { it.copy(autoCleanCache = false) }
                    else if (elevated) vm.set { it.copy(autoCleanCache = true) }
                    else onRequestAccess { vm.set { it.copy(autoCleanCache = true) } }
                },
            )
        }
    }

    // 3. The whole-phone pass through accessibility.
    GroupItem(2, 3) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Blob(Sym.Bolt, Blue, 40, MaterialShapes.SoftBurst)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.sweep_auto_all), style = MaterialTheme.typography.titleSmall, maxLines = 2)
                    Text(
                        stringResource(R.string.sweep_auto_all_sub),
                        style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                        maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            when {
                !accOn -> TextButton(onOpenAccessibility) {
                    Icon(Sym.Bolt, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.sweep_auto_all_enable))
                }
                running -> Text(stringResource(R.string.sweep_auto_working), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onStartAuto) {
                        Icon(Sym.CleaningServices, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (clearableCount > 0) stringResource(R.string.sweep_auto_all_clear_cached, clearableCount, sweepSize(clearableBytes))
                            else stringResource(R.string.sweep_auto_all_start),
                        )
                    }
                    if (totalRun > 0) Text(
                        stringResource(R.string.sweep_auto_run_summary, finished, totalRun, sweepSize(cleanState.freedBytes)),
                        style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Review list for orphaned folders (`CorpseFinder`): tap to keep, or delete unkept folders. */
@Composable
private fun ColumnScope.OrphanReviewScreen(
    orphans: List<Sweep.Orphan>,
    kept: Set<String>,
    busy: Boolean,
    onToggle: (String) -> Unit,
    onBack: () -> Unit,
    onDelete: (List<Sweep.Orphan>) -> Unit,
) {
    val live = orphans.filter { it.path !in kept }
    val keptCount = orphans.count { it.path in kept }
    val cs = MaterialTheme.colorScheme

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack) { Icon(Sym.ArrowBack, stringResource(R.string.sweep_back)) }
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(stringResource(R.string.sweep_orphans), style = MaterialTheme.typography.titleMediumEmphasized, maxLines = 1)
                Text(
                    stringResource(R.string.sweep_orphans_keep_hint),
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Tag(stringResource(R.string.sweep_delete_count, live.size), Caution)
            if (keptCount > 0) Tag(stringResource(R.string.sweep_kept_count, keptCount), cs.primary)
        }
    }

    LazyColumn(
        Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp),
        contentPadding = PaddingValues(top = 2.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(orphans, key = { it.path }) { o ->
            val keep = o.path in kept
            Surface(
                onClick = { onToggle(o.path) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = if (keep) cs.surfaceContainer else cs.surfaceContainerHigh,
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Sym.Folder, null, Modifier.size(22.dp), tint = if (keep) cs.primary else Caution)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(o.pkg, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(o.path, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(horizontalAlignment = Alignment.End) {
                        Text(sweepSize(o.bytes), style = MaterialTheme.typography.labelLarge, color = if (keep) cs.primary else Caution)
                        if (keep) Text(stringResource(R.string.sweep_kept), style = MaterialTheme.typography.labelSmall, color = cs.primary)
                    }
                }
            }
        }
        item {
            Spacer(Modifier.height(6.dp))
            CtaButton(
                text = if (live.isEmpty()) stringResource(R.string.sweep_detail_nothing) else stringResource(R.string.sweep_detail_clean, live.size),
                onClick = { onDelete(live) },
                icon = Sym.DeleteSweep,
                enabled = live.isNotEmpty() && !busy,
                loading = busy,
            )
        }
    }
}

/** Review list for per-app caches: exclude apps from auto-clean or clear a single app directly. */
@Composable
private fun ColumnScope.AppCacheReviewScreen(
    apps: List<Sweep.AppUse>,
    excluded: Set<String>,
    elevated: Boolean,
    busy: Boolean,
    onToggle: (String) -> Unit,
    onBack: () -> Unit,
    onClearOne: (Sweep.AppUse) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val excludedCount = apps.count { it.pkg in excluded }

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack) { Icon(Sym.ArrowBack, stringResource(R.string.sweep_back)) }
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(stringResource(R.string.sweep_app_caches), style = MaterialTheme.typography.titleMediumEmphasized, maxLines = 1)
                Text(
                    stringResource(R.string.sweep_app_caches_hint),
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (excludedCount > 0) Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp)) {
            Tag(stringResource(R.string.sweep_excluded_count, excludedCount), cs.primary)
        }
    }

    LazyColumn(
        Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp),
        contentPadding = PaddingValues(top = 2.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(apps, key = { it.pkg }) { app ->
            val skip = app.pkg in excluded
            Surface(
                onClick = { onToggle(app.pkg) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = if (skip) cs.surfaceContainer else cs.surfaceContainerHigh,
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Sym.Android, null, Modifier.size(22.dp), tint = if (skip) cs.onSurfaceVariant else Green)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(app.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (skip) "${stringResource(R.string.sweep_excluded)} · ${sweepSize(app.cache)}"
                            else "${sweepSize(app.cache)} · ${stringResource(R.string.sweep_app_total, sweepSize(app.total))}",
                            style = MaterialTheme.typography.bodySmall, color = if (skip) cs.primary else cs.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(
                        onClick = { onClearOne(app) },
                        enabled = !busy && (elevated || CacheCleaner.ready()),
                    ) {
                        Text(stringResource(R.string.sweep_app_clear_one))
                    }
                }
            }
        }
    }
}

/** The full-screen review list: what each item is, and whether it is being kept. */
@Composable
private fun ColumnScope.ReviewScreen(
    bucket: Sweep.Junk,
    kept: Set<String>,
    busy: Boolean,
    onToggle: (String) -> Unit,
    onBack: () -> Unit,
    onDelete: (List<Sweep.JunkItem>) -> Unit,
) {
    val live = bucket.items.filter { it.path !in kept }
    val paths = remember(bucket) { bucket.items.mapTo(HashSet()) { it.path } }
    val keptHere = kept.count { it in paths }

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack) { Icon(Sym.ArrowBack, stringResource(R.string.sweep_back)) }
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(stringResource(junkName(bucket.kind)), style = MaterialTheme.typography.titleMediumEmphasized, maxLines = 1)
                Text(
                    stringResource(R.string.sweep_keep_hint),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Tag(stringResource(R.string.sweep_delete_count, live.size), Caution)
            if (keptHere > 0) Tag(stringResource(R.string.sweep_kept_count, keptHere), MaterialTheme.colorScheme.primary)
        }
    }

    LazyColumn(
        Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp),
        contentPadding = PaddingValues(top = 2.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(bucket.items, key = { it.path }) { item ->
            JunkItemRow(item, item.path in kept) { onToggle(item.path) }
        }
        item {
            Spacer(Modifier.height(6.dp))
            CtaButton(
                text = if (live.isEmpty()) stringResource(R.string.sweep_detail_nothing) else stringResource(R.string.sweep_detail_clean, live.size),
                onClick = { onDelete(live) },
                icon = Sym.DeleteSweep,
                enabled = live.isNotEmpty() && !busy,
                loading = busy,
            )
        }
    }
}

/**
 * One file in the review list. The preview matters more than the filename: an old installer shows the
 * app it would install, a cached thumbnail shows the picture itself, and everything else falls back to a
 * file-type glyph.
 */
@Composable
private fun JunkItemRow(item: Sweep.JunkItem, keep: Boolean, onToggle: () -> Unit) {
    val ctx = LocalContext.current
    var preview by remember(item.path) { mutableStateOf<Sweep.Preview?>(null) }
    var modified by remember(item.path) { mutableStateOf<Long?>(null) }
    LaunchedEffect(item.path) {
        val (p, m) = withContext(Dispatchers.IO) { Sweep.previewOf(ctx, item.path) to Sweep.modified(item.path) }
        preview = p
        modified = m
    }
    val cs = MaterialTheme.colorScheme
    val art = preview?.art

    Surface(
        onClick = onToggle,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = if (keep) cs.surfaceContainer else cs.surfaceContainerHigh,
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(46.dp).clip(RoundedCornerShape(14.dp)).background(cs.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                if (art != null) {
                    Image(
                        art.asImageBitmap(), null,
                        Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp)),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Icon(junkIconOf(item.path), null, Modifier.size(22.dp), tint = cs.onSurfaceVariant)
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    preview?.label ?: item.path.substringAfterLast('/'),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (keep) cs.onSurfaceVariant else cs.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                val bits = buildList {
                    preview?.detail?.takeIf { it.isNotBlank() }?.let { add(stringResource(R.string.sweep_version_short, it)) }
                    add(sweepSize(item.bytes))
                    modified?.let { add(dateOf(it)) }
                }
                Text(
                    bits.joinToString("  \u00b7  "),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (keep) {
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.sweep_kept), style = MaterialTheme.typography.labelSmall, color = cs.primary)
                }
            }
            Spacer(Modifier.width(12.dp))
            if (keep) {
                Icon(Sym.CheckCircle, null, Modifier.size(22.dp), tint = cs.primary)
            } else {
                Box(Modifier.size(22.dp).clip(CircleShape).background(cs.surfaceContainerHighest))
            }
        }
    }
}

/** Two halves of one segmented control. */
@Composable
private fun ModeChip(text: String, selected: Boolean, shape: RoundedCornerShape, modifier: Modifier, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = shape,
        color = if (selected) cs.secondaryContainer else cs.surfaceContainerHigh,
    ) {
        Text(
            text,
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) cs.onSecondaryContainer else cs.onSurfaceVariant,
        )
    }
}

@Composable
private fun SweepLoading(label: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        LoadingIndicator(Modifier.size(44.dp))
        Spacer(Modifier.height(14.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** How full the phone is, and how much of what is left is Orion's own doing. */
@Composable
private fun SweepHero(r: Sweep.Report, reclaimable: Long = r.reclaimable) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    Surface(shape = RoundedCornerShape(28.dp), color = cs.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Blob(Sym.DeleteSweep, SkyC, 54)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.sweep_reclaimable), style = ty.labelLarge, color = cs.onSurfaceVariant)
                    Text(sweepSize(reclaimable), style = ty.headlineSmallEmphasized, maxLines = 1)
                }
            }
            LinearWavyProgressIndicator(
                { r.volume.fraction.coerceIn(0f, 1f) },
                Modifier.fillMaxWidth(),
                color = cs.primary,
                trackColor = cs.surfaceContainerHighest,
                waveSpeed = 8.dp,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    stringResource(R.string.sweep_free_of_total, sweepSize(r.volume.free), sweepSize(r.volume.total)),
                    style = ty.bodySmall, color = cs.onSurfaceVariant,
                )
                Text(stringResource(R.string.sweep_used, sweepSize(r.volume.used)), style = ty.bodySmall, color = cs.onSurfaceVariant)
            }
        }
    }
}

/** What the selected junk filters add up to, against everything that was found. */
@Composable
private fun JunkHero(selected: Long, total: Long, count: Int) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    Surface(shape = RoundedCornerShape(28.dp), color = cs.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Blob(Sym.CleaningServices, Blue, 54)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.sweep_junk_title), style = ty.labelLarge, color = cs.onSurfaceVariant)
                    Text(sweepSize(selected), style = ty.headlineSmallEmphasized, maxLines = 1)
                }
            }
            LinearWavyProgressIndicator(
                { if (total <= 0L) 0f else (selected.toFloat() / total).coerceIn(0f, 1f) },
                Modifier.fillMaxWidth(),
                color = Blue,
                trackColor = cs.surfaceContainerHighest,
                waveSpeed = 8.dp,
            )
            Text(stringResource(R.string.sweep_junk_items, count), style = ty.bodySmall, color = cs.onSurfaceVariant)
        }
    }
}

/** One line of a segmented list: glyph, name, an optional second line, and the figure on the right. */
@Composable
private fun SweepRow(icon: ImageVector, title: String, sub: String, value: String, tint: Color) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = tint)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotEmpty()) Text(
                sub, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(10.dp))
        Text(value, style = MaterialTheme.typography.labelLarge, color = tint)
    }
}

/** An explanation with an optional way out of it: missing access, or a privileged action that needs Shizuku. */
@Composable
private fun SweepNotice(icon: ImageVector, title: String, body: String, action: String?, onAction: (() -> Unit)?) {
    val cs = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(24.dp), color = cs.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(20.dp), tint = cs.onSurfaceVariant)
                Spacer(Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text(body, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            if (action != null && onAction != null) {
                TextButton(onAction) { Text(action) }
            }
        }
    }
}

/** A real failure, with the way out of it. Measurement problems are almost always transient or a missing permission. */
@Composable
private fun SweepFailed(detail: String, onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        EmptyState(Sym.ErrorOutline, stringResource(R.string.sweep_error), detail.ifEmpty { null }, Modifier.fillMaxWidth())
        TextButton(onRetry) {
            Icon(Sym.Refresh, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.sweep_rescan))
        }
    }
}

private fun junkName(kind: Sweep.JunkKind) = when (kind) {
    Sweep.JunkKind.INSTALLERS -> R.string.sweep_junk_installers
    Sweep.JunkKind.TEMP -> R.string.sweep_junk_temp
    Sweep.JunkKind.THUMBS -> R.string.sweep_junk_thumbs
    Sweep.JunkKind.EMPTY_DIRS -> R.string.sweep_junk_empty
    Sweep.JunkKind.TRACES -> R.string.sweep_junk_traces
}

private fun junkIcon(kind: Sweep.JunkKind) = when (kind) {
    Sweep.JunkKind.INSTALLERS -> Sym.InstallMobile
    Sweep.JunkKind.TEMP -> Sym.CloudOff
    Sweep.JunkKind.THUMBS -> Sym.PhotoCamera
    Sweep.JunkKind.EMPTY_DIRS -> Sym.Folder
    Sweep.JunkKind.TRACES -> Sym.Shield
}

private fun junkIconOf(path: String): ImageVector {
    val n = path.lowercase()
    return when {
        n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".webp") || n.endsWith(".gif") -> Sym.Image
        n.endsWith(".apk") || n.endsWith(".apks") || n.endsWith(".xapk") || n.endsWith(".apkm") -> Sym.InstallMobile
        else -> Sym.Folder
    }
}

private fun junkTint(kind: Sweep.JunkKind) = when (kind) {
    Sweep.JunkKind.INSTALLERS -> Blue
    Sweep.JunkKind.TEMP -> Caution
    Sweep.JunkKind.THUMBS -> SkyC
    Sweep.JunkKind.EMPTY_DIRS -> Gray
    Sweep.JunkKind.TRACES -> Red
}

private fun dateOf(millis: Long): String =
    java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.getDefault()).format(java.util.Date(millis))

/**
 * 0 B reads as "0 B". The catalogue's own formatter returns its "Varies" placeholder for zero, which is
 * right for an unknown release size and wrong for a measured, empty cache.
 */
private fun sweepSize(bytes: Long): String = Sweep.formatSize(bytes)
