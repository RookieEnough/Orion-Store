package com.orion.store.ui

import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.annotation.StringRes
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import com.orion.store.R
import com.orion.store.data.*
import com.orion.store.platform.ResultHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val full: androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }

@Composable
private fun sourceIcon(s: OrbitSource): ImageVector = when (s) {
    OrbitSource.GITHUB -> Sym.BrandGitHub; OrbitSource.GITLAB -> Sym.BrandGitLab; OrbitSource.CODEBERG, OrbitSource.FORGEJO -> Sym.BrandCodeberg
    OrbitSource.FDROID, OrbitSource.IZZY -> Sym.Inventory
    OrbitSource.UPTODOWN -> Sym.Public; OrbitSource.APKMIRROR -> Sym.Layers; OrbitSource.APKPURE -> Sym.Download
    OrbitSource.APTOIDE -> Sym.DownloadForOffline; OrbitSource.SOURCEFORGE -> Sym.Folder
    OrbitSource.ITCH -> Sym.SportsEsports; OrbitSource.FARSROID -> Sym.Public; OrbitSource.LITEAPKS -> Sym.Download
    OrbitSource.APK4FREE -> Sym.DownloadForOffline; OrbitSource.COOLAPK -> Sym.Apps; OrbitSource.SOURCEHUT -> Sym.Terminal
    OrbitSource.JENKINS -> Sym.AccountTree
    OrbitSource.TELEGRAM -> Sym.Chat; OrbitSource.DISCORD -> Sym.BrandDiscord
    OrbitSource.APPGALLERY -> Sym.Public
    OrbitSource.APK -> Sym.Android; OrbitSource.WEB -> Sym.Public
}

/** Orbit: apps the user tracks straight from their source. One card per app with the one action it needs right now,
 *  and add, discover and import one tap away. Phones get a list, wider windows a grid of cards. */
@Composable
fun OrbitTab(vm: MainViewModel, padding: PaddingValues) {
    val d = LocalD.current; val s = LocalS.current
    val orbit = d.orbit
    // Respect each entry's minimum release age and release stream, matching MainViewModel and AutoUpdate
    val items = remember(orbit, s.orbitMinAgeDays, s.orbitIncludePre, s.appStreams, s.installedVersions) {
        vm.orbitItemsById()
    }
    var add by remember { mutableStateOf<OrbitApp?>(null) }; var adding by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf<List<OrbitApp>?>(null) }; var discover by remember { mutableStateOf(false) }
    var acting by remember { mutableStateOf<String?>(null) }
    var pickedSources by remember { mutableStateOf(setOf<String>()) }
    var pickedTags by remember { mutableStateOf(setOf<String>()) }
    var updatesOnly by remember { mutableStateOf(false) }
    // Batch removal (#327): long-press any card to start picking, then remove everything picked in one go.
    var selecting by remember { mutableStateOf(false) }; var picked by remember { mutableStateOf(setOf<String>()) }
    fun togglePick(id: String) { picked = if (id in picked) picked - id else picked + id; if (picked.isEmpty()) selecting = false }
    androidx.activity.compose.BackHandler(selecting) { selecting = false; picked = emptySet() }
    var tokens by remember { mutableStateOf(false) }
    var sourcesHelp by remember { mutableStateOf(false) }
    LaunchedEffect(vm.orbitIncoming) {
        val inc = vm.orbitIncoming ?: return@LaunchedEffect
        vm.orbitIncoming = null
        if (inc.size == 1) { add = inc[0]; adding = true } else importing = inc
    }
    LaunchedEffect(vm.orbitAddRequest) {
        if (vm.orbitAddRequest > 0) {
            vm.orbitAddRequest = 0
            add = null
            adding = true
        }
    }
    val q = vm.orbitQuery.trim()
    val updates = remember(vm.updates, d.activeDownloads, d.readyToInstall) {
        vm.updates.filter { Orbit.owns(it.id) && it.id !in d.activeDownloads && it.id !in d.readyToInstall }
    }
    LaunchedEffect(updates.size) { if (updates.isEmpty() && updatesOnly) updatesOnly = false }
    val updateIds = remember(updates) { updates.map { it.id }.toSet() }
    val sources = remember(orbit) { orbit.map { Orbit.sourceOf(it.url) }.distinct() }
    val tags = remember(orbit) { orbit.flatMap { it.tags }.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted() }
    val shown = remember(orbit, q, pickedSources, pickedTags, updatesOnly, updateIds, s.orbitSort) {
        orbit.filter { o ->
            val hit = q.isEmpty() || listOf(o.name, o.author, o.url, o.tags.joinToString(" ")).any { it.contains(q, true) }
            val srcOk = pickedSources.isEmpty() || Orbit.sourceOf(o.url).label in pickedSources
            val tagOk = pickedTags.isEmpty() || o.tags.any { it in pickedTags }
            val updOk = !updatesOnly || o.id in updateIds
            hit && srcOk && tagOk && updOk
        }.let { list ->
            when (s.orbitSort) {
                OrbitSort.UPDATE_DATE -> {
                    val newest = list.associate { o -> o.id to o.versions.maxOfOrNull { it.date.take(10) }.orEmpty() }
                    list.sortedWith(
                        compareByDescending<OrbitApp> { newest[it.id].orEmpty() }
                            .thenByDescending { it.addedAt }
                            .thenComparator { a, b -> collator.compare(a.name, b.name) }
                    )
                }
                OrbitSort.UPDATE_AVAILABLE -> {
                    val newest = list.associate { o -> o.id to o.versions.maxOfOrNull { it.date.take(10) }.orEmpty() }
                    list.sortedWith(
                        compareByDescending<OrbitApp> { it.id in updateIds }
                            .thenByDescending { newest[it.id].orEmpty() }
                            .thenComparator { a, b -> collator.compare(a.name, b.name) }
                    )
                }
                OrbitSort.DATE_ADDED -> list.sortedWith(
                    compareByDescending<OrbitApp> { it.addedAt }
                        .thenComparator { a, b -> collator.compare(a.name, b.name) }
                )
                OrbitSort.NAME -> list.sortedWith { a, b ->
                    collator.compare(a.name.ifBlank { "Untitled" }, b.name.ifBlank { "Untitled" })
                }
            }
        }
    }
    val groups = remember(shown) { listOf("" to shown) }
    val twinMap = vm.orbitTwins
    val ptr = rememberPullToRefreshState()
    var shareNow by remember { mutableStateOf(false) }
    LaunchedEffect(vm.orbitShareFocus) {
        val id = vm.orbitShareFocus ?: return@LaunchedEffect
        vm.orbitShareFocus = null
        shareNow = true
        acting = id
    }
    // Same as the store: the header and the actions scroll away, and the last cards slide under the dock instead of stopping above it.
    PullToRefreshBox(vm.orbitRefreshing, { vm.sound(com.orion.store.platform.SoundEvent.PULL_REFRESH); vm.orbitRefresh() }, Modifier.fillMaxSize(), state = ptr,
        indicator = { PtrIndicator(ptr, vm.orbitRefreshing, s.pullToRefreshCharacter, Modifier.align(Alignment.TopCenter)) }) {
        LazyVerticalGrid(GridCells.Adaptive(340.dp), Modifier.fillMaxSize().adaptiveContentWidth(1200.dp), contentPadding = padding,
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item("header", span = full) { Header(vm) }
            item("bar", span = full) {
                if (selecting) {
                    SelectionBar(
                        count = picked.size,
                        total = shown.size,
                        onCancel = { selecting = false; picked = emptySet() },
                        onSelectAll = { picked = shown.map { it.id }.toSet(); vm.haptic(H.SELECTION) },
                        onRemove = { vm.orbitRemoveMany(picked); selecting = false; picked = emptySet() },
                    )
                } else OrbitBar(
                    sources, tags, pickedSources, pickedTags, updatesOnly, updates.size, s.orbitSort,
                    { pickedSources = emptySet(); pickedTags = emptySet(); updatesOnly = false },
                    { updatesOnly = !updatesOnly },
                    { pickedSources = it },
                    { pickedTags = it },
                    { chosen -> vm.set { it.copy(orbitSort = chosen) }; vm.haptic(H.SELECTION) },
                    { add = null; adding = true }, { discover = true }, { importing = emptyList() }, { tokens = true }, { sourcesHelp = true }
                )
            }
            if (orbit.isEmpty()) item("empty", span = full) { OrbitEmpty() }
            else if (shown.isEmpty()) item("none", span = full) { EmptyState(Sym.SearchOff, stringResource(R.string.orbit_nothing_in_this_view), stringResource(R.string.orbit_try_another_tag_or_clear_search)) }
            groups.forEach { (title, apps) ->
                if (title.isNotEmpty() && groups.size > 1) item("h-$title", span = full) { SectionTitle(title, Modifier.padding(start = 16.dp, top = 6.dp)) }
                items(apps, key = { it.id }, contentType = { "orbit-app" }) { o ->
                    val item = items[o.id] ?: return@items
                    val marked = o.id in picked; val markLabel = stringResource(R.string.orbit_mark_for_removal)
                    val markBg = cs.error; val markFg = cs.onError
                    // Swipe right to mark an Orbit app for removal: the first swipe starts the batch, each further swipe adds one.
                    SwipeRow(RoundedCornerShape(28.dp), Modifier.padding(horizontal = 16.dp),
                        right = remember(o.id, marked, markLabel, markBg, markFg) {
                            SwipeAction(if (marked) Sym.Close else Sym.Delete, markLabel, markBg, markFg, removes = false) { if (!marked) selecting = true; togglePick(o.id) }
                        },
                        hint = false) {
                        OrbitCard(vm, o, item, twinMap[o.id], Modifier.fillMaxWidth(), selected = marked,
                            onOpen = { if (selecting) togglePick(o.id) else vm.selectApp(item, "orbit") }) { shareNow = false; acting = o.id }
                    }
                }
            }
        }
    }
    if (!s.seenOrbitHello) OrbitHello(vm)
    vm.orbitRefusal?.let { msg ->
        val isMetrolist = "metrolist" in msg.lowercase()
        val localizedMetrolist = stringResource(R.string.orbit_refused_metrolist)
        val shownMsg = if (!isMetrolist) msg
            else msg.replace("Orion does not want Metrolist to be added on Orion.", localizedMetrolist)
        AlertDialog(
            onDismissRequest = { vm.orbitRefusal = null },
            icon = { Icon(Sym.WarningAmber, null) },
            title = { Text(stringResource(R.string.guide_not_for_orbit)) },
            text = { Text(shownMsg) },
            confirmButton = {
                Button({
                    vm.orbitRefusal = null
                    if (isMetrolist) {
                        adding = false
                        add = null
                        vm.openMusicCategory()
                    }
                }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.common_ok)) }
            },
        )
    }
    if (vm.orbitShareAsk) AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        icon = { Icon(Sym.VolunteerActivism, null) },
        title = { Text(stringResource(R.string.orbit_share_a_few_with_library)) },
        text = { Text(stringResource(R.string.orbit_share_prompt_body, orbit.size)) },
        confirmButton = { Button(vm::shareFromPrompt, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.orbit_share_one)) } },
        dismissButton = { TextButton(vm::laterOrbitShare) { Text(stringResource(R.string.common_later)) } },
    )
    if (adding) OrbitAddSheet(vm, add) { adding = false; add = null }
    importing?.let { OrbitImportSheet(vm, it) { importing = null } }
    if (discover) OrbitDiscoverSheet(vm, onPick = { cfg -> discover = false; add = cfg; adding = true }) { discover = false }
    if (tokens) OrbitTokenSheet(vm) { tokens = false }
    if (sourcesHelp) OrbitSourcesSheet { sourcesHelp = false }
    acting?.let { id -> orbit.firstOrNull { it.id == id }?.let { o -> OrbitAppSheet(vm, o, items[o.id], shareNow, { acting = null; shareNow = false; add = o; adding = true }) { acting = null; shareNow = false } } }
}

