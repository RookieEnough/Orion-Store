@file:OptIn(ExperimentalMaterial3Api::class)
package com.orion.store.ui

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.carousel.HorizontalMultiBrowseCarousel
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.orion.store.R
import com.orion.store.data.*
import com.orion.store.platform.SoundEvent
import kotlinx.coroutines.launch

private val magiskFull: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }

/** Magisk Store: clean M3 Expressive storefront with Recommended carousel, Puzzle icons, and native Orion DetailScreen. */
@Composable
fun MagiskTab(vm: MainViewModel, padding: PaddingValues) {
    val s = LocalS.current; val d = LocalD.current
    val scope = rememberCoroutineScope()
    val cache = vm.magiskCache
    val installed = vm.installedMagisk
    val q = vm.magiskQuery
    var sort by remember { mutableStateOf(MagiskSort.RECENT) }
    var favOnly by remember { mutableStateOf(false) }
    var verifiedOnly by remember { mutableStateOf(false) }
    var compatOnly by remember { mutableStateOf(false) }
    var installedOnly by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { vm.ensureMagiskLoaded() }
    LaunchedEffect(s.rootMode) { vm.refreshInstalledMagisk() }

    val modules = cache?.modules.orEmpty()
    val api = Build.VERSION.SDK_INT
    val recommendedModules = remember(modules) {
        modules.sortedWith(
            compareByDescending<MagiskModule> { it.verified }
                .thenByDescending { it.stars }
                .thenByDescending { it.timestamp }
        ).take(12)
    }
    val filtered = remember(modules, q, sort, verifiedOnly, compatOnly, installedOnly, favOnly, installed, d.favorites) {
        MagiskRepo.filterModules(modules, q, sort, verifiedOnly, installed.keys, installedOnly).filter { m ->
            val apiOk = !compatOnly || ((m.minApi == null || api >= m.minApi) && (m.maxApi == null || api <= m.maxApi))
            val favOk = !favOnly || "magisk:${m.id}" in d.favorites
            apiOk && favOk
        }
    }

    val modern = s.storeLayout == "modern"
    val showRecommended = modern && q.isBlank() && !verifiedOnly && !compatOnly && !installedOnly && !favOnly && sort == MagiskSort.RECENT
    val ptr = rememberPullToRefreshState()
    val wc = LocalWidthClass.current
    val grid = rememberLazyGridState()

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val gridW = minOf(maxWidth, 1200.dp)
        val cols = if (!wc.wide) 1 else ((gridW - 32.dp + 12.dp) / (320.dp + 12.dp)).toInt().coerceAtLeast(1)
        PullToRefreshBox(
            isRefreshing = vm.magiskRefreshing,
            onRefresh = { vm.sound(SoundEvent.PULL_REFRESH); vm.refreshMagisk(force = true) },
            modifier = Modifier.fillMaxSize(),
            state = ptr,
            indicator = { PtrIndicator(ptr, vm.magiskRefreshing, s.pullToRefreshCharacter, Modifier.align(Alignment.TopCenter)) },
        ) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(if (s.compactMode) 78.dp else 100.dp),
                modifier = Modifier.fillMaxSize().wrapContentWidth().widthIn(max = 1200.dp),
                state = grid,
                contentPadding = padding,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                item("header", span = magiskFull) { Header(vm) }
                item("filters", span = magiskFull) {
                    MagiskFilters(
                        vm = vm,
                        api = api,
                        sort = sort,
                        favOnly = favOnly,
                        verifiedOnly = verifiedOnly,
                        compatOnly = compatOnly,
                        installedOnly = installedOnly,
                        installedCount = installed.size,
                        count = filtered.size,
                        query = q,
                        modern = modern,
                        onSort = { sort = it },
                        onResetAll = { verifiedOnly = false; compatOnly = false; installedOnly = false },
                        onToggleFav = { favOnly = !favOnly },
                        onToggleVerified = { verifiedOnly = !verifiedOnly },
                        onToggleCompat = { compatOnly = !compatOnly },
                        onToggleInstalled = { installedOnly = !installedOnly },
                    )
                }

                when {
                    cache == null && vm.magiskLoading -> item("loading", span = magiskFull) { StoreSkeleton(false) }
                    cache == null && vm.magiskError != null -> item("error", span = magiskFull) {
                        Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            EmptyState(Sym.Extension, stringResource(R.string.magisk_could_not_load), vm.magiskError)
                            Button({ vm.refreshMagisk(force = true) }, shapes = ButtonDefaults.shapes()) {
                                Icon(Sym.Refresh, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.ai_retry))
                            }
                        }
                    }
                    filtered.isEmpty() -> item("empty", span = magiskFull) {
                        EmptyState(
                            icon = if (favOnly) Sym.HeartBroken else Sym.SearchOff,
                            title = if (favOnly) stringResource(R.string.magisk_no_favorites) else stringResource(R.string.magisk_no_matched),
                            body = if (favOnly) stringResource(R.string.magisk_no_favorites_body) else null,
                        )
                    }
                    else -> {
                        if (showRecommended && recommendedModules.isNotEmpty()) {
                            item("recommended", span = magiskFull) {
                                MagiskRecommendedCarousel(vm, recommendedModules)
                            }
                            item("catalog-title", span = magiskFull) {
                                SectionTitle(stringResource(R.string.magisk_all_modules), Modifier.padding(top = 12.dp), stringResource(R.string.magisk_modules_count, filtered.size))
                            }
                        }
                        if (cols == 1) {
                            itemsIndexed(filtered, key = { _, it -> "row:${it.id}" }, span = { _, _ -> GridItemSpan(maxLineSpan) }) { i, m ->
                                val item = remember(m) { m.toAppItem() }
                                MagiskListRow(vm, m, item, installed[m.id], i, filtered.size, Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null).reveal(i))
                            }
                        } else {
                            itemsIndexed(filtered.chunked(cols), key = { _, r -> "chunk:${r.first().id}" }, span = { _, _ -> GridItemSpan(maxLineSpan) }) { i, row ->
                                Row(Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null).reveal(i).padding(start = 16.dp, end = 16.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    row.forEach { m ->
                                        val item = remember(m) { m.toAppItem() }
                                        MagiskListRow(vm, m, item, installed[m.id], 0, 1, Modifier.weight(1f), inset = 0.dp)
                                    }
                                    repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        }
                    }
                }
            }
        }
        val showTop by remember { derivedStateOf { grid.firstVisibleItemIndex > 8 } }
        val lift by animateDpAsState(if (vm.navShown && navPlacement() == "bottom") 88.dp else 16.dp, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "fab")
        AnimatedVisibility(showTop, Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 16.dp, bottom = lift), enter = scaleIn() + fadeIn(), exit = scaleOut() + fadeOut()) {
            SmallFloatingActionButton({ scope.launch { grid.toTop() }; vm.haptic(H.LIGHT) }) { Icon(Sym.KeyboardArrowUp, stringResource(R.string.store_scroll_to_top)) }
        }
    }
}

