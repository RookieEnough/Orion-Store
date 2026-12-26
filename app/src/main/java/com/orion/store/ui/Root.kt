package com.orion.store.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.border
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.annotation.StringRes
import coil3.compose.AsyncImage
import com.orion.store.R
import com.orion.store.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

private data class NavItem(val tab: Tab, val icon: ImageVector, val selected: ImageVector, @StringRes val label: Int, @StringRes val subtitle: Int)
private val NAV = listOf(
    NavItem(Tab.ANDROID, Sym.Android, Sym.AndroidFilled, R.string.root_tab_apps, R.string.root_tab_apps_sub),
    NavItem(Tab.PC, Sym.DesktopWindows, Sym.DesktopWindowsFilled, R.string.root_tab_pc, R.string.root_tab_pc),
    NavItem(Tab.TV, Sym.Tv, Sym.TvFilled, R.string.root_tab_tv, R.string.root_tab_tv),
    NavItem(Tab.ORBIT, Sym.Orbit, Sym.OrbitFilled, R.string.guide_orbit, R.string.guide_orbit),
    NavItem(Tab.SHIZU, Sym.Bolt, Sym.BoltFilled, R.string.root_tab_relay, R.string.root_tab_relay_sub),
    NavItem(Tab.MAGISK, Sym.Extension, Sym.Extension, R.string.root_tab_magisk, R.string.root_tab_magisk_sub),
    NavItem(Tab.MYAPPS, Sym.GridView, Sym.GridViewFilled, R.string.root_my_apps, R.string.root_tab_my_apps_sub),
    NavItem(Tab.ABOUT, Sym.Code, Sym.CodeFilled, R.string.root_tab_dev, R.string.root_tab_dev_sub),
)
private val NAV_BY_KEY = NAV.associateBy { it.tab.name.lowercase() }

@Composable
fun OrionRoot(vm: MainViewModel) {
    val s by vm.settings.collectAsState(); val d by vm.data.collectAsState()
    val act = LocalActivity.current
    val view = LocalView.current
    // Disable Android OS touch click sounds inside Orion while Orion's click SFX is active so clicks never double up
    SideEffect { view.isSoundEffectsEnabled = !(s.soundEnabled && s.soundClick) }
    // The window's own width (it changes with split screen, freeform and folding), read once here for every screen
    val win = with(LocalDensity.current) { androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width.toDp() }
    CompositionLocalProvider(LocalVm provides vm, LocalS provides s, LocalD provides d, LocalWidthClass provides widthClassOf(win)) {
        OrionTheme(s) { ThemeRevealHost {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) { SharedTransitionLayout(if (Device.isTv) Modifier.padding(horizontal = 48.dp, vertical = 27.dp) else Modifier) { CompositionLocalProvider(LocalShared provides this) {
                Box(Modifier.fillMaxSize()) {
                BackHandler { if (!vm.back()) act?.finish() }
                val screen = when {
                    vm.forcedTest != null || vm.forcedBlocking -> 0
                    (vm.config?.maintenanceMode == true || s.localMaintenanceMode) && !vm.bypassMaintenance -> 1
                    else -> 2
                }
                AnimatedContent(screen, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "screen") {
                    when (it) { 0 -> ForcedGate(vm); 1 -> Maintenance(vm); else -> Home(vm) }
                }
                Overlays(vm)
                SnackbarHost(vm.snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(horizontal = 16.dp, vertical = 24.dp)) { OrionMessage(it) }
                }
            } } }
        } }
    }
}