/** GitHub, GitLab and Codeberg tokens, plus per-repository/owner token overrides. */
@Composable
internal fun OrbitTokenSheet(vm: MainViewModel, onDismiss: () -> Unit) {
    val s = LocalS.current; val cs = MaterialTheme.colorScheme
    var gh by remember { mutableStateOf(s.githubToken) }
    var gl by remember { mutableStateOf(s.gitlabToken) }
    var cb by remember { mutableStateOf(s.codebergToken) }
    var repoMap by remember { mutableStateOf(s.repoTokens) }
    var newRepo by remember { mutableStateOf("") }
    var newRepoTok by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    OrionSheet(onDismiss) {
        SheetTitle(stringResource(R.string.guide_source_tokens), Sym.Key, stringResource(R.string.orbit_paste_token_link_makes_one))
        Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.orbit_token_explanation), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            @Composable fun Field(label: String, value: String, hint: String, help: String, link: String, linkLabel: String, onChange: (String) -> Unit) {
                OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, placeholder = { Text(hint) }, supportingText = { Text(help) }, singleLine = true, shape = RoundedCornerShape(16.dp),
                    visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = { IconButton({ show = !show }) { Icon(if (show) Sym.VisibilityOff else Sym.Visibility, if (show) stringResource(R.string.common_hide) else stringResource(R.string.common_show)) } })
                TextButton({ vm.tracker.open(link) }) { Icon(Sym.OpenInNew, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text(linkLabel) }
            }
            Field("GitHub", gh, "ghp_ or github_pat_", stringResource(R.string.orbit_github_token_help), "https://github.com/settings/tokens/new?description=Orion%20Orbit&scopes=public_repo", stringResource(R.string.orbit_create_github_token), { gh = it })
            Field("GitLab", gl, "glpat-", stringResource(R.string.orbit_gitlab_token_help), "https://gitlab.com/-/user_settings/personal_access_tokens?name=Orion%20Orbit&scopes=read_api", stringResource(R.string.orbit_create_gitlab_token), { gl = it })
            Field("Codeberg", cb, stringResource(R.string.orbit_paste_the_token), stringResource(R.string.orbit_codeberg_token_help), "https://codeberg.org/user/settings/applications", stringResource(R.string.orbit_create_codeberg_token), { cb = it })
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = cs.outlineVariant)
            Text(stringResource(R.string.orbit_repo_tokens_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.orbit_repo_tokens_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            repoMap.entries.sortedBy { it.key }.forEach { (scope, tok) ->
                val masked = if (show) tok else if (tok.length > 6) "${tok.take(4)}••••${tok.takeLast(2)}" else "••••••"
                Surface(shape = RoundedCornerShape(16.dp), color = cs.surfaceContainerHigh) {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(scope, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(masked, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton({ repoMap = repoMap - scope; vm.haptic(H.LIGHT) }) { Icon(Sym.Close, stringResource(R.string.common_clear)) }
                    }
                }
            }
            OutlinedTextField(newRepo, { newRepo = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.orbit_repo_scope_label)) },
                placeholder = { Text(stringResource(R.string.orbit_repo_scope_hint)) }, singleLine = true, shape = RoundedCornerShape(16.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(newRepoTok, { newRepoTok = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.orbit_repo_token_label)) },
                placeholder = { Text(stringResource(R.string.orbit_paste_the_token)) }, singleLine = true, shape = RoundedCornerShape(16.dp),
                visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            val canAddRule = Orbit.normalizeTokenScope(newRepo).isNotEmpty() && newRepoTok.trim().isNotEmpty()
            FilledTonalButton({
                val k = Orbit.normalizeTokenScope(newRepo)
                if (k.isNotEmpty() && newRepoTok.isNotBlank()) {
                    repoMap = repoMap + (k to newRepoTok.trim())
                    newRepo = ""; newRepoTok = ""; vm.haptic(H.SUCCESS)
                }
            }, enabled = canAddRule, shapes = ButtonDefaults.shapes()) {
                Icon(Sym.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.orbit_add_repo_token))
            }
            Button({
                val pending = if (canAddRule) mapOf(Orbit.normalizeTokenScope(newRepo) to newRepoTok.trim()) else emptyMap()
                val finalRepoMap = (repoMap + pending).mapKeys { (k, _) -> Orbit.normalizeTokenScope(k) }.filterKeys { it.isNotEmpty() }.filterValues { it.isNotBlank() }
                vm.set { it.copy(githubToken = gh.trim(), gitlabToken = gl.trim(), codebergToken = cb.trim(), repoTokens = finalRepoMap) }
                vm.haptic(H.SUCCESS); onDismiss()
            }, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.common_save)) }
        }
    }
}

/** First open of Orbit. It stays until Hide or Keep is tapped, then it does not come back. */
@Composable
private fun OrbitHello(vm: MainViewModel) {
    val cs = MaterialTheme.colorScheme
    Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(24.dp).widthIn(max = 400.dp), shape = RoundedCornerShape(32.dp), color = cs.surfaceContainerHigh) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(72.dp).clip(RoundedCornerShape(22.dp)).background(cs.primaryContainer), contentAlignment = Alignment.Center) {
                    Icon(Sym.Orbit, null, Modifier.size(32.dp), tint = cs.onPrimaryContainer)
                }
                Text(stringResource(R.string.orbit_this_is_orbit), Modifier.padding(top = 16.dp), style = MaterialTheme.typography.headlineSmallEmphasized, textAlign = TextAlign.Center)
                Text(stringResource(R.string.orbit_is_your_own_list), Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                Text(stringResource(R.string.orbit_other_tabs_are_orions), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                Text(stringResource(R.string.orbit_only_want_those_hide), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
                Button({
                    vm.set { it.copy(seenOrbitHello = true, hiddenTabs = if ("orbit" in it.hiddenTabs) it.hiddenTabs else it.hiddenTabs + "orbit") }
                    vm.navTo(vm.homeTab)
                }, modifier = Modifier.fillMaxWidth().padding(top = 18.dp), shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.guide_hide_orbit)) }
                TextButton({ vm.set { it.copy(seenOrbitHello = true) } }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.orbit_keep_orbit)) }
            }
        }
    }
}

