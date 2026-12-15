@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
package com.orion.store.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import com.orion.store.R
import com.orion.store.data.MonthlyWrappedStats
import com.orion.store.data.Settings
import com.orion.store.data.Xp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

enum class WrappedCardRatio(
    val aspect: Float,
    val cardWidthDp: Int,
    val cardHeightDp: Int,
    @param:StringRes val labelRes: Int,
) {
    STORY(9f / 16f, 360, 640, R.string.wrapped_share_ratio_story),
    FEED(4f / 5f, 360, 450, R.string.wrapped_share_ratio_feed),
    SQUARE(1f, 360, 360, R.string.wrapped_share_ratio_square),
}

internal fun saveWrappedShareCardPng(ctx: Context, rawBitmap: Bitmap, monthKey: String): File {
    val targetWidth = 1080
    val softwareBitmap = if (Build.VERSION.SDK_INT >= 26 && rawBitmap.config == Bitmap.Config.HARDWARE) {
        rawBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: rawBitmap
    } else rawBitmap
    val outBitmap = if (softwareBitmap.width in 1 until targetWidth) {
        val targetHeight = ((softwareBitmap.height.toFloat() / softwareBitmap.width.toFloat()) * targetWidth).roundToInt().coerceAtLeast(1)
        Bitmap.createScaledBitmap(softwareBitmap, targetWidth, targetHeight, true)
    } else softwareBitmap

    val dir = File(ctx.cacheDir, "wrapped_share").apply { mkdirs() }
    val safeMonth = monthKey.replace(Regex("""[^0-9A-Za-z_-]"""), "_")
    // One file per export: a share sheet that is still reading the previous one must not have it deleted underneath it.
    // Only exports older than an hour are cleaned up.
    val file = File(dir, "orion_wrapped_${safeMonth}_${System.currentTimeMillis()}.png")
    val cutoff = System.currentTimeMillis() - 60L * 60_000L
    dir.listFiles()?.forEach { old -> if (old.name != file.name && old.lastModified() < cutoff) old.delete() }
    FileOutputStream(file).use { out ->
        outBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    }
    if (outBitmap !== softwareBitmap && outBitmap !== rawBitmap) outBitmap.recycle()
    if (softwareBitmap !== rawBitmap) softwareBitmap.recycle()
    return file
}

/** Animates every color slot read by [WrappedShareCardCanvas] so palette or Light/Dark switches crossfade smoothly. */
@Composable
private fun rememberAnimatedCardScheme(target: ColorScheme): ColorScheme {
    val spec = MaterialTheme.motionScheme.fastEffectsSpec<Color>()
    val surface by animateColorAsState(target.surface, spec, label = "cardSurface")
    val onSurface by animateColorAsState(target.onSurface, spec, label = "cardOnSurface")
    val onSurfaceVariant by animateColorAsState(target.onSurfaceVariant, spec, label = "cardOnSurfaceVar")
    val surfaceContainerHigh by animateColorAsState(target.surfaceContainerHigh, spec, label = "cardContainerHigh")
    val primary by animateColorAsState(target.primary, spec, label = "cardPrimary")
    val onPrimary by animateColorAsState(target.onPrimary, spec, label = "cardOnPrimary")
    val primaryContainer by animateColorAsState(target.primaryContainer, spec, label = "cardPriCont")
    val onPrimaryContainer by animateColorAsState(target.onPrimaryContainer, spec, label = "cardOnPriCont")
    val secondaryContainer by animateColorAsState(target.secondaryContainer, spec, label = "cardSecCont")
    val onSecondaryContainer by animateColorAsState(target.onSecondaryContainer, spec, label = "cardOnSecCont")
    val tertiary by animateColorAsState(target.tertiary, spec, label = "cardTertiary")
    val onTertiary by animateColorAsState(target.onTertiary, spec, label = "cardOnTertiary")
    val tertiaryContainer by animateColorAsState(target.tertiaryContainer, spec, label = "cardTerCont")
    val onTertiaryContainer by animateColorAsState(target.onTertiaryContainer, spec, label = "cardOnTerCont")
    val outlineVariant by animateColorAsState(target.outlineVariant, spec, label = "cardOutline")
    return target.copy(
        surface = surface,
        onSurface = onSurface,
        onSurfaceVariant = onSurfaceVariant,
        surfaceContainerHigh = surfaceContainerHigh,
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        tertiary = tertiary,
        onTertiary = onTertiary,
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = onTertiaryContainer,
        outlineVariant = outlineVariant,
    )
}

