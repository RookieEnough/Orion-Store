@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
package com.orion.store.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.WavyProgressIndicatorDefaults
import androidx.compose.material3.carousel.HorizontalCenteredHeroCarousel
import androidx.compose.material3.carousel.HorizontalMultiBrowseCarousel
import androidx.compose.material3.carousel.rememberCarouselState
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import com.orion.store.R
import com.orion.store.data.AppItem
import com.orion.store.data.MonthlyWrappedStats
import com.orion.store.data.PROFILE_BADGES
import com.orion.store.data.Settings
import com.orion.store.data.Xp
import com.orion.store.data.allUnlockedBadges
import com.orion.store.data.questChapter
import com.orion.store.data.yearMonthKey
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToLong

private const val WRAPPED_PAGE_COUNT = 8

private val TOP_CORNER_SHAPES = listOf(
    MaterialShapes.SoftBurst,
    MaterialShapes.Sunny,
    MaterialShapes.Cookie9Sided,
    MaterialShapes.Clover8Leaf,
    MaterialShapes.Flower,
    MaterialShapes.VerySunny,
    MaterialShapes.Cookie12Sided,
    MaterialShapes.SoftBurst,
)

private val BOTTOM_CORNER_SHAPES = listOf(
    MaterialShapes.Cookie12Sided,
    MaterialShapes.Clover4Leaf,
    MaterialShapes.Pill,
    MaterialShapes.Gem,
    MaterialShapes.Pentagon,
    MaterialShapes.Cookie7Sided,
    MaterialShapes.PuffyDiamond,
    MaterialShapes.Cookie9Sided,
)

internal fun formatWrappedMonth(monthKey: String, pattern: String = "MMMM yyyy"): String {
    val parts = monthKey.split('-')
    val y = parts.getOrNull(0)?.toIntOrNull() ?: return monthKey
    val m = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..12 } ?: return monthKey
    val c = Calendar.getInstance().apply { clear(); set(y, m - 1, 1) }
    return SimpleDateFormat(pattern, Locale.getDefault()).format(c.time)
}

/** Real Orion mark: the geometric triangle-circle-square logo centered inside an M3 Expressive 9-sided cookie. */
@Composable
fun OrionWrappedLogo(
    size: Dp,
    containerColor: Color,
    logoTint: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier.size(size).background(containerColor, MaterialShapes.Cookie9Sided.toShape()),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_splash_logo),
            contentDescription = null,
            modifier = Modifier.size(size * 0.96f),
            tint = logoTint,
        )
    }
}

@Composable
fun WrappedScreen(vm: MainViewModel, initialPage: Int = 0, initialShareOpen: Boolean = false) {
    val s = LocalS.current
    val d = LocalD.current
    val scale = LocalFontScale.current
    val activeMonth = vm.wrappedMonth ?: s.wrappedMonths().firstOrNull() ?: yearMonthKey(System.currentTimeMillis())
    val preview = vm.wrappedPreviewStats
    val stats = preview ?: (s.monthlyWrapped[activeMonth] ?: MonthlyWrappedStats(activeMonth))
    val allApps = remember(d.apps, d.importedApps, d.orbit, s.appStreams, s.orbitMinAgeDays, s.orbitIncludePre, s.installedVersions) { vm.allApps() }
    val months = remember(s.monthlyWrapped, activeMonth) { (s.wrappedMonths() + activeMonth).distinct().sortedDescending() }

    BackHandler { vm.closeWrapped() }

    MaterialExpressiveTheme(
        colorScheme = MaterialTheme.colorScheme,
        motionScheme = MaterialTheme.motionScheme,
        typography = remember(scale) { expressiveTypography(scale) },
    ) {
        WrappedContent(
            vm = vm,
            s = s,
            totalLibrarySize = d.appLibrary.size,
            stats = stats,
            availableMonths = months,
            isPreview = preview != null,
            allApps = allApps,
            initialPage = initialPage,
            initialShareOpen = initialShareOpen,
            onSelectMonth = { chosen ->
                vm.haptic(H.SELECTION)
                vm.wrappedPreviewStats = null
                vm.wrappedMonth = chosen
            },
            onClose = {
                vm.haptic(H.LIGHT)
                vm.closeWrapped()
            },
        )
    }
}

