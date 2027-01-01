package com.orion.store.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.animation.animateColorAsState
import androidx.compose.ui.graphics.Brush
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import coil3.compose.AsyncImage
import com.orion.store.R
import com.orion.store.data.*
import com.orion.store.platform.SoundEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun streamColor(t: String) = when (t) {
    "Stable" -> Safe; "Beta" -> MaterialTheme.colorScheme.primary
    "Alpha" -> Color(0xFFF97316); "Nightly" -> Color(0xFFA855F7); else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun StreamBadge(t: String) = Tag(t.uppercase(), streamColor(t))

@Composable
fun DetailScreen(vm: MainViewModel, base: AppItem) {
    val onBack = { vm.selectedApp = null }
    androidx.activity.compose.BackHandler(onBack = onBack)
    val s = LocalS.current; val d = LocalD.current; val scope = rememberCoroutineScope(); val cs = MaterialTheme.colorScheme
    val clip = LocalClipboardManager.current
    val emailFallbackMsg = stringResource(R.string.detail_no_email_copied)
    val hideToast = stringResource(R.string.detail_hidden_from_store, base.name)
    val unhideToast = stringResource(R.string.detail_shown_in_store, base.name)
    val liveBase = remember(base, d.orbit, s.orbitMinAgeDays, s.orbitIncludePre, s.appStreams, s.installedVersions) {
        if (!Orbit.owns(base.id)) base
        else d.orbit.firstOrNull { it.id == base.id }?.let(vm::orbitItem) ?: base
    }
    // Stable releases only: Orion Library's version picker and Download see just the stable build. Apps with no stable release keep theirs.
    val app = remember(liveBase, s.resolvedPackageNames, s.stableOnly, s.includePreReleases) { liveBase.copy(packageName = s.resolvedPackageNames[liveBase.id] ?: liveBase.packageName,
        availableVersions = if (s.stableOnly && !Orbit.owns(liveBase.id)) liveBase.availableVersions.filter { it.type == "Stable" }.ifEmpty { liveBase.availableVersions } else liveBase.availableVersions) }
    val isRelay = app.id.startsWith("shizu:")
    val isMagisk = app.id.startsWith("magisk:")
    val isExternalCatalog = isRelay || isMagisk
    val resolving = vm.resolvingExternalId == app.id
    val resolvingMeta = !isExternalCatalog && app.availableVersions.isEmpty() && vm.resolvingVersionId == app.id
    val activeStream = s.streamFor(app)
    val heldByOther = remember(app.id, app.packageName, s.installedVersions, s.resolvedPackageNames, d.apps, d.importedApps) { !isExternalCatalog && packageHeldByAnotherEntry(app, s, vm.allApps()) }
    val local = s.installedVersions[app.id]
        ?: if (isMagisk) vm.installedMagisk[app.id.removePrefix("magisk:")]?.version
        else if (heldByOther) null
        else normalizePackageName(app.packageName).takeIf { it.isNotEmpty() }?.let { vm.installedPackagesMap[it]?.version }
    val (devArch, devAbis) = remember { vm.tracker.deviceArch() }
    val deviceFormFactor = with(LocalContext.current) { remember { if (Device.isTv) FormFactor.TV else if (packageManager.hasSystemFeature("android.hardware.type.watch")) FormFactor.WATCH else FormFactor.PHONE } }
    val pkgInfo = if (heldByOther) null else vm.pkgInfoFor(app)
    val build = s.installedBuilds[app.id]
    val installerPkg = s.installSources[app.id].orEmpty()
    val installed = !local.isNullOrEmpty()
    val android = app.installsHere()
    val foreignStoreBlocked = installed && android && !isMagisk && isForeignStoreManagedPatchedBuild(app, installerPkg, build)
    // Judged exactly like the Updates lane, so an app page cannot claim an update the lane would not show.
    val needsUpdate = hasAvailableUpdate(
        app = app,
        installed = local,
        stream = activeStream,
        build = build,
        installedVersionCode = pkgInfo?.versionCode ?: 0L,
        installedLastUpdateTime = pkgInfo?.lastUpdateTime ?: build?.lastUpdateTime ?: 0L,
        installedApkSize = pkgInfo?.baseApkSize ?: build?.apkSize ?: 0L,
        installedIsSplit = pkgInfo?.isSplit ?: false,
        installerPkg = installerPkg,
        enableRebuildDateCheck = s.enableRebuildDateCheck,
        deviceArch = devArch,
        abis = devAbis,
        settings = s,
    ) && (!isPatchedBuildApp(app) || vm.hasConfirmedUpdate(app))
    val upToDate = installed && !needsUpdate && !foreignStoreBlocked
    val activeId = d.activeDownloads[app.id]; val cleanup = d.pendingCleanup[app.id]?.fileName; val ready = d.readyToInstall[app.id]
    val status = d.downloadStatus[app.id]; val progress = vm.dlProgress[app.id] ?: d.downloadProgress[app.id] ?: 0f
    val installing = vm.installingId == app.id; val scanning = vm.scanningId == app.id
    val fallback = app.latestVersion == "Unknown" || app.version == "View on GitHub"
    val hasTarget = (app.downloadUrl.isNotEmpty() && app.downloadUrl != "#") || app.variants.isNotEmpty() || app.availableVersions.isNotEmpty()
    val unavailable = ready == null && cleanup == null && !installed && !hasTarget && app.latestVersion == "Latest" && app.size == "Varies"
    val path = app.downloadUrl.lowercase().substringBefore('?').substringBefore('#')
    val packaged = listOf(".apk", ".apks", ".xapk", ".apkm", ".zip", ".exe", ".dmg").any(path::endsWith)
    val directHost = listOf("uptodown.com", "winudf.com", "apkpure.com", "apkmirror.com", "itch.io", "itch.zone").any { it in path }
    // A known source already resolved a file. The link itself often does not end in .apk (APKMirror's download page is one of those).
    val tracked = Orbit.owns(app.id) || app.repoUrl?.takeIf { it.isNotBlank() && it != "#" }?.let { Orbit.sourceOf(it) != OrbitSource.WEB } == true
    val external = !tracked && !directHost && (path.startsWith("http://") || path.startsWith("https://")) && !packaged && "github.com" !in path
    val domain = if (external) runCatching { app.downloadUrl.toUri().host!!.replace("www.", "") }.getOrDefault("Source") else stringResource(R.string.detail_external_source)
    val fav = app.id in d.favorites
    val shareText = stringResource(R.string.detail_check_out_on_orion_store, app.name)
    val launchError = stringResource(R.string.detail_could_not_launch_app_it_may)
    val updatesReturnMsg = stringResource(R.string.detail_updates_for_will_show_again, app.name)
    val leftMsg = stringResource(R.string.detail_left_my_apps_and_updates, app.name)
    val backMsg = stringResource(R.string.detail_is_back_in_my_apps, app.name)
    val undoLabel = stringResource(R.string.detail_undo)

    var target by remember(app.id) { mutableStateOf<VersionOption?>(null) }
    val activeTarget = target?.takeIf { t -> app.availableVersions.any { it.tag == t.tag && it.version == t.version && it.type == t.type } }
    // The version this page shows and Download installs: the one picked by hand, else the newest on the active channel
    val shown = activeTarget ?: preferredVersionOption(app, activeStream) ?: app.availableVersions.firstOrNull()
    var versions by remember { mutableStateOf(false) }; var variants by remember { mutableStateOf(false) }
    var microG by remember { mutableStateOf(false) }; var shareSheet by remember { mutableStateOf(false) }
    var ignoreMenu by remember { mutableStateOf(false) }; var lightbox by remember { mutableStateOf<Int?>(null) }
    var cleanupPrompt by remember(app.id) { mutableStateOf(cleanup != null) }; var handled by remember(app.id) { mutableStateOf(false) }
    var cleaning by remember { mutableStateOf(false) }; var more by remember { mutableStateOf(false) }
    var switchConfirm by remember(app.id) { mutableStateOf(false) }
    LaunchedEffect(cleanup) { if (cleanup != null) { if (!handled) cleanupPrompt = true } else { cleanupPrompt = false; handled = false } }

    fun microGThen(u: String?) {
        if (app.id in Defaults.MICROG_DEPENDENT_APPS && ready == null && MICROG_PACKAGES.none { runCatching { vm.tracker.appInfo(it).installed }.getOrDefault(false) }) { microG = true; return }
        vm.download(app, u)
    }
    fun proceed(v: VersionOption, allowLockedSkip: Boolean = true) {
        val picks = v.variants.filter(::isInstallableVariant).ifEmpty { v.variants }
        if (picks.size > 1) {
            // Lock variant: skip the picker only when the locked arch has exactly one phone/TV flavor,
            // and never when the user explicitly picked a version from the version list so cross-ABI
            // flavors (e.g. mpv-android allstorage-universal) stay reachable (#337).
            if (allowLockedSkip) lockedVariantPick(picks, v.secondaryVariants, s, deviceFormFactor)?.let { microGThen(it.url); return }
            target = v; variants = true
        } else microGThen(picks.firstOrNull()?.url ?: app.downloadUrl)
    }
    fun action(u: String? = null) {
        if (installing || activeId != null || scanning || unavailable) return
        when {
            u != null -> microGThen(u)
            ready != null -> vm.download(app)
            // With an update on offer and no version picked, start the update itself. The version list stays one tap away
            // from the Version cell and the "Other versions and builds" menu entry.
            needsUpdate && activeTarget == null -> microGThen(null)
            // Magisk pages have no version picker in the Version cell or the menu, so Download stays their way to older versions
            isMagisk && activeTarget == null && app.availableVersions.size > 1 -> versions = true
            else -> {
                // Download means the version on screen. Older ones are picked from the Version cell (#338).
                if (shown != null) proceed(shown) else {
                    val picks = app.variants.filter(::isInstallableVariant).ifEmpty { app.variants }
                    if (picks.size > 1) {
                        lockedVariantPick(picks, app.availableVersions.firstOrNull()?.secondaryVariants.orEmpty(), s, deviceFormFactor)
                            ?.let { microGThen(it.url); return }
                        variants = true
                    } else microGThen(picks.firstOrNull()?.url ?: app.downloadUrl)
                }
            }
        }
    }
    fun launch() {
        val p = app.packageName ?: return
        vm.haptic(H.HEAVY); runCatching { vm.tracker.launch(p) }.onFailure { vm.error(launchError) }
    }
    fun ignore(type: String, v: String? = null) {
        vm.set { it.ignoreUpdate(app.id, type, v, System.currentTimeMillis()) }; ignoreMenu = false; vm.selectedApp = null; vm.haptic(H.SUCCESS)
    }
    fun keep() { vm.haptic(H.SELECTION); handled = true; cleanupPrompt = false }
    fun cleanupDelete() {
        val f = cleanup ?: return
        cleaning = true; handled = true
        scope.launch {
            if (vm.purgeApk(app.id, f)) { vm.haptic(H.SUCCESS); vm.sound(SoundEvent.APK_DELETE) }
            delay(450)
            cleanupPrompt = false; cleaning = false
        }
    }
    fun report() {
        val mail = vm.config?.supportEmail ?: Defaults.SUPPORT_EMAIL
        if (!vm.tracker.open("mailto:$mail?subject=${Uri.encode("Report Issue: ${app.name}")}")) {
            clip.setText(AnnotatedString(mail))
            vm.toast(emailFallbackMsg)
        }
    }

    val directNotes = shown?.notes?.takeIf { it.isNotBlank() } ?: app.releaseNotes?.takeIf { it.isNotBlank() }
    val notesTag = (shown?.tag?.takeIf { it.isNotBlank() } ?: shown?.version?.takeIf { it.isNotBlank() && !it.equals("Latest", true) }).orEmpty()
    // Fetched as the page opens, not when the row scrolls in; null while loading, NOTES_FAILED when the call failed.
    // Catalog patches (explicit patch recipes) skip generic build-bot tag lookups unless notes are already bundled.
    val fetchedNotes by produceState<String?>(null, app.id, notesTag, directNotes) {
        value = if (directNotes != null || notesTag.isEmpty() || app.patches.isNotEmpty()) null else fetchReleaseNotes(app, notesTag, s.githubToken) ?: NOTES_FAILED
    }
    val notes = directNotes ?: fetchedNotes
    // Asked of the repo's host once per session: a fork shows where it came from
    val fork by produceState<ForkInfo?>(null, app.id, sourceRepoUrl(app)) { value = fetchForkOf(app, s.githubToken) }
    // Reads the same release JSON as the notes above: a release whose files came out long after the commit it was tagged on
    val sourceLag by produceState<SourceLag?>(null, app.id, notesTag) { value = fetchSourceLag(app, notesTag, s.githubToken) }
    // Anything that ends up as an APK on this phone can be read first: a downloaded file, the installed copy, or the direct link
    val directApk = remember(app) { inspectUrl(app) }
    val hasRepo = remember(app) { appRepo(app) != null }
    val canInspect = !isMagisk && android && (ready != null || installed || (!external && !fallback && TRACK_ONLY_TAG !in app.tags && (directApk != null || (!unavailable && hasRepo))))
    var inspecting by remember { mutableStateOf(false) }
    val from = remember(app.id) { vm.openFrom }
    val wc = LocalWidthClass.current
    val wide = wc.wide; val twoPane = wc == WidthClass.EXPANDED
    // Keyed by app: the page stays composed between apps, and a shared state opened the next app at the last one's scroll position
    val list = rememberSaveable(app.id, saver = LazyListState.Saver) { LazyListState() }
    val media = rememberSaveable(app.id, saver = LazyListState.Saver) { LazyListState() }
    val shotsState = rememberSaveable(app.id, saver = LazyListState.Saver) { LazyListState() }
    val scrolled by remember(list, media, twoPane) { derivedStateOf { list.firstVisibleItemIndex > 0 || (twoPane && media.firstVisibleItemIndex > 0) } }
    Scaffold(
        containerColor = cs.surface,
        topBar = {
            TopAppBar(
                title = { AnimatedVisibility(scrolled) { Text(app.name, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                navigationIcon = {
                    if (s.showDetailBackArrow) IconButton(onBack) { Icon(Sym.ArrowBack, stringResource(R.string.xtra_back)) }
                },
                actions = {
                    IconToggleButton(fav, { vm.toggleFavorite(app.id) }) {
                        Icon(if (fav) Sym.Favorite else Sym.FavoriteBorder, stringResource(R.string.detail_favorite), tint = if (fav) cs.primary else LocalContentColor.current)
                    }
                    IconButton({ vm.haptic(H.SELECTION); vm.tracker.share(app.name, shareText, if (Orbit.owns(app.id)) app.repoUrl.orEmpty() else Share.webLink(app.id)) }) { Icon(Sym.Share, stringResource(R.string.detail_share)) }
                    Box {
                        IconButton({ more = true }) { Icon(Sym.MoreVert, stringResource(R.string.detail_more_options)) }
                        DropdownMenu(more, { more = false }, shape = RoundedCornerShape(20.dp)) {
                            // Orbit apps are the user's own, not the catalog's: no catalog corrections, and leaving Orbit is one tap
                            if (Orbit.owns(app.id)) DropdownMenuItem({ Text(stringResource(R.string.orbit_remove_from_orbit)) }, { more = false; vm.orbitRemove(app.id); vm.selectedApp = null }, leadingIcon = { Icon(Sym.Orbit, null) })
                            else {
                                val orbitMatch = Orbit.findForCatalog(d.orbit, app)
                                if (orbitMatch != null) {
                                    DropdownMenuItem({ Text(stringResource(R.string.detail_view_in_orbit)) }, {
                                        more = false; vm.haptic(H.SELECTION)
                                        vm.selectApp(vm.orbitItem(orbitMatch))
                                    }, leadingIcon = { Icon(Sym.CheckCircle, null, tint = cs.primary) })
                                } else if (catalogSourceUrl(app) != null) {
                                    DropdownMenuItem({ Text(stringResource(R.string.detail_add_to_orbit)) }, { more = false; vm.addCatalogToOrbit(app) }, leadingIcon = { Icon(Sym.Orbit, null) })
                                }
                                if (installed && catalogSourceUrl(app) != null && isManaged(app.id, s)) {
                                    DropdownMenuItem({ Text(stringResource(R.string.detail_hand_off_to_orbit)) }, { more = false; vm.handOffCatalogToOrbit(app) }, leadingIcon = { Icon(Sym.SwapHoriz, null) })
                                }
                                if (!isExternalCatalog) {
                                    DropdownMenuItem({ Text(stringResource(R.string.detail_request_app_change)) }, { more = false; vm.haptic(H.LIGHT); vm.changeRequest = true }, leadingIcon = { Icon(Sym.EditNote, null) })
                                    DropdownMenuItem({ Text(stringResource(R.string.detail_report_an_issue)) }, { more = false; vm.haptic(H.LIGHT); report() }, leadingIcon = { Icon(Sym.Flag, null) })
                                }
                            }
                            sourceRepoWebUrl(app)?.let { repoWebUrl ->
                                DropdownMenuItem({ Text(stringResource(R.string.detail_open_source_repo)) }, {
                                    more = false; vm.haptic(H.LIGHT); vm.tracker.open(repoWebUrl)
                                }, leadingIcon = { Icon(Sym.OpenInNew, null) })
                            }
                            app.packageName?.takeIf { it.isNotBlank() }?.let { pkg ->
                                val copiedPkgMsg = stringResource(R.string.detail_package_copied)
                                DropdownMenuItem({ Text(stringResource(R.string.detail_copy_package_name)) }, {
                                    more = false; clip.setText(AnnotatedString(pkg)); vm.haptic(H.SUCCESS); vm.toast(copiedPkgMsg)
                                }, leadingIcon = { Icon(Sym.ContentCopy, null) })
                            }
                            val verText = formatAppCopyVersion(app.name, local, shown?.displayVersion() ?: app.latestVersion)
                            val copiedVerMsg = stringResource(R.string.detail_version_copied)
                            DropdownMenuItem({ Text(stringResource(R.string.detail_copy_version)) }, {
                                more = false; clip.setText(AnnotatedString(verText)); vm.haptic(H.SUCCESS); vm.toast(copiedVerMsg)
                            }, leadingIcon = { Icon(Sym.ContentCopy, null) })
                            if (installed && android && !isMagisk) DropdownMenuItem({ Text(stringResource(R.string.detail_uninstall)) }, { more = false; vm.uninstall(app) }, leadingIcon = { Icon(Sym.Delete, null) })
                            // Once installed (or when secondary keyword-filtered APKs exist), offer a menu entry to inspect other versions or extra APKs
                            val hasHiddenApks = (activeTarget ?: shown)?.secondaryVariants.orEmpty().any(::isInstallableVariant)
                            if (android && !isMagisk && !unavailable && (installed || hasHiddenApks) &&
                                (app.availableVersions.size > 1 || app.variants.filter(::isInstallableVariant).size > 1 || hasHiddenApks)) {
                                DropdownMenuItem({ Text(stringResource(R.string.detail_other_versions_and_builds)) }, {
                                    more = false; vm.haptic(H.SELECTION)
                                    if (app.availableVersions.size > 1) versions = true else { target = app.availableVersions.firstOrNull(); variants = true }
                                }, leadingIcon = { Icon(Sym.History, null) })
                            }
                            if (installed && !isMagisk) {
                                val managed = isManaged(app.id, s)
                                DropdownMenuItem({ Text(if (managed) stringResource(R.string.new_don_t_manage_with_orion) else stringResource(R.string.new_manage_with_orion)) }, {
                                    more = false; vm.haptic(H.SUCCESS); vm.set { it.withManaged(app.id, !managed) }
                                    vm.toast(if (managed) leftMsg else backMsg, action = undoLabel) { vm.set { it.withManaged(app.id, managed) } }
                                }, leadingIcon = { Icon(if (managed) Sym.VisibilityOff else Sym.Visibility, null) })
                                val skip = app.id in s.autoSkip
                                val autoBackMsg = stringResource(R.string.detail_auto_update_back, app.name)
                                val autoSkipMsg = stringResource(R.string.detail_auto_update_skip, app.name)
                                DropdownMenuItem({ Text(if (skip) stringResource(R.string.myapps_include_auto_update) else stringResource(R.string.myapps_skip_auto_update)) }, {
                                    more = false; vm.haptic(H.SUCCESS); vm.set { it.copy(autoSkip = if (skip) it.autoSkip - app.id else it.autoSkip + app.id) }
                                    vm.toast(if (skip) autoBackMsg else autoSkipMsg)
                                }, leadingIcon = { Icon(Sym.Autorenew, null) })
                            }
                            if (!Orbit.owns(app.id) && !isExternalCatalog) {
                                val hidden = app.id in s.hiddenApps
                                DropdownMenuItem({ Text(if (hidden) stringResource(R.string.detail_show_in_store) else stringResource(R.string.detail_hide_from_store)) }, {
                                    more = false; vm.haptic(H.SUCCESS)
                                    vm.set { if (hidden) it.unhideApp(app.id) else it.hideApp(app.id) }
                                    if (!hidden) vm.selectedApp = null
                                    vm.toast(if (hidden) unhideToast else hideToast, action = undoLabel) {
                                        vm.set { if (hidden) it.hideApp(app.id) else it.unhideApp(app.id) }
                                    }
                                }, leadingIcon = { Icon(if (hidden) Sym.Visibility else Sym.VisibilityOff, null) })
                            }
                            if (s.isDevUnlocked) DropdownMenuItem({ Text(stringResource(R.string.detail_developer_deep_links)) }, { more = false; vm.haptic(H.SELECTION); shareSheet = true }, leadingIcon = { Icon(Sym.Link, null) })
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = if (scrolled) cs.surfaceContainer else Color.Transparent),
                windowInsets = WindowInsets.statusBarsIgnoringVisibility, expandedHeight = 48.dp,
            )
        },
        bottomBar = {
            // Phones: a sheet-like bar along the bottom edge. Tablets, foldables and TVs: a floating card the size of its buttons,
            // so no full-width slab of color runs from one side of the screen to the other.
            Box(Modifier.fillMaxWidth().then(if (wide) Modifier.navigationBarsPadding().padding(16.dp) else Modifier), contentAlignment = Alignment.Center) {
            Surface(if (wide) Modifier.widthIn(max = 560.dp) else Modifier.fillMaxWidth(), color = if (wide) cs.surfaceContainerHigh else cs.surfaceContainer,
                shape = if (wide) RoundedCornerShape(36.dp) else RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), shadowElevation = if (wide) 6.dp else 0.dp) {
                Row(Modifier.fillMaxWidth().then(if (wide) Modifier.padding(10.dp) else Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp)), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val h = Modifier.heightIn(min = ButtonDefaults.MediumContainerHeight)
                    val side = Modifier.size(ButtonDefaults.MediumContainerHeight)
                    val big = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight)
                    @Composable fun Main(icon: ImageVector?, label: String, enabled: Boolean = true, busy: Boolean = false, focus: androidx.compose.ui.focus.FocusRequester? = null, onClick: () -> Unit) =
                        Button(onClick, modifier = h.weight(1f).let { m -> if (focus != null) m.focusRequester(focus) else m }, enabled = enabled, shapes = ButtonDefaults.shapesFor(ButtonDefaults.MediumContainerHeight)) {
                            if (busy) LoadingIndicator(Modifier.size(28.dp), color = LocalContentColor.current) else icon?.let { Icon(it, null) }
                            Spacer(Modifier.width(10.dp)); Text(label, style = big, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    @Composable fun Side(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) =
                        FilledTonalIconButton(onClick, modifier = side, enabled = enabled, shapes = IconButtonDefaults.shapes()) { Icon(icon, label) }
                    when {
                        scanning -> Main(null, stringResource(R.string.detail_scanning), enabled = false, busy = true) {}
                        resolving -> Main(null, stringResource(R.string.detail_finding_release), enabled = false, busy = true) {}
                        activeId != null || status == "RUNNING" || status == "PENDING" -> {
                            val p by animateFloatAsState(progress / 100f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "dl")
                            Surface(h.weight(1f), shape = Pill, color = cs.primaryContainer, contentColor = cs.onPrimaryContainer) {
                                Row(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (progress <= 0f) LinearWavyProgressIndicator(Modifier.weight(1f)) else LinearWavyProgressIndicator({ p }, Modifier.weight(1f))
                                    if (progress > 0f) {
                                        Spacer(Modifier.width(14.dp))
                                        Text("${progress.toInt()}%", style = MaterialTheme.typography.titleMediumEmphasized)
                                    }
                                }
                            }
                            Side(Sym.Close, stringResource(R.string.detail_cancel_download)) { vm.cancelDownload(app.id) }
                        }
                        ready != null -> {
                            val isZip = ready.endsWith(".zip", true)
                            val readyLabel = when {
                                installing || vm.flashingId == app.id -> if (isZip) stringResource(R.string.detail_flashing) else stringResource(R.string.detail_installing)
                                isZip -> if (s.rootMode) stringResource(R.string.detail_flash_module) else stringResource(R.string.detail_export_zip)
                                else -> stringResource(R.string.logic_install_now)
                            }
                            // TV: when the download finishes the Download button is replaced by Install, so the remote's focus
                            // would be lost; put it on Install.
                            val installFocus = remember { androidx.compose.ui.focus.FocusRequester() }
                            if (Device.isTv) LaunchedEffect(Unit) { androidx.compose.runtime.withFrameNanos { }; runCatching { installFocus.requestFocus() } }
                            Main(if (isZip) Sym.BoltFilled else Sym.InstallMobile, readyLabel, enabled = !installing && vm.flashingId != app.id, busy = installing || vm.flashingId == app.id, focus = installFocus) { action() }
                            Side(Sym.Delete, if (isZip) stringResource(R.string.detail_remove_zip) else stringResource(R.string.detail_remove_apk), enabled = !installing && vm.flashingId != app.id) { vm.haptic(H.MEDIUM); vm.deleteReadyFile(app, ready) }
                        }
                        cleanup != null && android && !isMagisk -> {
                            Main(Sym.OpenInNew, stringResource(R.string.myapps_open), onClick = ::launch)
                            Side(Sym.SaveAlt, stringResource(R.string.detail_export_apk_to_downloads)) { vm.exportApk(app, cleanup) }
                        }
                        upToDate && isMagisk -> {
                            Main(Sym.CheckCircle, stringResource(R.string.relay_installed_v, local.orEmpty().removePrefix("v")), enabled = false) {}
                        }
                        upToDate && android -> {
                            Side(Sym.Delete, stringResource(R.string.detail_uninstall)) { vm.uninstall(app) }
                            Main(Sym.OpenInNew, stringResource(R.string.myapps_open), onClick = ::launch)
                        }
                        foreignStoreBlocked && android -> {
                            Side(Sym.OpenInNew, stringResource(R.string.myapps_open), onClick = ::launch)
                            Main(Sym.SwapHoriz, stringResource(R.string.detail_switch_to_this_build), enabled = !installing) {
                                vm.haptic(H.WARNING); switchConfirm = true
                            }
                        }
                        TRACK_ONLY_TAG in app.tags && ready == null -> Main(Sym.Visibility, stringResource(R.string.guide_track_only)) { app.repoUrl?.let { vm.tracker.open(it) } }
                        else -> {
                            val resolved = resolveTargetVariant(app, activeStream, build?.variantKey, s, devArch, devAbis)
                            val offerOpt = resolved.option ?: preferredVersionOption(app, activeStream)
                            val (icon, label) = when {
                                resolvingMeta -> Sym.Download to stringResource(R.string.common_loading)
                                unavailable -> Sym.Block to stringResource(R.string.detail_currently_unavailable)
                                fallback -> Sym.Code to stringResource(R.string.detail_view_on_github)
                                external -> Sym.OpenInNew to stringResource(R.string.detail_get_from_source)
                                needsUpdate -> Sym.SystemUpdate to formatUpdateTransition(
                                    local,
                                    offerOpt?.displayVersion() ?: preferredVersion(app, activeStream),
                                    build,
                                    resolved.releaseDate.ifBlank { offerOpt?.date.orEmpty() },
                                )
                                isMagisk -> Sym.Download to stringResource(R.string.detail_download_zip)
                                app.platform == Platform.PC -> Sym.DesktopWindows to stringResource(R.string.detail_get_on_pc)
                                else -> Sym.Download to stringResource(R.string.detail_download)
                            }
                            Main(icon, if (installing) stringResource(R.string.detail_installing) else label, enabled = !installing && !fallback && !unavailable && !resolvingMeta, busy = installing || resolvingMeta) { action() }
                            if (needsUpdate && !installing && !fallback && !unavailable && isUpdateIgnored(app, s, System.currentTimeMillis()))
                                Side(Sym.Notifications, stringResource(R.string.detail_stop_ignoring_this_update)) { vm.set { it.copy(ignoredUpdates = it.ignoredUpdates - app.id) }; vm.haptic(H.SUCCESS); vm.toast(updatesReturnMsg) }
                            else if (needsUpdate && !installing && !fallback && !unavailable) Box {
                                Side(Sym.NotificationsOff, stringResource(R.string.detail_ignore_update_options)) { ignoreMenu = !ignoreMenu; if (ignoreMenu) vm.haptic(H.LIGHT) }
                                DropdownMenu(ignoreMenu, { ignoreMenu = false }, shape = RoundedCornerShape(20.dp)) {
                                    Text(stringResource(R.string.detail_ignore_update), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                                    DropdownMenuItem({ Text(stringResource(R.string.detail_ignore_for_1_week)) }, { ignore("week") }, leadingIcon = { Icon(Sym.Schedule, null) })
                                    DropdownMenuItem({ Text(stringResource(R.string.detail_until_next_version)) }, { ignore("version", offerOpt?.displayVersion() ?: preferredVersion(app, activeStream)) }, leadingIcon = { Icon(Sym.SkipNext, null) })
                                    DropdownMenuItem({ Text(stringResource(R.string.detail_stay_on_v, local.orEmpty().removePrefix("v"))) }, { ignore("cap", local) }, leadingIcon = { Icon(Sym.Lock, null) })
                                    DropdownMenuItem({ Text(stringResource(R.string.detail_never_show_again)) }, { ignore("never") }, leadingIcon = { Icon(Sym.Block, null) })
                                }
                            }
                        }
                    }
                }
            }
            }
        },
    ) { pad ->
        // Sections as list pieces, so phones stack them in one column and wide screens split them into two panes
        fun LazyListScope.top() {
            item("head") {
                // The bar only holds actions on the right now, so the head tucks up right under it.
                Row(Modifier.fillMaxWidth().padding(top = pad.calculateTopPadding())
                    .padding(start = 20.dp, end = 20.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    AppIcon(app, 96.dp, state = true, from = from, target = true)
                    Spacer(Modifier.width(18.dp))
                    Column(Modifier.weight(1f)) {
                        Text(app.name, style = MaterialTheme.typography.headlineSmallEmphasized, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(app.author, style = MaterialTheme.typography.titleSmall, color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, false).clip(Pill).clickable(enabled = app.author.isNotBlank()) { vm.haptic(H.LIGHT); vm.devProfile = app.author to app.id })
                            Spacer(Modifier.width(4.dp)); Icon(Sym.VerifiedFilled, stringResource(R.string.detail_verified), Modifier.size(16.dp), tint = cs.primary)
                        }
                        val counts = listOfNotNull(app.stars?.let { if (it == 1) stringResource(R.string.detail_star, compactCount(it)) else stringResource(R.string.detail_stars, compactCount(it)) }, app.downloadCount?.takeIf { it > 0 }?.let { stringResource(R.string.detail_downloads_count, compactCount(it)) })
                        if (counts.isNotEmpty()) Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (app.stars != null) Sym.StarFilled else Sym.Download, null, Modifier.size(14.dp), tint = cs.tertiary); Spacer(Modifier.width(4.dp))
                            Text(counts.joinToString(" · "), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (foreignStoreBlocked) Text(stringResource(R.string.detail_installed_via_other_store), style = MaterialTheme.typography.labelLarge, color = Caution, modifier = Modifier.padding(top = 2.dp))
                        else statusText(app)?.let { (t, c) -> Text(t, style = MaterialTheme.typography.labelLarge, color = c, modifier = Modifier.padding(top = 2.dp)) }
                        if (cleanup != null) Box(Modifier.padding(top = 6.dp)) { Tag(stringResource(R.string.detail_pending_cleanup), Caution, Sym.CleaningServices) }
                        else if (external) Box(Modifier.padding(top = 6.dp)) { Tag(stringResource(R.string.detail_hosted_on, domain), Caution, Sym.OpenInNew) }
                        val appInfoPkg = app.packageName?.takeIf { it.isNotBlank() }
                        if (installed && android && !isMagisk && appInfoPkg != null) {
                            val ctx = LocalContext.current
                            Surface(
                                onClick = {
                                    vm.haptic(H.LIGHT)
                                    runCatching {
                                        ctx.startActivity(
                                            Intent(
                                                AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                Uri.parse("package:$appInfoPkg"),
                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }
                                },
                                modifier = Modifier.padding(top = 8.dp),
                                shape = Pill,
                                color = cs.secondaryContainer,
                                contentColor = cs.onSecondaryContainer,
                            ) {
                                Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Icon(Sym.Settings, null, Modifier.size(16.dp))
                                    Text(stringResource(R.string.detail_android_app_info), style = MaterialTheme.typography.labelLargeEmphasized)
                                }
                            }
                        }
                    }
                }
            }
            if (isMagisk) {
                val mod = vm.magiskModuleFor(app.id)
                if (mod != null) item("magisk-compat") {
                    val info = remember(mod, Build.VERSION.SDK_INT, Device.isTv) {
                        magiskCompatibility(mod, Build.VERSION.SDK_INT, Device.isTv)
                    }
                    val compatBg = when (info.status) {
                        MagiskCompat.COMPATIBLE -> Safe.copy(alpha = 0.14f)
                        MagiskCompat.UNSUPPORTED -> cs.errorContainer
                        MagiskCompat.UNKNOWN -> cs.surfaceContainerHigh
                    }
                    val compatFg = when (info.status) {
                        MagiskCompat.COMPATIBLE -> Safe
                        MagiskCompat.UNSUPPORTED -> cs.onErrorContainer
                        MagiskCompat.UNKNOWN -> cs.onSurfaceVariant
                    }
                    val compatIcon = when (info.status) {
                        MagiskCompat.COMPATIBLE -> Sym.CheckCircle
                        MagiskCompat.UNSUPPORTED -> Sym.Block
                        MagiskCompat.UNKNOWN -> Sym.HelpOutline
                    }
                    val compatTitleRes = when (info.status) {
                        MagiskCompat.COMPATIBLE -> R.string.magisk_compat_compatible
                        MagiskCompat.UNSUPPORTED -> R.string.magisk_compat_unsupported
                        MagiskCompat.UNKNOWN -> R.string.magisk_compat_unknown
                    }
                    val reason = when (info.reasonKey) {
                        "min_api" -> stringResource(R.string.magisk_compat_reason_min_api, info.minApi ?: 0, Build.VERSION.SDK_INT)
                        "max_api" -> stringResource(R.string.magisk_compat_reason_max_api, info.maxApi ?: 0, Build.VERSION.SDK_INT)
                        "tv_unsupported" -> stringResource(R.string.magisk_compat_reason_tv_unsupported)
                        "tv_compatible" -> stringResource(R.string.magisk_compat_reason_tv_compatible)
                        "tv_unknown" -> stringResource(R.string.magisk_compat_reason_tv_unknown)
                        "api_compatible" -> stringResource(R.string.magisk_compat_reason_api_compatible, Build.VERSION.SDK_INT)
                        else -> stringResource(R.string.magisk_compat_reason_unknown)
                    }
                    Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), shape = RoundedCornerShape(20.dp), color = compatBg) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(compatIcon, null, Modifier.size(22.dp), tint = compatFg)
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(compatTitleRes), style = MaterialTheme.typography.titleSmallEmphasized, color = compatFg)
                                Text(reason, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            item("stats") {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth().height(IntrinsicSize.Min)) {
                    @Composable fun Cell(value: @Composable () -> Unit, label: String, labelColor: Color = cs.onSurfaceVariant, onClick: (() -> Unit)? = null) =
                        Column(Modifier.weight(1f).then(if (onClick != null) Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClickLabel = label, onClick = onClick) else Modifier)
                            .padding(horizontal = 4.dp, vertical = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.height(28.dp), contentAlignment = Alignment.Center) { value() }
                            Text(label, style = MaterialTheme.typography.labelMedium, color = labelColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    val divider = @Composable { VerticalDivider(Modifier.padding(vertical = 8.dp), color = cs.outlineVariant) }
                    val rawVer = (shown?.displayVersion() ?: app.latestVersion.takeIf { !it.equals("Latest", ignoreCase = true) && it.isNotBlank() } ?: app.version).removePrefix("v")
                    // Tier 0 bakes version and size at build time and tier 3 is the live truth, so while the
                    // fetch is in flight the value is withheld rather than shown and swapped a second later.
                    val shownVer = if (resolvingMeta) "\u2026" else rawVer
                    val rawSize = (resolveTargetVariant(app, activeStream, build?.variantKey, s, devArch, devAbis).variant ?: shown?.variants?.firstOrNull())
                        ?.size?.takeIf { it > 0L }?.let(CatalogProcessor::formatSize) ?: app.size
                    val shownSize = if (resolvingMeta) "\u2026" else rawSize
                    val canPickVersion = !isMagisk && !unavailable && app.availableVersions.size > 1
                    Cell(
                        value = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(shownVer, style = MaterialTheme.typography.titleMediumEmphasized, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (shown != null && shown.type != "Stable") StreamBadge(shown.type)
                                if (canPickVersion) Icon(Sym.ExpandMore, stringResource(R.string.detail_select_version), Modifier.size(16.dp), tint = cs.primary)
                            }
                        },
                        label = stringResource(R.string.detail_version),
                        labelColor = if (canPickVersion) cs.primary else cs.onSurfaceVariant,
                        onClick = if (canPickVersion) { { vm.haptic(H.SELECTION); versions = true } } else null,
                    )
                    divider()
                    Cell({ Text(shownSize.ifBlank { if (resolving || resolvingMeta) "…" else "Varies" }, style = MaterialTheme.typography.titleMediumEmphasized, maxLines = 1) }, stringResource(R.string.detail_size))
                    divider()
                    Cell({ Icon(when (app.platform) { Platform.ANDROID -> Sym.Android; Platform.TV -> Sym.Tv; else -> Sym.DesktopWindows }, null, Modifier.size(24.dp)) }, app.platform)
                    // The package inspector, one tap from the stats: a tonal cookie that names what it found once it has looked
                    if (canInspect) {
                        divider()
                        val r = InspectCache.reports[InspectCache.key(app)]
                        androidx.compose.runtime.SideEffect { InspectCache.keep(app) }
                        Cell({
                            Box(Modifier.size(28.dp).background(cs.secondaryContainer, MaterialShapes.Cookie6Sided.toShape()), contentAlignment = Alignment.Center) {
                                Icon(Sym.Science, null, Modifier.size(16.dp), tint = cs.onSecondaryContainer)
                            }
                        }, r?.let { when (it.trackers.size) { 0 -> stringResource(R.string.detail_no_trackers); 1 -> stringResource(R.string.detail_1_tracker); else -> stringResource(R.string.detail_trackers_count, it.trackers.size) } } ?: stringResource(R.string.detail_inspect), cs.primary) { vm.haptic(H.SELECTION); inspecting = true }
                    }
                }
            }
        }
        fun LazyListScope.media() {
            if (app.screenshots.isNotEmpty()) item("shots") {
                val portrait = app.platform == Platform.ANDROID
                val shots = app.screenshots
                val wide = if (twoPane) 520.dp else 320.dp
                val tall = if (portrait) (if (twoPane) 460.dp else 340.dp) else (if (twoPane) 300.dp else 200.dp)
                // The wide pane has the room: screenshots grow instead of leaving the page half empty.
                LaunchedEffect(shotsState) {
                    var lastIdx = shotsState.firstVisibleItemIndex
                    snapshotFlow { shotsState.firstVisibleItemIndex }.collect { idx ->
                        if (idx != lastIdx) { lastIdx = idx; vm.sound(SoundEvent.SCREENSHOT_SCROLL) }
                    }
                }
                // Fixed carousel height: each screenshot keeps its own aspect ratio, but the row must not resize as the
                // visible shots change, or everything below it jumps while scrolling. Shots shorter than the row are
                // centred inside it.
                LazyRow(Modifier.reveal(1).padding(top = 8.dp).height(tall), shotsState, contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    items(shots.size) { i ->
                        Shot(shots[i], wide, tall, Modifier.reveal(i), portrait = portrait) { lightbox = i; vm.haptic(H.SELECTION) }
                    }
                }
            }
            item("about") { Column(Modifier.reveal(2)) {
                var open by rememberSaveable(app.id) { mutableStateOf(false) }
                SectionTitle(stringResource(R.string.detail_about_this_app), Modifier.padding(top = 20.dp))
                Text(app.description, Modifier.fillMaxWidth().padding(horizontal = 20.dp).clickable { open = !open },
                    style = MaterialTheme.typography.bodyLarge, color = cs.onSurfaceVariant, maxLines = if (open) Int.MAX_VALUE else 4, overflow = if (open) TextOverflow.Clip else TextOverflow.Ellipsis)
                if (app.description.length > 180) TextButton({ open = !open }, Modifier.padding(start = 8.dp)) { Text(if (open) stringResource(R.string.detail_show_less) else stringResource(R.string.detail_read_more)) }
            } }
            if (!app.shizukuUsage.isNullOrBlank()) item("shizuku") { Column(Modifier.reveal(3)) {
                var open by rememberSaveable(app.id) { mutableStateOf(false) }
                val turn by animateFloatAsState(if (open) 180f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "shz")
                Column(Modifier.padding(horizontal = 16.dp).padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    SegmentedListItem(
                        { open = !open; vm.haptic(H.SELECTION) },
                        ListItemDefaults.segmentedShapes(0, if (open) 2 else 1),
                        colors = if (open) ListItemDefaults.segmentedColors(
                            containerColor = cs.secondaryContainer,
                            contentColor = cs.onSecondaryContainer,
                            leadingContentColor = cs.onSecondaryContainer,
                            trailingContentColor = cs.onSecondaryContainer,
                            supportingContentColor = cs.onSecondaryContainer.copy(.8f),
                        ) else ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
                        leadingContent = { IconBox(Sym.Bolt, if (open) cs.onSecondaryContainer else cs.primary) },
                        trailingContent = { Icon(Sym.ExpandMore, if (open) stringResource(R.string.detail_hide_shizuku) else stringResource(R.string.detail_show_shizuku), Modifier.graphicsLayer { rotationZ = turn }) },
                        supportingContent = { Text(if (open) stringResource(R.string.detail_tap_to_hide) else stringResource(R.string.detail_shizuku_caps), maxLines = 1) },
                    ) { Text(stringResource(R.string.detail_how_uses_shizuku), style = MaterialTheme.typography.titleMedium) }
                    AnimatedVisibility(open, enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(), exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeOut()) {
                        SegmentedListItem(
                            ListItemDefaults.segmentedShapes(1, 2),
                            colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
                        ) {
                            SelectionContainer { Text(notesText(app.shizukuUsage), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant) }
                        }
                    }
                }
            } }
            if (notesTag.isNotEmpty() || !app.releaseNotes.isNullOrBlank()) item("new") { WhatsNew(vm, shown, notes, needsUpdate) }
            if (app.patches.isNotEmpty()) item("patches") { Column(Modifier.reveal(3)) {
                // Folded like App info: one row with the count, every patch name listed once opened
                var open by rememberSaveable { mutableStateOf(false) }
                val list = remember(app.patches) { app.patches.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER) }
                val turn by animateFloatAsState(if (open) 180f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "chev")
                Column(Modifier.padding(horizontal = 16.dp).padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    SegmentedListItem({ open = !open; vm.haptic(H.SELECTION) }, ListItemDefaults.segmentedShapes(0, if (open) list.size + 1 else 1),
                        colors = if (open) ListItemDefaults.segmentedColors(containerColor = cs.tertiaryContainer, contentColor = cs.onTertiaryContainer, leadingContentColor = cs.onTertiaryContainer,
                            trailingContentColor = cs.onTertiaryContainer, supportingContentColor = cs.onTertiaryContainer.copy(.8f)) else ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
                        leadingContent = { IconBox(Sym.Extension, if (open) cs.onTertiaryContainer else cs.tertiary) }, trailingContent = { Icon(Sym.ExpandMore, if (open) stringResource(R.string.detail_hide_patches) else stringResource(R.string.detail_show_patches), Modifier.graphicsLayer { rotationZ = turn }) },
                        supportingContent = { Text(stringResource(R.string.detail_applied_to_this_build, list.size), maxLines = 1) }) { Text(stringResource(R.string.detail_patches), style = MaterialTheme.typography.titleMedium) }
                    AnimatedVisibility(open, enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(), exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeOut()) {
                        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                            list.forEachIndexed { i, p ->
                                SegmentedListItem(ListItemDefaults.segmentedShapes(i + 1, list.size + 1), colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
                                    leadingContent = { Icon(Sym.Check, null, Modifier.size(20.dp), tint = cs.tertiary) }) { Text(p, style = MaterialTheme.typography.bodyLarge) }
                            }
                        }
                    }
                }
            } }
        }
        fun LazyListScope.facts() {
            item("source") { Column(Modifier.reveal(4)) {
                SectionTitle(stringResource(R.string.detail_source_safety), Modifier.padding(top = 20.dp))
                val repo = sourceRepoUrl(app)
                val f = fork
                val lag = sourceLag
                val n = 1 + (if (repo != null) 1 else 0) + (if (f != null) 1 else 0) + (if (lag != null) 1 else 0)
                var at = 0
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    repo?.let { r ->
                        val (mark, name, tint) = repoBrand(r)
                        SegmentedListItem({ vm.haptic(H.SELECTION); vm.tracker.open(r) }, ListItemDefaults.segmentedShapes(at++, n), colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
                            leadingContent = { Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { Icon(mark, null, Modifier.size(30.dp), tint = tint) } },
                            trailingContent = { Icon(Sym.OpenInNew, stringResource(R.string.detail_open, name)) },
                            supportingContent = { Text(r.substringAfter("://").substringAfter('/').trimEnd('/'), maxLines = 1, overflow = TextOverflow.Ellipsis) }) { Text(name, style = MaterialTheme.typography.titleMedium) }
                    }
                    // A fork names its upstream, right under its own repo
                    f?.let {
                        SegmentedListItem({ vm.haptic(H.SELECTION); vm.tracker.open(it.url) }, ListItemDefaults.segmentedShapes(at++, n), colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
                            leadingContent = { IconBox(Sym.AccountTree, cs.secondary) }, trailingContent = { Icon(Sym.OpenInNew, stringResource(R.string.detail_open_the_original_project)) },
                            supportingContent = { Text(listOfNotNull(it.parent, it.stars?.let { n -> stringResource(R.string.detail_stars, compactCount(n)) }).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis) }) {
                            Text(stringResource(R.string.detail_forked_from), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                    // The release's own "Source code" archive is older than its APK by months: said with both dates, not as a verdict
                    lag?.let { l ->
                        val day = remember { java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM) }
                        SegmentedListItem({ vm.haptic(H.SELECTION); if (l.url.isNotEmpty()) vm.tracker.open(l.url) }, ListItemDefaults.segmentedShapes(at++, n), colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
                            leadingContent = { IconBox(Sym.WarningAmber, cs.tertiary) }, trailingContent = { Icon(Sym.OpenInNew, stringResource(R.string.detail_open_release_page)) },
                            supportingContent = { Text(stringResource(R.string.detail_source_older_body, day.format(java.util.Date(l.sourceAt)), day.format(java.util.Date(l.releasedAt)), l.days)) }) {
                            Text(stringResource(R.string.detail_source_older_title), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                    SegmentedListItem({ vm.haptic(H.SELECTION); vm.vtTarget = app }, ListItemDefaults.segmentedShapes(at, n), colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
                        leadingContent = { IconBox(Sym.Shield) }, trailingContent = { Icon(Sym.ChevronRight, null) },
                        supportingContent = { Text(stringResource(R.string.detail_check_the_download_against_70_antivirus), maxLines = 1, overflow = TextOverflow.Ellipsis) }) { Text(stringResource(R.string.detail_scan_with_virustotal), style = MaterialTheme.typography.titleMedium) }
                }
                val alternatives = remember(app.id, d.apps, d.importedApps, d.orbit) { alternativePackageSources(app, vm.allApps()) }
                if (alternatives.isNotEmpty()) {
                    SectionTitle(stringResource(R.string.detail_other_sources), Modifier.padding(top = 20.dp))
                    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                        alternatives.forEachIndexed { idx, alt ->
                            val altVer = alt.latestVersion.takeIf { it.isNotBlank() && !it.equals("Latest", ignoreCase = true) }?.let { "v${it.removePrefix("v")}" }
                            val sub = listOfNotNull(alt.author.takeIf { it.isNotBlank() }, sourceRepoUrl(alt)?.substringAfter("://")?.substringAfter('/')?.trimEnd('/'), altVer).joinToString(" · ")
                            SegmentedListItem({ vm.haptic(H.SELECTION); vm.selectApp(alt, "alternative") }, ListItemDefaults.segmentedShapes(idx, alternatives.size),
                                colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
                                leadingContent = { AppIcon(alt, 40.dp) },
                                trailingContent = { Icon(Sym.ChevronRight, null) },
                                supportingContent = sub.takeIf { it.isNotEmpty() }?.let { sText -> { Text(sText, maxLines = 1, overflow = TextOverflow.Ellipsis) } }) {
                                Text(alt.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            } }
            item("info") { Column(Modifier.reveal(5)) {
                var open by rememberSaveable { mutableStateOf(false) }
                val rows = listOfNotNull(
                    local?.takeIf { installed }?.let { Triple(Sym.CheckCircle, stringResource(R.string.detail_installed), it) }, Triple(Sym.Person, stringResource(R.string.settings_developer), app.author), Triple(Sym.Storage, stringResource(R.string.detail_size), (resolveTargetVariant(app, activeStream, build?.variantKey, s, devArch, devAbis).variant ?: app.variants.firstOrNull())?.size?.takeIf { it > 0L }?.let(CatalogProcessor::formatSize) ?: app.size),
                    app.githubRepo?.takeIf { it.isNotBlank() }?.let { Triple(Sym.BrandGitHub, "GitHub", it) }, app.gitlabRepo?.takeIf { it.isNotBlank() }?.let { Triple(Sym.BrandGitLab, "GitLab", it) },
                    app.codebergRepo?.takeIf { it.isNotBlank() }?.let { Triple(Sym.BrandCodeberg, "Codeberg", it) },
                    app.packageName?.takeIf { it.isNotBlank() }?.let { Triple(Sym.Package2, stringResource(R.string.detail_package), it) },
                    if (isMagisk) Triple(Sym.Extension, stringResource(R.string.detail_module_id), app.id.removePrefix("magisk:")) else null,
                )
                val turn by animateFloatAsState(if (open) 180f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "chev")
                Column(Modifier.padding(horizontal = 16.dp).padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    SegmentedListItem({ open = !open; vm.haptic(H.SELECTION) }, ListItemDefaults.segmentedShapes(0, if (open) rows.size + 1 else 1),
                        colors = ListItemDefaults.segmentedColors(containerColor = if (open) cs.secondaryContainer else cs.surfaceContainer),
                        leadingContent = { IconBox(Sym.Info) }, trailingContent = { Icon(Sym.ExpandMore, if (open) stringResource(R.string.detail_hide_app_info) else stringResource(R.string.detail_show_app_info), Modifier.graphicsLayer { rotationZ = turn }) },
                        supportingContent = { Text(if (open) stringResource(R.string.detail_tap_to_hide) else stringResource(R.string.detail_developer_size_package_and_source), maxLines = 1) }) { Text(stringResource(R.string.detail_app_info), style = MaterialTheme.typography.titleMedium) }
                    AnimatedVisibility(open, enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(), exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeOut()) {
                        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                            rows.forEachIndexed { i, (ic, k, v) ->
                                SegmentedListItem(ListItemDefaults.segmentedShapes(i + 1, rows.size + 1), colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainer),
                                    leadingContent = { Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { Icon(ic, null, Modifier.size(22.dp)) } }, overlineContent = { Text(k) }) {
                                    SelectionContainer { Text(v, style = MaterialTheme.typography.bodyLarge) }
                                }
                            }
                        }
                    }
                }
            } }
        }
        // The icon's color washes the top of the page from edge to edge, behind both panes, and scrolls away with the head
        val washColor = if (isMagisk) tonal(magiskTone(app.id)).first else iconColor(app)?.let { tonal(it).first }
        val wash by animateColorAsState(washColor ?: cs.surfaceContainer, MaterialTheme.motionScheme.slowEffectsSpec(), label = "wash")
        val bottom = PaddingValues(bottom = pad.calculateBottomPadding() + 24.dp)
        Box(Modifier.fillMaxSize()) {
            // Height capped, so on big screens it stays a soft band instead of a billboard; it fades as either pane scrolls
            Box(Modifier.fillMaxWidth().height(pad.calculateTopPadding() + 150.dp)
                .graphicsLayer {
                    fun gone(l: LazyListState) = if (l.firstVisibleItemIndex > 0) 1f else (l.firstVisibleItemScrollOffset / size.height).coerceIn(0f, 1f)
                    val k = maxOf(gone(list), if (twoPane) gone(media) else 0f)
                    if (twoPane) alpha = 1f - k else translationY = -k * size.height
                }
                .background(Brush.verticalGradient(listOf(wash, cs.surface))))
            if (twoPane) Row(Modifier.fillMaxSize().wrapContentWidth().widthIn(max = 1280.dp)) {
                LazyColumn(Modifier.fillMaxHeight().fillMaxWidth(.36f).widthIn(min = 340.dp, max = 460.dp), list, contentPadding = bottom) { top(); facts() }
                LazyColumn(Modifier.weight(1f).fillMaxHeight(), media, contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = bottom.calculateBottomPadding())) { media() }
            } else LazyColumn(Modifier.fillMaxSize().readableWidth(), list, contentPadding = bottom) { top(); media(); facts() }
        }
    }

    if (versions) OrionSheet({ versions = false }) {
        SheetTitle(stringResource(R.string.detail_select_version), Sym.History, stringResource(R.string.detail_choose_your_release_channel))
        val versionCap = (app.availableVersions.size * 76).coerceAtMost((LocalConfiguration.current.screenHeightDp * 0.62f).toInt()).coerceAtLeast(88).dp
        // The check mark follows the version Orion is targeting, so the installed one is labelled separately. Only the first
        // release with the installed version name is labelled, so releases that share a name are never all marked.
        val installedName = if (installed) local.orEmpty().removePrefix("v") else ""
        val installedIdx = if (installedName.isEmpty()) -1 else app.availableVersions.indexOfFirst { it.displayVersion().removePrefix("v") == installedName }
        LazyColumn(Modifier.fillMaxWidth().height(versionCap).navigationBarsPadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            items(app.availableVersions.size, key = { app.availableVersions[it].let { v -> "${v.tag}|${v.version}|$it" } }) { i ->
                val v = app.availableVersions[i]
                val isCurrent = v.type == (activeTarget?.type ?: activeStream) && v.displayVersion() == (shown?.displayVersion() ?: "")
                SegmentedListItem({ versions = false; target = v; proceed(v, allowLockedSkip = false) }, ListItemDefaults.segmentedShapes(i, app.availableVersions.size),
                    colors = ListItemDefaults.segmentedColors(containerColor = if (isCurrent) cs.secondaryContainer else cs.surfaceContainerHigh),
                    leadingContent = { IconBox(Sym.Layers, streamColor(v.type)) },
                    trailingContent = { Icon(if (isCurrent) Sym.Check else Sym.ChevronRight, null) },
                    supportingContent = { Text(if (i == installedIdx) "${v.date.take(10)} · ${stringResource(R.string.detail_installed)}" else v.date.take(10)) }) {
                    Row(verticalAlignment = Alignment.CenterVertically) { Text(v.displayVersion(), fontWeight = FontWeight.Bold); Spacer(Modifier.width(8.dp)); StreamBadge(v.type) }
                }
            }
        }
    }

    if (variants) OrionSheet({ variants = false; target = null }) {
        val (raw, abis) = remember { vm.tracker.deviceArch() }
        val baseOpt = activeTarget ?: shown
        var showAllApks by remember(variants, baseOpt?.tag, baseOpt?.version) { mutableStateOf(false) }
        val rawPrimary = remember(activeTarget, shown, app.variants) {
            (activeTarget?.variants ?: shown?.variants ?: app.variants).filter(::isInstallableVariant).distinctBy { it.url }
        }
        val rawSecondary = remember(baseOpt) {
            baseOpt?.secondaryVariants.orEmpty().filter(::isInstallableVariant)
        }
        // With a locked variant the sheet shows only that arch by default; other-arch and wrong-form-factor builds move into the
        // hidden section below so they stay reachable. Labels still resolve against the full set.
        val (shownPrimary, hiddenRaw) = remember(rawPrimary, rawSecondary, s.lockVariant, s.preferredVariant, deviceFormFactor) {
            lockedPickerSplit(rawPrimary, rawSecondary, s, deviceFormFactor)
        }
        val list2 = remember(shownPrimary, raw, abis, deviceFormFactor, s.lockVariant, s.preferredVariant) {
            shownPrimary.map { it to archCompat(it.arch, raw, abis) }
                .sortedWith(compareByDescending<Pair<AppVariant, Pair<Boolean, Boolean>>> { it.second.second }.thenByDescending { it.second.first })
                .let { applyFormFactor(it, deviceFormFactor) }
                // With a locked arch the shown rows are already flavor-ranked, so only the first
                // row earns the Recommended badge; the rest keep the compatibility hint. Promoted
                // secondary builds sit in this list, so they can earn it; hidden rows never do.
                .let { rows ->
                    if (!s.lockVariant || s.preferredVariant.isEmpty()) rows
                    else rows.mapIndexed { i, (v, c) -> v to (c.first to (c.second && i == 0)) }
                }
        }
        val hiddenList = remember(hiddenRaw, raw, abis) {
            hiddenRaw
                // Hidden rows are never the recommended pick, whether the app's own filter left them out
                // (SystemWebView builds beside the browser, for one) or the arch lock tucked them away.
                // Only the compatibility hint survives; the Recommended badge is cleared here.
                .map { it to secondaryArchCompat(it.arch, raw, abis) }
                .sortedWith(compareByDescending<Pair<AppVariant, Pair<Boolean, Boolean>>> { it.second.second }.thenByDescending { it.second.first })
        }
        val allVariants = remember(rawPrimary, rawSecondary) { (rawPrimary + rawSecondary).distinctBy { it.url } }
        Row(Modifier.padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.detail_select_download_option), style = MaterialTheme.typography.headlineSmallEmphasized)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.detail_target), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant); Spacer(Modifier.width(6.dp))
                    Text(baseOpt?.displayVersion()?.removePrefix("v") ?: app.latestVersion.removePrefix("v"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold); Spacer(Modifier.width(6.dp))
                    StreamBadge(baseOpt?.type ?: activeStream)
                }
            }
        }
        Surface(Modifier.padding(16.dp).fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = cs.secondaryContainer) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Sym.Memory, null); Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.detail_device_architecture), style = MaterialTheme.typography.labelMedium)
                    Text(friendlyArch(raw), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                if (normalizeArch(raw) != Arch.Unknown) Tag(stringResource(R.string.detail_your_phone), cs.primary)
            }
        }
        @Composable fun VariantRow(i: Int, count: Int, v: AppVariant, c: Pair<Boolean, Boolean>) {
            val (compat, rec) = c
            val displayName = variantLabel(v, allVariants)
            val sizeStr = v.size?.let(CatalogProcessor::formatSize)
            val rawFile = v.name.ifBlank { v.url.substringBefore('?').substringAfterLast('/') }
            val subText = listOfNotNull(
                if (compat) stringResource(R.string.detail_compatible) else stringResource(R.string.detail_may_not_compatible),
                sizeStr
            ).joinToString(" · ")
            val shapes = ListItemDefaults.segmentedShapes(i, count)
            val isTv = "tv" in v.arch.lowercase() || "tv" in displayName.lowercase()
            SegmentedListItem(
                onClick = { if (s.lockVariant && s.preferredVariant.isEmpty()) vm.set { it.copy(preferredVariant = v.arch) }; variants = false; action(v.url) },
                shapes = shapes,
                modifier = if (rec) Modifier.border(1.5.dp, cs.primary.copy(alpha = 0.45f), shapes.shape) else Modifier,
                colors = when {
                    rec -> ListItemDefaults.segmentedColors(containerColor = cs.primaryContainer, contentColor = cs.onPrimaryContainer)
                    compat -> ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainerHigh)
                    else -> ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainerLow)
                },
                leadingContent = {
                    Box(
                        Modifier.size(42.dp)
                            .clip(if (rec) MaterialShapes.Cookie6Sided.toShape() else CircleShape)
                            .background(if (rec) cs.primary else if (compat) cs.primary.copy(alpha = 0.1f) else cs.error.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(if (isTv) Sym.Tv else Sym.DeveloperBoard, null, tint = if (rec) cs.onPrimary else if (compat) cs.primary else cs.error)
                    }
                },
                trailingContent = {
                    if (rec) {
                        Box(Modifier.size(34.dp).clip(CircleShape).background(cs.primary), contentAlignment = Alignment.Center) {
                            Icon(Sym.Download, null, Modifier.size(18.dp), tint = cs.onPrimary)
                        }
                    } else {
                        Icon(Sym.Download, null)
                    }
                },
                supportingContent = {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (rec) {
                            FlowRow(
                                Modifier.padding(top = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(shape = Pill, color = cs.primary, contentColor = cs.onPrimary) {
                                    Row(Modifier.padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Icon(Sym.AutoAwesome, null, Modifier.size(12.dp))
                                        Text(stringResource(R.string.detail_recommended), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                    }
                                }
                                if (sizeStr != null) {
                                    Text(sizeStr, style = MaterialTheme.typography.bodySmall, color = cs.onPrimaryContainer.copy(alpha = 0.85f))
                                }
                            }
                        } else {
                            Text(subText, color = if (compat) cs.onSurfaceVariant else cs.error)
                        }
                        if (rawFile.isNotBlank()) {
                            Text(
                                rawFile,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = if (rec) cs.onPrimaryContainer.copy(alpha = 0.78f) else cs.onSurfaceVariant.copy(alpha = 0.85f),
                            )
                        }
                    }
                },
            ) {
                Text(displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
        }
        Column(Modifier.weight(1f, false).heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.55f).dp).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            list2.forEachIndexed { i, (v, c) -> VariantRow(i, list2.size, v, c) }
            if (hiddenList.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                val turn by animateFloatAsState(if (showAllApks) 180f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "all_apks")
                SegmentedListItem(
                    onClick = { vm.haptic(H.SELECTION); showAllApks = !showAllApks },
                    shapes = ListItemDefaults.segmentedShapes(0, if (showAllApks) hiddenList.size + 1 else 1),
                    colors = ListItemDefaults.segmentedColors(containerColor = if (showAllApks) cs.secondaryContainer else cs.surfaceContainer),
                    leadingContent = { IconBox(Sym.Layers, if (showAllApks) cs.onSecondaryContainer else cs.primary) },
                    trailingContent = { Icon(Sym.ExpandMore, null, Modifier.graphicsLayer { rotationZ = turn }) },
                    supportingContent = { Text(stringResource(R.string.detail_extra_apk_hint), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                ) {
                    Text(
                        if (showAllApks) stringResource(R.string.detail_hide_extra_apks)
                        else stringResource(R.string.detail_show_all_apks, hiddenList.size),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                AnimatedVisibility(showAllApks, enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                        hiddenList.forEachIndexed { idx, (hv, hc) -> VariantRow(idx + 1, hiddenList.size + 1, hv, hc) }
                    }
                }
            }
        }
    }

    if (microG) AlertDialog({ microG = false },
        confirmButton = { Button({ microG = false; vm.navigateToApp("microG-re") }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.detail_install_microg)) } },
        dismissButton = { TextButton({ microG = false; vm.tracker.open(Defaults.MICROG_INFO_URL) }) { Text(stringResource(R.string.detail_learn_about_microg)) } },
        icon = { Icon(Sym.GppMaybe, null, tint = Caution) }, title = { Text(stringResource(R.string.detail_microg_required)) },
        text = { Text(stringResource(R.string.detail_this_app_requires_microg_to_sign)) })

    if (cleanupPrompt && cleanup != null) AlertDialog({ if (!cleaning) keep() },
        confirmButton = { AnimatedVisibility(!cleaning) { Button({ cleanupDelete() }, shapes = ButtonDefaults.shapes()) { Icon(Sym.Delete, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.detail_delete_apk)) } } },
        dismissButton = { AnimatedVisibility(!cleaning) { TextButton({ keep() }) { Text(stringResource(R.string.detail_keep_for_now)) } } },
        icon = { if (cleaning) LoadingIndicator(Modifier.size(48.dp)) else Icon(Sym.CleaningServices, null) },
        title = { Text(if (cleaning) stringResource(R.string.detail_scrubbing_bits) else stringResource(R.string.detail_cleanup_time)) },
        text = {
            Text(if (cleaning) AnnotatedString(stringResource(R.string.detail_reclaiming_space_for_you)) else buildAnnotatedString {
                append(stringResource(R.string.detail_the_apk_for)); withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(app.name) }; append(stringResource(R.string.detail_is_no_longer_needed))
            })
        })

    if (switchConfirm) AlertDialog(
        { switchConfirm = false },
        confirmButton = {
            Button(
                { switchConfirm = false; vm.switchToBuild(app) },
                shapes = ButtonDefaults.shapes(),
                colors = ButtonDefaults.buttonColors(cs.error, cs.onError),
            ) { Text(stringResource(R.string.detail_uninstall_and_install)) }
        },
        dismissButton = { TextButton({ switchConfirm = false }) { Text(stringResource(R.string.common_cancel)) } },
        icon = { Icon(Sym.Warning, null, tint = Caution) },
        title = { Text(stringResource(R.string.detail_switch_build_title, app.name)) },
        text = { Text(stringResource(R.string.detail_switch_build_body)) },
    )

    if (shareSheet) ShareLinksSheet(vm, app) { shareSheet = false }
    if (inspecting) InspectSheet(vm, app) { inspecting = false }
    lightbox?.let { Lightbox(app.screenshots, it) { lightbox = null } }
}