@Composable
private fun Home(vm: MainViewModel) {
    val s = LocalS.current; val d = LocalD.current
    val (dock1Keys, dock2Keys) = remember(s.dock1Tabs, s.dock2Tabs, s.dock2Enabled) { s.activeDocks() }
    val dock1 = remember(dock1Keys, s.hiddenTabs) { dock1Keys.mapNotNull { NAV_BY_KEY[it] }.filter { it.tab == Tab.ABOUT || it.tab.name.lowercase() !in s.hiddenTabs } }
    val dock2 = remember(dock2Keys, s.hiddenTabs) { dock2Keys.mapNotNull { NAV_BY_KEY[it] }.filter { it.tab != Tab.ABOUT && it.tab.name.lowercase() !in s.hiddenTabs } }
    val hasDock2 = s.dock2Enabled && dock2.isNotEmpty()
    LaunchedEffect(hasDock2) { if (!hasDock2 && vm.activeDock != 0) vm.activeDock = 0 }
    val nav = navPlacement(); val rail = nav == "rail"; val topDock = nav == "top"; val bottomDock = nav == "bottom"
    val density = LocalDensity.current
    val navDensity = Density(density.density * s.bottomNavScale.coerceIn(.8f, 1.2f), density.fontScale)
    val updateCount = vm.updates.size
    LaunchedEffect(vm.tab) { vm.navShown = true }
    val hideOnScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < -8f) vm.navShown = false else if (available.y > 8f) vm.navShown = true
                return Offset.Zero
            }
        }
    }
    Row(Modifier.fillMaxSize()) {
        if (rail) CompositionLocalProvider(LocalDensity provides navDensity) {
            NavigationRail(containerColor = if (s.isOled) Color.Black else MaterialTheme.colorScheme.surfaceContainer, header = {
                Spacer(Modifier.height(12.dp))
                if (s.aiButton) AiStarFace(vm, Modifier.padding(vertical = 8.dp))
            }) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    dock1.forEach { n -> NavigationRailItem(vm.tab == n.tab, { vm.navTo(n.tab) }, { NavIcon(n, vm.tab == n.tab, updateCount) }, label = { Text(stringResource(n.label), maxLines = 1) }) }
                    if (hasDock2) {
                        HorizontalDivider(Modifier.width(36.dp).padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        dock2.forEach { n -> NavigationRailItem(vm.tab == n.tab, { vm.navTo(n.tab) }, { NavIcon(n, vm.tab == n.tab, updateCount) }, label = { Text(stringResource(n.label), maxLines = 1) }) }
                    }
                }
            }
        }
        Box(Modifier.weight(1f)) {
            Scaffold(
                Modifier.nestedScroll(hideOnScroll),
                contentWindowInsets = WindowInsets(0),
                snackbarHost = {},
                floatingActionButton = {
                    androidx.compose.animation.AnimatedVisibility(vm.cleanupPill && vm.selectedApp == null && vm.overlays.isEmpty(), Modifier.padding(bottom = if (bottomDock) 80.dp else 0.dp),
                        enter = scaleIn() + fadeIn(), exit = scaleOut() + fadeOut()) {
                        ExtendedFloatingActionButton({ vm.batchCleanup() }, containerColor = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer) {
                            Icon(Sym.CleaningServices, null); Spacer(Modifier.width(12.dp))
                            Column { Text(stringResource(R.string.root_files, d.pendingCleanup.size), fontWeight = FontWeight.Bold); Text(stringResource(R.string.root_tap_to_clean), style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                },
                floatingActionButtonPosition = FabPosition.Center,
                // The root Surface already paints the page; a second full-screen fill here was pure overdraw on every frame
                containerColor = Color.Transparent,
            ) { pad ->
                // Status bar is hidden; its slot is kept so the header clears the camera cutout, and content scrolls up through it.
                val top = WindowInsets.statusBarsIgnoringVisibility.asPaddingValues().calculateTopPadding()
                // A top dock floats over the first row, so the content starts under it (scaled like the dock itself)
                val dockH = 80.dp * s.bottomNavScale.coerceIn(.8f, 1.2f)
                val inner = PaddingValues(top = top + if (topDock) dockH else 0.dp, bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + if (bottomDock) 84.dp else 16.dp)
                // Tab switches swap instantly. The fade-through used to compose and draw both screens at once, and with a
                // grid full of artwork the incoming tab's icons loaded while the outgoing one was still on screen: that is
                // what read as a laggy, glitchy switch. Each tab keeps its saved state (scroll, entrances) while away.
                val saved = rememberSaveableStateHolder()
                Box(Modifier.fillMaxSize()) {
                    saved.SaveableStateProvider(vm.tab.name) {
                        when (vm.tab) {
                            Tab.MYAPPS -> MyAppsTab(vm, inner)
                            Tab.ORBIT -> OrbitTab(vm, inner)
                            Tab.SHIZU -> RelayTab(vm, inner)
                            Tab.MAGISK -> MagiskTab(vm, inner)
                            Tab.ABOUT -> AboutTab(vm, inner)
                            else -> StoreTab(vm, vm.tab.platform ?: Platform.ANDROID, inner)
                        }
                    }
                }
            }
            // The dock coach sits under the nav: the scrim swallows every touch on the page, while the dock stays interactive
            // so the gesture it asks for is the one that ends it.
            if (!rail && vm.dockCoach) DockSwipeCoach(vm, topDock)
            LaunchedEffect(rail, vm.dockCoach) { if (rail && vm.dockCoach) vm.dockCoach = false }
            if (!rail) CompositionLocalProvider(LocalDensity provides navDensity) {
                FloatingNav(vm, dock1, dock2, updateCount, vm.navShown, topDock, Modifier.align(if (topDock) Alignment.TopCenter else Alignment.BottomCenter))
            }
            if (!rail && s.aiButton) AiStar(vm)
        }
    }
}

/** Orion AI's entry point: a small translucent star on a slowly turning cookie. Drag it anywhere; the spot is saved as a fraction
 *  of the screen so it survives rotation. The rail gets the same star, fixed in place. */
@Composable
private fun AiStarFace(vm: MainViewModel, modifier: Modifier = Modifier, lifted: Boolean = false) {
    val cs = MaterialTheme.colorScheme; val still = LocalS.current.calm
    val spin by if (still) remember { mutableFloatStateOf(0f) } else rememberInfiniteTransition(label = "star").animateFloat(0f, 360f, infiniteRepeatable(tween(14_000, easing = androidx.compose.animation.core.LinearEasing)), label = "spin")
    val k by animateFloatAsState(if (lifted) 1.18f else 1f, MaterialTheme.motionScheme.fastSpatialSpec(), label = "lift")
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val starShape = MaterialShapes.Cookie9Sided.toShape()
    Box(modifier.size(44.dp).graphicsLayer { scaleX = k; scaleY = k }.focusRing(src, CircleShape).clip(CircleShape)
        .clickable(src, ripple()) { vm.haptic(H.MEDIUM); vm.open(Overlay.AI) }, contentAlignment = Alignment.Center) {
        Box(Modifier.matchParentSize().graphicsLayer { rotationZ = spin }.background(cs.primaryContainer.copy(alpha = .6f), starShape))
        Icon(Sym.AutoAwesome, stringResource(R.string.guide_orion_ai), Modifier.size(22.dp), tint = cs.onPrimaryContainer)
    }
}

@Composable
private fun BoxScope.AiStar(vm: MainViewModel) = BoxWithConstraints(Modifier.matchParentSize()) {
    val s = LocalS.current; val d = LocalDensity.current
    val size = with(d) { 44.dp.toPx() }; val m = with(d) { 12.dp.toPx() }
    val spanX = (constraints.maxWidth - size - 2 * m).coerceAtLeast(1f); val spanY = (constraints.maxHeight - size - 2 * m).coerceAtLeast(1f)
    // Default spot: right edge, just above the dock
    var x by remember { mutableFloatStateOf(s.aiFabX.takeIf { it >= 0f } ?: 1f) }; var y by remember { mutableFloatStateOf(s.aiFabY.takeIf { it >= 0f } ?: .84f) }
    var dragging by remember { mutableStateOf(false) }
    AiStarFace(vm, Modifier.offset { androidx.compose.ui.unit.IntOffset((m + x * spanX).toInt(), (m + y * spanY).toInt()) }
        .pointerInput(spanX, spanY) {
            detectDragGestures(onDragStart = { dragging = true; vm.haptic(H.LIGHT) }, onDragCancel = { dragging = false },
                onDragEnd = { dragging = false; vm.set { it.copy(aiFabX = x, aiFabY = y) } }) { c, delta ->
                c.consume(); x = (x + delta.x / spanX).coerceIn(0f, 1f); y = (y + delta.y / spanY).coerceIn(0f, 1f)
            }
        }, dragging)
}

/** Where the navigation lives: phones always get the bottom dock; wider windows (tablets, unfolded foldables, TVs, a wide split screen)
 *  get the side rail unless Settings moved the dock to the bottom or top. */
@Composable
fun navPlacement(): String {
    if (!LocalWidthClass.current.wide) return "bottom"
    return LocalS.current.wideNav.takeIf { it == "bottom" || it == "top" } ?: "rail"
}

/** Points at the dock and asks for the swipe, then gets out of the way. Nothing dismisses it but a real dock switch: the scrim
 *  consumes every touch on the page, and Back is swallowed too. */
@Composable
private fun BoxScope.DockSwipeCoach(vm: MainViewModel, top: Boolean) {
    val cs = MaterialTheme.colorScheme
    val s = LocalS.current
    val classicBar = (DOCKS.firstOrNull { it.id == s.navDock && it.unlocked(s) }?.id ?: "pill") == "bar"
    BackHandler(enabled = vm.dockCoach) { /* the coach ends on a successful switch, not on Back */ }
    Box(
        Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.55f)).pointerInput(Unit) {
            awaitPointerEventScope { while (true) { awaitPointerEvent().changes.forEach { it.consume() } } }
        },
    )
    val bob by rememberInfiniteTransition(label = "coachBob").animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(760, easing = androidx.compose.animation.core.LinearEasing), RepeatMode.Reverse),
        label = "coachBobValue",
    )
    Column(
        Modifier.align(if (top) Alignment.TopCenter else Alignment.BottomCenter)
            .padding(bottom = if (top) 0.dp else 96.dp, top = if (top) 96.dp else 0.dp)
            .offset { androidx.compose.ui.unit.IntOffset(0, ((if (top) 1 else -1) * (18 + 14 * bob).dp.toPx()).toInt()) }
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            if (classicBar) Sym.ArrowBack else Sym.ArrowUpward, null,
            Modifier.size(44.dp),
            tint = cs.onPrimary,
        )
        Surface(shape = RoundedCornerShape(20.dp), color = cs.primary, contentColor = cs.onPrimary) {
            Text(
                stringResource(if (classicBar) R.string.root_dock_coach_swipe_bar else R.string.root_dock_coach_swipe_pill),
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                style = MaterialTheme.typography.titleSmall,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
        Text(
            stringResource(R.string.root_dock_coach_hint),
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = .85f),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}
/** The dock in the style picked in Settings (see [DOCKS]); every style slides away while scrolling down. A locked style falls back to the pill.
 *  Supports Dock 1 <-> Dock 2 switching: swipe up on pill docks (stacked deck animation), swipe left on full-screen classic bar. */
@Composable
private fun FloatingNav(vm: MainViewModel, dock1: List<NavItem>, dock2: List<NavItem>, updates: Int, shown: Boolean, top: Boolean, modifier: Modifier) {
    val cs = MaterialTheme.colorScheme; val s = LocalS.current
    val dock = DOCKS.firstOrNull { it.id == s.navDock && it.unlocked(s) }?.id ?: "pill"
    val hasDock2 = s.dock2Enabled && dock2.isNotEmpty()
    val dockIdx = if (hasDock2) vm.activeDock.coerceIn(0, 1) else 0
    val drop by animateFloatAsState(if (shown) 0f else 1f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "drop")
    // Slides by its own height plus everything past it (system bar, margin, shadow), so no sliver stays on screen at any dock size or inset
    val dn = LocalDensity.current
    val past = if (top) WindowInsets.statusBarsIgnoringVisibility.getTop(dn) else WindowInsets.navigationBars.getBottom(dn)
    val slide = Modifier.graphicsLayer { translationY = (if (top) -1 else 1) * drop * (size.height + past + 32.dp.toPx()) }
    val edge = if (top) Modifier.windowInsetsPadding(WindowInsets.statusBarsIgnoringVisibility).padding(top = 8.dp) else Modifier.navigationBarsPadding().padding(bottom = 12.dp)
    val navElev = if (s.perf == "lite") 2.dp else 8.dp
    val swipePx = with(dn) { 26.dp.toPx() }
    if (dock == "bar") {
        // The classic bar spans the screen on phones; wide screens get it as a floating card, so it never stretches edge to edge
        val wide = LocalWidthClass.current.wide
        var dragX by remember { mutableFloatStateOf(0f) }
        val barSwipe = if (!hasDock2) Modifier else Modifier.pointerInput(hasDock2, dockIdx) {
            detectHorizontalDragGestures(
                onDragStart = { dragX = 0f },
                onDragEnd = {
                    if (dragX <= -swipePx) vm.switchDock(1 - dockIdx, fromBar = true)
                    else if (dragX >= swipePx && dockIdx == 1) vm.switchDock(0, fromBar = true)
                    dragX = 0f
                },
                onDragCancel = { dragX = 0f },
            ) { c, d -> c.consume(); dragX += d }
        }
        val m = if (wide) modifier.then(edge).then(slide).widthIn(max = 560.dp).shadow(navElev, RoundedCornerShape(28.dp)).clip(RoundedCornerShape(28.dp)).then(barSwipe)
        else modifier.then(slide).then(barSwipe)
        Box(m) {
            val spBar = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
            val fxBar = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
            AnimatedContent(dockIdx, transitionSpec = {
                (slideInHorizontally(spBar) { if (targetState == 1) it / 2 else -it / 2 } + fadeIn(fxBar)) togetherWith
                    (slideOutHorizontally(spBar) { if (targetState == 1) -it / 2 else it / 2 } + fadeOut(fxBar))
            }, label = "bar_dock") { active ->
                val activeItems = if (active == 1) dock2 else dock1
                val tight = activeItems.size >= 6
                NavigationBar(containerColor = if (s.isOled) Color.Black else cs.surfaceContainer, windowInsets = if (wide) WindowInsets(0) else NavigationBarDefaults.windowInsets) {
                    activeItems.forEach { n -> NavigationBarItem(vm.tab == n.tab, { vm.navTo(n.tab) }, { NavIcon(n, vm.tab == n.tab, updates) }, label = { Text(stringResource(n.label), maxLines = 1, overflow = TextOverflow.Ellipsis, style = if (tight) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium) }) }
                }
            }
            if (hasDock2) Row(Modifier.align(Alignment.TopCenter).padding(top = 5.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                repeat(2) { i ->
                    Box(Modifier.size(width = if (dockIdx == i) 16.dp else 5.dp, height = 4.dp).clip(Pill).background(if (dockIdx == i) cs.primary else cs.outlineVariant.copy(alpha = .7f)))
                }
            }
        }
        return
    }
    var dragY by remember { mutableFloatStateOf(0f) }
    val pillSwipe = if (!hasDock2) Modifier else Modifier.pointerInput(hasDock2, dockIdx, top) {
        detectVerticalDragGestures(
            onDragStart = { dragY = 0f },
            onDragEnd = {
                if (dragY <= -swipePx) vm.switchDock(1 - dockIdx, fromBar = false)
                else if (dragY >= swipePx && dockIdx == 1) vm.switchDock(0, fromBar = false)
                dragY = 0f
            },
            onDragCancel = { dragY = 0f },
        ) { c, d -> c.consume(); dragY += d }
    }
    val oled = s.isOled
    val frontColor = if (oled) Color.Black else cs.surfaceContainerHigh.copy(alpha = if (s.glassEffect) .96f else 1f)
    val backColor = if (oled) Color(0xFF121212) else cs.surfaceContainerHighest
    val dockShape = if (dock == "labels") RoundedCornerShape(28.dp) else Pill
    // Continuous front-to-back / back-to-front depth progress (0f = Dock 1 front, 1f = Dock 2 front), rendered without clipping or alpha layers so shadows never box on the sides
    val depth = remember { Animatable(dockIdx.toFloat()) }
    val depthSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    LaunchedEffect(dockIdx, s.calm) {
        if (s.calm) depth.snapTo(dockIdx.toFloat()) else depth.animateTo(dockIdx.toFloat(), depthSpec)
    }
    // Flat layout draws only the dock in front; stacked keeps the parked one behind it.
    val flatDock = hasDock2 && s.dockStyle == "flat"
    val dockIndices = if (hasDock2 && !flatDock) listOf(0, 1) else listOf(dockIdx)
    Box(modifier.then(edge).then(slide).then(pillSwipe), contentAlignment = if (top) Alignment.TopCenter else Alignment.BottomCenter) {
        dockIndices.forEach { i ->
            val items = if (i == 1) dock2 else dock1
            val tight = items.size >= 6
            // t = 0f when i is completely in front; t = 1f when i is parked behind the front dock
            val t = if (hasDock2 && !flatDock) (if (i == 0) depth.value else 1f - depth.value) else 0f
            val u = t.coerceIn(0f, 1f)
            val isFront = t < 0.5f
            val dir = if (top) 1f else -1f
            val incoming = i == dockIdx
            val arc = sin(u * PI).toFloat()
            val yShiftDp = if (!hasDock2) 0.dp else {
                val baseY = 10.dp * u
                val passArc = (if (incoming) -14.dp else 6.dp) * arc
                (baseY + passArc) * dir
            }
            val scale = 1f - (0.11f * u) - (0.03f * arc * if (incoming) 0f else 1f)
            val contentAlpha = (1f - (u * 1.45f)).coerceIn(0f, 1f)
            val cardElev = if (!isFront) 0.dp else navElev * (1f - (u * 1.6f)).coerceIn(0f, 1f)
            val cardColor = androidx.compose.ui.graphics.lerp(frontColor, backColor, u)
            val cardBorder = when {
                oled -> androidx.compose.foundation.BorderStroke(1.dp, cs.outline.copy(alpha = if (isFront) .5f else .35f))
                !isFront -> androidx.compose.foundation.BorderStroke(1.dp, cs.outlineVariant.copy(alpha = .5f))
                else -> null
            }
            Box(
                Modifier
                    .zIndex(if (isFront) 2f else 1f)
                    .graphicsLayer {
                        translationY = with(dn) { yShiftDp.toPx() }
                        scaleX = scale
                        scaleY = scale
                    }
            ) {
                if (dock == "vibrant" && isFront) {
                    ExpressiveDock(vm, items, updates, Modifier)
                } else {
                    Surface(
                        shape = dockShape,
                        color = cardColor,
                        shadowElevation = cardElev,
                        border = cardBorder,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Row(
                                Modifier
                                    .padding(if (tight) 4.dp else 6.dp)
                                    .graphicsLayer { alpha = contentAlpha },
                                horizontalArrangement = Arrangement.spacedBy(if (dock == "pill") 2.dp else 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                items.forEach { n ->
                                    val on = vm.tab == n.tab
                                    val fx = MaterialTheme.motionScheme.defaultEffectsSpec<Color>(); val sp = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntSize>()
                                    val (onBg, onFg, offFg) = Triple(cs.secondaryContainer, cs.onSecondaryContainer, cs.onSurfaceVariant)
                                    val bg by animateColorAsState(if (on) onBg else Color.Transparent, fx, label = "bg")
                                    val fg by animateColorAsState(if (on) onFg else offFg, fx, label = "fg")
                                    val src = remember(n.tab, i) { MutableInteractionSource() }
                                    val ind = ripple()
                                    val tap = if (!isFront) Modifier else Modifier.selectable(on, interactionSource = src, indication = null, role = Role.Tab) { vm.navTo(n.tab) }
                                    when (dock) {
                                        "pill" -> Box(Modifier.height(if (tight) 48.dp else 52.dp).then(tap), contentAlignment = Alignment.Center) {
                                            Box(Modifier.matchParentSize().clip(Pill).background(bg).indication(src, ind))
                                            Row(Modifier.padding(horizontal = if (tight) 10.dp else 14.dp), verticalAlignment = Alignment.CenterVertically) {
                                                CompositionLocalProvider(LocalContentColor provides fg) { NavIcon(n, on, updates) }
                                                AnimatedVisibility(on, enter = expandHorizontally(sp) + fadeIn(), exit = shrinkHorizontally(sp) + fadeOut()) {
                                                    Text(stringResource(n.label), Modifier.padding(start = if (tight) 4.dp else 8.dp), style = if (tight) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge, color = fg, maxLines = 1)
                                                }
                                            }
                                        }
                                        "labels" -> Column(Modifier.then(tap).padding(horizontal = if (tight) 2.dp else 8.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                            Box(Modifier.size(if (tight) 46.dp else 56.dp, if (tight) 30.dp else 32.dp), contentAlignment = Alignment.Center) {
                                                Box(Modifier.matchParentSize().clip(Pill).background(bg).indication(src, ind))
                                                CompositionLocalProvider(LocalContentColor provides fg) { NavIcon(n, on, updates) }
                                            }
                                            Text(stringResource(n.label), Modifier.padding(top = if (tight) 2.dp else 4.dp), style = when {
                                                tight -> MaterialTheme.typography.labelSmall
                                                on -> MaterialTheme.typography.labelMediumEmphasized
                                                else -> MaterialTheme.typography.labelMedium
                                            }, color = if (on) cs.onSurface else offFg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        // Each tab owns an M3 shape: picking it morphs its indicator from a circle into that shape
                                        "shapes" -> MorphBlob(listOf(MaterialShapes.Circle, DOCK_SHAPES[items.indexOf(n) % DOCK_SHAPES.size]), if (on) 1 else 0, if (tight) 48.dp else 52.dp, bg, Modifier.then(tap), Modifier.indication(src, ind)) {
                                            CompositionLocalProvider(LocalContentColor provides fg) { NavIcon(n, on, updates) }
                                        }
                                        else -> Box(Modifier.size(if (tight) 48.dp else 52.dp).then(tap), contentAlignment = Alignment.Center) {
                                            Box(Modifier.matchParentSize().clip(CircleShape).background(bg).indication(src, ind))
                                            CompositionLocalProvider(LocalContentColor provides fg) { NavIcon(n, on, updates) }
                                        }
                                    }
                                }
                            }
                            if (!isFront && hasDock2) {
                                Box(Modifier.matchParentSize().clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null) { vm.switchDock(i, fromBar = false) })
                            }
                        }
                    }
                }
            }
        }
    }
}

private val DOCK_SHAPES = listOf(MaterialShapes.Cookie9Sided, MaterialShapes.Clover4Leaf, MaterialShapes.Sunny, MaterialShapes.Flower, MaterialShapes.Gem, MaterialShapes.Pentagon)

/** The all-Expressive dock: an M3 floating toolbar whose tabs are toggle buttons that morph from circle to rounded square when picked
 *  and squash on press, in the toolbar's own color roles. */
@Composable
private fun ExpressiveDock(vm: MainViewModel, items: List<NavItem>, updates: Int, modifier: Modifier) {
    val s = LocalS.current
    HorizontalFloatingToolbar(true, modifier, colors = if (s.isOled) FloatingToolbarDefaults.standardFloatingToolbarColors(toolbarContainerColor = Color.Black)
        else FloatingToolbarDefaults.standardFloatingToolbarColors()) {
        items.forEach { n ->
            val on = vm.tab == n.tab
            FilledIconToggleButton(on, { vm.navTo(n.tab) }, modifier = Modifier.size(if (items.size >= 6) 48.dp else 52.dp), shapes = IconButtonDefaults.toggleableShapes(),
                colors = IconButtonDefaults.filledIconToggleButtonColors(containerColor = Color.Transparent)) { NavIcon(n, on, updates) }
        }
    }
}

/** A short message along the bottom: the same job as a snackbar, drawn as an expressive card instead of a plain white bar. */
@Composable
private fun OrionMessage(data: SnackbarData) {
    val cs = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp), color = cs.primaryContainer, shadowElevation = 6.dp) {
        Row(Modifier.padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            MorphBlob(listOf(MaterialShapes.Cookie9Sided, MaterialShapes.Sunny), 0, 40.dp, cs.primary) {
                Icon(Sym.Info, null, Modifier.size(20.dp), tint = cs.onPrimary)
            }
            Text(data.visuals.message, Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.bodyMedium, color = cs.onPrimaryContainer, maxLines = 4)
            data.visuals.actionLabel?.let { label ->
                FilledTonalButton({ data.performAction() }, contentPadding = ButtonDefaults.ContentPadding) { Text(label, maxLines = 1) }
            }
            IconButton({ data.dismiss() }) { Icon(Sym.Close, stringResource(R.string.xtra_close), tint = cs.onPrimaryContainer) }
        }
    }
}

@Composable
private fun NavIcon(n: NavItem, on: Boolean, updates: Int) {
    val k = remember { Animatable(1f) }; val spec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    LaunchedEffect(on) { if (on) { k.snapTo(.7f); k.animateTo(1f, spec) } }
    val lbl = stringResource(n.label)
    val icon = @Composable { Icon(if (on) n.selected else n.icon, lbl, Modifier.graphicsLayer { scaleX = k.value; scaleY = k.value }) }
    if (n.tab == Tab.MYAPPS && updates > 0) BadgedBox({ Badge(Modifier.offset(x = (-2).dp, y = 3.dp)) { Text("$updates") } }) { icon() } else icon()
}

/** Tab header, drawn as the first item of every tab so it scrolls away with the content. */
@Composable
fun Header(vm: MainViewModel) {
    val s = LocalS.current; val d = LocalD.current; val cs = MaterialTheme.colorScheme
    val subtitle = NAV.firstOrNull { it.tab == vm.tab }?.subtitle?.let { stringResource(it) } ?: ""
    Row(Modifier.fillMaxWidth().height(72.dp).padding(start = 16.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            if (vm.tab == Tab.ABOUT) Row(verticalAlignment = Alignment.CenterVertically) {
                Logo(vm); Spacer(Modifier.width(12.dp)); Text(subtitle, style = MaterialTheme.typography.titleLargeEmphasized)
            } else SearchPill(vm, subtitle)
        }
        AnimatedVisibility(vm.storeUpdateAvailable) {
            FilledTonalIconButton({ vm.fBypassed = false; vm.set { it.copy(postponedStoreUpdateUntil = 0L) }; vm.loadApps(true) }, shapes = IconButtonDefaults.shapes()) { Icon(Sym.SystemUpdate, stringResource(R.string.root_store_update)) }
        }
        if (Device.isTv) TvBetaPill(vm)
        if (vm.tab == Tab.ABOUT) IconButton({ vm.haptic(H.LIGHT); vm.open(Overlay.GUIDE) }) { Icon(Sym.MenuBook, stringResource(R.string.guide_know_orion)) }
        // The pill carries the shield on store tabs; the Dev tab has no pill, so it sits here. The megaphone, when there is news, lives here too.
        if (vm.tab == Tab.ABOUT) ShieldButton(vm)
        else AnnouncementButton(vm)
        // Updates already downloading or waiting to install are counted by those two sets; adding vm.updates.size counted them twice.
        val pendingUpdates = vm.updates.count { it.id !in d.activeDownloads && it.id !in d.readyToInstall }
        val queueCount = d.activeDownloads.size + d.readyToInstall.size + pendingUpdates
        IconButton({ vm.openSettings() }) {
            BadgedBox({
                when {
                    queueCount > 0 -> Badge(Modifier.offset(x = (-2).dp, y = 4.dp), containerColor = cs.tertiaryContainer, contentColor = cs.onTertiaryContainer) { Text("$queueCount") }
                    vm.storeUpdateAvailable -> Badge(Modifier.offset(x = (-2).dp, y = 4.dp)) { Text("!") }
                }
            }) { Icon(Sym.Settings, stringResource(R.string.root_settings)) }
        }
        val p = s.userProfile
        // Keep the saved avatarId visible when avatarUrl is missing or empty
        val headerAvatarUrl = p?.avatarUrl?.ifEmpty { null } ?: p?.avatarId?.let { id -> CHARACTERS.firstOrNull { it.id == id }?.url }
        IconButton(vm::openProfileStats) {
            Box(Modifier.size(34.dp).clip(CircleShape).background(cs.secondaryContainer), contentAlignment = Alignment.Center) {
                if (!headerAvatarUrl.isNullOrEmpty()) AsyncImage(pngAvatar(headerAvatarUrl), stringResource(R.string.root_profile), Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Text(p?.name?.firstOrNull()?.uppercase() ?: "U", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Black, color = cs.onSecondaryContainer)
            }
        }
    }
}

/** TV support is in beta: a pill in the header says so and leads to a prefilled bug report. */
@Composable
private fun TvBetaPill(vm: MainViewModel) {
    val cs = MaterialTheme.colorScheme; var open by remember { mutableStateOf(false) }
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Surface({ open = true; vm.haptic(H.LIGHT) }, Modifier.padding(end = 4.dp).focusRing(src, Pill), shape = Pill, color = cs.tertiaryContainer, contentColor = cs.onTertiaryContainer, interactionSource = src) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Sym.Tv, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.root_tv_beta), style = MaterialTheme.typography.labelLargeEmphasized)
        }
    }
    if (open) AlertDialog({ open = false }, icon = { Icon(Sym.Tv, null) }, title = { Text(stringResource(R.string.root_orion_on_tv_is_in_beta)) },
        text = { Text(stringResource(R.string.root_browse_with_your_remote_and_install)) },
        confirmButton = { TextButton({ open = false; vm.tracker.open(TV_BUG_URL) }) { Text(stringResource(R.string.root_report_a_tv_bug)) } },
        dismissButton = { TextButton({ open = false }) { Text(stringResource(R.string.root_got_it)) } })
}