/** What a pasted link can be. Forgejo uses the same path as Codeberg, so it is not listed on its own. */
@Composable
private fun OrbitSourcesSheet(onDismiss: () -> Unit) = OrionSheet(onDismiss) {
    val rows = OrbitSource.entries.filter { it != OrbitSource.FORGEJO }
    SheetTitle(stringResource(R.string.xtra_sources), Sym.Info, stringResource(R.string.orbit_paste_one_of_these_links))
    Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        rows.forEachIndexed { i, s ->
            SegmentedListItem(ListItemDefaults.segmentedShapes(i, rows.size), colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                leadingContent = { Icon(sourceIcon(s), null) }, supportingContent = { Text(stringResource(sourceNote(s))) }) { Text(s.label) }
        }
    }
}

@StringRes
private fun sourceNote(s: OrbitSource): Int = when (s) {
    OrbitSource.GITHUB -> R.string.orbit_note_github
    OrbitSource.GITLAB -> R.string.orbit_note_gitlab
    OrbitSource.CODEBERG -> R.string.orbit_note_codeberg
    OrbitSource.FDROID -> R.string.orbit_note_fdroid
    OrbitSource.IZZY -> R.string.orbit_note_izzy
    OrbitSource.UPTODOWN -> R.string.orbit_note_uptodown
    OrbitSource.APKMIRROR -> R.string.orbit_note_apkmirror
    OrbitSource.APKPURE -> R.string.orbit_note_apkpure
    OrbitSource.APTOIDE -> R.string.orbit_note_aptoide
    OrbitSource.SOURCEFORGE -> R.string.orbit_note_sourceforge
    OrbitSource.ITCH -> R.string.orbit_note_itch
    OrbitSource.FARSROID -> R.string.orbit_note_farsroid
    OrbitSource.LITEAPKS -> R.string.orbit_note_liteapks
    OrbitSource.APK4FREE -> R.string.orbit_note_apk4free
    OrbitSource.COOLAPK -> R.string.orbit_note_coolapk
    OrbitSource.SOURCEHUT -> R.string.orbit_note_sourcehut
    OrbitSource.JENKINS -> R.string.orbit_note_jenkins
    OrbitSource.TELEGRAM -> R.string.orbit_note_telegram
    OrbitSource.DISCORD -> R.string.orbit_note_discord
    OrbitSource.APPGALLERY -> R.string.orbit_note_appgallery
    OrbitSource.APK -> R.string.orbit_note_apk
    OrbitSource.WEB -> R.string.orbit_note_web
    OrbitSource.FORGEJO -> R.string.orbit_note_forgejo
}
@Composable
private fun OrbitBar(
    sources: List<OrbitSource>,
    tags: List<String>,
    pickedSources: Set<String>,
    pickedTags: Set<String>,
    updatesOnly: Boolean,
    updates: Int,
    sort: OrbitSort,
    onAll: () -> Unit,
    onToggleUpdates: () -> Unit,
    onSourcesPicked: (Set<String>) -> Unit,
    onTagsPicked: (Set<String>) -> Unit,
    onSort: (OrbitSort) -> Unit,
    onAdd: () -> Unit,
    onDiscover: () -> Unit,
    onImport: () -> Unit,
    onTokens: () -> Unit,
    onSources: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme; val vm = LocalVm.current
    var box by remember { mutableStateOf("") }
    var sortMenu by remember { mutableStateOf(false) }
    val allOn = pickedSources.isEmpty() && pickedTags.isEmpty() && !updatesOnly
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp), shape = RoundedCornerShape(24.dp), color = cs.surfaceContainer) {
            Row(Modifier.fillMaxWidth().height(68.dp), verticalAlignment = Alignment.CenterVertically) {
                BarAct(Sym.AddLink, stringResource(R.string.common_add), onAdd)
                VerticalDivider(Modifier.height(28.dp), color = cs.outlineVariant)
                BarAct(Sym.TravelExplore, stringResource(R.string.guide_discover), onDiscover)
                VerticalDivider(Modifier.height(28.dp), color = cs.outlineVariant)
                BarAct(Sym.FileDownload, stringResource(R.string.common_import), onImport)
                VerticalDivider(Modifier.padding(horizontal = 10.dp).height(28.dp), color = cs.outlineVariant)
                Box(Modifier.padding(end = 12.dp).size(44.dp).clip(RoundedCornerShape(14.dp)).background(cs.surfaceContainerHigh).clickable { vm.haptic(H.SELECTION); onTokens() }, contentAlignment = Alignment.Center) {
                    Icon(Sym.Key, stringResource(R.string.orbit_tokens), Modifier.size(20.dp), tint = cs.onSurface)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box {
                    FilledTonalIconButton({ sortMenu = true }, Modifier.size(40.dp)) { Icon(Sym.SwapVert, stringResource(R.string.orbit_sort_by_arg, stringResource(sort.labelRes))) }
                    DropdownMenu(sortMenu, { sortMenu = false }, shape = RoundedCornerShape(20.dp)) {
                        Text(stringResource(R.string.orbit_sort_by), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                        OrbitSort.entries.forEach { o ->
                            val on = sort == o
                            DropdownMenuItem({ Text(stringResource(o.labelRes), fontWeight = if (on) FontWeight.Bold else null) }, { onSort(o); sortMenu = false }, leadingIcon = { RadioButton(on, null) })
                        }
                    }
                }
                FilledTonalIconButton({ vm.haptic(H.SELECTION); onSources() }, Modifier.size(40.dp)) { Icon(Sym.Info, stringResource(R.string.orbit_sources_orion_can_read)) }
                VerticalDivider(Modifier.padding(start = 4.dp).height(26.dp), color = cs.outlineVariant)
            }
            Row(
                Modifier.weight(1f).clipToBounds().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Spacer(Modifier.width(2.dp))
                OrbitPill(stringResource(R.string.myapps_select_all), allOn) { vm.haptic(H.SELECTION); onAll() }
                if (updates > 0) OrbitPill(if (updates == 1) stringResource(R.string.orbit_one_up) else stringResource(R.string.orbit_updates_up, updates), updatesOnly) { vm.haptic(H.SELECTION); onToggleUpdates() }
                OrbitPill(if (pickedSources.isEmpty()) stringResource(R.string.xtra_sources) else stringResource(R.string.orbit_sources_count, pickedSources.size), pickedSources.isNotEmpty(), sources.isNotEmpty()) { vm.haptic(H.SELECTION); box = "src" }
                OrbitPill(if (pickedTags.isEmpty()) stringResource(R.string.guide_tags) else stringResource(R.string.orbit_tags_count, pickedTags.size), pickedTags.isNotEmpty(), tags.isNotEmpty()) { vm.haptic(H.SELECTION); box = "tag" }
                Spacer(Modifier.width(8.dp))
            }
        }
    }
    if (box == "src") PickBox(stringResource(R.string.xtra_sources), sources.map { it.label to sourceIcon(it) }, pickedSources, { box = "" }, { onSourcesPicked(it); box = "" })
    if (box == "tag") PickBox(stringResource(R.string.guide_tags), tags.map { it to Sym.Sell }, pickedTags, { box = "" }, { onTagsPicked(it); box = "" })
}

/** Intrinsic-width filter pill so every Orbit filter renders its full label inside the edge-to-edge scroller without ellipsis. */
@Composable
private fun OrbitPill(label: String, on: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(Modifier.height(40.dp), shape = Pill, color = when {
        !enabled -> cs.surfaceContainer; on -> cs.secondaryContainer; else -> cs.surfaceContainerHigh
    }) {
        Box(Modifier.fillMaxHeight().clip(Pill).clickable(enabled) { onClick() }.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
            Text(label, maxLines = 1, style = MaterialTheme.typography.labelLarge, color = if (enabled) if (on) cs.onSecondaryContainer else cs.onSurface else cs.onSurface.copy(alpha = .38f))
        }
    }
}