@Composable
internal fun WrappedShareStudioOverlay(
    vm: MainViewModel,
    s: Settings,
    totalLibrarySize: Int,
    stats: MonthlyWrappedStats,
    shareText: String,
    initialRatio: WrappedCardRatio = WrappedCardRatio.STORY,
    initialPaletteId: String? = null,
    initialDark: Boolean? = null,
    onDismiss: () -> Unit,
) {
    val hostCs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    val wide = LocalWidthClass.current.wide
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cardLayer = rememberGraphicsLayer()

    val paletteItems = remember(s.customPalettes) {
        (PALETTES + s.customPalettes.map(::customScheme)).distinctBy { it.id }
    }
    var ratio by rememberSaveable { mutableStateOf(initialRatio) }
    var cardDark by rememberSaveable { mutableStateOf(initialDark ?: !hostCs.isLight) }
    var paletteId by rememberSaveable {
        mutableStateOf(
            initialPaletteId ?: paletteItems.firstOrNull { it.id == s.palette }?.id ?: "orion",
        )
    }
    var exporting by remember { mutableStateOf(false) }

    val rawCardScheme = remember(paletteId, cardDark, s.customPalettes, hostCs) {
        if (paletteId == "current") hostCs
        else palette(paletteId, s.customPalettes).scheme(if (cardDark) "dark" else "light")
    }
    val cardScheme = rememberAnimatedCardScheme(rawCardScheme)
    val monthLabel = remember(stats.month) { formatWrappedMonth(stats.month, "MMMM yyyy") }
    val monthShort = remember(stats.month) { formatWrappedMonth(stats.month, "MMM yyyy") }

    val copyAction = {
        vm.haptic(H.SELECTION)
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(ctx.getString(R.string.wrapped_title), shareText))
        vm.toast(ctx.getString(R.string.wrapped_share_copied))
    }
    val shareAction = {
        if (!exporting) {
            vm.haptic(H.MEDIUM)
            exporting = true
            scope.launch {
                runCatching {
                    // A graphics layer only has content after it has been drawn, so sharing right after opening the
                    // studio (or on the very first frame) used to fail. Wait for a drawn frame, a few times if needed.
                    var captured: Bitmap? = null
                    repeat(5) {
                        captured = runCatching { withFrameNanos { }; cardLayer.toImageBitmap().asAndroidBitmap() }.getOrNull()
                        if (captured != null) return@repeat
                        kotlinx.coroutines.delay(32)
                    }
                    val bmp = captured ?: error("card layer has no drawn content yet")
                    val file = withContext(Dispatchers.IO) { saveWrappedShareCardPng(ctx, bmp, stats.month) }
                    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_TEXT, shareText)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    ctx.startActivity(Intent.createChooser(send, ctx.getString(R.string.wrapped_title)))
                }.onFailure {
                    vm.error(ctx.getString(R.string.wrapped_share_error))
                }
                exporting = false
            }
        }
    }

    BackHandler { onDismiss() }

    Surface(Modifier.fillMaxSize().trapFocus(), color = hostCs.surface) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            // Top Bar
            Row(
                Modifier
                    .then(if (wide) Modifier.fillMaxWidth() else Modifier.readableWidth())
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.wrapped_share_card_title), style = ty.titleLargeEmphasized)
                    Text(monthLabel, style = ty.bodySmall, color = hostCs.onSurfaceVariant)
                }
                FilledTonalIconButton(onClick = onDismiss, modifier = Modifier.size(48.dp), shapes = IconButtonDefaults.shapes()) {
                    Icon(Sym.Close, stringResource(R.string.wrapped_close))
                }
            }

            if (wide) {
                // Tablet & landscape split workspace: preview stage left, customization panel right
                Row(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShareCardPreviewStage(
                        s = s,
                        totalLibrarySize = totalLibrarySize,
                        stats = stats,
                        monthLabel = monthLabel,
                        monthShort = monthShort,
                        ratio = ratio,
                        cardScheme = cardScheme,
                        cardLayer = cardLayer,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                    Surface(
                        shape = RoundedCornerShape(28.dp),
                        color = hostCs.surfaceContainerLow,
                        border = BorderStroke(1.dp, hostCs.outlineVariant.copy(alpha = 0.25f)),
                        modifier = Modifier.widthIn(min = 300.dp, max = 380.dp).fillMaxHeight(),
                    ) {
                        Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Column(
                                Modifier.weight(1f).verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                Text(
                                    stringResource(R.string.wrapped_share_ratio),
                                    style = ty.labelMedium,
                                    color = hostCs.onSurfaceVariant,
                                )
                                ShareRatioAndThemeRow(
                                    ratio = ratio,
                                    cardDark = cardDark,
                                    onSelectRatio = { vm.haptic(H.SELECTION); ratio = it },
                                    onToggleDark = {
                                        vm.haptic(H.SELECTION)
                                        if (paletteId == "current") paletteId = paletteItems.firstOrNull { it.id == s.palette }?.id ?: "orion"
                                        cardDark = !cardDark
                                    },
                                )
                                Text(
                                    stringResource(R.string.wrapped_share_color),
                                    style = ty.labelMedium,
                                    color = hostCs.onSurfaceVariant,
                                )
                                SharePaletteSwatchSelector(
                                    palettes = paletteItems,
                                    selectedId = paletteId,
                                    cardDark = cardDark,
                                    grid = true,
                                    onSelect = { vm.haptic(H.SELECTION); paletteId = it },
                                )
                            }
                            ShareStudioActionRow(
                                exporting = exporting,
                                onCopy = copyAction,
                                onShare = shareAction,
                            )
                        }
                    }
                }
            } else {
                // Compact portrait layout: generous scaled stage above a scrollable bottom control tray
                ShareCardPreviewStage(
                    s = s,
                    totalLibrarySize = totalLibrarySize,
                    stats = stats,
                    monthLabel = monthLabel,
                    monthShort = monthShort,
                    ratio = ratio,
                    cardScheme = cardScheme,
                    cardLayer = cardLayer,
                    modifier = Modifier
                        .weight(1f)
                        .readableWidth()
                        .padding(horizontal = 20.dp, vertical = 6.dp),
                )
                Surface(
                    shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                    color = hostCs.surfaceContainerLow,
                    modifier = Modifier.readableWidth(),
                ) {
                    Column(
                        Modifier
                            .heightIn(max = 264.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ShareRatioAndThemeRow(
                            ratio = ratio,
                            cardDark = cardDark,
                            onSelectRatio = { vm.haptic(H.SELECTION); ratio = it },
                            onToggleDark = {
                                vm.haptic(H.SELECTION)
                                if (paletteId == "current") paletteId = paletteItems.firstOrNull { it.id == s.palette }?.id ?: "orion"
                                cardDark = !cardDark
                            },
                        )
                        SharePaletteSwatchSelector(
                            palettes = paletteItems,
                            selectedId = paletteId,
                            cardDark = cardDark,
                            grid = false,
                            onSelect = { vm.haptic(H.SELECTION); paletteId = it },
                        )
                        ShareStudioActionRow(
                            exporting = exporting,
                            onCopy = copyAction,
                            onShare = shareAction,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ShareCardPreviewStage(
    s: Settings,
    totalLibrarySize: Int,
    stats: MonthlyWrappedStats,
    monthLabel: String,
    monthShort: String,
    ratio: WrappedCardRatio,
    cardScheme: ColorScheme,
    cardLayer: androidx.compose.ui.graphics.layer.GraphicsLayer,
    modifier: Modifier = Modifier,
) {
    val hostCs = MaterialTheme.colorScheme
    Box(modifier, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            shadowElevation = 8.dp,
            border = BorderStroke(1.dp, hostCs.outlineVariant.copy(alpha = 0.4f)),
            color = cardScheme.surface,
        ) {
            Layout(
                content = {
                    Box(
                        Modifier
                            .requiredSize(ratio.cardWidthDp.dp, ratio.cardHeightDp.dp)
                            .drawWithContent {
                                cardLayer.record { this@drawWithContent.drawContent() }
                                drawLayer(cardLayer)
                            },
                    ) {
                        WrappedShareCardCanvas(
                            s = s,
                            totalLibrarySize = totalLibrarySize,
                            stats = stats,
                            monthLabel = monthLabel,
                            monthShort = monthShort,
                            ratio = ratio,
                            cardScheme = cardScheme,
                        )
                    }
                },
            ) { measurables, constraints ->
                val cw = ratio.cardWidthDp.dp.roundToPx()
                val ch = ratio.cardHeightDp.dp.roundToPx()
                val placeable = measurables.first().measure(Constraints.fixed(cw, ch))
                val availW = if (constraints.hasBoundedWidth) constraints.maxWidth.toFloat() else cw.toFloat()
                val availH = if (constraints.hasBoundedHeight) constraints.maxHeight.toFloat() else ch.toFloat()
                val fit = minOf(availW / cw, availH / ch, 1f)
                val outW = (cw * fit).roundToInt().coerceIn(1, constraints.maxWidth)
                val outH = (ch * fit).roundToInt().coerceIn(1, constraints.maxHeight)
                layout(outW, outH) {
                    placeable.placeRelativeWithLayer((outW - cw) / 2, (outH - ch) / 2) {
                        scaleX = fit
                        scaleY = fit
                    }
                }
            }
        }
    }
}

@Composable
private fun ShareRatioAndThemeRow(
    ratio: WrappedCardRatio,
    cardDark: Boolean,
    onSelectRatio: (WrappedCardRatio) -> Unit,
    onToggleDark: () -> Unit,
) {
    val ty = MaterialTheme.typography
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WrappedCardRatio.entries.forEach { item ->
            ToggleButton(
                checked = ratio == item,
                onCheckedChange = { onSelectRatio(item) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f).heightIn(min = 42.dp),
            ) {
                Text(
                    stringResource(item.labelRes),
                    style = ty.labelLargeEmphasized,
                    maxLines = 1,
                    autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = ty.labelLargeEmphasized.fontSize),
                )
            }
        }
        FilledTonalIconButton(
            onClick = onToggleDark,
            modifier = Modifier.size(44.dp),
            shapes = IconButtonDefaults.shapes(),
        ) {
            Icon(
                if (cardDark) Sym.LightMode else Sym.DarkMode,
                contentDescription = if (cardDark) stringResource(R.string.wrapped_share_light) else stringResource(R.string.wrapped_share_dark),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SharePaletteSwatchSelector(
    palettes: List<Palette>,
    selectedId: String,
    cardDark: Boolean,
    grid: Boolean,
    onSelect: (String) -> Unit,
) {
    if (grid) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            palettes.forEach { pal ->
                SharePaletteSwatchItem(
                    pal = pal,
                    selected = selectedId == pal.id,
                    cardDark = cardDark,
                    modifier = Modifier.width(56.dp),
                    onClick = { onSelect(pal.id) },
                )
            }
        }
    } else {
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 2.dp),
        ) {
            items(palettes, key = { it.id }) { pal ->
                SharePaletteSwatchItem(
                    pal = pal,
                    selected = selectedId == pal.id,
                    cardDark = cardDark,
                    onClick = { onSelect(pal.id) },
                )
            }
        }
    }
}

@Composable
private fun SharePaletteSwatchItem(
    pal: Palette,
    selected: Boolean,
    cardDark: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hostCs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    val scheme = pal.scheme(if (cardDark) "dark" else "light")
    val swatchScale by animateFloatAsState(
        if (selected) 1.08f else 0.94f,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "sw-${pal.id}",
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        Box(
            Modifier
                .size(42.dp)
                .graphicsLayer { scaleX = swatchScale; scaleY = swatchScale }
                .background(scheme.primary, MaterialShapes.Cookie9Sided.toShape())
                .then(
                    if (selected) Modifier.border(2.dp, hostCs.onSurface, MaterialShapes.Cookie9Sided.toShape())
                    else Modifier,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(Sym.Check, pal.label, Modifier.size(18.dp), tint = scheme.onPrimary)
            } else {
                Box(Modifier.size(14.dp).background(scheme.tertiaryContainer, CircleShape))
            }
        }
        Text(
            pal.label,
            style = ty.labelSmall,
            color = if (selected) hostCs.primary else hostCs.onSurfaceVariant,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = ty.labelSmall.fontSize),
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ShareStudioActionRow(
    exporting: Boolean,
    onCopy: () -> Unit,
    onShare: () -> Unit,
) {
    val ty = MaterialTheme.typography
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledTonalButton(
            onClick = onCopy,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            modifier = Modifier.heightIn(min = 50.dp),
            shapes = ButtonDefaults.shapes(),
        ) {
            Icon(Sym.ContentCopy, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                stringResource(R.string.wrapped_share_copy_text),
                style = ty.labelLargeEmphasized,
                maxLines = 1,
                autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = ty.labelLargeEmphasized.fontSize),
            )
        }
        Button(
            onClick = onShare,
            enabled = !exporting,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            modifier = Modifier.weight(1f).heightIn(min = 50.dp),
            shapes = ButtonDefaults.shapes(),
        ) {
            Icon(Sym.Share, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(R.string.wrapped_share_image_cta),
                style = ty.labelLargeEmphasized,
                maxLines = 1,
                autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = ty.labelLargeEmphasized.fontSize),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WrappedShareCardCanvas(
    s: Settings,
    totalLibrarySize: Int,
    stats: MonthlyWrappedStats,
    monthLabel: String,
    monthShort: String,
    ratio: WrappedCardRatio,
    cardScheme: ColorScheme,
) {
    val nf = remember { NumberFormat.getIntegerInstance(Locale.getDefault()) }
    val profile = s.userProfile
    val pilotName = profile?.name?.ifBlank { null } ?: stringResource(R.string.community_unnamed_pilot)
    val avatarUrl = profile?.avatarUrl?.takeIf { it.isNotBlank() } ?: CHARACTERS[0].url
    val totalXp = Xp.total(s, totalLibrarySize)
    val totalLvl = Xp.level(totalXp)

    // Lock Share Card poster typography to 1x fontScale so user accessibility zoom never clips exported 1080px artwork.
    val baseDensity = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 1f)) {
        MaterialExpressiveTheme(
            colorScheme = cardScheme,
            motionScheme = MaterialTheme.motionScheme,
            typography = remember { expressiveTypography(1f) },
        ) {
        val cs = MaterialTheme.colorScheme
        val ty = MaterialTheme.typography

        Surface(Modifier.fillMaxSize(), color = cs.surface, contentColor = cs.onSurface) {
            Box(Modifier.fillMaxSize()) {
                // Maintenance-mode signature corner shapes on the shareable poster!
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .offset((-56).dp, (-46).dp)
                        .size(if (ratio == WrappedCardRatio.SQUARE) 136.dp else 172.dp)
                        .background(cs.primaryContainer.copy(alpha = 0.36f), MaterialShapes.SoftBurst.toShape()),
                )
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .offset(60.dp, 52.dp)
                        .size(if (ratio == WrappedCardRatio.SQUARE) 148.dp else 188.dp)
                        .background(cs.tertiaryContainer.copy(alpha = 0.36f), MaterialShapes.Cookie12Sided.toShape()),
                )

            when (ratio) {
                WrappedCardRatio.STORY -> {
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 22.dp, vertical = 24.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        // Top Orion Logo + Month Header
                        ShareCardHeaderRow(monthLabel = monthLabel, totalLvl = totalLvl, logoSize = 44.dp)

                        // Pilot PFP + Name Strip
                        SharePilotIdentityStrip(
                            pilotName = pilotName,
                            avatarUrl = avatarUrl,
                            subtitle = stringResource(R.string.community_xp, Xp.title(totalLvl), totalXp),
                            pfpSize = 58.dp,
                        )

                        // Metrics Sculpted Constellation (all 6!)
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Surface(
                                    shape = CircleShape,
                                    color = cs.primary,
                                    contentColor = cs.onPrimary,
                                    modifier = Modifier.weight(1f).height(126.dp),
                                ) {
                                    Column(
                                        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 14.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center,
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                            Icon(Sym.BoltFilled, null, Modifier.size(16.dp))
                                            Text(stringResource(R.string.wrapped_short_xp), style = ty.labelMedium)
                                        }
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            nf.format(stats.xpEarned),
                                            style = ty.displaySmallEmphasized.copy(fontFeatureSettings = "tnum"),
                                            maxLines = 1,
                                            autoSize = TextAutoSize.StepBased(minFontSize = 20.sp, maxFontSize = ty.displaySmallEmphasized.fontSize),
                                        )
                                    }
                                }
                                Box(
                                    Modifier.size(126.dp).background(cs.tertiaryContainer, MaterialShapes.Cookie9Sided.toShape()),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(Modifier.padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(Sym.PlayCircle, null, Modifier.size(16.dp), tint = cs.onTertiaryContainer)
                                        Text(nf.format(stats.adsWatched), style = ty.headlineSmallEmphasized.copy(fontFeatureSettings = "tnum"), color = cs.onTertiaryContainer)
                                        Text(
                                            stringResource(R.string.wrapped_finale_short_ads),
                                            style = ty.labelSmall,
                                            color = cs.onTertiaryContainer.copy(alpha = 0.85f),
                                            maxLines = 1,
                                            autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = ty.labelSmall.fontSize),
                                        )
                                    }
                                }
                            }

                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                ShareMiniMedallion(
                                    MaterialShapes.Clover8Leaf,
                                    cs.secondaryContainer,
                                    cs.onSecondaryContainer,
                                    Sym.DownloadDone,
                                    nf.format(stats.appsDownloaded),
                                    stringResource(R.string.wrapped_finale_short_downloads),
                                    82.dp,
                                    Modifier.weight(1f),
                                )
                                ShareMiniMedallion(
                                    MaterialShapes.Gem,
                                    cs.tertiary,
                                    cs.onTertiary,
                                    Sym.Publish,
                                    nf.format(stats.appsSubmitted),
                                    stringResource(R.string.wrapped_finale_short_submitted),
                                    82.dp,
                                    Modifier.weight(1f),
                                )
                                ShareMiniMedallion(
                                    MaterialShapes.Pentagon,
                                    cs.primaryContainer,
                                    cs.onPrimaryContainer,
                                    Sym.EditNote,
                                    nf.format(stats.appChangesSubmitted),
                                    stringResource(R.string.wrapped_finale_short_changes),
                                    82.dp,
                                    Modifier.weight(1f),
                                )
                            }

                            ShareBadgesRibbon(stats = stats, monthShort = monthShort, maxChips = 4)
                        }

                        ShareCardFooterWordmark()
                    }
                }

                WrappedCardRatio.FEED -> {
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 18.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        ShareCardHeaderRow(monthLabel = monthLabel, totalLvl = totalLvl, logoSize = 38.dp)

                        SharePilotIdentityStrip(
                            pilotName = pilotName,
                            avatarUrl = avatarUrl,
                            subtitle = stringResource(R.string.community_xp, Xp.title(totalLvl), totalXp),
                            pfpSize = 48.dp,
                        )

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = CircleShape,
                                color = cs.primary,
                                contentColor = cs.onPrimary,
                                modifier = Modifier.weight(1f).height(106.dp),
                            ) {
                                Column(
                                    Modifier.fillMaxSize().padding(horizontal = 16.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    Text(stringResource(R.string.wrapped_short_xp), style = ty.labelSmall)
                                    Text(
                                        nf.format(stats.xpEarned),
                                        style = ty.headlineLargeEmphasized.copy(fontFeatureSettings = "tnum"),
                                        maxLines = 1,
                                        autoSize = TextAutoSize.StepBased(minFontSize = 18.sp, maxFontSize = ty.headlineLargeEmphasized.fontSize),
                                    )
                                }
                            }
                            Box(
                                Modifier.size(106.dp).background(cs.tertiaryContainer, MaterialShapes.Cookie9Sided.toShape()),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(Sym.PlayCircle, null, Modifier.size(14.dp), tint = cs.onTertiaryContainer)
                                    Text(nf.format(stats.adsWatched), style = ty.headlineSmallEmphasized.copy(fontFeatureSettings = "tnum"), color = cs.onTertiaryContainer)
                                    Text(
                                        stringResource(R.string.wrapped_finale_short_ads),
                                        style = ty.labelSmall,
                                        color = cs.onTertiaryContainer.copy(alpha = 0.85f),
                                        maxLines = 1,
                                        autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = ty.labelSmall.fontSize),
                                    )
                                }
                            }
                        }

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            ShareMiniMedallion(MaterialShapes.Clover8Leaf, cs.secondaryContainer, cs.onSecondaryContainer, Sym.DownloadDone, nf.format(stats.appsDownloaded), stringResource(R.string.wrapped_finale_short_downloads), 70.dp, Modifier.weight(1f))
                            ShareMiniMedallion(MaterialShapes.Gem, cs.tertiary, cs.onTertiary, Sym.Publish, nf.format(stats.appsSubmitted), stringResource(R.string.wrapped_finale_short_submitted), 70.dp, Modifier.weight(1f))
                            ShareMiniMedallion(MaterialShapes.Pentagon, cs.primaryContainer, cs.onPrimaryContainer, Sym.EditNote, nf.format(stats.appChangesSubmitted), stringResource(R.string.wrapped_finale_short_changes), 70.dp, Modifier.weight(1f))
                        }

                        ShareBadgesRibbon(stats = stats, monthShort = monthShort, maxChips = 2)
                    }
                }

                WrappedCardRatio.SQUARE -> {
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        // Top Compact Lockup: Pilot PFP + Name + Orion Wrapped Logo + Month
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            SharePilotAvatar(avatarUrl = avatarUrl, pilotName = pilotName, size = 44.dp)
                            Column(Modifier.weight(1f)) {
                                Text(pilotName, style = ty.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("$monthShort · Lv $totalLvl", style = ty.labelSmall, color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OrionWrappedLogo(size = 38.dp, containerColor = cs.primary, logoTint = cs.onPrimary)
                        }

                        // Center Hero Row: XP Pill + symmetrical 1:1 Ads Cookie9Sided
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = CircleShape,
                                color = cs.primary,
                                contentColor = cs.onPrimary,
                                modifier = Modifier.weight(1f).height(102.dp),
                            ) {
                                Column(Modifier.fillMaxSize().padding(horizontal = 14.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                    Text(stringResource(R.string.wrapped_short_xp), style = ty.labelSmall)
                                    Text(
                                        nf.format(stats.xpEarned),
                                        style = ty.headlineLargeEmphasized.copy(fontFeatureSettings = "tnum"),
                                        maxLines = 1,
                                        autoSize = TextAutoSize.StepBased(minFontSize = 18.sp, maxFontSize = ty.headlineLargeEmphasized.fontSize),
                                    )
                                }
                            }
                            Box(
                                Modifier.size(102.dp).background(cs.tertiaryContainer, MaterialShapes.Cookie9Sided.toShape()),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(Sym.PlayCircle, null, Modifier.size(14.dp), tint = cs.onTertiaryContainer)
                                    Text(nf.format(stats.adsWatched), style = ty.headlineSmallEmphasized.copy(fontFeatureSettings = "tnum"), color = cs.onTertiaryContainer)
                                    Text(
                                        stringResource(R.string.wrapped_finale_short_ads),
                                        style = ty.labelSmall,
                                        color = cs.onTertiaryContainer.copy(alpha = 0.85f),
                                        maxLines = 1,
                                        autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = ty.labelSmall.fontSize),
                                    )
                                }
                            }
                        }

                        // Bottom 4 Distinct M3 Shape Medallions (Downloads, Submitted, Changes, Badges)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            ShareMiniMedallion(MaterialShapes.Clover8Leaf, cs.secondaryContainer, cs.onSecondaryContainer, Sym.DownloadDone, nf.format(stats.appsDownloaded), stringResource(R.string.wrapped_finale_short_downloads), 60.dp, Modifier.weight(1f))
                            ShareMiniMedallion(MaterialShapes.Gem, cs.tertiary, cs.onTertiary, Sym.Publish, nf.format(stats.appsSubmitted), stringResource(R.string.wrapped_finale_short_submitted), 60.dp, Modifier.weight(1f))
                            ShareMiniMedallion(MaterialShapes.Pentagon, cs.primaryContainer, cs.onPrimaryContainer, Sym.EditNote, nf.format(stats.appChangesSubmitted), stringResource(R.string.wrapped_finale_short_changes), 60.dp, Modifier.weight(1f))
                            ShareMiniMedallion(MaterialShapes.Cookie12Sided, cs.tertiaryContainer, cs.onTertiaryContainer, Sym.WorkspacePremium, nf.format(stats.unlockedBadges.size), stringResource(R.string.wrapped_short_badges), 60.dp, Modifier.weight(1f))
                        }

                        ShareCardFooterWordmark()
                    }
                }
            }
            }
        }
    }
    }
}