private const val TV_BUG_URL = "https://github.com/RookieEnough/Orion-Store/issues/new?title=%5BTV%20beta%5D%20&body=TV%20model%3A%20%0AAndroid%20TV%20version%3A%20%0AWhat%20happened%3A%20"

@Composable
private fun Logo(vm: MainViewModel) {
    val cs = MaterialTheme.colorScheme
    Box(Modifier.size(40.dp).clip(MaterialShapes.Cookie9Sided.toShape()).background(cs.primary).clickable(onClick = vm::titleClick), contentAlignment = Alignment.Center) {
        Icon(painterResource(R.drawable.ic_splash_logo), stringResource(R.string.vm_orion_store), Modifier.size(40.dp), tint = cs.onPrimary)
    }
}

@Composable
private fun SearchPill(vm: MainViewModel, scope: String) {
    val cs = MaterialTheme.colorScheme
    val lib = vm.tab == Tab.MYAPPS; val orbit = vm.tab == Tab.ORBIT; val shizu = vm.tab == Tab.SHIZU; val magisk = vm.tab == Tab.MAGISK
    // Read through LocalD: vm.tabState is a plain StateFlow read, invisible to Compose, so this skippable pill never saw the typed text.
    val q = when { lib -> vm.libraryQuery; orbit -> vm.orbitQuery; shizu -> vm.shizuQuery; magisk -> vm.magiskQuery; else -> LocalD.current.tab(vm.tab.key()).query }
    val set: (String) -> Unit = { when { lib -> vm.libraryQuery = it; orbit -> vm.orbitQuery = it; shizu -> vm.shizuQuery = it; magisk -> vm.magiskQuery = it; else -> vm.search(it) } }
    // The field keeps its own text so typing never waits on the store's state: writing the query into the persisted state
    // recomposes the whole catalog, and doing that per keystroke made the box lag behind the keyboard and drop letters.
    var typed by remember { mutableStateOf(q) }
    LaunchedEffect(q) { if (q != typed) typed = q }
    LaunchedEffect(typed) { if (typed != q) { kotlinx.coroutines.delay(120); set(typed) } }
    var searchFocused by remember { mutableStateOf(false) }
    // The pill stays on screen under an app's page with its focus, so leaving Orion and coming back made Android raise the keyboard over the page.
    val focusManager = LocalFocusManager.current
    LaunchedEffect(vm.selectedApp != null) { if (vm.selectedApp != null && searchFocused) focusManager.clearFocus() }
    // Capped so the pill keeps a search bar's proportions on tablets and TVs instead of running across the whole store
    Row(Modifier.fillMaxWidth().widthIn(max = 680.dp).height(52.dp).clip(Pill).background(cs.surfaceContainerHigh).padding(start = 6.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Logo(vm)
        BasicTextField(typed, { typed = it }, Modifier.weight(1f).onFocusChanged { st ->
            if (st.isFocused && !searchFocused) vm.sound(com.orion.store.platform.SoundEvent.SEARCH_ACTIVATE)
            searchFocused = st.isFocused
        }.padding(horizontal = 12.dp), singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = cs.onSurface), cursorBrush = SolidColor(cs.primary),
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (typed.isEmpty()) Text(when { lib -> stringResource(R.string.root_search_my_apps); orbit -> stringResource(R.string.root_search_orbit); shizu -> stringResource(R.string.root_search_relay); magisk -> stringResource(R.string.root_search_magisk); else -> stringResource(R.string.root_search, scope) }, style = MaterialTheme.typography.bodyLarge, color = cs.onSurfaceVariant, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    field()
                }
            })
        AnimatedContent(typed.isNotEmpty(), label = "trail") { typing ->
            if (typing) IconButton({ typed = ""; set("") }) { Icon(Sym.Close, stringResource(R.string.guide_clear_search)) }
            else ShieldButton(vm)
        }
    }
}

