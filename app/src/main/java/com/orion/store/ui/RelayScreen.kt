@file:OptIn(ExperimentalMaterial3Api::class)
package com.orion.store.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.orion.store.R
import com.orion.store.data.*
import com.orion.store.platform.SoundEvent
import kotlinx.coroutines.launch

private val relayFull: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }

/** Relay storefront aligned 1:1 with the Android App Store home, category blobs, charts, bundles and classic list. */
@Composable
fun RelayTab(vm: MainViewModel, padding: PaddingValues) {
    val s = LocalS.current; val d = LocalD.current; val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prep = vm.relayPrepared
    val pkgs = vm.installedPackagesMap
    val q = vm.shizuQuery
    var selectedCat by rememberSaveable { mutableStateOf("all") }
    var sort by rememberSaveable { mutableStateOf(ShizuSort.FEATURED) }
    var favOnly by rememberSaveable { mutableStateOf(false) }
    var installedOnly by rememberSaveable { mutableStateOf(false) }
    var expandedView by rememberSaveable { mutableStateOf<String?>(null) }
    var returnToExpanded by rememberSaveable { mutableStateOf<String?>(null) }
    var showAllSorted by rememberSaveable { mutableStateOf(false) }
    var viewAllMode by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        vm.ensureShizuLoaded()
        vm.refreshInstalledPackagesMap()
    }

    val modern = s.storeLayout == "modern"
    val activeSort = if (modern && (selectedCat != "all" || q.isNotBlank() || favOnly || installedOnly) && sort == ShizuSort.FEATURED) {
        ShizuSort.TRENDING
    } else if (!modern && sort == ShizuSort.FEATURED) {
        ShizuSort.TRENDING
    } else sort

    val apps = prep?.apps.orEmpty()
    val summaryById = prep?.summaryById.orEmpty()
    val cats = prep?.cats.orEmpty()
    val trendingRank = prep?.trendingRank.orEmpty()
    val installedCount = prep?.installedCount ?: 0
    val updateItems = prep?.updateItems.orEmpty()

    val isModernHome = modern && selectedCat == "all" && q.isBlank() && !favOnly && !installedOnly && viewAllMode == null
    val needsFilteredList = showAllSorted || !isModernHome || activeSort != ShizuSort.FEATURED || expandedView != null
    val filtered = remember(apps, q, selectedCat, activeSort, favOnly, installedOnly, trendingRank, pkgs, d.favorites, needsFilteredList) {
        if (!needsFilteredList) apps
        else ShizuRepo.filterApps(apps, q, selectedCat, activeSort, includeClosedSource = true, trendingRank).filter { app ->
            val favOk = !favOnly || "shizu:${app.slug}" in d.favorites
            val instOk = !installedOnly || (!app.packageName.isNullOrBlank() && pkgs[normalizePackageName(app.packageName)]?.installed == true)
            favOk && instOk
        }
    }

    val filteredItems = remember(filtered, prep, needsFilteredList) {
        if (!needsFilteredList || prep == null) emptyList()
        else filtered.mapNotNull { prep.itemsBySlug[it.slug] }
    }

    val homeCols = remember(prep, isModernHome, activeSort, filteredItems) {
        when {
            !isModernHome || prep == null -> emptyList()
            activeSort == ShizuSort.FEATURED -> prep.homeCols
            else -> ShizuRepo.sortedModernCollections(ctx.getString(activeSort.labelRes), filteredItems, activeSort.name, showAll = false)
        }
    }

    val expandedNewUpdated = remember(prep, expandedView) {
        if (expandedView != "new_updated" || prep == null) emptyList()
        else prep.apps.sortedWith(compareByDescending<ShizuAppSummary> { it.updatedAt.orEmpty() }.thenByDescending { it.stars ?: 0 })
            .take(18)
            .mapNotNull { prep.itemsBySlug[it.slug] }
    }

    val listItems = remember(viewAllMode, filteredItems, updateItems) {
        if (viewAllMode == "updates") updateItems else filteredItems
    }
    val displayCount = if (viewAllMode == "updates") updateItems.size else filtered.size
    val groups = remember(listItems, activeSort, viewAllMode) {
        if (activeSort == ShizuSort.NAME && viewAllMode != "updates") listItems.groupBy { initial(it.name) }.toList()
        else listOf("" to listItems)
    }

    val heroSlugs = remember(homeCols) {
        homeCols.firstOrNull { it.type == CollectionType.HERO }?.apps.orEmpty()
            .map { it.id.removePrefix("shizu:") }
            .filter { it.isNotEmpty() }
    }
    LaunchedEffect(heroSlugs) {
        if (heroSlugs.isNotEmpty()) vm.prefetchShizuHeroDetails(heroSlugs)
    }

    val canReset = expandedView != null || viewAllMode != null || showAllSorted || selectedCat != "all" ||
        installedOnly || favOnly || q.isNotBlank() || (modern && sort != ShizuSort.FEATURED)

    fun resetHome() {
        expandedView = null
        returnToExpanded = null
        viewAllMode = null
        showAllSorted = false
        selectedCat = "all"
        installedOnly = false
        favOnly = false
        if (modern) sort = ShizuSort.FEATURED
        vm.shizuQuery = ""
    }

    BackHandler(enabled = vm.selectedApp == null && vm.selectedBundle == null && vm.overlays.isEmpty() && canReset) {
        when {
            expandedView != null -> expandedView = null
            showAllSorted -> {
                showAllSorted = false; viewAllMode = null
                if (returnToExpanded == "new_updated") { expandedView = "new_updated"; returnToExpanded = null }
            }
            viewAllMode != null -> viewAllMode = null
            else -> resetHome()
        }
    }

    val ptr = rememberPullToRefreshState()
    val wc = LocalWidthClass.current
    val grid = rememberLazyGridState()
    val shizukuRunning = vm.shizukuRunning
    val view = "$selectedCat|${activeSort.name}|$favOnly|$installedOnly|$showAllSorted|$expandedView|$viewAllMode|$q"
    var lastView by rememberSaveable { mutableStateOf(view) }
    LaunchedEffect(view, displayCount) { if (view != lastView) { lastView = view; grid.scrollToItem(0) } }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val gridW = minOf(maxWidth, 1200.dp)
        val cols = if (!wc.wide) 1 else ((gridW - 32.dp + 12.dp) / (320.dp + 12.dp)).toInt().coerceAtLeast(1)
        PullToRefreshBox(
            isRefreshing = vm.shizuRefreshing,
            onRefresh = { vm.sound(SoundEvent.PULL_REFRESH); vm.refreshShizu(force = true) },
            modifier = Modifier.fillMaxSize(),
            state = ptr,
            indicator = { PtrIndicator(ptr, vm.shizuRefreshing, s.pullToRefreshCharacter, Modifier.align(Alignment.TopCenter)) },
        ) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(if (s.compactMode) 78.dp else 100.dp),
                modifier = Modifier.fillMaxSize().wrapContentWidth().widthIn(max = 1200.dp),
                state = grid,
                contentPadding = padding,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                item("header", span = relayFull) { Header(vm) }
                item("filters", span = relayFull) {
                    RelayFilters(
                        vm = vm,
                        cats = cats,
                        selectedCat = selectedCat,
                        sort = if (modern && viewAllMode == null && expandedView == null && selectedCat == "all" && q.isBlank() && !favOnly && !installedOnly) sort else activeSort,
                        favOnly = favOnly,
                        installedOnly = installedOnly,
                        installedCount = installedCount,
                        count = displayCount,
                        query = q,
                        modern = modern,
                        viewAllMode = viewAllMode,
                        updateCount = updateItems.size,
                        shizukuRunning = shizukuRunning,
                        onSelectCat = {
                            expandedView = null; returnToExpanded = null; viewAllMode = null; showAllSorted = false
                            selectedCat = it; installedOnly = false
                        },
                        onSort = {
                            expandedView = null; returnToExpanded = null; viewAllMode = null; showAllSorted = false
                            sort = it
                        },
                        onHome = ::resetHome,
                        onToggleFav = {
                            expandedView = null; returnToExpanded = null; viewAllMode = null; showAllSorted = false
                            favOnly = !favOnly
                        },
                        onToggleInstalled = {
                            expandedView = null; returnToExpanded = null; viewAllMode = null; showAllSorted = false
                            installedOnly = !installedOnly
                        },
                    )
                }

                when {
                    prep == null && vm.shizuError != null && !vm.shizuLoading -> item("error", span = relayFull) {
                        Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            EmptyState(Sym.Bolt, stringResource(R.string.relay_could_not_load), vm.shizuError)
                            Button({ vm.refreshShizu(force = true) }, shapes = ButtonDefaults.shapes()) {
                                Icon(Sym.Refresh, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.ai_retry))
                            }
                        }
                    }
                    prep == null -> item("loading", span = relayFull) { StoreSkeleton(modern) }
                    displayCount == 0 -> item("empty", span = relayFull) {
                        EmptyState(
                            icon = if (favOnly) Sym.HeartBroken else Sym.SearchOff,
                            title = if (favOnly) stringResource(R.string.relay_no_favorites) else stringResource(R.string.relay_no_apps_found),
                            body = if (favOnly) stringResource(R.string.relay_no_favorites_body) else null,
                        )
                    }
                    modern && homeCols.isNotEmpty() && !showAllSorted && expandedView == null -> {
                        homeCols.forEachIndexed { i, c ->
                            storeCollection(
                                vm = vm,
                                c = c,
                                index = i,
                                onCategory = { slug ->
                                    expandedView = null; viewAllMode = null; showAllSorted = false
                                    selectedCat = slug; installedOnly = false
                                },
                                onCategoryCard = { card ->
                                    expandedView = null; viewAllMode = null; showAllSorted = false
                                    selectedCat = card.id; installedOnly = false
                                },
                                onShowCollectionAll = { col ->
                                    when (col.id) {
                                        "new_updated" -> { expandedView = "new_updated"; showAllSorted = false; viewAllMode = null }
                                        "updates-available" -> { expandedView = null; viewAllMode = "updates"; showAllSorted = true }
                                        else -> { expandedView = null; viewAllMode = null; showAllSorted = true }
                                    }
                                },
                                onShowAll = { expandedView = null; viewAllMode = null; showAllSorted = true },
                                onUpdateAll = {
                                    updateItems.forEach { updApp ->
                                        if (updApp.id !in d.activeDownloads && updApp.id !in d.readyToInstall) {
                                            summaryById[updApp.id]?.let(vm::downloadRelay) ?: vm.download(updApp)
                                        }
                                    }
                                },
                            )
                        }
                    }
                    modern && expandedView == "new_updated" && expandedNewUpdated.isNotEmpty() -> {
                        item("exp-title", span = relayFull) { SectionTitle(stringResource(R.string.store_new_updated), Modifier.padding(top = 8.dp)) }
                        itemsIndexed(expandedNewUpdated, key = { _, it -> "rexp-" + it.id }) { i, it ->
                            AppTile(vm, it, "rexp", Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null).reveal(i))
                        }
                        item("exp-more", span = relayFull) {
                            MoreButton(stringResource(R.string.store_view_more_apps)) {
                                returnToExpanded = "new_updated"
                                expandedView = null
                                sort = ShizuSort.RECENT
                                showAllSorted = true
                            }
                        }
                    }
                    else -> classicList(vm, groups, view, cols) { app, i, count, mod, inset ->
                        val summary = summaryById[app.id]
                        if (summary != null) RelayListRow(vm, summary, app, i, count, mod, inset = inset)
                        else AppRow(vm, app, i, count, mod, inset = inset)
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
private fun RelayFilters(
    vm: MainViewModel,
    cats: List<ShizuCategoryNode>,
    selectedCat: String,
    sort: ShizuSort,
    favOnly: Boolean,
    installedOnly: Boolean,
    installedCount: Int,
    count: Int,
    query: String,
    modern: Boolean,
    viewAllMode: String?,
    updateCount: Int,
    shizukuRunning: Boolean,
    onSelectCat: (String) -> Unit,
    onSort: (ShizuSort) -> Unit,
    onHome: () -> Unit,
    onToggleFav: () -> Unit,
    onToggleInstalled: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val lctx = LocalContext.current
    var sortMenu by remember { mutableStateOf(false) }
    val sortOpts = remember(modern) { if (modern) ShizuSort.entries else ShizuSort.entries.filter { it != ShizuSort.FEATURED } }
    val activeCatName = cats.firstOrNull { it.slug == selectedCat }?.name
    val filtered = selectedCat != "all" || query.isNotBlank() || installedOnly || viewAllMode != null
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            item("sort") {
                Box {
                    FilledTonalIconButton({ sortMenu = true }, shapes = IconButtonDefaults.shapes()) { Icon(Sym.SwapVert, stringResource(R.string.store_sort_apps)) }
                    DropdownMenu(sortMenu, { sortMenu = false }, shape = RoundedCornerShape(20.dp)) {
                        Text(stringResource(R.string.store_sort_by), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                        sortOpts.forEach { o ->
                            val on = sort == o
                            val labelRes = if (o == ShizuSort.FEATURED && modern) R.string.sort_home_page else o.labelRes
                            DropdownMenuItem(
                                { Text(stringResource(labelRes), fontWeight = if (on) FontWeight.Bold else null) },
                                { onSort(o); sortMenu = false; vm.haptic(H.SELECTION) },
                                leadingIcon = { RadioButton(on, null) },
                            )
                        }
                    }
                }
            }
            item("fav") {
                FilledTonalIconToggleButton(favOnly, { vm.haptic(H.SELECTION); onToggleFav() }, shapes = IconButtonDefaults.toggleableShapes()) {
                    Icon(if (favOnly) Sym.Favorite else Sym.FavoriteBorder, stringResource(R.string.store_show_favorites))
                }
            }
            if (cats.isNotEmpty() || installedCount > 0) item("div") { VerticalDivider(Modifier.height(28.dp).padding(horizontal = 4.dp), color = cs.outlineVariant) }
            item("home") {
                val homeOn = selectedCat == "all" && !installedOnly && viewAllMode == null
                Choice(
                    on = homeOn,
                    label = stringResource(if (modern) R.string.relay_home_tab else R.string.myapps_select_all),
                    icon = if (modern) (if (homeOn) Sym.HomeFilled else Sym.Home) else null,
                ) { onHome() }
            }
            if (installedCount > 0) {
                item("inst") {
                    Choice(installedOnly, stringResource(R.string.relay_installed_count, installedCount)) { onToggleInstalled() }
                }
            }
            items(cats, key = { it.slug }) { c ->
                Choice(selectedCat == c.slug && !installedOnly, localizedCategory(lctx, c.name)) {
                    onSelectCat(if (selectedCat == c.slug) "all" else c.slug)
                }
            }
        }
        Row(Modifier.padding(start = 20.dp, end = 12.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                if (modern && filtered) {
                    val header = when {
                        viewAllMode == "updates" -> if (updateCount == 1) stringResource(R.string.store_1_update_ready) else stringResource(R.string.store_updates_ready, updateCount)
                        activeCatName != null -> localizedCategory(lctx, activeCatName)
                        installedOnly -> stringResource(R.string.relay_installed_title)
                        else -> stringResource(R.string.store_search_results)
                    }
                    Text(header, style = MaterialTheme.typography.headlineSmallEmphasized, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val sortLabel = stringResource(if (sort == ShizuSort.FEATURED && modern) R.string.sort_home_page else sort.labelRes)
                Text(
                    "${stringResource(R.string.relay_apps_count_sub, count)} · ${if (query.isNotEmpty()) "“$query”" else sortLabel}",
                    style = MaterialTheme.typography.labelLarge,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!modern || Device.isTv) {
                IconButton({ vm.refreshShizu(force = true) }, enabled = !vm.shizuRefreshing) {
                    if (vm.shizuRefreshing) LoadingIndicator(Modifier.size(24.dp)) else Icon(Sym.Refresh, stringResource(R.string.common_refresh))
                }
            }
            if (!shizukuRunning) {
                TextButton({ vm.openSettings("installer") }, shapes = ButtonDefaults.shapes()) {
                    Icon(Sym.Bolt, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.relay_shizuku_off))
                }
            }
        }
    }
}

@Composable
private fun RelayListRow(
    vm: MainViewModel,
    summary: ShizuAppSummary,
    app: AppItem,
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    inset: Dp = 16.dp,
) {
    val cs = MaterialTheme.colorScheme; val s = LocalS.current; val compact = s.compactMode
    val lctx = LocalContext.current; val catLabel = localizedCategory(lctx, app.category)
    val fav = app.id in LocalD.current.favorites
    val src = remember { MutableInteractionSource() }
    val shapes = ListItemDefaults.segmentedShapes(index, count)
    var menu by remember { mutableStateOf(false) }
    val pkgInfo = summary.packageName?.let { vm.installedPackagesMap[normalizePackageName(it)] }
    val installedLabel = if (pkgInfo?.installed == true) stringResource(R.string.relay_installed_v, pkgInfo.version.removePrefix("v")) else null
    val metaLine = installedLabel ?: listOfNotNull(summary.authorName?.ifBlank { null }, app.size.ifBlank { null }).joinToString(" · ")
    val desc = summary.description.trim()
    val hasDesc = !compact && desc.isNotBlank()

    SwipeRow(
        shapes.shape,
        modifier.padding(horizontal = inset).focusRing(src, shapes.shape),
        left = SwipeAction(
            if (fav) Sym.HeartBroken else Sym.Favorite,
            if (fav) stringResource(R.string.store_remove_from_favorites) else stringResource(R.string.store_add_to_favorites),
            cs.tertiaryContainer,
            cs.onTertiaryContainer,
            removes = false,
        ) { vm.toggleFavorite(app.id) },
    ) {
        SegmentedListItem(
            { vm.haptic(H.SELECTION); vm.openRelayApp(summary, "relay-list") },
            shapes,
            if (compact) CompactRowHeight else Modifier,
            colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
            contentPadding = if (compact) CompactRowPadding else ListItemDefaults.ContentPadding,
            verticalAlignment = Alignment.CenterVertically,
            interactionSource = src,
            leadingContent = { AppIcon(app, if (compact) 44.dp else 52.dp, state = true) },
            overlineContent = if (compact) null else ({
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(categoryIcon(app.category), null, Modifier.size(14.dp), tint = cs.primary); Spacer(Modifier.width(4.dp))
                    Text(catLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }),
            supportingContent = {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (compact) {
                            Icon(categoryIcon(app.category), catLabel, Modifier.size(14.dp), tint = cs.primary)
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(
                            metaLine.ifEmpty { catLabel },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (pkgInfo?.installed == true) cs.primary else cs.onSurfaceVariant,
                            fontWeight = if (pkgInfo?.installed == true) FontWeight.Medium else null,
                        )
                    }
                    if (hasDesc && s.showAppAbout) {
                        Text(desc, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
            },
            trailingContent = {
                Box {
                    IconButton({ vm.haptic(H.LIGHT); menu = true }) { Icon(Sym.MoreVert, stringResource(R.string.relay_more_options_for, app.name)) }
                    RelayAppMenu(vm, summary, app, menu, { menu = false }) { vm.openRelayApp(summary, "relay-list") }
                }
            },
            onLongClick = { menu = true },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(app.name, Modifier.weight(1f, false), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                AnimatedVisibility(fav, enter = scaleIn(MaterialTheme.motionScheme.fastSpatialSpec()), exit = scaleOut()) {
                    Icon(Sym.Favorite, stringResource(R.string.detail_favorite), Modifier.padding(start = 6.dp).size(16.dp), tint = cs.primary)
                }
            }
        }
    }
}

@Composable
private fun RelayAppMenu(
    vm: MainViewModel,
    summary: ShizuAppSummary,
    app: AppItem,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onOpenDetails: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme; val d = LocalD.current; val s = LocalS.current
    val inOrbit = Orbit.findForCatalog(d.orbit, app)
    val isFav = app.id in d.favorites
    DropdownMenu(expanded, onDismiss, shape = RoundedCornerShape(20.dp)) {
        if (inOrbit != null) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.detail_view_in_orbit)) },
                leadingIcon = { Icon(Sym.CheckCircle, null, tint = cs.primary) },
                onClick = {
                    onDismiss(); vm.haptic(H.SELECTION)
                    vm.selectedApp = inOrbit.toItem(s.daysFor(inOrbit), s.streamOf(inOrbit.id), allowPre = !s.stableOnly && (inOrbit.includePre || s.orbitIncludePre))
                },
            )
        } else {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.orbit_add_to_orbit)) },
                leadingIcon = { Icon(Sym.Orbit, null) },
                onClick = { onDismiss(); vm.addRelayToOrbit(summary, vm.resolvedShizuDetailCache[summary.slug]) },
            )
        }
        DropdownMenuItem(
            text = { Text(stringResource(R.string.detail_download)) },
            leadingIcon = { Icon(Sym.Download, null) },
            onClick = { onDismiss(); vm.downloadRelay(summary) },
        )
        DropdownMenuItem(
            text = { Text(if (isFav) stringResource(R.string.relay_remove_from_wishlist) else stringResource(R.string.relay_add_to_wishlist)) },
            leadingIcon = { Icon(if (isFav) Sym.Favorite else Sym.FavoriteBorder, null) },
            onClick = { onDismiss(); vm.toggleFavorite(app.id) },
        )
        (ShizuRepo.trackUrl(summary, vm.resolvedShizuDetailCache[summary.slug]))?.let { link ->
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