@Composable
internal fun WrappedContent(
    vm: MainViewModel,
    s: Settings,
    totalLibrarySize: Int,
    stats: MonthlyWrappedStats,
    availableMonths: List<String>,
    isPreview: Boolean,
    allApps: List<AppItem>,
    initialPage: Int = 0,
    initialShareOpen: Boolean = false,
    onSelectMonth: (String) -> Unit,
    onClose: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    val scope = rememberCoroutineScope()
    val pager = rememberPagerState(initialPage = initialPage.coerceIn(0, WRAPPED_PAGE_COUNT - 1)) { WRAPPED_PAGE_COUNT }
    PagerScrollSound(pager, vm)

    // Month only on screen: the year sat under the notch on notched phones and was the first thing clipped. The share card
    // keeps the year, where nothing clips it.
    val monthLabel = remember(stats.month) { formatWrappedMonth(stats.month, "MMMM") }
    val monthShort = remember(stats.month) { formatWrappedMonth(stats.month, "MMM") }
    var menuOpen by remember { mutableStateOf(false) }
    var shareOpen by remember(initialShareOpen) { mutableStateOf(initialShareOpen) }

    val downloadedApps = remember(stats.downloadedAppIds, allApps) {
        val byId = allApps.associateBy { it.id }
        stats.downloadedAppIds.mapNotNull { byId[it] }
    }
    val totalXp = Xp.total(s, totalLibrarySize)
    val totalLvl = Xp.level(totalXp)
    val shareSummary = stringResource(
        R.string.wrapped_share_text,
        monthLabel,
        stats.xpEarned.toInt(),
        stats.adsWatched,
        stats.appsDownloaded,
        stats.appsSubmitted,
        stats.appChangesSubmitted,
        stats.unlockedBadges.size,
    )

    Box(Modifier.fillMaxSize().background(cs.surface)) {
        MaintenanceWrappedBackdrop(page = pager.currentPage, calm = s.calm)

        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            // Top bar: vibrant M3 month selector pill + Expressive Close button
            Row(
                Modifier.readableWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box {
                    Surface(
                        shape = CircleShape,
                        color = cs.primaryContainer,
                        contentColor = cs.onPrimaryContainer,
                        modifier = Modifier.clip(CircleShape).clickable(enabled = !isPreview && availableMonths.size > 1) { menuOpen = true },
                    ) {
                        Row(
                            Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_splash_logo), null, Modifier.size(22.dp), tint = cs.onPrimaryContainer)
                            Text(monthLabel, style = ty.labelLargeEmphasized, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (isPreview) {
                                Surface(shape = CircleShape, color = cs.tertiary, contentColor = cs.onTertiary) {
                                    Text(
                                        stringResource(R.string.wrapped_dev_preview),
                                        Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                        style = ty.labelSmall,
                                    )
                                }
                            } else if (availableMonths.size > 1) {
                                Icon(Sym.ArrowDropDown, stringResource(R.string.wrapped_select_month), Modifier.size(18.dp))
                            }
                        }
                    }
                    DropdownMenu(menuOpen, { menuOpen = false }) {
                        availableMonths.forEach { m ->
                            DropdownMenuItem(
                                text = { Text(formatWrappedMonth(m), fontWeight = if (m == stats.month) FontWeight.Bold else FontWeight.Medium) },
                                onClick = { menuOpen = false; onSelectMonth(m) },
                                trailingIcon = if (m == stats.month) ({ Icon(Sym.Check, null, tint = cs.primary) }) else null,
                            )
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                FilledTonalIconButton(onClick = onClose, modifier = Modifier.size(48.dp), shapes = IconButtonDefaults.shapes()) {
                    Icon(Sym.Close, stringResource(R.string.wrapped_close))
                }
            }

            // Segmented interactive chapter indicator strip
            Row(
                Modifier.readableWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(WRAPPED_PAGE_COUNT) { idx ->
                    val current = idx == pager.currentPage
                    val passed = idx < pager.currentPage
                    val pillColor by animateColorAsState(
                        when {
                            current -> cs.primary
                            passed -> cs.tertiary.copy(alpha = 0.72f)
                            else -> cs.surfaceContainerHighest
                        },
                        MaterialTheme.motionScheme.fastEffectsSpec(),
                        label = "seg-$idx",
                    )
                    Box(
                        Modifier
                            .weight(if (current) 1.8f else 1f)
                            .height(6.dp)
                            .clip(CircleShape)
                            .background(pillColor)
                            .clickable {
                                vm.haptic(H.SELECTION)
                                scope.launch { pager.animateScrollToPage(idx) }
                            },
                    )
                }
            }

            // Main story pager: every single slide features distinct M3 Expressive geometry, components, & popping color pairings
            HorizontalPager(
                state = pager,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) { page ->
                val active = pager.currentPage == page
                when (page) {
                    0 -> CoverSlide(monthLabel = monthLabel, s = s, totalLvl = totalLvl, onPulse = { vm.haptic(H.LIGHT) })
                    1 -> XpRadialSlide(s = s, stats = stats, totalXp = totalXp, totalLvl = totalLvl, active = active, onPulse = { vm.haptic(H.LIGHT) })
                    2 -> AdsPetalSlide(s = s, stats = stats, active = active, onPulse = { vm.haptic(H.LIGHT) })
                    3 -> DownloadsCarouselSlide(
                        stats = stats,
                        downloadedApps = downloadedApps,
                        active = active,
                        calm = s.calm,
                        onOpenApp = { app ->
                            vm.haptic(H.SELECTION)
                            vm.closeWrapped()
                            vm.selectApp(app)
                        },
                    )
                    4 -> SubmittedBurstSlide(stats = stats, active = active, calm = s.calm, onPulse = { vm.haptic(H.LIGHT) })
                    5 -> ChangesGemSlide(stats = stats, active = active, calm = s.calm, onPulse = { vm.haptic(H.LIGHT) })
                    6 -> BadgesHeroCarouselSlide(
                        s = s,
                        stats = stats,
                        active = active,
                        onOpenBadge = { id ->
                            vm.haptic(H.SELECTION)
                            val idx = PROFILE_BADGES.indexOf(id).takeIf { it >= 0 }
                            vm.closeWrapped()
                            vm.profileClick("badges", idx)
                        },
                    )
                    else -> FinaleConstellationSlide(monthLabel = monthLabel, monthShort = monthShort, stats = stats, active = active, calm = s.calm)
                }
            }

            // Bottom M3 Expressive HorizontalFloatingToolbar + VibrantFloatingActionButton
            val nextContentDesc = when (pager.currentPage) {
                0 -> stringResource(R.string.wrapped_open_recap)
                WRAPPED_PAGE_COUNT - 2 -> stringResource(R.string.wrapped_final_recap)
                WRAPPED_PAGE_COUNT - 1 -> stringResource(R.string.wrapped_done)
                else -> stringResource(R.string.wrapped_next)
            }
            Box(
                Modifier.readableWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                val toolbarColors = FloatingToolbarDefaults.vibrantFloatingToolbarColors()
                val toolbarTextColors = ButtonDefaults.textButtonColors(contentColor = toolbarColors.toolbarContentColor)
                HorizontalFloatingToolbar(
                    expanded = true,
                    colors = toolbarColors,
                    floatingActionButton = {
                        FloatingToolbarDefaults.VibrantFloatingActionButton(
                            onClick = {
                                if (pager.currentPage >= WRAPPED_PAGE_COUNT - 1) {
                                    onClose()
                                } else {
                                    vm.haptic(H.MEDIUM)
                                    scope.launch { pager.animateScrollToPage(pager.currentPage + 1) }
                                }
                            },
                            modifier = Modifier.semantics { contentDescription = nextContentDesc },
                            containerColor = toolbarColors.fabContainerColor,
                            contentColor = toolbarColors.fabContentColor,
                        ) {
                            Icon(
                                if (pager.currentPage >= WRAPPED_PAGE_COUNT - 1) Sym.Check else Sym.ArrowForward,
                                contentDescription = nextContentDesc,
                            )
                        }
                    },
                ) {
                    if (pager.currentPage > 0) {
                        IconButton(
                            onClick = {
                                vm.haptic(H.LIGHT)
                                scope.launch { pager.animateScrollToPage((pager.currentPage - 1).coerceAtLeast(0)) }
                            },
                        ) {
                            Icon(Sym.ChevronLeft, stringResource(R.string.wrapped_previous), tint = toolbarColors.toolbarContentColor)
                        }
                    }

                    when (pager.currentPage) {
                        0 -> {
                            TextButton(
                                onClick = {
                                    vm.haptic(H.MEDIUM)
                                    scope.launch { pager.animateScrollToPage(1) }
                                },
                                colors = toolbarTextColors,
                            ) {
                                Text(stringResource(R.string.wrapped_open_recap), style = ty.labelLargeEmphasized, maxLines = 1)
                            }
                            Box(Modifier.width(1.dp).height(18.dp).background(toolbarColors.toolbarContentColor.copy(alpha = 0.24f)))
                            TextButton(
                                onClick = {
                                    vm.haptic(H.SELECTION)
                                    scope.launch { pager.animateScrollToPage(WRAPPED_PAGE_COUNT - 1) }
                                },
                                colors = toolbarTextColors,
                            ) {
                                Text(stringResource(R.string.wrapped_summary_short), style = ty.labelLargeEmphasized, maxLines = 1)
                            }
                        }
                        in 1..(WRAPPED_PAGE_COUNT - 2) -> {
                            TextButton(
                                onClick = {
                                    vm.haptic(H.SELECTION)
                                    scope.launch { pager.animateScrollToPage(WRAPPED_PAGE_COUNT - 1) }
                                },
                                colors = toolbarTextColors,
                            ) {
                                Text(
                                    stringResource(R.string.wrapped_jump_summary),
                                    style = ty.labelLargeEmphasized,
                                    maxLines = 1,
                                    autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = ty.labelLargeEmphasized.fontSize),
                                )
                            }
                            Surface(
                                shape = CircleShape,
                                color = toolbarColors.toolbarContentColor.copy(alpha = 0.16f),
                                contentColor = toolbarColors.toolbarContentColor,
                            ) {
                                Text(
                                    stringResource(R.string.wrapped_page_progress, pager.currentPage + 1, WRAPPED_PAGE_COUNT),
                                    Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    style = ty.labelMedium,
                                    maxLines = 1,
                                )
                            }
                        }
                        else -> {
                            TextButton(
                                onClick = {
                                    vm.haptic(H.SELECTION)
                                    shareOpen = true
                                },
                                colors = toolbarTextColors,
                            ) {
                                Icon(Sym.Share, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.wrapped_share), style = ty.labelLargeEmphasized, maxLines = 1)
                            }
                            Box(Modifier.width(1.dp).height(18.dp).background(toolbarColors.toolbarContentColor.copy(alpha = 0.24f)))
                            TextButton(onClick = onClose, colors = toolbarTextColors) {
                                Text(stringResource(R.string.wrapped_done), style = ty.labelLargeEmphasized, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = shareOpen,
            enter = slideInVertically { it / 4 } + fadeIn(),
            exit = slideOutVertically { it / 4 } + fadeOut(),
        ) {
            WrappedShareStudioOverlay(
                vm = vm,
                s = s,
                totalLibrarySize = totalLibrarySize,
                stats = stats,
                shareText = shareSummary,
                onDismiss = { shareOpen = false },
            )
        }
    }
}

@Composable
private fun rememberCountProgress(active: Boolean, target: Long, calm: Boolean, replayKey: Int = 0): Float {
    val anim = remember(target, calm) { Animatable(if (calm) 1f else 0f) }
    LaunchedEffect(active, target, calm, replayKey) {
        if (calm) {
            anim.snapTo(1f)
        } else if (active) {
            anim.snapTo(0f)
            anim.animateTo(1f, tween(durationMillis = 1050, easing = FastOutSlowInEasing))
        }
    }
    return anim.value
}

@Composable
private fun Modifier.wrappedHeroMotion(
    active: Boolean,
    calm: Boolean,
    spinDegrees: Float = -6f,
    onTap: (() -> Unit)? = null,
): Modifier {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val enterScale by animateFloatAsState(
        targetValue = if (calm || active) 1f else 0.86f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "hero-enter-scale",
    )
    val pressScale by animateFloatAsState(
        targetValue = if (!calm && pressed) 0.92f else 1f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "hero-press-scale",
    )
    val rot by animateFloatAsState(
        targetValue = if (calm || active) 0f else spinDegrees,
        animationSpec = MaterialTheme.motionScheme.slowSpatialSpec(),
        label = "hero-enter-rot",
    )
    val layered = graphicsLayer {
        val totalScale = enterScale * pressScale
        scaleX = totalScale
        scaleY = totalScale
        rotationZ = rot
    }
    return if (onTap != null) layered.clickable(src, indication = null, onClick = onTap) else layered
}

@Composable
private fun CountingDisplayNumber(
    target: Long,
    active: Boolean,
    calm: Boolean,
    color: Color,
    style: TextStyle,
    minFontSizeSp: Float = 30f,
    maxFontSizeSp: Float = 68f,
    replayKey: Int = 0,
    modifier: Modifier = Modifier,
) {
    val progress = rememberCountProgress(active, target, calm, replayKey)
    val nf = remember { NumberFormat.getIntegerInstance(Locale.getDefault()) }
    val scale = LocalFontScale.current
    val pop by animateFloatAsState(
        targetValue = if (calm || progress >= 0.98f || !active) 1f else 0.90f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "num-pop",
    )
    val valueNow = (target.toDouble() * progress).roundToLong().coerceIn(0L, target)
    val maxSp = (maxFontSizeSp * scale).coerceAtLeast(minFontSizeSp + 4f).sp

    Text(
        text = nf.format(valueNow),
        style = style.copy(
            fontSize = maxSp,
            lineHeight = (maxSp.value * 1.04f).sp,
            fontFeatureSettings = "tnum",
        ),
        color = color,
        maxLines = 1,
        autoSize = TextAutoSize.StepBased(minFontSize = minFontSizeSp.sp, maxFontSize = maxSp),
        modifier = modifier.graphicsLayer {
            scaleX = pop
            scaleY = pop
        },
    )
}

@Composable
private fun MaintenanceWrappedBackdrop(page: Int, calm: Boolean) {
    val cs = MaterialTheme.colorScheme
    val inf = rememberInfiniteTransition(label = "wrapped-bg")
    val spin by inf.animateFloat(
        initialValue = 0f,
        targetValue = if (calm) 0f else 360f,
        animationSpec = infiniteRepeatable(tween(54_000, easing = LinearEasing)),
        label = "spin",
    )
    val pulse by inf.animateFloat(
        initialValue = 0.95f,
        targetValue = if (calm) 0.95f else 1.06f,
        animationSpec = infiniteRepeatable(tween(4_800, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "pulse",
    )

    val topTarget = when (page % 3) {
        0 -> cs.primaryContainer
        1 -> cs.tertiaryContainer
        else -> cs.secondaryContainer
    }.copy(alpha = 0.62f)

    val bottomTarget = when (page % 3) {
        0 -> cs.tertiaryContainer
        1 -> cs.secondaryContainer
        else -> cs.primaryContainer
    }.copy(alpha = 0.56f)

    val topTint by animateColorAsState(topTarget, MaterialTheme.motionScheme.slowEffectsSpec(), label = "topTint")
    val bottomTint by animateColorAsState(bottomTarget, MaterialTheme.motionScheme.slowEffectsSpec(), label = "bottomTint")

    Box(Modifier.fillMaxSize()) {
        MorphCornerShape(
            shapes = TOP_CORNER_SHAPES,
            index = page,
            color = topTint,
            rotation = spin,
            scale = 1f,
            calm = calm,
            modifier = Modifier.align(Alignment.TopStart).offset((-90).dp, (-70).dp).size(300.dp),
        )
        MorphCornerShape(
            shapes = BOTTOM_CORNER_SHAPES,
            index = page,
            color = bottomTint,
            rotation = -spin,
            scale = if (calm) 1f else pulse,
            calm = calm,
            modifier = Modifier.align(Alignment.BottomEnd).offset(100.dp, 80.dp).size(340.dp),
        )
    }
}

@Composable
private fun MorphCornerShape(
    shapes: List<RoundedPolygon>,
    index: Int,
    color: Color,
    rotation: Float,
    scale: Float,
    calm: Boolean,
    modifier: Modifier = Modifier,
) {
    val safeIndex = index.coerceIn(0, shapes.lastIndex)
    var from by remember { mutableIntStateOf(safeIndex) }
    var to by remember { mutableIntStateOf(safeIndex) }
    val prog = remember { Animatable(1f) }
    val spec = MaterialTheme.motionScheme.slowSpatialSpec<Float>()

    LaunchedEffect(safeIndex, calm) {
        if (safeIndex != to) {
            from = to
            to = safeIndex
            if (calm) prog.snapTo(1f) else {
                prog.snapTo(0f)
                prog.animateTo(1f, spec)
            }
        }
    }

    val morph = remember(from, to) { Morph(shapes[from], shapes[to]) }
    Box(
        modifier
            .graphicsLayer {
                rotationZ = rotation
                scaleX = scale
                scaleY = scale
            }
            .background(color, MorphShape(morph, prog.value)),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CoverSlide(monthLabel: String, s: Settings, totalLvl: Int, onPulse: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    val name = s.userProfile?.name?.takeIf { it.isNotBlank() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 28.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(Modifier.widthIn(max = 460.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            OrionWrappedLogo(
                size = 152.dp,
                containerColor = cs.primary,
                logoTint = cs.onPrimary,
                modifier = Modifier.wrappedHeroMotion(active = true, calm = s.calm, onTap = onPulse),
            )

            Spacer(Modifier.height(22.dp))
            Surface(shape = CircleShape, color = cs.tertiaryContainer, contentColor = cs.onTertiaryContainer) {
                Text(
                    monthLabel.uppercase(Locale.getDefault()),
                    Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                    style = ty.labelLargeEmphasized,
                    letterSpacing = 1.2.sp,
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                stringResource(R.string.wrapped_title),
                style = ty.displayMediumEmphasized.copy(fontSize = 52.sp, lineHeight = 56.sp),
                textAlign = TextAlign.Center,
                color = cs.onSurface,
            )
            if (name != null) {
                Spacer(Modifier.height(10.dp))
                Surface(shape = CircleShape, color = cs.secondaryContainer, contentColor = cs.onSecondaryContainer) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Sym.Verified, null, Modifier.size(16.dp))
                        Text(stringResource(R.string.wrapped_pilot_level, name, totalLvl), style = ty.labelLargeEmphasized)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(R.string.wrapped_cover_subtitle),
                style = ty.bodyLarge,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AssistChip(
                    onClick = {},
                    label = { Text(stringResource(R.string.wrapped_cover_chip_chapters)) },
                    leadingIcon = { Icon(Sym.QueryStats, null, Modifier.size(AssistChipDefaults.IconSize), tint = cs.primary) },
                    shape = CircleShape,
                )
                AssistChip(
                    onClick = {},
                    label = { Text(stringResource(R.string.wrapped_cover_chip_device)) },
                    leadingIcon = { Icon(Sym.VerifiedUser, null, Modifier.size(AssistChipDefaults.IconSize), tint = cs.tertiary) },
                    shape = CircleShape,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun XpRadialSlide(s: Settings, stats: MonthlyWrappedStats, totalXp: Long, totalLvl: Int, active: Boolean, onPulse: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    val density = LocalDensity.current
    val lvlStart = Xp.start(totalLvl)
    val lvlNext = Xp.step(totalLvl).coerceAtLeast(1L)
    val lvlFill = ((totalXp - lvlStart).coerceAtLeast(0L).toFloat() / lvlNext.toFloat()).coerceIn(0f, 1f)
    val remaining = (lvlNext - (totalXp - lvlStart)).coerceAtLeast(0L)
    var replayKey by remember { mutableIntStateOf(0) }
    val countProgress = rememberCountProgress(active, maxOf(1L, stats.xpEarned), s.calm, replayKey)
    val strokePx = with(density) { 10.dp.toPx() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(Modifier.widthIn(max = 460.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(shape = CircleShape, color = cs.primaryContainer, contentColor = cs.onPrimaryContainer) {
                Text(stringResource(R.string.wrapped_step_xp), Modifier.padding(horizontal = 14.dp, vertical = 5.dp), style = ty.labelLargeEmphasized, letterSpacing = 1.sp)
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.wrapped_label_xp), style = ty.headlineMediumEmphasized, textAlign = TextAlign.Center)
            Spacer(Modifier.height(22.dp))

            // Radial M3 Expressive Wavy Circular Gauge framing a Sunny core — ZERO square box!
            Box(
                Modifier
                    .size(248.dp)
                    .wrappedHeroMotion(active = active, calm = s.calm, spinDegrees = -10f) {
                        onPulse()
                        replayKey++
                    },
                contentAlignment = Alignment.Center,
            ) {
                CircularWavyProgressIndicator(
                    progress = { (lvlFill * countProgress).coerceIn(0.08f, 1f) },
                    modifier = Modifier.fillMaxSize(),
                    color = cs.primary,
                    trackColor = cs.primaryContainer,
                    stroke = Stroke(width = strokePx, cap = StrokeCap.Round),
                    trackStroke = Stroke(width = strokePx, cap = StrokeCap.Round),
                    wavelength = 28.dp,
                )
                Box(
                    Modifier.size(186.dp).background(cs.primaryContainer, MaterialShapes.Sunny.toShape()),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        CountingDisplayNumber(
                            target = stats.xpEarned,
                            active = active,
                            calm = s.calm,
                            color = cs.onPrimaryContainer,
                            style = ty.displayLargeEmphasized,
                            minFontSizeSp = 28f,
                            maxFontSizeSp = 60f,
                            replayKey = replayKey,
                        )
                        Spacer(Modifier.height(4.dp))
                        Surface(shape = CircleShape, color = cs.primary, contentColor = cs.onPrimary) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Icon(Sym.BoltFilled, null, Modifier.size(14.dp))
                                Text(stringResource(R.string.wrapped_unit_xp), style = ty.labelLargeEmphasized)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(shape = CircleShape, color = cs.tertiaryContainer, contentColor = cs.onTertiaryContainer) {
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Sym.MilitaryTech, null, Modifier.size(16.dp))
                        Text(stringResource(R.string.wrapped_pilot_level, Xp.title(totalLvl), totalLvl), style = ty.labelLargeEmphasized)
                    }
                }
                Surface(shape = CircleShape, color = cs.secondaryContainer, contentColor = cs.onSecondaryContainer) {
                    Text(stringResource(R.string.wrapped_xp_next_level, remaining.toInt(), totalLvl + 1), Modifier.padding(horizontal = 14.dp, vertical = 8.dp), style = ty.labelLargeEmphasized)
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(
                when {
                    stats.xpEarned >= 1000 -> stringResource(R.string.wrapped_caption_xp_high)
                    stats.xpEarned > 0 -> stringResource(R.string.wrapped_caption_xp_active)
                    else -> stringResource(R.string.wrapped_caption_xp_empty)
                },
                style = ty.bodyLarge,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AdsPetalSlide(s: Settings, stats: MonthlyWrappedStats, active: Boolean, onPulse: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    var replayKey by remember { mutableIntStateOf(0) }
    val sweep = rememberCountProgress(active, maxOf(1L, stats.adsWatched.toLong()), s.calm, replayKey)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(Modifier.widthIn(max = 460.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(shape = CircleShape, color = cs.tertiaryContainer, contentColor = cs.onTertiaryContainer) {
                Text(stringResource(R.string.wrapped_step_ads), Modifier.padding(horizontal = 14.dp, vertical = 5.dp), style = ty.labelLargeEmphasized, letterSpacing = 1.sp)
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.wrapped_label_ads), style = ty.headlineMediumEmphasized, textAlign = TextAlign.Center)
            Spacer(Modifier.height(22.dp))

            // Tilted Cookie9Sided petal halo with popping Play Orb overlap — ZERO square box!
            Box(
                Modifier
                    .size(246.dp)
                    .wrappedHeroMotion(active = active, calm = s.calm, spinDegrees = 8f) {
                        onPulse()
                        replayKey++
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(230.dp)
                        .graphicsLayer { rotationZ = -6f }
                        .background(cs.tertiaryContainer, MaterialShapes.Cookie9Sided.toShape()),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(Modifier.graphicsLayer { rotationZ = 6f }.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        CountingDisplayNumber(
                            target = stats.adsWatched.toLong(),
                            active = active,
                            calm = s.calm,
                            color = cs.onTertiaryContainer,
                            style = ty.displayLargeEmphasized,
                            minFontSizeSp = 34f,
                            maxFontSizeSp = 74f,
                            replayKey = replayKey,
                        )
                        Text(
                            stringResource(R.string.wrapped_missions_unit),
                            style = ty.titleMedium,
                            color = cs.onTertiaryContainer.copy(alpha = 0.85f),
                        )
                    }
                }
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset((-6).dp, 8.dp)
                        .size(62.dp)
                        .background(cs.primary, MaterialShapes.Clover4Leaf.toShape()),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Sym.PlayCircle, null, Modifier.size(30.dp), tint = cs.onPrimary)
                }
            }

            Spacer(Modifier.height(22.dp))
            val questFraction = ((stats.adsWatched.coerceAtLeast(1).toFloat() / 25f).coerceIn(0.15f, 1f) * sweep)
            LinearWavyProgressIndicator(
                progress = { questFraction },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                color = cs.tertiary,
                trackColor = cs.tertiaryContainer,
            )
            Spacer(Modifier.height(16.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(shape = CircleShape, color = cs.primaryContainer, contentColor = cs.onPrimaryContainer) {
                    Text(stringResource(R.string.wrapped_plus_xp_badge, stats.adsWatched * Xp.AD), Modifier.padding(horizontal = 14.dp, vertical = 8.dp), style = ty.labelLargeEmphasized)
                }
                Surface(shape = CircleShape, color = cs.secondaryContainer, contentColor = cs.onSecondaryContainer) {
                    Text(stringResource(R.string.wrapped_chapter_badge, questChapter(s.adWatchCount)), Modifier.padding(horizontal = 14.dp, vertical = 8.dp), style = ty.labelLargeEmphasized)
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(
                if (stats.adsWatched > 0) stringResource(R.string.wrapped_caption_ads_active) else stringResource(R.string.wrapped_caption_ads_empty),
                style = ty.bodyLarge,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun DownloadsCarouselSlide(
    stats: MonthlyWrappedStats,
    downloadedApps: List<AppItem>,
    active: Boolean,
    calm: Boolean,
    onOpenApp: (AppItem) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    var replayKey by remember { mutableIntStateOf(0) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // Editorial asymmetric Clover8Leaf + headline lockup
        Row(
            Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Box(
                Modifier
                    .size(146.dp)
                    .wrappedHeroMotion(active = active, calm = calm, spinDegrees = -8f) { replayKey++ }
                    .background(cs.primary, MaterialShapes.Clover8Leaf.toShape()),
                contentAlignment = Alignment.Center,
            ) {
                CountingDisplayNumber(
                    target = stats.appsDownloaded.toLong(),
                    active = active,
                    calm = calm,
                    color = cs.onPrimary,
                    style = ty.displayLargeEmphasized,
                    minFontSizeSp = 30f,
                    maxFontSizeSp = 58f,
                    replayKey = replayKey,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Surface(shape = CircleShape, color = cs.secondaryContainer, contentColor = cs.onSecondaryContainer) {
                    Text(stringResource(R.string.wrapped_step_downloads), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = ty.labelMedium, letterSpacing = 1.sp)
                }
                Text(stringResource(R.string.wrapped_label_downloads), style = ty.headlineSmallEmphasized, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    if (stats.appsDownloaded > 0) stringResource(R.string.wrapped_caption_downloads_active) else stringResource(R.string.wrapped_caption_downloads_empty),
                    style = ty.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(26.dp))

        // Real M3 Expressive HorizontalMultiBrowseCarousel for downloaded apps!
        if (downloadedApps.size >= 2) {
            val carouselState = rememberCarouselState { downloadedApps.size }
            HorizontalMultiBrowseCarousel(
                state = carouselState,
                preferredItemWidth = 172.dp,
                itemSpacing = 10.dp,
                contentPadding = PaddingValues(horizontal = 24.dp),
                modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth().height(198.dp),
            ) { idx ->
                val app = downloadedApps[idx]
                val (bg, fg) = when (idx % 3) {
                    0 -> cs.primaryContainer to cs.onPrimaryContainer
                    1 -> cs.tertiaryContainer to cs.onTertiaryContainer
                    else -> cs.secondaryContainer to cs.onSecondaryContainer
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .maskClip(RoundedCornerShape(30.dp))
                        .background(bg)
                        .clickable { onOpenApp(app) }
                        .padding(16.dp),
                ) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                            AppIcon(app, 58.dp, Modifier.clip(RoundedCornerShape(18.dp)))
                            Box(Modifier.size(32.dp).background(fg.copy(alpha = 0.14f), MaterialShapes.Cookie4Sided.toShape()), contentAlignment = Alignment.Center) {
                                Icon(Sym.DownloadDone, null, Modifier.size(16.dp), tint = fg)
                            }
                        }
                        Column(
                            Modifier.graphicsLayer {
                                val span = (carouselItemDrawInfo.maxSize - carouselItemDrawInfo.minSize).coerceAtLeast(1f)
                                val t = ((carouselItemDrawInfo.size - carouselItemDrawInfo.minSize) / span).coerceIn(0f, 1f)
                                alpha = t
                            },
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(app.name, style = ty.titleMedium, fontWeight = FontWeight.Bold, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(app.category.ifBlank { app.platform }, style = ty.labelSmall, color = fg.copy(alpha = 0.78f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        } else if (downloadedApps.size == 1) {
            val app = downloadedApps.first()
            Surface(
                onClick = { onOpenApp(app) },
                shape = CircleShape,
                color = cs.tertiaryContainer,
                contentColor = cs.onTertiaryContainer,
                modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth().padding(horizontal = 24.dp),
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    AppIcon(app, 52.dp, Modifier.clip(CircleShape))
                    Column(Modifier.weight(1f)) {
                        Text(app.name, style = ty.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(app.category.ifBlank { app.platform }, style = ty.bodySmall, color = cs.onTertiaryContainer.copy(alpha = 0.8f))
                    }
                    Icon(Sym.DownloadDone, null)
                }
            }
        } else {
            // Sculpted M3 shape trio when 0 apps downloaded
            Row(Modifier.padding(horizontal = 24.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf(
                    Triple(MaterialShapes.Pill, Sym.Android, cs.primaryContainer to cs.onPrimaryContainer),
                    Triple(MaterialShapes.Diamond, Sym.Computer, cs.tertiaryContainer to cs.onTertiaryContainer),
                    Triple(MaterialShapes.Arch, Sym.Tv, cs.secondaryContainer to cs.onSecondaryContainer),
                ).forEach { (shape, icon, colors) ->
                    Box(Modifier.size(72.dp).background(colors.first, shape.toShape()), contentAlignment = Alignment.Center) {
                        Icon(icon, null, Modifier.size(28.dp), tint = colors.second)
                    }
                }
            }
        }
    }
}

@Composable
private fun SubmittedBurstSlide(stats: MonthlyWrappedStats, active: Boolean, calm: Boolean, onPulse: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    var replayKey by remember { mutableIntStateOf(0) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(Modifier.widthIn(max = 460.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(shape = CircleShape, color = cs.primaryContainer, contentColor = cs.onPrimaryContainer) {
                Text(stringResource(R.string.wrapped_step_submitted), Modifier.padding(horizontal = 14.dp, vertical = 5.dp), style = ty.labelLargeEmphasized, letterSpacing = 1.sp)
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.wrapped_label_submitted), style = ty.headlineMediumEmphasized, textAlign = TextAlign.Center)
            Spacer(Modifier.height(20.dp))

            // High-energy Burst starburst with Flower seal + Pill XP tag overlapping asymmetrically
            Box(
                Modifier
                    .size(246.dp)
                    .wrappedHeroMotion(active = active, calm = calm, spinDegrees = -10f) {
                        onPulse()
                        replayKey++
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(224.dp).background(cs.primary, MaterialShapes.VerySunny.toShape()),
                    contentAlignment = Alignment.Center,
                ) {
                    CountingDisplayNumber(
                        target = stats.appsSubmitted.toLong(),
                        active = active,
                        calm = calm,
                        color = cs.onPrimary,
                        style = ty.displayLargeEmphasized,
                        minFontSizeSp = 34f,
                        maxFontSizeSp = 74f,
                        replayKey = replayKey,
                    )
                }
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .offset(6.dp, (-6).dp)
                        .size(72.dp)
                        .background(cs.tertiaryContainer, MaterialShapes.Flower.toShape()),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Sym.Publish, null, Modifier.size(30.dp), tint = cs.onTertiaryContainer)
                }
                if (stats.appsSubmitted > 0) {
                    Surface(
                        shape = CircleShape,
                        color = cs.secondaryContainer,
                        contentColor = cs.onSecondaryContainer,
                        modifier = Modifier.align(Alignment.TopEnd).offset((-4).dp, 14.dp),
                    ) {
                        Text(
                            stringResource(R.string.wrapped_plus_xp_badge, stats.appsSubmitted * Xp.SUBMISSION),
                            Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            style = ty.labelLargeEmphasized,
                        )
                    }
                }
            }

            Spacer(Modifier.height(22.dp))
            // Capsule Pill callout banner (no rectangle!) with ContainedLoadingIndicator accent
            Surface(shape = CircleShape, color = cs.secondaryContainer, contentColor = cs.onSecondaryContainer, modifier = Modifier.fillMaxWidth()) {
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (!calm) {
                        ContainedLoadingIndicator(
                            modifier = Modifier.size(38.dp),
                            containerColor = cs.primary,
                            indicatorColor = cs.onPrimary,
                        )
                    } else {
                        Box(Modifier.size(38.dp).background(cs.primary, MaterialShapes.SoftBurst.toShape()), contentAlignment = Alignment.Center) {
                            Icon(Sym.RocketLaunch, null, Modifier.size(18.dp), tint = cs.onPrimary)
                        }
                    }
                    Text(
                        if (stats.appsSubmitted > 0) stringResource(R.string.wrapped_caption_submitted_active) else stringResource(R.string.wrapped_caption_submitted_empty),
                        style = ty.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ChangesGemSlide(stats: MonthlyWrappedStats, active: Boolean, calm: Boolean, onPulse: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    var replayKey by remember { mutableIntStateOf(0) }
    val sweep = rememberCountProgress(active, maxOf(1L, stats.appChangesSubmitted.toLong()), calm, replayKey)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(Modifier.widthIn(max = 460.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(shape = CircleShape, color = cs.tertiaryContainer, contentColor = cs.onTertiaryContainer) {
                Text(stringResource(R.string.wrapped_step_changes), Modifier.padding(horizontal = 14.dp, vertical = 5.dp), style = ty.labelLargeEmphasized, letterSpacing = 1.sp)
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.wrapped_label_changes), style = ty.headlineMediumEmphasized, textAlign = TextAlign.Center)
            Spacer(Modifier.height(20.dp))

            // Interlocking Gem jewel + Clover4Leaf seal — pure M3 sculptural geometry!
            Box(
                Modifier
                    .size(236.dp)
                    .wrappedHeroMotion(active = active, calm = calm, spinDegrees = 8f) {
                        onPulse()
                        replayKey++
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(220.dp).background(cs.tertiaryContainer, MaterialShapes.Gem.toShape()),
                    contentAlignment = Alignment.Center,
                ) {
                    CountingDisplayNumber(
                        target = stats.appChangesSubmitted.toLong(),
                        active = active,
                        calm = calm,
                        color = cs.onTertiaryContainer,
                        style = ty.displayLargeEmphasized,
                        minFontSizeSp = 34f,
                        maxFontSizeSp = 74f,
                        replayKey = replayKey,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .offset((-6).dp, (-6).dp)
                        .size(76.dp)
                        .background(cs.primary, MaterialShapes.Clover4Leaf.toShape()),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Sym.EditNote, null, Modifier.size(32.dp), tint = cs.onPrimary)
                }
            }

            Spacer(Modifier.height(22.dp))
            LinearWavyProgressIndicator(
                progress = { sweep },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                color = cs.primary,
                trackColor = cs.primaryContainer,
                amplitude = { if (stats.appChangesSubmitted > 0) 0.9f else 0f },
            )
            Spacer(Modifier.height(14.dp))
            if (stats.appChangesSubmitted > 0) {
                Surface(shape = CircleShape, color = cs.primaryContainer, contentColor = cs.onPrimaryContainer) {
                    Text(stringResource(R.string.wrapped_changes_xp, stats.appChangesSubmitted * Xp.SUBMISSION), Modifier.padding(horizontal = 16.dp, vertical = 7.dp), style = ty.labelLargeEmphasized)
                }
                Spacer(Modifier.height(12.dp))
            }
            Text(
                if (stats.appChangesSubmitted > 0) stringResource(R.string.wrapped_caption_changes_active) else stringResource(R.string.wrapped_caption_changes_empty),
                style = ty.bodyLarge,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun BadgesHeroCarouselSlide(
    s: Settings,
    stats: MonthlyWrappedStats,
    active: Boolean,
    onOpenBadge: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    val unlockedTotal = remember(s) { allUnlockedBadges(s).size }
    var replayKey by remember { mutableIntStateOf(0) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // Editorial asymmetric VerySunny badge count header
        Row(
            Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Box(
                Modifier
                    .size(144.dp)
                    .wrappedHeroMotion(active = active, calm = s.calm, spinDegrees = -10f) { replayKey++ }
                    .background(cs.tertiary, MaterialShapes.VerySunny.toShape()),
                contentAlignment = Alignment.Center,
            ) {
                CountingDisplayNumber(
                    target = stats.unlockedBadges.size.toLong(),
                    active = active,
                    calm = s.calm,
                    color = cs.onTertiary,
                    style = ty.displayLargeEmphasized,
                    minFontSizeSp = 30f,
                    maxFontSizeSp = 58f,
                    replayKey = replayKey,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Surface(shape = CircleShape, color = cs.primaryContainer, contentColor = cs.onPrimaryContainer) {
                    Text(stringResource(R.string.wrapped_step_badges), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = ty.labelMedium, letterSpacing = 1.sp)
                }
                Text(stringResource(R.string.wrapped_label_badges), style = ty.headlineSmallEmphasized, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Surface(shape = CircleShape, color = cs.secondaryContainer, contentColor = cs.onSecondaryContainer) {
                    Text(
                        stringResource(R.string.wrapped_badges_collected, unlockedTotal, PROFILE_BADGES.size),
                        Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        style = ty.labelMedium,
                    )
                }
            }
        }

        Spacer(Modifier.height(26.dp))

        // Real M3 Expressive HorizontalCenteredHeroCarousel showcasing Cookie12Sided tonal badge medallions!
        if (stats.unlockedBadges.size >= 2) {
            val badgeCarousel = rememberCarouselState { stats.unlockedBadges.size }
            HorizontalCenteredHeroCarousel(
                state = badgeCarousel,
                preferredItemWidth = 176.dp,
                itemSpacing = 10.dp,
                contentPadding = PaddingValues(horizontal = 24.dp),
                modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth().height(192.dp),
            ) { idx ->
                val id = stats.unlockedBadges[idx]
                val (ic, accent) = BADGES[id] ?: (Sym.EmojiEventsFilled to cs.primary)
                val (bg, fg) = tonal(accent)
                Column(
                    Modifier
                        .fillMaxSize()
                        .maskClip(RoundedCornerShape(32.dp))
                        .background(bg)
                        .clickable { onOpenBadge(id) }
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        Modifier.size(84.dp).background(fg.copy(alpha = 0.14f), MaterialShapes.Cookie12Sided.toShape()),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(ic, id, Modifier.size(40.dp), tint = fg)
                    }
                    Surface(
                        shape = CircleShape,
                        color = fg.copy(alpha = 0.14f),
                        contentColor = fg,
                        modifier = Modifier.graphicsLayer {
                            val span = (carouselItemDrawInfo.maxSize - carouselItemDrawInfo.minSize).coerceAtLeast(1f)
                            val t = ((carouselItemDrawInfo.size - carouselItemDrawInfo.minSize) / span).coerceIn(0f, 1f)
                            alpha = ((t - 0.15f) / 0.85f).coerceIn(0f, 1f)
                        },
                    ) {
                        Text(id, Modifier.padding(horizontal = 12.dp, vertical = 5.dp), style = ty.labelLargeEmphasized, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        } else if (stats.unlockedBadges.size == 1) {
            val id = stats.unlockedBadges.first()
            val (ic, accent) = BADGES[id] ?: (Sym.EmojiEventsFilled to cs.primary)
            val (bg, fg) = tonal(accent)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.clip(RoundedCornerShape(28.dp)).clickable { onOpenBadge(id) }.padding(8.dp),
            ) {
                Box(Modifier.size(124.dp).background(bg, MaterialShapes.Cookie12Sided.toShape()), contentAlignment = Alignment.Center) {
                    Icon(ic, id, Modifier.size(52.dp), tint = fg)
                }
                Surface(shape = CircleShape, color = bg, contentColor = fg) {
                    Text(id, Modifier.padding(horizontal = 16.dp, vertical = 7.dp), style = ty.labelLargeEmphasized)
                }
            }
        } else {
            Column(Modifier.padding(horizontal = 28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    repeat(3) {
                        Box(Modifier.size(64.dp).background(cs.surfaceContainerHighest, MaterialShapes.Cookie12Sided.toShape()), contentAlignment = Alignment.Center) {
                            Icon(Sym.Lock, null, Modifier.size(24.dp), tint = cs.onSurfaceVariant.copy(alpha = 0.55f))
                        }
                    }
                }
                Text(stringResource(R.string.wrapped_caption_badges_empty), style = ty.bodyMedium, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FinaleConstellationSlide(
    monthLabel: String,
    monthShort: String,
    stats: MonthlyWrappedStats,
    active: Boolean,
    calm: Boolean,
) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    val nf = remember { NumberFormat.getIntegerInstance(Locale.getDefault()) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(
            Modifier
                .widthIn(max = 500.dp)
                .fillMaxWidth()
                .wrappedHeroMotion(active = active, calm = calm, spinDegrees = 0f),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OrionWrappedLogo(
                    size = 54.dp,
                    containerColor = cs.primaryContainer,
                    logoTint = cs.onPrimaryContainer,
                )
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.wrapped_finale_eyebrow), style = ty.labelMedium, color = cs.primary, letterSpacing = 1.sp)
                    Text(stringResource(R.string.wrapped_month_recap, monthLabel), style = ty.headlineSmallEmphasized, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }

            // Asymmetric Row 1: Giant Pill Capsule (XP) + symmetrical 1:1 Cookie9Sided (Ads Watched)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = CircleShape,
                    color = cs.primary,
                    contentColor = cs.onPrimary,
                    modifier = Modifier.weight(1f).height(142.dp),
                ) {
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 26.dp, vertical = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Icon(Sym.BoltFilled, null, Modifier.size(18.dp))
                            Text(stringResource(R.string.wrapped_short_xp), style = ty.labelLargeEmphasized)
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            nf.format(stats.xpEarned),
                            style = ty.displayMediumEmphasized.copy(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                            autoSize = TextAutoSize.StepBased(minFontSize = 22.sp, maxFontSize = ty.displayMediumEmphasized.fontSize),
                        )
                    }
                }

                Box(
                    Modifier
                        .size(142.dp)
                        .background(cs.tertiaryContainer, MaterialShapes.Cookie9Sided.toShape()),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Icon(Sym.PlayCircle, null, Modifier.size(18.dp), tint = cs.onTertiaryContainer)
                        Text(
                            nf.format(stats.adsWatched),
                            style = ty.headlineMediumEmphasized.copy(fontFeatureSettings = "tnum"),
                            color = cs.onTertiaryContainer,
                            maxLines = 1,
                        )
                        Text(
                            stringResource(R.string.wrapped_finale_short_ads),
                            style = ty.labelSmall,
                            color = cs.onTertiaryContainer.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Row 2: Three Pure Sculpted M3 Medallion Shapes (Clover8Leaf, Gem, Pentagon) — ZERO square tiles!
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                ShapeStatMedallion(
                    shape = MaterialShapes.Clover8Leaf,
                    container = cs.secondaryContainer,
                    contentColor = cs.onSecondaryContainer,
                    icon = Sym.DownloadDone,
                    value = nf.format(stats.appsDownloaded),
                    label = stringResource(R.string.wrapped_finale_short_downloads),
                    modifier = Modifier.weight(1f),
                )
                ShapeStatMedallion(
                    shape = MaterialShapes.Gem,
                    container = cs.tertiary,
                    contentColor = cs.onTertiary,
                    icon = Sym.Publish,
                    value = nf.format(stats.appsSubmitted),
                    label = stringResource(R.string.wrapped_finale_short_submitted),
                    modifier = Modifier.weight(1f),
                )
                ShapeStatMedallion(
                    shape = MaterialShapes.Pentagon,
                    container = cs.primaryContainer,
                    contentColor = cs.onPrimaryContainer,
                    icon = Sym.EditNote,
                    value = nf.format(stats.appChangesSubmitted),
                    label = stringResource(R.string.wrapped_finale_short_changes),
                    modifier = Modifier.weight(1f),
                )
            }

            // Row 3: Sculpted Full-Width Pill Ribbon featuring Cookie12Sided Badge Seal & Unlocked Badges!
            Surface(
                shape = RoundedCornerShape(44.dp),
                color = cs.secondaryContainer,
                contentColor = cs.onSecondaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        Modifier.size(60.dp).background(cs.primary, MaterialShapes.Cookie12Sided.toShape()),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            nf.format(stats.unlockedBadges.size),
                            style = ty.headlineSmallEmphasized.copy(fontFeatureSettings = "tnum"),
                            color = cs.onPrimary,
                        )
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (stats.unlockedBadges.isNotEmpty()) stringResource(R.string.wrapped_unlocked_row_label, monthShort)
                            else stringResource(R.string.wrapped_label_badges),
                            style = ty.labelLargeEmphasized,
                        )
                        if (stats.unlockedBadges.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                stats.unlockedBadges.forEach { id ->
                                    val (ic, c) = BADGES[id] ?: (Sym.EmojiEventsFilled to cs.primary)
                                    val (bg, fg) = tonal(c)
                                    Surface(shape = CircleShape, color = bg, contentColor = fg) {
                                        Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Icon(ic, null, Modifier.size(14.dp))
                                            Text(id, style = ty.labelSmall)
                                        }
                                    }
                                }
                            }
                        } else {
                            Text(stringResource(R.string.wrapped_caption_badges_empty), style = ty.bodySmall, color = cs.onSecondaryContainer.copy(alpha = 0.78f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShapeStatMedallion(
    shape: RoundedPolygon,
    container: Color,
    contentColor: Color,
    icon: ImageVector,
    value: String,
    label: String,
    modifier: Modifier = Modifier,
) {
    val ty = MaterialTheme.typography
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.size(98.dp).background(container, shape.toShape()),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Icon(icon, null, Modifier.size(16.dp), tint = contentColor.copy(alpha = 0.85f))
                Text(
                    value,
                    style = ty.headlineMediumEmphasized.copy(fontFeatureSettings = "tnum"),
                    color = contentColor,
                    maxLines = 1,
                    autoSize = TextAutoSize.StepBased(minFontSize = 18.sp, maxFontSize = ty.headlineMediumEmphasized.fontSize),
                )
            }
        }
        Text(
            label,
            style = ty.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