/** Sideloading protection, always one tap away: crossed while Android's developer verification is on, checked once Orion turned it off.
 *  Only the Orion Xtra switch hides it. */
@Composable
private fun ShieldButton(vm: MainViewModel) {
    val s = LocalS.current; val cs = MaterialTheme.colorScheme
    if (!s.verifierBadge || (vm.verifierState == com.orion.store.platform.Verifier.State.ABSENT && "verifier=secured" !in s.seenFlags)) return
    val on = vm.verifierState != com.orion.store.platform.Verifier.State.ACTIVE
    IconButton({ vm.haptic(H.LIGHT); vm.openVerifier() }) {
        Icon(if (on) Sym.GppGood else Sym.GppBad, if (on) stringResource(R.string.root_sideloading_protected_tap_to_revert) else stringResource(R.string.root_sideloading_not_protected), tint = if (on) cs.primary else cs.error)
    }
}

/** Announcements arrive as a rich tooltip that drops from a megaphone in the header; it pulses while unread and leaves after Got it. */
@Composable
private fun AnnouncementButton(vm: MainViewModel) {
    val ann = vm.config?.announcement?.takeIf { it.isNotBlank() } ?: return
    val cs = MaterialTheme.colorScheme
    // Gone for good once read; only a new announcement brings it back. Old ones are read from Settings.
    val unread = !vm.announcementDismissed()
    if (!unread) return
    val tip = rememberTooltipState(isPersistent = true)
    // The popup queue decides when the announcement drops; closing it hands the turn to the next popup
    LaunchedEffect(vm.announceNow) { if (vm.announceNow) { tip.show(); vm.announceNow = false } }
    DisposableEffect(Unit) { onDispose { vm.announceNow = false } }
    LaunchedEffect(vm.selectedApp, vm.overlays.size, vm.tab) { if (vm.selectedApp != null || vm.overlays.isNotEmpty()) tip.dismiss() }
    TooltipBox(
        TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below, 8.dp),
        tooltip = {
            RichTooltip(title = { Text(stringResource(R.string.root_from_the_orion_team)) }, caretShape = TooltipDefaults.caretShape(),
                action = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton({ tip.dismiss() }) { Text(stringResource(R.string.root_later)) }
                        if (unread) TextButton({ vm.dismissAnnouncement(); vm.haptic(H.SELECTION); tip.dismiss() }) { Text(stringResource(R.string.root_got_it)) }
                    }
                },
                colors = TooltipDefaults.richTooltipColors(containerColor = cs.secondaryContainer, contentColor = cs.onSecondaryContainer,
                    titleContentColor = cs.onSecondaryContainer, actionContentColor = cs.primary)) { Text(ann) }
        },
        state = tip, hasAction = true,
    ) {
        val scope = rememberCoroutineScope()
        IconButton({ scope.launch { tip.show() } }) {
            val still = LocalS.current.calm
            BadgedBox({ if (unread) {
                // The pulse only runs while unread and animations are active: an idle infinite transition still ticks every frame.
                val pulse by if (still) remember { mutableFloatStateOf(1f) } else rememberInfiniteTransition(label = "pulse").animateFloat(1f, 1.18f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "p")
                Badge(Modifier.graphicsLayer { scaleX = pulse; scaleY = pulse })
            } }) {
                Icon(Sym.Campaign, stringResource(R.string.root_announcement), tint = if (unread) cs.primary else LocalContentColor.current)
            }
        }
    }
}