@Composable
private fun ShareCardHeaderRow(monthLabel: String, totalLvl: Int, logoSize: Dp) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OrionWrappedLogo(size = logoSize, containerColor = cs.primary, logoTint = cs.onPrimary)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.wrapped_title).uppercase(Locale.getDefault()), style = ty.labelSmall, color = cs.primary, letterSpacing = 1.sp)
            Text(monthLabel, style = ty.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Surface(shape = CircleShape, color = cs.secondaryContainer, contentColor = cs.onSecondaryContainer) {
            Text(stringResource(R.string.community_lv, totalLvl), Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = ty.labelMedium)
        }
    }
}

/** Software-backed avatar inside a 1:1 Cookie9Sided frame so GraphicsLayer PNG export never reads a HARDWARE bitmap. */
@Composable
private fun SharePilotAvatar(avatarUrl: String, pilotName: String, size: Dp) {
    val cs = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val request = remember(ctx, avatarUrl) {
        ImageRequest.Builder(ctx)
            .data(pngAvatar(avatarUrl))
            .allowHardware(false)
            .build()
    }
    Box(
        Modifier.size(size).clip(MaterialShapes.Cookie9Sided.toShape()).background(cs.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Sym.PersonFilled, null, Modifier.size(size * 0.5f), tint = cs.onSecondaryContainer.copy(alpha = 0.68f))
        AsyncImage(request, pilotName, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
private fun SharePilotIdentityStrip(pilotName: String, avatarUrl: String, subtitle: String, pfpSize: Dp) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    Surface(
        shape = CircleShape,
        color = cs.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SharePilotAvatar(avatarUrl = avatarUrl, pilotName = pilotName, size = pfpSize)
            Column(Modifier.weight(1f)) {
                Text(pilotName, style = ty.titleLargeEmphasized, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = ty.labelMedium, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShareBadgesRibbon(stats: MonthlyWrappedStats, monthShort: String, maxChips: Int) {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    val nf = remember { NumberFormat.getIntegerInstance(Locale.getDefault()) }

    Surface(
        shape = RoundedCornerShape(34.dp),
        color = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(48.dp).background(cs.primary, MaterialShapes.Cookie12Sided.toShape()),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    nf.format(stats.unlockedBadges.size),
                    Modifier.padding(horizontal = 6.dp),
                    style = ty.titleMedium.copy(fontFeatureSettings = "tnum"),
                    fontWeight = FontWeight.ExtraBold,
                    color = cs.onPrimary,
                    maxLines = 1,
                    autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = ty.titleMedium.fontSize),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (stats.unlockedBadges.isNotEmpty()) stringResource(R.string.wrapped_unlocked_row_label, monthShort)
                    else stringResource(R.string.wrapped_label_badges),
                    style = ty.labelMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (stats.unlockedBadges.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        stats.unlockedBadges.take(maxChips).forEach { id ->
                            val (ic, c) = BADGES[id] ?: (Sym.EmojiEventsFilled to cs.primary)
                            val (bg, fg) = tonal(c)
                            Surface(shape = CircleShape, color = bg, contentColor = fg) {
                                Row(Modifier.padding(horizontal = 7.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Icon(ic, null, Modifier.size(12.dp))
                                    Text(id, style = ty.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        val extra = stats.unlockedBadges.size - maxChips
                        if (extra > 0) {
                            Surface(shape = CircleShape, color = cs.surface.copy(alpha = 0.55f), contentColor = cs.onSurface) {
                                Text("+$extra", Modifier.padding(horizontal = 7.dp, vertical = 3.dp), style = ty.labelSmall, maxLines = 1)
                            }
                        }
                    }
                } else {
                    Text(stringResource(R.string.wrapped_short_badges), style = ty.labelSmall, color = cs.onSecondaryContainer.copy(alpha = 0.78f))
                }
            }
        }
    }
}

@Composable
private fun ShareMiniMedallion(
    shape: androidx.graphics.shapes.RoundedPolygon,
    container: Color,
    contentColor: Color,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    value: String,
    label: String,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val ty = MaterialTheme.typography
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(size).background(container, shape.toShape()), contentAlignment = Alignment.Center) {
            Column(Modifier.padding(horizontal = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(icon, null, Modifier.size(13.dp), tint = contentColor.copy(alpha = 0.85f))
                Text(
                    value,
                    style = ty.titleLargeEmphasized.copy(fontFeatureSettings = "tnum"),
                    color = contentColor,
                    maxLines = 1,
                    autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = ty.titleLargeEmphasized.fontSize),
                )
            }
        }
        Text(
            label,
            style = ty.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = ty.labelSmall.fontSize),
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ShareCardFooterWordmark() {
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_splash_logo), null, Modifier.size(16.dp), tint = cs.primary)
        Spacer(Modifier.width(4.dp))
        Text(
            stringResource(R.string.wrapped_card_brand),
            style = ty.labelSmall,
            color = cs.onSurfaceVariant,
            letterSpacing = 1.2.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