@Composable
private fun MagiskFilters(
    vm: MainViewModel,
    api: Int,
    sort: MagiskSort,
    favOnly: Boolean,
    verifiedOnly: Boolean,
    compatOnly: Boolean,
    installedOnly: Boolean,
    installedCount: Int,
    count: Int,
    query: String,
    modern: Boolean,
    onSort: (MagiskSort) -> Unit,
    onResetAll: () -> Unit,
    onToggleFav: () -> Unit,
    onToggleVerified: () -> Unit,
    onToggleCompat: () -> Unit,
    onToggleInstalled: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme; val s = LocalS.current
    var sortMenu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            item("sort") {
                Box {
                    FilledTonalIconButton({ sortMenu = true }, shapes = IconButtonDefaults.shapes()) { Icon(Sym.SwapVert, stringResource(R.string.magisk_sort_modules)) }
                    DropdownMenu(sortMenu, { sortMenu = false }, shape = RoundedCornerShape(20.dp)) {
                        Text(stringResource(R.string.store_sort_by), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                        MagiskSort.entries.forEach { o ->
                            val on = sort == o
                            DropdownMenuItem({ Text(stringResource(o.labelRes), fontWeight = if (on) FontWeight.Bold else null) }, { onSort(o); sortMenu = false; vm.haptic(H.SELECTION) }, leadingIcon = { RadioButton(on, null) })
                        }
                    }
                }
            }
            item("fav") {
                FilledTonalIconToggleButton(favOnly, { vm.haptic(H.SELECTION); onToggleFav() }, shapes = IconButtonDefaults.toggleableShapes()) {
                    Icon(if (favOnly) Sym.Favorite else Sym.FavoriteBorder, stringResource(R.string.guide_favorites))
                }
            }
            item("div") { VerticalDivider(Modifier.height(28.dp).padding(horizontal = 4.dp), color = cs.outlineVariant) }
            item("all") {
                val home = !verifiedOnly && !compatOnly && !installedOnly
                Choice(home, stringResource(R.string.myapps_select_all), if (home) Sym.HomeFilled else Sym.Home) { onResetAll() }
            }
            item("ver") { Choice(verifiedOnly, stringResource(R.string.magisk_verified), Sym.Verified) { onToggleVerified() } }
            item("api") { Choice(compatOnly, stringResource(R.string.magisk_api_level, api)) { onToggleCompat() } }
            if (installedCount > 0) item("inst") { Choice(installedOnly, stringResource(R.string.relay_installed_count, installedCount)) { onToggleInstalled() } }
        }
        Row(Modifier.padding(start = 20.dp, end = 12.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val sub = "${stringResource(R.string.magisk_modules_count_sub, count)} · " + if (query.isNotEmpty()) "“$query”" else stringResource(sort.labelRes)
                Text(sub, style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!modern || Device.isTv) {
                IconButton({ vm.refreshMagisk(force = true) }, enabled = !vm.magiskRefreshing) {
                    if (vm.magiskRefreshing) LoadingIndicator(Modifier.size(24.dp)) else Icon(Sym.Refresh, stringResource(R.string.common_refresh))
                }
            }
            TextButton({ vm.openSettings("installer") }, shapes = ButtonDefaults.shapes()) {
                Text(if (s.rootMode) stringResource(R.string.magisk_root_flash_ready) else stringResource(R.string.magisk_zip_export_mode))
            }
        }
    }
}