@Composable
private fun Overlays(vm: MainViewModel) {
    var lastApp by remember { mutableStateOf<AppItem?>(null) }
    vm.selectedApp?.let { lastApp = it }
    // Under the app page, so an app opened from the chat lands on top and backing out returns to the conversation
    AnimatedVisibility(Overlay.AI in vm.overlays, enter = slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { it / 5 } + fadeIn(), exit = slideOutVertically { it / 5 } + fadeOut()) {
        Surface(Modifier.fillMaxSize().trapFocus(), color = MaterialTheme.colorScheme.surface) { AiScreen(vm) { vm.close(Overlay.AI) } }
    }
    AnimatedVisibility(vm.selectedApp != null, enter = EnterTransition.None, exit = ExitTransition.None) {
        LaunchedEffect(vm.selectedApp, transition.currentState, transition.targetState) {
            if (vm.selectedApp == null && transition.currentState == EnterExitState.PostExit && transition.targetState == EnterExitState.PostExit) {
                lastApp = null
                vm.openFrom = null
            }
        }
        val duration = if (LocalS.current.calm) 0 else 220
        val progress by transition.animateFloat(transitionSpec = { tween(duration, easing = LinearEasing) }, label = "app detail") {
            if (it == EnterExitState.Visible) 1f else 0f
        }
        Surface(Modifier.fillMaxSize().trapFocus().graphicsLayer {
            // Ease the shared progress so Back retraces the opening frames.
            val p = FastOutSlowInEasing.transform(progress)
            alpha = p; scaleX = .92f + .08f * p; scaleY = scaleX
            clip = true; shape = RoundedCornerShape(48.dp * (1f - p))
        }, color = MaterialTheme.colorScheme.surface) {
            lastApp?.let { app -> key(app.id) { DetailScreen(vm, app) } }
        }
    }
    AnimatedVisibility(Overlay.SETTINGS in vm.overlays, enter = slideInHorizontally { it / 3 } + fadeIn(), exit = slideOutHorizontally { it / 3 } + fadeOut()) {
        Surface(Modifier.fillMaxSize().trapFocus(), color = MaterialTheme.colorScheme.surface) { SettingsScreen(vm) }
    }
    AnimatedVisibility(Overlay.GUIDE in vm.overlays, enter = slideInVertically { it / 4 } + fadeIn(), exit = slideOutVertically { it / 4 } + fadeOut()) {
        Surface(Modifier.fillMaxSize().trapFocus(), color = MaterialTheme.colorScheme.surface) { KnowOrionScreen(vm) { vm.close(Overlay.GUIDE) } }
    }
    AnimatedVisibility(Overlay.WRAPPED in vm.overlays, enter = slideInVertically { it / 5 } + fadeIn(), exit = slideOutVertically { it / 5 } + fadeOut()) {
        Surface(Modifier.fillMaxSize().trapFocus(), color = MaterialTheme.colorScheme.surface) { WrappedScreen(vm) }
    }
    fun o(x: Overlay) = x in vm.overlays
    if (o(Overlay.RELEASE_NOTES)) ReleaseNotesSheet(vm) { vm.close(Overlay.RELEASE_NOTES) }
    if (o(Overlay.FAQ)) FaqSheet(vm) { vm.close(Overlay.FAQ) }
    if (o(Overlay.SUBMISSION)) SubmissionSheet(vm) { vm.close(Overlay.SUBMISSION) }
    if (o(Overlay.AD_DONATION)) AdDonationSheet(vm) { vm.close(Overlay.AD_DONATION) }
    if (vm.welcomeOpen) WelcomeSheet(vm)
    if (o(Overlay.CUSTOM_BUNDLE)) CustomBundleSheet(vm) { vm.close(Overlay.CUSTOM_BUNDLE) }
    if (o(Overlay.PROFILE_STATS)) ProfileStatsSheet(vm) { vm.close(Overlay.PROFILE_STATS) }
    if (o(Overlay.DOWNLOADS)) DownloadsSheet(vm) { vm.close(Overlay.DOWNLOADS) }
    if (o(Overlay.NOTICE)) NoticeSheet(vm) { vm.dismissNotice() }
    if (o(Overlay.TUTORIAL)) TutorialSheet(vm) { vm.close(Overlay.TUTORIAL) }
    // The bundle stays selected while one of its apps is open, so backing out of the detail page lands on the bundle again.
    vm.selectedBundle?.takeIf { vm.selectedApp == null }?.let { BundlePreviewSheet(vm, it) { vm.selectedBundle = null } }
    vm.vtTarget?.let { VirusTotalSheet(vm, it) { vm.vtTarget = null } }
    if (vm.changeRequest) vm.selectedApp?.let { ChangeRequestSheet(vm, it) { vm.changeRequest = false } }
    vm.autoReport?.let { log -> AutoReportDialog(vm, log) }
    if (vm.guidePrompt) GuidePromptDialog(vm)
    if (vm.doubleDockPrompt) DoubleDockIntroDialog(vm)
    if (vm.verifierPrompt) VerifierDialog(vm)
    if (vm.verifierSetup) DirectInstallSheet(vm) { vm.verifierSetupClosed() }
    vm.devProfile?.let { (dev, from) -> if (vm.selectedApp?.id == from) DevSheet(vm, dev) { vm.devProfile = null } else SideEffect { vm.devProfile = null } }
    if (vm.donateNudge) DonateNudgeDialog(vm)
    vm.installAsk?.let { (a, f) -> InstallOptionsSheet(vm, a, f) { vm.installAsk = null } }
    vm.uninstallManyAsk?.let { list ->
        AlertDialog({ vm.uninstallManyAsk = null }, icon = { Icon(Sym.Delete, null) }, title = { Text(stringResource(R.string.root_uninstall_apps, list.size)) },
            text = { Text(stringResource(R.string.root_uninstall_many_body, list.joinToString(", ") { it.name }), maxLines = 6, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
            confirmButton = { Button({ vm.uninstallManyAsk = null; vm.uninstallMany(list) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.detail_uninstall)) } },
            dismissButton = { TextButton({ vm.uninstallManyAsk = null }) { Text(stringResource(R.string.common_cancel)) } })
    }
    vm.uninstallAsk?.let { a ->
        AlertDialog({ vm.uninstallAsk = null }, icon = { Icon(Sym.Delete, null) }, title = { Text(stringResource(R.string.root_uninstall_app, a.name)) },
            text = { Text(stringResource(R.string.root_uninstall_body)) },
            confirmButton = { Button({ vm.uninstallAsk = null; vm.uninstall(a, true) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.detail_uninstall)) } },
            dismissButton = { TextButton({ vm.uninstallAsk = null }) { Text(stringResource(R.string.common_cancel)) } })
    }
    vm.wifiAsk?.let { (app, url) ->
        AlertDialog({ vm.wifiAsk = null }, icon = { Icon(Sym.Wifi, null) }, title = { Text(stringResource(R.string.root_mobile_data_title)) },
            text = { Text(stringResource(R.string.root_wifi_only_dl_body, app.name)) },
            confirmButton = { Button({ vm.wifiAsk = null; vm.download(app, url, allowMobile = true) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.root_download_anyway)) } },
            dismissButton = { TextButton({ vm.wifiAsk = null }) { Text(stringResource(R.string.root_not_now)) } })
    }
    vm.directFailed?.let { f ->
        fun close() { vm.directFailed = null }
        var always by remember(f) { mutableStateOf(false) }
        AlertDialog(::close, icon = { Icon(Sym.ErrorOutline, null) },
            title = { Text(if (f.noWifi) stringResource(R.string.root_adb_needs_wifi) else stringResource(R.string.apkinstall_wireless_didnt_answer)) },
            text = {
                Column {
                    Text(if (f.noWifi) stringResource(R.string.root_adb_connect_wifi_body)
                        else stringResource(R.string.root_adb_retry_or_installer, f.msg))
                    if (f.noWifi) Row(Modifier.fillMaxWidth().clickable { always = !always }.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(always, { always = it }); Text(stringResource(R.string.root_always_installer_no_wifi))
                    }
                }
            },
            confirmButton = { TextButton({ if (always) vm.set { it.copy(offWifiInstall = "installer") }; close(); vm.installFile(f.app, f.file, regular = true) }) { Text(stringResource(R.string.vm_use_installer)) } },
            dismissButton = { TextButton(::close) { Text(stringResource(R.string.common_cancel)) } })
    }
    vm.installIssue?.let { i ->
        fun close() { vm.installIssue = null }
        AlertDialog(::close, icon = { Icon(Sym.ErrorOutline, null) }, title = { Text(i.title) },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(i.text)
                    if (i.uninstall != null && i.retry != null) {
                        TextButton({ close(); vm.exportApk(i.app, i.retry) }) {
                            Icon(Sym.SaveAlt, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.detail_export_apk_to_downloads))
                        }
                    }
                }
            },
            confirmButton = {
                if (i.uninstall != null) TextButton({ close(); vm.tracker.uninstall(i.uninstall) }) { Text(stringResource(R.string.root_uninstall_current)) }
                else TextButton(::close) { Text(stringResource(R.string.root_got_it)) }
            },
            dismissButton = { i.retry?.let { f -> TextButton({
                // The Beyond install picks were just saved when the user tapped Install in the options sheet. Passing them keeps the retry from
                // opening that sheet again, which would run the same checks again and show this dialog again.
                close(); vm.installFile(i.app, f, regular = i.regular, force = !i.regular, opts = if (!i.regular && vm.s.installOptions) vm.s.installFlags else null)
            }) { Text(if (i.regular) stringResource(R.string.root_use_installer) else stringResource(R.string.root_try_anyway)) } } })
    }
}