/** Pick any number of sources or tags, then Done. Nothing is applied until then. */
@Composable
private fun PickBox(title: String, options: List<Pair<String, ImageVector>>, picked: Set<String>, onDismiss: () -> Unit, onDone: (Set<String>) -> Unit) {
    val cs = MaterialTheme.colorScheme; val vm = LocalVm.current
    var draft by remember { mutableStateOf(picked) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                options.forEach { (label, icon) ->
                    val on = label in draft
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable { vm.haptic(H.SELECTION); draft = if (on) draft - label else draft + label }.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(icon, null, Modifier.size(22.dp), tint = if (on) cs.primary else cs.onSurfaceVariant)
                        Text(label, Modifier.weight(1f).padding(horizontal = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Checkbox(on, null)
                    }
                }
            }
        },
        confirmButton = { Button({ onDone(draft) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.xtra_done)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun RowScope.BarAct(icon: ImageVector, label: String, onClick: () -> Unit) {
    val vm = LocalVm.current; val cs = MaterialTheme.colorScheme
    Column(Modifier.weight(1f).fillMaxHeight().clickable { vm.haptic(H.SELECTION); onClick() }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(icon, label, Modifier.size(20.dp), tint = cs.primary)
        Text(label, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.labelMedium, color = cs.onSurface, maxLines = 1)
    }
}

@Composable
private fun OrbitEmpty() = Column(Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    val cs = MaterialTheme.colorScheme
    Box(Modifier.size(72.dp).clip(RoundedCornerShape(22.dp)).background(cs.secondaryContainer), contentAlignment = Alignment.Center) {
        Icon(Sym.Orbit, null, Modifier.size(32.dp), tint = cs.onSecondaryContainer)
    }
    Text(stringResource(R.string.orbit_nothing_in_orbit_yet), Modifier.padding(top = 20.dp), style = MaterialTheme.typography.titleLargeEmphasized)
    Text(stringResource(R.string.orbit_empty_body),
        Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
}

/** Shown instead of the filters while marking Orbit apps: how many are marked, remove them together, or cancel. */
@Composable
private fun SelectionBar(count: Int, total: Int, onCancel: () -> Unit, onSelectAll: () -> Unit, onRemove: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), shape = RoundedCornerShape(24.dp), color = cs.errorContainer, contentColor = cs.onErrorContainer) {
        Column(Modifier.padding(start = 6.dp, end = 12.dp, top = 4.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onCancel) { Icon(Sym.Close, stringResource(R.string.common_cancel), tint = cs.onErrorContainer) }
                Text(stringResource(R.string.orbit_selected_count, count), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = cs.onErrorContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (count < total) {
                    TextButton(onClick = onSelectAll) {
                        Icon(Sym.DoneAll, null, Modifier.size(18.dp), tint = cs.onErrorContainer)
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.orbit_select_all), color = cs.onErrorContainer, maxLines = 1)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 10.dp), horizontalArrangement = Arrangement.End) {
                Button(
                    onClick = onRemove,
                    enabled = count > 0,
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError),
                ) {
                    Icon(Sym.Delete, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.orbit_remove_selected), maxLines = 1)
                }
            }
        }
    }
}