private const val NOTES_FAILED = "\u0000"


/** The release notes of the version Download would fetch, folded into one row that shows at once; the notes fill in when they arrive. */
@Composable
private fun WhatsNew(vm: MainViewModel, v: VersionOption?, notes: String?, update: Boolean) {
    val cs = MaterialTheme.colorScheme
    var open by rememberSaveable(v?.tag) { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 180f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "chev")
    // An update wears the secondary container pair: tinted enough to stand out, and its on-color keeps the text readable on every palette
    val (bg, fg) = if (update) cs.secondaryContainer to cs.onSecondaryContainer else cs.surfaceContainer to cs.onSurface
    Surface(Modifier.padding(horizontal = 16.dp).padding(top = 20.dp).fillMaxWidth().animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
        shape = RoundedCornerShape(24.dp), color = bg, contentColor = fg) {
        Column {
            Row(Modifier.fillMaxWidth().clickable { open = !open; vm.haptic(H.SELECTION) }.padding(16.dp, 14.dp), verticalAlignment = Alignment.CenterVertically) {
                IconBox(Sym.NewReleases, if (update) cs.onSecondaryContainer else cs.primary)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.about_what_s_new), style = MaterialTheme.typography.titleMedium)
                    Text(listOfNotNull(v?.displayVersion()?.let { if (update) stringResource(R.string.detail_update_to, it.removePrefix("v")) else stringResource(R.string.detail_version_label, it.removePrefix("v")) }, v?.date?.take(10)?.ifBlank { null }).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium, color = if (update) fg.copy(.8f) else cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(Sym.ExpandMore, if (open) stringResource(R.string.detail_hide_changelog) else stringResource(R.string.detail_show_changelog), Modifier.graphicsLayer { rotationZ = turn })
            }
            if (open) when (notes) {
                null -> Box(Modifier.fillMaxWidth().padding(bottom = 18.dp), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(40.dp), color = fg) }
                NOTES_FAILED, "" -> Text(if (notes.isEmpty()) stringResource(R.string.detail_this_release_came_without_notes) else stringResource(R.string.detail_could_not_load_the_release_notes),
                    Modifier.padding(start = 20.dp, end = 20.dp, bottom = 18.dp), style = MaterialTheme.typography.bodyMedium, color = fg.copy(.8f))
                // The scroll sits outside SelectionContainer so a drag on the text reaches it; the card keeps a capped height for long notes
                else -> Box(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                    SelectionContainer {
                        Text(notesText(notes), Modifier.padding(start = 20.dp, end = 20.dp, bottom = 18.dp),
                            style = MaterialTheme.typography.bodyMedium, color = fg.copy(.9f))
                    }
                }
            }
        }
    }
}