/** The occasional ask for support, shown after an install now and then (see MainViewModel.maybeNudgeDonate). */
@Composable
private fun DonateNudgeDialog(vm: MainViewModel) {
    val cs = MaterialTheme.colorScheme
    fun done(support: Boolean, never: Boolean = false) {
        vm.donateNudge = false
        if (never) vm.set { it.copy(donateNudgeOff = true) }
        if (support) { vm.haptic(H.SUCCESS); vm.tab = Tab.ABOUT; vm.donateOpen = true }
    }
    AlertDialog({ done(false) },
        icon = { MorphBlob(listOf(MaterialShapes.Cookie9Sided, MaterialShapes.Heart), 0, 64.dp, cs.tertiaryContainer) { Icon(Sym.VolunteerActivism, null, Modifier.size(30.dp), tint = cs.onTertiaryContainer) } },
        title = { Text(stringResource(R.string.root_orion_is_one_person), style = MaterialTheme.typography.headlineSmallEmphasized) },
        text = { Text(stringResource(R.string.root_donate_nudge_body)) },
        confirmButton = { Button({ done(true) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.about_support_orion)) } },
        dismissButton = {
            Row {
                TextButton({ done(false, never = true) }) { Text(stringResource(R.string.root_dont_ask_again)) }
                TextButton({ done(false) }) { Text(stringResource(R.string.root_maybe_later)) }
            }
        })
}