/** One Orbit app: icon with its install state, name, where it stands, and the single action it needs now. */
@Composable
private fun OrbitCard(vm: MainViewModel, o: OrbitApp, item: AppItem, twin: AppItem?, modifier: Modifier, selected: Boolean = false, onOpen: () -> Unit, onMore: () -> Unit) {
    val s = LocalS.current; val cs = MaterialTheme.colorScheme
    val card = cardState(item)
    val (st, p) = card
    val local = s.installedVersions[item.id]
    val src = Orbit.sourceOf(o.url)
    val waiting = o.versions.isNotEmpty() && item.availableVersions.isEmpty()
    val stream = s.streamFor(item)
    val relDate = remember(o.versions) { o.versions.maxOfOrNull { it.date.take(10) }?.takeIf { it.isNotEmpty() } }
    val offeredVer = remember(item, stream) { (preferredVersionOption(item, stream)?.displayVersion() ?: item.latestVersion).removePrefix("v") }
    val line = when {
        o.error != null && o.versions.isEmpty() -> o.error to cs.error
        st == CardState.DOWNLOADING -> downloadLine(item.id, p) to cs.primary
        st == CardState.READY -> stringResource(R.string.logic_ready_to_install) to cs.primary
        o.trackOnly && st == CardState.UPDATE -> stringResource(R.string.orbit_tracking_suffix, offeredVer) to cs.onSurfaceVariant
        st == CardState.UPDATE -> stringResource(R.string.orbit_version_update, local.orEmpty().removePrefix("v"), offeredVer) to cs.tertiary
        st == CardState.INSTALLED -> stringResource(R.string.orbit_version_up_to_date, local.orEmpty().removePrefix("v")) to cs.onSurfaceVariant
        waiting -> stringResource(R.string.orbit_waiting_min_age) to cs.onSurfaceVariant
        o.versions.isEmpty() -> stringResource(R.string.orbit_looking_for_releases) to cs.onSurfaceVariant
        o.trackOnly -> stringResource(R.string.orbit_tracking_suffix, offeredVer) to cs.onSurfaceVariant
        else -> listOfNotNull("v$offeredVer", relDate, src.label).joinToString(" · ") to cs.onSurfaceVariant
    }
    Surface(modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).combinedClickableOrbit(onOpen, onMore, stringResource(R.string.detail_more_options)), shape = RoundedCornerShape(28.dp), color = if (selected) cs.secondaryContainer else cs.surfaceContainer) {
        Row(Modifier.padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            AppIcon(item, 52.dp, state = true, from = "orbit", card = card)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(item.name, Modifier.weight(1f, false), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (o.published) { Spacer(Modifier.width(6.dp)); Icon(Sym.Inventory2, stringResource(R.string.orbit_shared_with_orion_library_badge), Modifier.size(16.dp), tint = cs.tertiary) }
                    if (twin != null) { Spacer(Modifier.width(6.dp)); Icon(Sym.Bookmark, stringResource(R.string.orbit_also_in_library), Modifier.size(16.dp).clickable { vm.selectApp(twin, "orbit") }, tint = cs.primary) }
                    if (o.trackOnly) { Spacer(Modifier.width(6.dp)); Icon(Sym.Visibility, stringResource(R.string.orbit_track_only), Modifier.size(16.dp), tint = cs.onSurfaceVariant) }
                    if (o.paused) { Spacer(Modifier.width(6.dp)); Icon(Sym.NotificationsOff, stringResource(R.string.orbit_updates_paused), Modifier.size(16.dp), tint = cs.onSurfaceVariant) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(sourceIcon(src), null, Modifier.size(14.dp), tint = cs.onSurfaceVariant); Spacer(Modifier.width(6.dp))
                    Text(line.first, style = MaterialTheme.typography.bodySmall, color = line.second, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (o.tags.isNotEmpty()) Text(o.tags.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val busy = vm.installingId == item.id || vm.scanningId == item.id
            when {
                busy || st == CardState.DOWNLOADING -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    val prog by animateFloatAsState(p / 100f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "dl")
                    if (busy || p <= 0f) LoadingIndicator(Modifier.size(36.dp)) else CircularWavyProgressIndicator({ prog }, Modifier.size(36.dp))
                }
                st == CardState.READY && !o.trackOnly -> Button({ vm.download(item) }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.SmallContentPadding) { Text(stringResource(R.string.common_install)) }
                st == CardState.UPDATE && !o.trackOnly -> FilledTonalButton({ vm.haptic(H.MEDIUM); vm.download(item) }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.SmallContentPadding) { Text(stringResource(R.string.common_update)) }
                st == CardState.INSTALLED -> TextButton({ (s.resolvedPackageNames[item.id] ?: item.packageName)?.let { runCatching { vm.tracker.launch(it) } } }) { Text(stringResource(R.string.myapps_open)) }
                o.trackOnly -> TextButton({ vm.tracker.open(o.url) }) { Text(stringResource(R.string.orbit_source_btn)) }
                waiting -> Text(stringResource(R.string.orbit_waiting_btn), style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
                o.versions.isEmpty() -> IconButton({ vm.orbitRefresh(setOf(o.id)) }) { Icon(Sym.Refresh, stringResource(R.string.orbit_check_again)) }
                else -> Button({ vm.haptic(H.MEDIUM); vm.download(item) }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.SmallContentPadding) { Text(stringResource(R.string.common_install)) }
            }
        }
    }
}

@Composable
private fun Modifier.combinedClickableOrbit(onClick: () -> Unit, onLong: () -> Unit, moreOptionsLabel: String): Modifier {
    val vm = LocalVm.current
    return this.combinedClickable(onLongClick = { vm.haptic(H.HEAVY); onLong() }, onLongClickLabel = moreOptionsLabel) { vm.haptic(H.SELECTION); onClick() }
}

// region add and edit
/** Add by link, or edit an entry: the source is read as you type, a preview shows what Orion found, and the fine controls
 *  (APK filter, pre-releases, version pattern, icon, screenshots) sit folded under the preview. */
@Composable
fun OrbitAddSheet(vm: MainViewModel, base: OrbitApp?, onDismiss: () -> Unit) = OrionSheet(onDismiss) {
    val cs = MaterialTheme.colorScheme; val s = LocalS.current; val close = LocalSheetClose.current; val clip = LocalClipboardManager.current; val scope = rememberCoroutineScope()
    val editing = base != null && LocalD.current.orbit.any { it.id == base.id }
    val globalPre = s.orbitIncludePre
    var url by remember { mutableStateOf(base?.url.orEmpty()) }
    var draft by remember { mutableStateOf(base?.takeIf { it.versions.isNotEmpty() || editing }) }
    var probing by remember { mutableStateOf(false) }
    var fine by remember { mutableStateOf(false) }
    var cachedReleases by remember { mutableStateOf<Pair<String, List<CatalogProcessor.Release>>?>(null) }
    var reloadNonce by remember { mutableIntStateOf(0) }
    // Fetch metadata + releases only when the URL changes (or manual refresh), skipping redundant initial hits when opening Edit
    LaunchedEffect(url, reloadNonce) {
        val u = url.trim(); if (!u.startsWith("http")) return@LaunchedEffect
        val skipInitial = reloadNonce == 0 && editing && base.url == u && draft != null
        if (skipInitial) return@LaunchedEffect
        Orbit.refused(u)?.let { vm.orbitRefuse(it); draft = null; return@LaunchedEffect }
        if (reloadNonce == 0) delay(650)
        probing = true
        try {
            val seed = draft?.takeIf { it.url == u } ?: base?.takeIf { it.url == u }
            val probed = runCatching {
                if (seed != null && seed.name.isNotBlank() && seed.versions.isNotEmpty() && reloadNonce == 0) seed
                else vm.orbitProbe(u, seed)
            }.getOrNull() ?: seed
            val raw = runCatching { withContext(Dispatchers.IO) { Orbit.fetchRawReleases(probed ?: OrbitApp(Orbit.idFor(u), u), vm.s.orbitTokens()) } }.getOrNull()
            if (raw != null) cachedReleases = u to raw
            val live = draft?.takeIf { it.url == u }
            val merged = when {
                live != null && raw != null -> Orbit.applyReleases(live, raw, System.currentTimeMillis(), keepEmptyFallback = false, globalIncludePre = globalPre)
                live != null && probed != null -> live.copy(versions = probed.versions, downloads = maxOf(live.downloads, probed.downloads), checkedAt = probed.checkedAt, error = probed.error)
                probed != null && raw != null -> Orbit.applyReleases(probed, raw, System.currentTimeMillis(), keepEmptyFallback = false, globalIncludePre = globalPre)
                else -> probed ?: live
            }
            if (merged != null) {
                Orbit.refused(merged.url, merged.name, merged.packageName.orEmpty(), merged.author)?.let {
                    vm.orbitRefuse(it); draft = null
                } ?: run { draft = merged }
            }
        } finally {
            probing = false
        }
    }
    // Filter / regex / toggle tuning runs locally in 0ms once raw releases are cached, fetching once on demand if editing
    val filterKey = "${draft?.apkFilter}|${draft?.apkFilterInvert}|${draft?.linkFilter}|${draft?.includePre}|${draft?.versionRegex}|${draft?.releaseFilter}|${draft?.verifyLatestTag}|${draft?.token}|$globalPre"
    LaunchedEffect(filterKey) {
        val u = url.trim(); val dr = draft ?: return@LaunchedEffect
        if (!u.startsWith("http") || dr.url != u) return@LaunchedEffect
        val cached = cachedReleases?.takeIf { it.first == u }?.second
        if (cached != null) {
            draft = Orbit.applyReleases(dr, cached, System.currentTimeMillis(), keepEmptyFallback = false, globalIncludePre = globalPre)
        } else if (editing || dr.versions.isNotEmpty()) {
            delay(450)
            probing = true
            try {
                val raw = runCatching { withContext(Dispatchers.IO) { Orbit.fetchRawReleases(dr, vm.s.orbitTokens()) } }.getOrNull()
                if (raw != null) {
                    cachedReleases = u to raw
                    draft?.takeIf { it.url == u }?.let { live ->
                        draft = Orbit.applyReleases(live, raw, System.currentTimeMillis(), keepEmptyFallback = false, globalIncludePre = globalPre)
                    }
                }
            } finally {
                probing = false
            }
        }
    }
    val linkFilterErr = remember(draft?.linkFilter) { draft?.linkFilter?.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.isFailure } == true }
    val apkFilterErr = remember(draft?.apkFilter) { draft?.apkFilter?.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.isFailure } == true }
    val versionRegexErr = remember(draft?.versionRegex) { draft?.versionRegex?.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.isFailure } == true }
    val releaseFilterErr = remember(draft?.releaseFilter) { draft?.releaseFilter?.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.isFailure } == true }
    SheetTitle(if (editing) stringResource(R.string.orbit_edit_in_orbit) else stringResource(R.string.orbit_add_to_orbit), Sym.AddLink)
    Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(url, { url = it.trim(); if (draft?.url != url.trim()) draft = null }, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(20.dp),
            label = { Text(stringResource(R.string.common_link)) }, leadingIcon = { Icon(if (url.startsWith("http")) sourceIcon(Orbit.sourceOf(url)) else Sym.Link, null) },
            trailingIcon = {
                if (url.isEmpty()) IconButton({ clip.getText()?.text?.trim()?.let { url = it } }) { Icon(Sym.ContentCopy, stringResource(R.string.common_paste)) }
                else IconButton({ url = ""; draft = null; cachedReleases = null }) { Icon(Sym.Close, stringResource(R.string.common_clear)) }
            },
            supportingText = { Text(if (url.startsWith("http")) Orbit.sourceOf(url).label else stringResource(R.string.orbit_link_hint)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        AnimatedContent(Triple(probing && draft == null, draft != null, url.startsWith("http")), transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "probe") { (loading, found, link) ->
            when {
                loading -> Row(Modifier.fillMaxWidth().padding(vertical = 20.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    LoadingIndicator(Modifier.size(40.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.orbit_reading_the_source), style = MaterialTheme.typography.titleSmall)
                }
                found -> draft?.let { OrbitPreview(it, probing) { reloadNonce++ } } ?: Spacer(Modifier)
                link -> Spacer(Modifier.height(4.dp))
                else -> Spacer(Modifier.height(4.dp))
            }
        }
        draft?.let { dr ->
            Surface({ fine = !fine; vm.haptic(H.SELECTION) }, shape = RoundedCornerShape(20.dp), color = if (fine) cs.secondaryContainer else cs.surfaceContainerHigh) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Sym.Tune, null, Modifier.size(20.dp)); Spacer(Modifier.width(12.dp))
                    Text(stringResource(R.string.guide_fine_tune), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    val t by animateFloatAsState(if (fine) 180f else 0f, label = "chev")
                    Icon(Sym.ExpandMore, null, Modifier.graphicsLayer { rotationZ = t })
                }
            }
            AnimatedVisibility(fine, enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OrbitField(dr.name, { draft = draft?.copy(name = it) }, stringResource(R.string.common_name))
                    TagEditor(dr.tags) { draft = draft?.copy(tags = it) }
                    OrbitField(dr.author, { draft = draft?.copy(author = it) }, stringResource(R.string.settings_developer))
                    IconEditor(dr.icon, dr.name, { draft = draft?.copy(icon = it) }) {
                        scope.launch {
                            val picked = ResultHost.run(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")).second?.data ?: return@launch
                            vm.importOrbitIcon(picked)?.let { saved -> draft = draft?.copy(icon = saved); vm.haptic(H.SUCCESS) }
                        }
                    }
                    OrbitField(dr.apkFilter, { draft = draft?.copy(apkFilter = it) }, stringResource(R.string.orbit_apk_filter),
                        hint = if (apkFilterErr) stringResource(R.string.orbit_invalid_regex) else stringResource(R.string.orbit_apk_filter_hint), error = apkFilterErr)
                    if (dr.apkFilter.isNotBlank()) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerHigh).clickable { draft = draft?.copy(apkFilterInvert = !dr.apkFilterInvert) }
                        .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.orbit_apk_filter_invert), style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(R.string.orbit_apk_filter_invert_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                        Switch(dr.apkFilterInvert, { draft = draft?.copy(apkFilterInvert = it) })
                    }
                    if (dr.linkFilter.isNotBlank() || Orbit.sourceOf(dr.url) == OrbitSource.WEB) OrbitField(dr.linkFilter, { cachedReleases = null; draft = draft?.copy(linkFilter = it) }, stringResource(R.string.orbit_link_filter),
                        hint = if (linkFilterErr) stringResource(R.string.orbit_invalid_regex) else stringResource(R.string.orbit_link_filter_hint), error = linkFilterErr)
                    OrbitField(dr.versionRegex, { draft = draft?.copy(versionRegex = it) }, stringResource(R.string.orbit_version_pattern),
                        hint = if (versionRegexErr) stringResource(R.string.orbit_invalid_regex) else stringResource(R.string.orbit_version_pattern_hint), error = versionRegexErr)
                    OrbitField(dr.releaseFilter, { draft = draft?.copy(releaseFilter = it) }, stringResource(R.string.orbit_release_title_filter),
                        hint = if (releaseFilterErr) stringResource(R.string.orbit_invalid_regex) else stringResource(R.string.orbit_release_title_filter_hint), error = releaseFilterErr)
                    var showAppToken by remember { mutableStateOf(false) }
                    OutlinedTextField(
                        value = dr.token,
                        onValueChange = { next ->
                            cachedReleases = null
                            draft = draft?.copy(token = next.trim())
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(18.dp),
                        label = { Text(stringResource(R.string.orbit_app_token_label)) },
                        placeholder = { Text(stringResource(R.string.orbit_paste_the_token)) },
                        supportingText = { Text(stringResource(R.string.orbit_app_token_hint)) },
                        visualTransformation = if (showAppToken) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = { IconButton({ showAppToken = !showAppToken }) { Icon(if (showAppToken) Sym.VisibilityOff else Sym.Visibility, if (showAppToken) stringResource(R.string.common_hide) else stringResource(R.string.common_show)) } },
                    )
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerHigh).clickable { draft = draft?.copy(includePre = !dr.includePre) }
                        .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.orbit_pre_releases), style = MaterialTheme.typography.titleSmall)
                            if (s.orbitIncludePre) Text(stringResource(R.string.orbit_enabled_globally), style = MaterialTheme.typography.bodySmall, color = cs.primary)
                        }
                        Switch(dr.includePre, { draft = draft?.copy(includePre = it) })
                    }
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerHigh).clickable { draft = draft?.copy(verifyLatestTag = !dr.verifyLatestTag) }
                        .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.orbit_verify_latest_tag), style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(R.string.orbit_verify_latest_tag_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                        Switch(dr.verifyLatestTag, { draft = draft?.copy(verifyLatestTag = it) })
                    }
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerHigh).clickable { draft = draft?.copy(trackOnly = !dr.trackOnly) }
                        .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.guide_track_only), style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(R.string.orbit_track_only_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                        Switch(dr.trackOnly, { draft = draft?.copy(trackOnly = it) })
                    }
                    val waitLabel = when (dr.minAgeDays) { -1 -> stringResource(R.string.orbit_wait_global); 0 -> stringResource(R.string.orbit_wait_day_zero); 1 -> stringResource(R.string.orbit_wait_one_day); else -> stringResource(R.string.orbit_wait_days, dr.minAgeDays) }
                    val waitNext = when (dr.minAgeDays) { -1 -> 0; 0 -> 1; 1 -> 2; 2 -> 3; 3 -> 7; else -> -1 }
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerHigh).clickable { draft = draft?.copy(minAgeDays = waitNext) }
                        .padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.orbit_wait_before_offering), style = MaterialTheme.typography.titleSmall)
                            Text(waitLabel, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                        Icon(Sym.Schedule, null, tint = cs.primary)
                    }
                    ShotsEditor(dr.screenshots) { draft = draft?.copy(screenshots = it) }
                }
            }
        }
    }
    val dr = draft
    val joinedMsg = dr?.let { stringResource(R.string.orbit_joined_your_orbit, it.name) }
    Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!editing && dr != null && dr.versions.isNotEmpty()) FilledTonalButton({
            Orbit.refused(dr.url, dr.name, dr.packageName.orEmpty(), dr.author)?.let { vm.orbitRefuse(it) } ?: run { vm.orbitSave(dr); vm.haptic(H.SUCCESS); if (!dr.trackOnly) vm.download(vm.orbitItem(dr)); close() }
        },
            modifier = Modifier.weight(1f).heightIn(min = 56.dp), shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.orbit_add_and_install), maxLines = 1) }
        Button({
            dr?.let { o ->
                val saved = o.copy(id = base?.id?.takeIf { editing } ?: o.id)
                if (!editing) Orbit.refused(saved.url, saved.name, saved.packageName.orEmpty(), saved.author)?.let { vm.orbitRefuse(it); return@Button }
                vm.orbitSave(saved); vm.haptic(H.SUCCESS); if (!editing) joinedMsg?.let { msg -> vm.toast(msg) }
            }; close()
        },
            modifier = Modifier.weight(1f).heightIn(min = 56.dp), enabled = dr != null && !probing, shapes = ButtonDefaults.shapes()) {
            Icon(if (editing) Sym.Check else Sym.Orbit, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text(if (editing) stringResource(R.string.common_save) else stringResource(R.string.orbit_add_to_orbit), maxLines = 1)
        }
    }
}