@Composable
private fun MagiskRecommendedCarousel(vm: MainViewModel, modules: List<MagiskModule>) = Column(Modifier.padding(top = 12.dp)) {
    SectionTitle(stringResource(R.string.detail_recommended), subtitle = stringResource(R.string.magisk_handpicked_subtitle))
    HorizontalMultiBrowseCarousel(
        androidx.compose.material3.carousel.rememberCarouselState { modules.size },
        preferredItemWidth = 176.dp,
        modifier = Modifier.fillMaxWidth().height(220.dp).horizontalStepScrollSound(vm, SoundEvent.RECOMMENDED_SCROLL, 120.dp),
        itemSpacing = 8.dp,
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) { i ->
        val m = modules[i]
        val (bg, fg) = tonal(magiskTone("magisk:${m.id}"))
        val info = carouselItemDrawInfo
        Box(Modifier.fillMaxSize().maskClip(RoundedCornerShape(28.dp)).background(bg).clickable { vm.haptic(H.SELECTION); vm.openMagiskModule(m, "magisk-rec") }) {
            Box(Modifier.align(Alignment.TopCenter).padding(top = 20.dp).size(132.dp).background(fg.copy(.1f), MaterialShapes.Cookie9Sided.toShape()), contentAlignment = Alignment.Center) {
                Icon(Sym.Extension, null, Modifier.size(56.dp), tint = fg)
            }
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(16.dp).graphicsLayer {
                alpha = ((info.size - info.minSize) / (info.maxSize - info.minSize).coerceAtLeast(1f)).coerceIn(0f, 1f)
            }) {
                Text(m.displayName, style = MaterialTheme.typography.titleMediumEmphasized, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(m.author.ifBlank { "Magisk" }, style = MaterialTheme.typography.labelMedium, color = fg.copy(.8f), maxLines = 1)
            }
        }
    }
}