/** Sideloading protection. Offered once by itself while Android's developer-verification component is on, then always reachable from the
 *  header shield, which also reverts it in one tap. Taps outside never close it; only its buttons and Back do. */
@Composable
private fun VerifierDialog(vm: MainViewModel) {
    val cs = MaterialTheme.colorScheme
    val step = vm.verifierStep; val revert = vm.verifierReverting
    val working = step == "working"; val safe = step == "protected"; val failed = step == "failed"; val setup = step == "setup"
    AlertDialog({ if (!working) vm.finishVerifier() },
        properties = androidx.compose.ui.window.DialogProperties(dismissOnClickOutside = false),
        icon = {
            when {
                working -> LoadingIndicator(Modifier.size(64.dp))
                safe -> MorphBlob(listOf(MaterialShapes.Cookie9Sided, MaterialShapes.Sunny), 0, 64.dp, cs.primaryContainer) { Icon(Sym.GppGood, null, Modifier.size(32.dp), tint = cs.onPrimaryContainer) }
                else -> MorphBlob(listOf(MaterialShapes.Cookie9Sided, MaterialShapes.Heart), 0, 64.dp, if (failed) cs.errorContainer else cs.tertiaryContainer) {
                    Icon(when { failed -> Sym.GppMaybe; setup -> Sym.Speed; else -> Sym.GppBad }, null, Modifier.size(32.dp), tint = if (failed) cs.onErrorContainer else cs.onTertiaryContainer)
                }
            }
        },
        title = {
            Text(when {
                working -> if (revert) stringResource(R.string.root_verifier_reverting) else stringResource(R.string.root_verifier_securing); safe -> stringResource(R.string.root_verifier_protected); failed -> if (revert) stringResource(R.string.root_verifier_couldnt_revert) else stringResource(R.string.root_verifier_couldnt_secure)
                setup -> stringResource(R.string.root_verifier_one_quick_setup_first); else -> stringResource(R.string.root_verifier_protect_sideloading)
            }, style = MaterialTheme.typography.headlineSmallEmphasized)
        },
        text = {
            Text(when {
                working -> if (revert) stringResource(R.string.root_verifier_switching_back_on) else stringResource(R.string.root_verifier_switching_off)
                safe -> stringResource(R.string.root_verifier_safe_body)
                failed -> vm.verifierError
                setup -> stringResource(R.string.root_verifier_setup_body)
                else -> stringResource(R.string.root_verifier_intro_body)
            })
        },
        confirmButton = {
            when {
                working -> {}
                safe -> Button({ vm.finishVerifier() }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.xtra_done)) }
                failed -> Button({ if (revert) vm.revertVerifier() else vm.secureDevice() }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.root_try_again)) }
                setup -> Button({ vm.setupForVerifier() }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.root_set_up)) }
                else -> Button({ vm.secureDevice() }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.root_secure_me)) }
            }
        },
        dismissButton = {
            when {
                working -> {}
                safe -> TextButton({ vm.revertVerifier() }) { Text(stringResource(R.string.root_revert)) }
                else -> TextButton({ vm.finishVerifier() }) { Text(if (failed || setup) stringResource(R.string.xtra_close) else stringResource(R.string.root_not_now)) }
            }
        })
}