private val INLINE = Regex("""\*\*(.+?)\*\*|`([^`]+)`""")

/** Headings bold, **bold** and `code` styled, the markers dropped. */
internal fun notesText(t: String) = buildAnnotatedString {
    t.lines().forEachIndexed { i, raw ->
        if (i > 0) append('\n')
        val h = raw.trimStart().startsWith("#")
        val line = if (h) raw.trimStart().trimStart('#').trim() else raw
        if (h) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(line.replace("**", "")) }
        else INLINE.let { re ->
            var at = 0
            re.findAll(line).forEach { m ->
                append(line.substring(at, m.range.first))
                if (m.groupValues[1].isNotEmpty()) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(m.groupValues[1]) }
                else withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(m.groupValues[2]) }
                at = m.range.last + 1
            }
            append(line.substring(at))
        }
    }
}

/** 40dp tonal icon container for list rows. */
@Composable
private fun repoBrand(url: String): Triple<ImageVector, String, Color> = when {
    "gitlab" in url -> Triple(Sym.BrandGitLab, "GitLab", Color(0xFFFC6D26))
    "codeberg" in url -> Triple(Sym.BrandCodeberg, "Codeberg", Color(0xFF2185D0))
    "github" in url -> Triple(Sym.BrandGitHub, "GitHub", MaterialTheme.colorScheme.onSurface)
    else -> Triple(Sym.Code, stringResource(R.string.detail_source_code), MaterialTheme.colorScheme.primary)
}