@Composable
private fun OrbitPreview(o: OrbitApp, refreshing: Boolean, onRefresh: () -> Unit) {
    val cs = MaterialTheme.colorScheme; val item = remember(o) { o.toItem() }
    val latest = o.versions.firstOrNull()
    Surface(shape = RoundedCornerShape(28.dp), color = cs.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RemoteIcon(o.icon, item.name, 56.dp)
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    Text(item.name, style = MaterialTheme.typography.titleMediumEmphasized, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (o.author.isNotBlank()) Text(o.author, style = MaterialTheme.typography.bodySmall, color = cs.primary, maxLines = 1)
                }
                if (refreshing) LoadingIndicator(Modifier.size(28.dp))
                else IconButton(onRefresh) { Icon(Sym.Refresh, stringResource(R.string.orbit_refresh_source)) }
            }
            if (o.about.isNotBlank()) Text(o.about, Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
            FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (latest != null) {
                    InsightChip(Sym.NewReleases, stringResource(R.string.orbit_version_only, latest.version.removePrefix("v")))
                    val kind = fileExt(latest.variants.firstOrNull()?.url).uppercase()
                    InsightChip(Sym.Layers, if (latest.variants.size == 1) stringResource(R.string.orbit_one_file_kind, kind) else stringResource(R.string.root_files, latest.variants.size))
                    InsightChip(Sym.History, if (o.versions.size == 1) stringResource(R.string.orbit_one_release) else stringResource(R.string.orbit_releases_count, o.versions.size))
                } else InsightChip(Sym.WarningAmber, o.error ?: stringResource(R.string.orbit_no_apk_found), warn = true)
                o.packageName?.let { InsightChip(Sym.Android, it) }
                if (o.screenshots.isNotEmpty()) InsightChip(Sym.Image, stringResource(R.string.community_screenshots_count, o.screenshots.size))
            }
        }
    }
}

@Composable
private fun TagEditor(tags: List<String>, onChange: (List<String>) -> Unit) {
    val cs = MaterialTheme.colorScheme; var text by remember { mutableStateOf("") }
    fun add() {
        val t = text.trim()
        if (t.isNotEmpty() && t !in tags) onChange(tags + t)
        text = ""
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerHigh).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.guide_tags), Modifier.padding(start = 4.dp), style = MaterialTheme.typography.titleSmall)
        if (tags.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            tags.forEach { t -> InputChip(true, { onChange(tags - t) }, { Text(t) }, trailingIcon = { Icon(Sym.Close, stringResource(R.string.community_remove, t), Modifier.size(16.dp)) }) }
        }
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(16.dp), placeholder = { Text(stringResource(R.string.orbit_add_a_tag)) },
            trailingIcon = { IconButton(::add, enabled = text.isNotBlank()) { Icon(Sym.Add, stringResource(R.string.orbit_add_tag)) } }, keyboardOptions = KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { add() }))
    }
}

@Composable
private fun OrbitField(value: String, onChange: (String) -> Unit, label: String, hint: String? = null, uri: Boolean = false, error: Boolean = false) =
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(20.dp), label = { Text(label) }, isError = error,
        supportingText = hint?.let { { Text(it) } }, keyboardOptions = if (uri) KeyboardOptions(keyboardType = KeyboardType.Uri) else KeyboardOptions.Default)