/** One-time 3.0 Double Dock walkthrough: immediate on upgrade, after 5 boots on a fresh 3.0 install, immune to stray taps. */
@Composable
fun DoubleDockIntroDialog(vm: MainViewModel) {
    val cs = MaterialTheme.colorScheme
    val s = LocalS.current
    val dock = DOCKS.firstOrNull { it.id == s.navDock && it.unlocked(s) }?.id ?: "pill"
    val classicBar = dock == "bar"
    val body = stringResource(if (classicBar) R.string.root_double_dock_body_bar else R.string.root_double_dock_body_pill)
    AlertDialog(
        onDismissRequest = {},
        properties = androidx.compose.ui.window.DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
        icon = {
            MorphBlob(listOf(MaterialShapes.Cookie9Sided, MaterialShapes.Sunny), 0, 64.dp, cs.primaryContainer) {
                Icon(if (classicBar) Sym.SwapHoriz else Sym.SwapVert, null, Modifier.size(30.dp), tint = cs.onPrimaryContainer)
            }
        },
        title = { Text(stringResource(R.string.root_double_dock_title), style = MaterialTheme.typography.headlineSmallEmphasized) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(body, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                Surface(shape = RoundedCornerShape(20.dp), color = cs.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(
                            Modifier.size(48.dp).background(cs.primary.copy(alpha = .14f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(if (classicBar) Sym.SwapHoriz else Sym.SwapVert, null, tint = cs.primary)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                stringResource(if (classicBar) R.string.root_double_dock_bar_gesture_title else R.string.root_double_dock_pill_gesture_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                stringResource(if (classicBar) R.string.root_double_dock_bar_gesture_desc else R.string.root_double_dock_pill_gesture_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button({ vm.haptic(H.SUCCESS); vm.dismissDoubleDockGuide(false) }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.root_got_it))
            }
        },
        dismissButton = {
            TextButton({ vm.dismissDoubleDockGuide(true) }) { Text(stringResource(R.string.root_arrange_docks)) }
        },
    )
}

/** One-time hello for 2.2.0: points everyone at Know Orion. */
@Composable
private fun GuidePromptDialog(vm: MainViewModel) {
    val cs = MaterialTheme.colorScheme
    fun done(open: Boolean) { vm.guidePrompt = false; vm.setFlag("guide", STORE_VERSION); if (open) { vm.haptic(H.SUCCESS); vm.open(Overlay.GUIDE) } }
    AlertDialog({ done(false) },
        icon = { MorphBlob(listOf(MaterialShapes.Cookie9Sided, MaterialShapes.Sunny), 0, 64.dp, cs.primaryContainer) { Icon(Sym.MenuBook, null, Modifier.size(30.dp), tint = cs.onPrimaryContainer) } },
        title = { Text(stringResource(R.string.root_get_to_know_orion), style = MaterialTheme.typography.headlineSmallEmphasized) },
        text = { Text(stringResource(R.string.root_every_feature_now_lives_in_one)) },
        confirmButton = { Button({ done(true) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.root_show_me)) } },
        dismissButton = { TextButton({ done(false) }) { Text(stringResource(R.string.root_later)) } })
}

/** Shown on the first start after a background pass that hit a problem. Failed updates stay ready to install with one tap. */
@Composable
private fun AutoReportDialog(vm: MainViewModel, log: List<AutoResult>) {
    val clean = remember(log) { mergeAutoLog(log, emptyList()) }
    val failed = clean.filter { !it.ok }; val ok = clean.filter { it.ok }
    AlertDialog(vm::dismissAutoReport, icon = { Icon(Sym.SystemUpdate, null) },
        title = { Text(if (failed.size == 1) stringResource(R.string.root_1_update_needs_you) else stringResource(R.string.root_updates_need_you, failed.size)) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (ok.isNotEmpty()) Text(stringResource(R.string.root_updated_in_the_background, ok.joinToString { it.name }), style = MaterialTheme.typography.bodyMedium)
                failed.forEach { r ->
                    Column {
                        Text("${r.name} ${r.version}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(r.error ?: stringResource(R.string.autoupdate_install_failed), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = { TextButton({ vm.dismissAutoReport(); vm.openSettings("queue") }) { Text(stringResource(R.string.root_open_queue)) } },
        dismissButton = { TextButton(vm::dismissAutoReport) { Text(stringResource(R.string.root_later)) } })
}