@Composable
fun IconBox(icon: ImageVector, tint: Color = MaterialTheme.colorScheme.primary) =
    Box(Modifier.size(40.dp).clip(CircleShape).background(tint.copy(.12f)), contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(22.dp), tint = tint) }

@Composable
fun Lightbox(shots: List<String>, start: Int, onClose: () -> Unit) = Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
    val s = LocalS.current; val calm = s.calm
    // Respect Full screen setting (#407): keep system bars visible unless immersive is enabled or user taps the photo.
    var hideBars by remember(s.immersive) { mutableStateOf(s.immersive) }
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(view, hideBars) {
        (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.let { w ->
            androidx.core.view.WindowCompat.getInsetsController(w, view).run {
                systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
                if (hideBars) hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                else show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose { }
    }
    val n = shots.size
    val vm = LocalVm.current
    val pager = rememberPagerState(start) { n }; val scope = rememberCoroutineScope()
    var zoom by remember { mutableFloatStateOf(1f) }; var pan by remember { mutableStateOf(Offset.Zero) }
    var firstPage by remember { mutableStateOf(true) }
    LaunchedEffect(pager.currentPage) {
        zoom = 1f; pan = Offset.Zero
        if (firstPage) firstPage = false else vm.sound(SoundEvent.SCREENSHOT_SCROLL)
    }
    val tf = rememberTransformableState { z, p, _ -> zoom = (zoom * z).coerceIn(1f, 4f); pan = if (zoom > 1f) pan + p else Offset.Zero }
    var pull by remember { mutableFloatStateOf(0f) }; var returning by remember { mutableStateOf(false) }
    LaunchedEffect(returning, calm) {
        if (returning) {
            if (calm) pull = 0f else animate(pull, 0f, animationSpec = tween(160)) { value, _ -> pull = value }
            returning = false
        }
    }
    val pullToDismiss = Modifier.pointerInput(Unit) {
        val threshold = 96.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (zoom != 1f || returning || pager.isScrollInProgress) return@awaitEachGesture
            val slop = viewConfiguration.touchSlop
            var dragging = false
            var released = false
            while (true) {
                val change = awaitPointerEvent().changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed || zoom != 1f) break
                if (!change.pressed) {
                    released = true
                    break
                }
                val delta = change.position - down.position
                if (!dragging) {
                    if (delta.getDistance() <= slop) continue
                    // Leave horizontal swipes to the pager and multi-touch to transformable.
                    if (delta.y <= kotlin.math.abs(delta.x)) break
                    dragging = true
                }
                change.consume()
                pull = (delta.y - slop).coerceAtLeast(0f)
            }
            if (released && pull >= threshold) onClose() else if (pull > 0f) returning = true
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize().then(pullToDismiss).graphicsLayer { translationY = pull },
            userScrollEnabled = zoom == 1f, beyondViewportPageCount = 1) { i ->
            val cur = i == pager.currentPage
            val rawShot = shots[i]
            val proxiedShot = remember(rawShot) { optimizedImageUrl(rawShot, null, 1600) }
            var useRawShot by remember(rawShot) { mutableStateOf(false) }
            AsyncImage(if (useRawShot || proxiedShot == rawShot) rawShot else proxiedShot, stringResource(R.string.community_screenshot_2, i + 1), Modifier.fillMaxSize()
                .then(if (cur) Modifier.pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { hideBars = !hideBars },
                        onDoubleTap = { if (zoom > 1f) { zoom = 1f; pan = Offset.Zero } else zoom = 2.5f },
                    )
                }.transformable(tf, canPan = { zoom > 1f }) else Modifier)
                .graphicsLayer { if (cur) { scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y } },
                contentScale = ContentScale.Fit, onError = { if (!useRawShot && proxiedShot != rawShot) useRawShot = true })
        }
        val chrome = IconButtonDefaults.filledTonalIconButtonColors(Color.White.copy(.14f), Color.White)
        AnimatedVisibility(!hideBars, Modifier.align(Alignment.TopEnd).statusBarsPadding().displayCutoutPadding().padding(12.dp), enter = fadeIn(), exit = fadeOut()) {
            FilledTonalIconButton(onClose, colors = chrome) { Icon(Sym.Close, stringResource(R.string.xtra_close)) }
        }
        if (n > 1 && zoom == 1f) {
            AnimatedVisibility(!hideBars, Modifier.align(Alignment.CenterStart).displayCutoutPadding().padding(12.dp), enter = fadeIn(), exit = fadeOut()) {
                FilledTonalIconButton({ scope.launch { pager.animateScrollToPage((pager.currentPage - 1 + n) % n) } }, colors = chrome) { Icon(Sym.ChevronLeft, stringResource(R.string.detail_previous)) }
            }
            AnimatedVisibility(!hideBars, Modifier.align(Alignment.CenterEnd).displayCutoutPadding().padding(12.dp), enter = fadeIn(), exit = fadeOut()) {
                FilledTonalIconButton({ scope.launch { pager.animateScrollToPage((pager.currentPage + 1) % n) } }, colors = chrome) { Icon(Sym.ChevronRight, stringResource(R.string.detail_next)) }
            }
            AnimatedVisibility(!hideBars, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(20.dp), enter = fadeIn(), exit = fadeOut()) {
                Text("${pager.currentPage + 1} / $n", Modifier.clip(Pill).background(Color.White.copy(.14f)).padding(horizontal = 14.dp, vertical = 6.dp),
                    color = Color.White, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun ShareLinksSheet(vm: MainViewModel, app: AppItem, onDismiss: () -> Unit) = OrionSheet(onDismiss) {
    val clip = LocalClipboardManager.current; val cs = MaterialTheme.colorScheme
    var open by remember { mutableStateOf<String?>(null) }; var copied by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(copied) { if (copied != null) { delay(2000); copied = null } }
    val web = Share.webLink(app.id)
    data class Row5(val key: String, val label: String, val helper: String, val value: String, val action: String, val multi: Boolean)
    val rows = listOf(
        Row5("deep", stringResource(R.string.detail_deep_link), stringResource(R.string.detail_launches_orion_store_directly_to_this), Share.deepLink(app.id), stringResource(R.string.detail_copy), false),
        Row5("web", stringResource(R.string.detail_web_link), stringResource(R.string.detail_uses_the_fallback_redirect_page_before), web, stringResource(R.string.detail_copy), false),
        Row5("md", stringResource(R.string.detail_markdown_badge), stringResource(R.string.detail_badge_snippet_for_markdown_readmes_and), Share.markdown(web), stringResource(R.string.community_copy_markdown), true),
        Row5("html", stringResource(R.string.detail_html_badge), stringResource(R.string.detail_badge_snippet_for_websites_and_embedded), Share.html(web), stringResource(R.string.detail_copy_html), true),
    )
    SheetTitle(stringResource(R.string.detail_developer_deep_links), Sym.Link)
    Text(buildAnnotatedString { append(stringResource(R.string.detail_open_one_item_at_a_time)); withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(app.name) }; append(".") },
        Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
    Column(Modifier.navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        rows.forEachIndexed { i, r ->
            val on = open == r.key
            Surface(shape = ListItemDefaults.segmentedShapes(i, rows.size).shape, color = cs.surfaceContainerHigh) {
                Column {
                    ListItem({ Text(r.label, fontWeight = FontWeight.Bold) }, Modifier.clickable { open = if (on) null else r.key; vm.haptic(H.SELECTION) },
                        supportingContent = { Text(r.helper) }, trailingContent = { Icon(if (on) Sym.ExpandLess else Sym.ExpandMore, null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent))
                    AnimatedVisibility(on) {
                        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                            SelectionContainer {
                                Text(r.value, Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(cs.surfaceContainerLowest).padding(12.dp),
                                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = if (r.multi) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                            }
                            FilledTonalButton({ clip.setText(AnnotatedString(r.value)); copied = r.key; vm.haptic(H.SUCCESS) }, modifier = Modifier.padding(top = 10.dp), shapes = ButtonDefaults.shapes()) {
                                Icon(if (copied == r.key) Sym.Check else Sym.ContentCopy, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                                Text(if (copied == r.key) stringResource(R.string.detail_copied) else r.action)
                            }
                        }
                    }
                }
            }
        }
    }
}