/** Custom icon editor: accepts an http(s) link or lets the user pick a local image file saved privately inside app storage. */
@Composable
private fun IconEditor(icon: String, name: String, onChange: (String) -> Unit, onPickFile: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val local = isLocalMediaUri(icon)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerHigh).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RemoteIcon(icon, name.ifBlank { "App" }, 48.dp)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.orbit_custom_icon), style = MaterialTheme.typography.titleSmall)
                Text(if (local) stringResource(R.string.orbit_saved_from_device) else stringResource(R.string.orbit_paste_or_choose_local), style = MaterialTheme.typography.bodySmall, color = if (local) cs.primary else cs.onSurfaceVariant)
            }
            FilledTonalButton(onPickFile, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.SmallContentPadding) {
                Icon(Sym.AddPhotoAlternate, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.orbit_local_file))
            }
        }
        OutlinedTextField(
            value = if (local) "" else icon,
            onValueChange = { onChange(it.trim()) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            placeholder = { Text(if (local) stringResource(R.string.orbit_local_image_placeholder) else "https://.../icon.png") },
            trailingIcon = {
                if (icon.isNotEmpty()) IconButton({ onChange("") }) { Icon(Sym.Close, stringResource(R.string.orbit_reset_icon)) }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
    }
}

/** Screenshots as a strip of thumbnails: tap the cross to drop one, add more by link. */
@Composable
private fun ShotsEditor(shots: List<String>, onChange: (List<String>) -> Unit) {
    val cs = MaterialTheme.colorScheme; var link by remember { mutableStateOf("") }
    fun add() { val u = link.trim(); if (u.startsWith("http") && explainRejectedImageLink(u) == null) { onChange(shots + sanitizeGitHubImageUrl(u)); link = "" } }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerHigh).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.guide_screenshots), Modifier.padding(start = 4.dp), style = MaterialTheme.typography.titleSmall)
        if (shots.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            shots.forEachIndexed { i, u ->
                Box(Modifier.size(72.dp, 128.dp).clip(RoundedCornerShape(14.dp)).background(cs.surfaceContainerHighest)) {
                    AsyncImage(u, stringResource(R.string.community_screenshot_2, i + 1), Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    FilledTonalIconButton({ onChange(shots.filterIndexed { j, _ -> j != i }) }, Modifier.align(Alignment.TopEnd).padding(4.dp).size(28.dp)) { Icon(Sym.Close, stringResource(R.string.community_remove_screenshot, i + 1), Modifier.size(14.dp)) }
                }
            }
        }
        OutlinedTextField(link, { link = it }, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(16.dp), placeholder = { Text(stringResource(R.string.orbit_image_link)) },
            trailingIcon = { IconButton(::add, enabled = link.isNotBlank()) { Icon(Sym.AddPhotoAlternate, stringResource(R.string.community_add_screenshot)) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    }
}
// endregion

// region actions
/** Long-press on an Orbit app: everything you can do with it, and sharing it with the Orion library. */
@Composable
private fun OrbitAppSheet(vm: MainViewModel, o: OrbitApp, item: AppItem?, startSharing: Boolean, onEdit: () -> Unit, onDismiss: () -> Unit) = OrionSheet(onDismiss) {
    val cs = MaterialTheme.colorScheme; val close = LocalSheetClose.current
    var sharing by remember { mutableStateOf(startSharing) }; var removing by remember { mutableStateOf(false) }
    var linking by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RemoteIcon(o.icon, o.name, 56.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(o.name, style = MaterialTheme.typography.titleLargeEmphasized, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val effectiveCheckedAt = maxOf(o.checkedAt, Orbit.lastUpstreamCheckAt("orbit:${o.id}"))
            val checked = if (effectiveCheckedAt == 0L) stringResource(R.string.orbit_not_checked_yet) else stringResource(R.string.orbit_checked, android.text.format.DateUtils.getRelativeTimeSpanString(effectiveCheckedAt))
            Text(stringResource(R.string.orbit_source_and_checked, Orbit.sourceOf(o.url).label, checked), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1)
        }
    }
    AnimatedContent(sharing, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "share") { share ->
        if (share) OrbitShare(vm, o) { sharing = false }
        else if (linking) LinkInstalledView(
            load = { vm.installedPackagesOffMain() },
            onPick = { pkg, label -> vm.orbitLinkPackage(o.id, pkg); vm.haptic(H.SUCCESS); vm.toast(label); linking = false },
            onBack = { linking = false },
        )
        else {
            data class SheetAction(
                val icon: ImageVector,
                val title: String,
                val sub: String?,
                val tint: androidx.compose.ui.graphics.Color = cs.primary,
                val trailing: (@Composable () -> Unit)? = null,
                val onClick: () -> Unit,
            )
            val actAppPage = stringResource(R.string.orbit_app_page)
            val actCheckUpdates = stringResource(R.string.orbit_check_for_updates)
            val actEdit = stringResource(R.string.common_edit)
            val actEditSub = stringResource(R.string.orbit_edit_subtitle_full)
            val actTrackOnly = stringResource(R.string.guide_track_only)
            val actTrackSub = if (o.trackOnly) stringResource(R.string.orbit_track_only_active) else stringResource(R.string.orbit_track_only_inactive)
            val actPause = stringResource(R.string.guide_pause_updates)
            val actPausedSub = if (o.paused) stringResource(R.string.orbit_updates_are_paused) else null
            val actShare = if (o.published) stringResource(R.string.orbit_shared_with_orion_library) else stringResource(R.string.guide_share_with_the_orion_library)
            val actShareSub = stringResource(R.string.orbit_everyone_gets_it)
            val actLink = stringResource(R.string.orbit_link_installed)
            val actLinkSub = stringResource(R.string.orbit_link_installed_sub)
            val actRemove = stringResource(R.string.orbit_remove_from_orbit)
            val actRemoveSub = stringResource(R.string.orbit_app_stays_installed)
            val actions = buildList {
                item?.let { appItem -> add(SheetAction(Sym.OpenInNew, actAppPage, null) { vm.selectApp(appItem, "orbit"); close() }) }
                add(SheetAction(Sym.Refresh, actCheckUpdates, o.error) { vm.orbitRefresh(setOf(o.id)); vm.haptic(H.LIGHT); close() })
                add(SheetAction(Sym.Android, actLink, actLinkSub) { linking = true; vm.haptic(H.LIGHT) })
                add(SheetAction(Sym.Edit, actEdit, actEditSub) { onEdit() })
                add(SheetAction(Sym.Visibility, actTrackOnly, actTrackSub, trailing = { Switch(o.trackOnly, { vm.orbitSave(o.copy(trackOnly = it)) }) }) { vm.orbitSave(o.copy(trackOnly = !o.trackOnly)) })
                add(SheetAction(Sym.NotificationsOff, actPause, actPausedSub, trailing = { Switch(o.paused, { vm.orbitSave(o.copy(paused = it)) }) }) { vm.orbitSave(o.copy(paused = !o.paused)) })
                add(SheetAction(Sym.Publish, actShare, actShareSub, tint = cs.tertiary) { sharing = true; vm.haptic(H.LIGHT) })
                add(SheetAction(Sym.Delete, actRemove, actRemoveSub, tint = cs.error) { removing = true })
            }
            Column(Modifier.navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                actions.forEachIndexed { i, act ->
                    SegmentedListItem(act.onClick, ListItemDefaults.segmentedShapes(i, actions.size), colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainerHigh),
                        leadingContent = { IconBox(act.icon, act.tint) }, supportingContent = act.sub?.let { { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) } }, trailingContent = act.trailing) {
                        Text(act.title, style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
    if (removing) AlertDialog({ removing = false }, icon = { Icon(Sym.Orbit, null) }, title = { Text(stringResource(R.string.orbit_remove_name_from_orbit, o.name)) },
        text = { Text(stringResource(R.string.orbit_remove_dialog_body)) },
        confirmButton = { Button({ removing = false; vm.orbitRemove(o.id); close() }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.xtra_remove)) } },
        dismissButton = { TextButton({ removing = false }) { Text(stringResource(R.string.common_keep)) } })
}


/**
 * The deterministic last resort: an Orbit entry whose package cannot be read from the network or from a
 * saved APK is pinned to an installed app by hand, which is what finally lets its updates be followed.
 */
@Composable
private fun LinkInstalledView(
    load: suspend () -> List<Pair<String, String>>,
    onPick: (pkg: String, label: String) -> Unit,
    onBack: () -> Unit,
) {
    var q by remember { mutableStateOf("") }
    var installed by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    LaunchedEffect(Unit) { installed = load() }
    val list = remember(installed, q) {
        val needle = q.trim()
        installed.orEmpty()
            .filter { needle.isEmpty() || it.first.contains(needle, true) || it.second.contains(needle, true) }
            .sortedBy { it.first.lowercase() }
    }
    Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onBack) { Icon(Sym.ArrowBack, null) }
        Text(stringResource(R.string.orbit_link_title), style = MaterialTheme.typography.titleMediumEmphasized, maxLines = 1)
    }
    OutlinedTextField(
        q, { q = it }, Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 8.dp),
        singleLine = true, shape = RoundedCornerShape(20.dp),
        placeholder = { Text(stringResource(R.string.orbit_link_search)) },
        leadingIcon = { Icon(Sym.Search, null) },
    )
    if (installed == null) {
        Box(Modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(36.dp)) }
    } else if (list.isEmpty()) {
        Text(
            stringResource(R.string.orbit_link_none),
            Modifier.fillMaxWidth().padding(24.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp).padding(horizontal = 20.dp)) {
            itemsIndexed(list) { i, entry ->
                GroupItem(i, list.size, onClick = { onPick(entry.second, entry.first) }) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text(entry.first, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                        Text(
                            entry.second, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                        )
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    }
}

/** Share with the Orion library: what is still missing, why it matters, and the ready submission. */
@Composable
private fun OrbitShare(vm: MainViewModel, o: OrbitApp, onBack: () -> Unit) {
    val cs = MaterialTheme.colorScheme; val close = LocalSheetClose.current
    val validImgMsg = stringResource(R.string.orbit_enter_valid_image_url)
    var liveShots by remember(o.id) { mutableStateOf(o.screenshots) }
    var shotUrl by remember(o.id) { mutableStateOf("") }
    var allowNoShots by remember(o.id) { mutableStateOf(false) }
    val draftEntry = remember(o, liveShots) { o.copy(screenshots = liveShots) }
    val gaps = remember(draftEntry) { Orbit.publishGaps(draftEntry, allowNoShots = true) }; val wait = vm.submissionCooldown
    fun addShot() {
        val u = shotUrl.trim()
        if (u.startsWith("http") && explainRejectedImageLink(u) == null) {
            liveShots = (liveShots + sanitizeGitHubImageUrl(u)).distinct()
            vm.orbitSave(draftEntry.copy(screenshots = liveShots))
            shotUrl = ""
            vm.haptic(H.LIGHT)
        } else vm.toast(validImgMsg)
    }
    Column(Modifier.navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 16.dp, top = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = RoundedCornerShape(28.dp), color = cs.tertiaryContainer, contentColor = cs.onTertiaryContainer) {
            Row(Modifier.padding(18.dp), verticalAlignment = Alignment.Top) {
                Box(Modifier.size(48.dp).clip(RoundedCornerShape(16.dp)).background(cs.onTertiaryContainer.copy(.12f)), contentAlignment = Alignment.Center) {
                    Icon(Sym.VolunteerActivism, null, Modifier.size(24.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(stringResource(R.string.orbit_put_in_orbit_for_everyone), style = MaterialTheme.typography.titleMediumEmphasized)
                    Text(stringResource(R.string.orbit_share_body, o.name),
                        Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = cs.onTertiaryContainer.copy(.85f))
                }
            }
        }
        if (gaps.isNotEmpty()) Surface(shape = RoundedCornerShape(20.dp), color = cs.surfaceContainerHigh) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Sym.Info, null, Modifier.size(20.dp), tint = cs.primary); Spacer(Modifier.width(12.dp))
                Text(stringResource(R.string.orbit_still_needed, gaps.joinToString(", ")), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (liveShots.size < 3) Surface(shape = RoundedCornerShape(20.dp), color = cs.surfaceContainerHigh) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.orbit_screenshots_count, liveShots.size), style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    shotUrl, { shotUrl = it }, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(16.dp),
                    placeholder = { Text(stringResource(R.string.orbit_paste_public_shot_hint)) },
                    trailingIcon = { IconButton(::addShot, enabled = shotUrl.isNotBlank()) { Icon(Sym.AddPhotoAlternate, stringResource(R.string.community_add_screenshot)) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { allowNoShots = !allowNoShots; vm.haptic(H.SELECTION) }.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(allowNoShots, { allowNoShots = it; vm.haptic(H.SELECTION) })
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.orbit_no_shots_submit), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
            }
        }
        val ready = gaps.isEmpty() && (liveShots.size >= 3 || allowNoShots)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onBack, modifier = Modifier.weight(1f).heightIn(min = 56.dp), shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.xtra_back)) }
            Button({ vm.orbitPublish(draftEntry); close() }, modifier = Modifier.weight(1f).heightIn(min = 56.dp), enabled = ready && wait == null, shapes = ButtonDefaults.shapes()) {
                Text(wait ?: stringResource(R.string.common_share), maxLines = 1)
            }
        }
    }
}
// endregion