@Composable
private fun MagiskListRow(
    vm: MainViewModel,
    m: MagiskModule,
    item: AppItem,
    installedInfo: InstalledMagiskModule?,
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    inset: Dp = 16.dp,
) {
    val cs = MaterialTheme.colorScheme; val compact = LocalS.current.compactMode
    val shapes = ListItemDefaults.segmentedShapes(index, count)
    var menu by remember { mutableStateOf(false) }
    val metaLine = if (installedInfo != null) stringResource(R.string.relay_installed_v, installedInfo.version.removePrefix("v"))
    else listOfNotNull(m.author.ifBlank { null }, m.version.ifBlank { null }?.let { "v${it.removePrefix("v")}" }, item.size.ifBlank { null }).joinToString(" · ").ifBlank { m.id }
    val compat = remember(m, Build.VERSION.SDK_INT, Device.isTv) { magiskCompatibility(m, Build.VERSION.SDK_INT, Device.isTv) }
    val (compatLabelRes, compatColor) = when (compat.status) {
        MagiskCompat.COMPATIBLE -> R.string.magisk_compat_compatible to Safe
        MagiskCompat.UNSUPPORTED -> R.string.magisk_compat_unsupported to cs.error
        MagiskCompat.UNKNOWN -> R.string.magisk_compat_unknown to cs.onSurfaceVariant
    }
    val desc = m.description.trim()
    val hasDesc = !compact && desc.isNotBlank()
    SegmentedListItem(
        { vm.haptic(H.SELECTION); vm.openMagiskModule(m, "magisk-list") },
        shapes,
        modifier.padding(horizontal = inset).padding(bottom = ListItemDefaults.SegmentedGap),
        colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
        leadingContent = { AppIcon(item, if (compact) 44.dp else 52.dp, state = true) },
        overlineContent = if (hasDesc) ({ Text(metaLine, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (installedInfo != null) cs.primary else cs.onSurfaceVariant) }) else null,
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (hasDesc) desc else metaLine,
                    maxLines = if (hasDesc) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (!hasDesc && installedInfo != null) cs.primary else cs.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(
                        when (compat.status) {
                            MagiskCompat.COMPATIBLE -> Sym.CheckCircle
                            MagiskCompat.UNSUPPORTED -> Sym.Block
                            MagiskCompat.UNKNOWN -> Sym.HelpOutline
                        },
                        null,
                        Modifier.size(13.dp),
                        tint = compatColor,
                    )
                    Text(stringResource(compatLabelRes), style = MaterialTheme.typography.labelSmall, color = compatColor, maxLines = 1)
                }
            }
        },
        trailingContent = {
            Box {
                IconButton({ vm.haptic(H.LIGHT); menu = true }) { Icon(Sym.MoreVert, stringResource(R.string.relay_more_options_for, m.displayName)) }
                MagiskAppMenu(vm, m, item, menu, { menu = false }) { vm.openMagiskModule(m, "magisk-list") }
            }
        },
        onLongClick = { menu = true },
    ) {
        Text(m.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun MagiskAppMenu(
    vm: MainViewModel,
    m: MagiskModule,
    item: AppItem,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onOpenDetails: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme; val d = LocalD.current; val s = LocalS.current
    val inOrbit = Orbit.findForCatalog(d.orbit, item)
    val isFav = item.id in d.favorites
    val readyFile = d.readyToInstall[item.id]
    DropdownMenu(expanded, onDismiss, shape = RoundedCornerShape(20.dp)) {
        if (inOrbit != null) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.detail_view_in_orbit)) },
                leadingIcon = { Icon(Sym.CheckCircle, null, tint = cs.primary) },
                onClick = {
                    onDismiss(); vm.haptic(H.SELECTION)
                    vm.selectedApp = vm.orbitItem(inOrbit)
                },
            )
        } else {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.orbit_add_to_orbit)) },
                leadingIcon = { Icon(Sym.Orbit, null) },
                onClick = { onDismiss(); vm.addMagiskToOrbit(m) },
            )
        }
        if (readyFile != null) {
            if (s.rootMode) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.detail_flash_module)) },
                    leadingIcon = { Icon(Sym.BoltFilled, null) },
                    onClick = { onDismiss(); vm.flashMagiskZip(item, readyFile) },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.detail_export_zip)) },
                leadingIcon = { Icon(Sym.SaveAlt, null) },
                onClick = { onDismiss(); vm.exportApk(item, readyFile) },
            )
        } else {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.detail_download_zip)) },
                leadingIcon = { Icon(Sym.Download, null) },
                onClick = { onDismiss(); vm.downloadMagisk(m) },
            )
        }
        DropdownMenuItem(
            text = { Text(if (isFav) stringResource(R.string.relay_remove_from_wishlist) else stringResource(R.string.relay_add_to_wishlist)) },
            leadingIcon = { Icon(if (isFav) Sym.Favorite else Sym.FavoriteBorder, null) },
            onClick = { onDismiss(); vm.toggleFavorite(item.id) },
        )
        m.orbitSourceUrl?.let { link ->
            DropdownMenuItem(
                text = { Text(stringResource(R.string.relay_open_source)) },
                leadingIcon = { Icon(Sym.Code, null) },
                onClick = { onDismiss(); vm.tracker.open(link) },
            )
        }
        DropdownMenuItem(
            text = { Text(stringResource(R.string.community_details)) },
            leadingIcon = { Icon(Sym.Info, null) },
            onClick = { onDismiss(); onOpenDetails() },
        )
    }
}