// region import, export and discover
/** Bring apps in from Obtainium (its export file, a JSON list, obtainium:// links or plain links), or take the whole Orbit out
 *  as an Obtainium export. [preset] arrives from an outside link and is shown ready to add. */
@Composable
private fun OrbitImportSheet(vm: MainViewModel, preset: List<OrbitApp>, onDismiss: () -> Unit) = OrionSheet(onDismiss) {
    val cs = MaterialTheme.colorScheme; val close = LocalSheetClose.current; val scope = rememberCoroutineScope(); val ctx = LocalContext.current
    val orbit = LocalD.current.orbit
    var text by remember { mutableStateOf("") }; var parsed by remember { mutableStateOf(preset) }; var off by remember { mutableStateOf(emptySet<String>()) }
    var importedAge by remember { mutableStateOf<Int?>(null) }
    val noAppsInFileMsg = stringResource(R.string.orbit_no_apps_found_in_file)
    val exportedMsg = stringResource(R.string.orbit_exported_in_obtainium_format)
    LaunchedEffect(text) { if (text.isNotBlank()) { delay(300); parsed = Orbit.parseImport(text, System.currentTimeMillis()); importedAge = Orbit.importMinAge(text) } }
    SheetTitle(stringResource(R.string.common_import), Sym.FileDownload, stringResource(R.string.orbit_from_obtainium_or_list))
    Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton({
                scope.launch {
                    val u = ResultHost.run(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")).second?.data ?: return@launch
                    val raw = withContext(Dispatchers.IO) { runCatching { ctx.contentResolver.openInputStream(u)!!.use { it.readBytes().decodeToString() } }.getOrNull() } ?: return@launch
                    text = ""; parsed = Orbit.parseImport(raw, System.currentTimeMillis()); importedAge = Orbit.importMinAge(raw); if (parsed.isEmpty()) vm.error(noAppsInFileMsg)
                }
            }, modifier = Modifier.weight(1f).heightIn(min = 52.dp), shapes = ButtonDefaults.shapes()) { Icon(Sym.FolderOpen, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.community_obtainium_export), maxLines = 1) }
            FilledTonalButton({ scope.launch { vm.tracker.saveFile(Orbit.export(orbit, vm.s.orbitMinAgeDays), "orion_orbit_${System.currentTimeMillis()}.json"); vm.toast(exportedMsg) } },
                modifier = Modifier.weight(1f).heightIn(min = 52.dp), enabled = orbit.isNotEmpty(), shapes = ButtonDefaults.shapes()) { Icon(Sym.FileUpload, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.common_export), maxLines = 1) }
        }
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 110.dp), shape = RoundedCornerShape(20.dp), label = { Text(stringResource(R.string.common_paste)) },
            placeholder = { Text(stringResource(R.string.orbit_import_placeholder)) }, maxLines = 8)
        if (parsed.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            parsed.forEachIndexed { i, o ->
                val already = orbit.any { Orbit.sameEntry(it, o) }; val on = !already && o.id !in off
                SegmentedListItem({ if (!already) off = if (o.id in off) off - o.id else off + o.id }, ListItemDefaults.segmentedShapes(i, parsed.size),
                    colors = ListItemDefaults.segmentedColors(containerColor = if (on) cs.secondaryContainer else cs.surfaceContainerHigh),
                    leadingContent = { Icon(sourceIcon(Orbit.sourceOf(o.url)), null) },
                    supportingContent = { Text(if (already) stringResource(R.string.orbit_already_in_orbit) else o.url.removePrefix("https://"), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingContent = { Checkbox(on, null, enabled = !already) }) { Text(o.name.ifBlank { Orbit.sourceOf(o.url).label }, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
    val pick = parsed.filter { it.id !in off && orbit.none { ex -> Orbit.sameEntry(ex, it) } }
    CtaButton(if (pick.isEmpty()) stringResource(R.string.common_add) else stringResource(R.string.orbit_add_count_to_orbit, pick.size), {
        importedAge?.let { days -> vm.set { it.copy(orbitMinAgeDays = days) } }
        vm.orbitImport(pick); close()
    }, Modifier.navigationBarsPadding().padding(16.dp), Sym.Orbit, enabled = pick.isNotEmpty())
}

/** The Obtainium apps directory, inside Orion: hundreds of ready configs, searchable, one tap to add. */
@Composable
private fun OrbitDiscoverSheet(vm: MainViewModel, onPick: (OrbitApp) -> Unit, onDismiss: () -> Unit) = OrionSheet(onDismiss) {
    val cs = MaterialTheme.colorScheme; val orbit = LocalD.current.orbit
    var q by remember { mutableStateOf("") }; var page by remember { mutableIntStateOf(1) }
    var debounced by remember { mutableStateOf("") }
    var list by remember { mutableStateOf<List<DirectoryApp>>(emptyList()) }; var more by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }; var failed by remember { mutableStateOf(false) }
    // The query waits, then one request runs. Clearing the list on a timer used to land after a finished search and wipe it.
    LaunchedEffect(q) { delay(if (q.isEmpty()) 0 else 400); page = 1; debounced = q }
    LaunchedEffect(debounced, page) {
        val query = debounced; val p = page
        loading = true; failed = false
        runCatching { withContext(Dispatchers.IO) { Orbit.directory(query, p, System.currentTimeMillis()) } }
            .onSuccess { (a, m) -> if (query == debounced && p == page) { list = if (p == 1) a else (list + a).distinctBy { it.configs.firstOrNull()?.id to it.name }; more = m } }
            .onFailure { if (query == debounced && p == page) failed = true }
        if (query == debounced && p == page) loading = false
    }
    val inOrbitMsg = stringResource(R.string.orbit_already_in_orbit)
    val valid = remember(list) { list.filter { it.configs.isNotEmpty() } }
    SheetTitle(stringResource(R.string.guide_discover), Sym.TravelExplore, stringResource(R.string.orbit_discover_subtitle))
    OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), singleLine = true, shape = RoundedCornerShape(28.dp),
        leadingIcon = { Icon(Sym.Search, null) }, placeholder = { Text(stringResource(R.string.orbit_search_apps)) })
    LazyColumn(
        Modifier.weight(1f, false).navigationBarsPadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        itemsIndexed(valid, key = { i, a -> "${a.configs.first().id}|$i" }) { i, a ->
            val cfg = a.configs.first(); val added = orbit.any { Orbit.sameEntry(it, cfg) }
            SegmentedListItem(
                { if (added) vm.toast(inOrbitMsg) else { vm.haptic(H.LIGHT); onPick(cfg) } },
                ListItemDefaults.segmentedShapes(i, valid.size),
                colors = ListItemDefaults.segmentedColors(containerColor = cs.surfaceContainerHigh),
                leadingContent = { RemoteIcon(a.icon, a.name, 48.dp) },
                supportingContent = { Text(a.about.ifBlank { a.author }, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                trailingContent = {
                    if (added) Icon(Sym.CheckCircle, stringResource(R.string.orbit_in_orbit), tint = cs.primary)
                    else FilledTonalIconButton({ vm.haptic(H.SUCCESS); vm.orbitImport(listOf(cfg)) }, shapes = IconButtonDefaults.shapes()) { Icon(Sym.Add, stringResource(R.string.orbit_add_name, a.name)) }
                },
            ) { Text(a.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        item("footer") {
            when {
                loading -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(44.dp)) }
                failed -> EmptyState(Sym.CloudOff, stringResource(R.string.orbit_directory_didnt_answer), stringResource(R.string.orbit_check_connection_try_again))
                valid.isEmpty() -> EmptyState(Sym.SearchOff, stringResource(R.string.orbit_no_configs_for, q), stringResource(R.string.orbit_paste_app_link_in_add))
                more -> Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) { FilledTonalButton({ if (!loading) page++ }, enabled = !loading, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.orbit_show_more)) } }
            }
        }
    }
}
// endregion
