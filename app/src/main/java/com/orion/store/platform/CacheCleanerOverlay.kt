package com.orion.store.platform

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.orion.store.Lang
import com.orion.store.R
import com.orion.store.ui.Blob
import com.orion.store.ui.Blue
import com.orion.store.ui.OrionTheme
import com.orion.store.ui.Store
import com.orion.store.ui.Sym
import com.orion.store.ui.isLight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * System-wide accessibility overlay rendered directly over System Settings during automated cache cleanup.
 *
 * Uses [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] attached to [AccessibilityService], so it
 * requires no extra "Display over other apps" permission. `FLAG_NOT_FOCUSABLE` keeps Settings active as
 * the focus window for node retrieval while the full-screen scrim consumes user touches.
 */
internal class CacheCleanerOverlay(private val service: AccessibilityService) {

    private val main = Handler(Looper.getMainLooper())
    private val wm by lazy { service.getSystemService(Context.WINDOW_SERVICE) as WindowManager }

    private var view: ComposeView? = null
    private var owner: OverlayTreeOwner? = null

    fun show() {
        if (Looper.myLooper() == Looper.getMainLooper()) showOnMain() else main.post { showOnMain() }
    }

    fun hide() {
        if (Looper.myLooper() == Looper.getMainLooper()) hideOnMain() else main.post { hideOnMain() }
    }

    private fun showOnMain() {
        if (view != null) return
        Store.init(service.applicationContext)
        val treeOwner = OverlayTreeOwner().apply { create() }
        val resCtx = Lang.localizedContext(service.applicationContext)

        val compose = ComposeView(service).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setViewTreeLifecycleOwner(treeOwner)
            setViewTreeSavedStateRegistryOwner(treeOwner)
            setViewTreeViewModelStoreOwner(treeOwner)
            setContent {
                val settings by Store.settings.flow.collectAsState()
                OrionTheme(settings) {
                    AutoCleanWindowContent(
                        resCtx = resCtx,
                        appCtx = service.applicationContext,
                        onCancel = { CacheCleaner.stop() },
                    )
                }
            }
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val added = runCatching {
            wm.addView(compose, params)
            true
        }.getOrDefault(false)

        if (added) {
            treeOwner.resume()
            view = compose
            owner = treeOwner
        } else {
            treeOwner.destroy()
        }
    }

    private fun hideOnMain() {
        val currentView = view
        val currentOwner = owner
        view = null
        owner = null
        currentOwner?.destroy()
        if (currentView != null) {
            runCatching { wm.removeViewImmediate(currentView) }
        }
    }

    private class OverlayTreeOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
        private val registry = LifecycleRegistry(this)
        private val savedState = SavedStateRegistryController.create(this)
        override val viewModelStore = ViewModelStore()

        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

        fun create() {
            savedState.performRestore(null)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        }

        fun resume() {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        fun destroy() {
            if (registry.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            }
            if (registry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            }
            if (registry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
                registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            }
            viewModelStore.clear()
        }
    }
}

@Composable
private fun AutoCleanWindowContent(
    resCtx: Context,
    appCtx: Context,
    onCancel: () -> Unit,
) {
    val state by CacheCleaner.state.collectAsState()
    val cs = MaterialTheme.colorScheme
    val ty = MaterialTheme.typography
    val target = state.progress.coerceIn(0f, 1f)
    val shown by animateFloatAsState(
        targetValue = target,
        animationSpec = spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessLow),
        label = "overlayWavyProgress",
    )
    val pct = (shown * 100f).roundToInt().coerceIn(0, 100)
    val left = (state.total - state.done).coerceAtLeast(0)
    // Light theme primary colors can look dim over a dark scrim; lift slightly so the wavy ring pops clearly.
    val ringColor = if (cs.isLight) lerp(cs.primary, Color.White, 0.35f) else cs.primary
    val blockerInteraction = remember { MutableInteractionSource() }

    val appIcon by produceState<ImageBitmap?>(null, state.currentPkg) {
        val pkg = state.currentPkg
        value = if (pkg.isNullOrBlank()) null else loadAppIconBitmap(appCtx, pkg)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.80f))
            .clickable(interactionSource = blockerInteraction, indication = null, onClick = {}),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = 24.dp, vertical = 20.dp)
                .widthIn(max = 420.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Spacer(Modifier.height(12.dp))

            // Hero M3 Expressive wavy progress circle + lock message directly beneath it.
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (state.total <= 0) {
                        CircularWavyProgressIndicator(
                            modifier = Modifier.size(164.dp),
                            color = ringColor,
                            trackColor = Color.White.copy(alpha = 0.16f),
                        )
                    } else {
                        CircularWavyProgressIndicator(
                            progress = { shown },
                            modifier = Modifier.size(164.dp),
                            color = ringColor,
                            trackColor = Color.White.copy(alpha = 0.16f),
                        )
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "$pct%",
                            style = ty.displaySmallEmphasized,
                            color = Color.White,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "${state.done} / ${state.total}",
                            style = ty.labelMedium,
                            color = Color.White.copy(alpha = 0.72f),
                        )
                    }
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = resCtx.getString(R.string.sweep_auto_working),
                        style = ty.titleLargeEmphasized,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = resCtx.getString(R.string.sweep_auto_overlay_notice),
                        style = ty.bodyMedium,
                        color = Color.White.copy(alpha = 0.78f),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
            }

            // Bottom M3 Expressive info card matching the screenshot structure, without any emojis.
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(30.dp),
                color = cs.surfaceContainerHigh,
                tonalElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // Header row: badge + automation title + freed space / cleared pill.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Blob(Sym.CleaningServices, Blue, 40, MaterialShapes.Cookie6Sided)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = resCtx.getString(R.string.sweep_auto_overlay_title),
                                style = ty.titleMediumEmphasized,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = resCtx.getString(R.string.sweep_auto_overlay_sub),
                                style = ty.bodySmall,
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (state.freedBytes > 0L) {
                            Spacer(Modifier.width(8.dp))
                            Surface(shape = CircleShape, color = cs.primaryContainer) {
                                Text(
                                    text = resCtx.getString(R.string.sweep_auto_freed_so_far, Sweep.formatSize(state.freedBytes)),
                                    style = ty.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = cs.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }

                    // Active app card row.
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        color = cs.surfaceContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(cs.surfaceContainerHighest),
                                contentAlignment = Alignment.Center,
                            ) {
                                val bmp = appIcon
                                if (bmp != null) {
                                    Image(
                                        bitmap = bmp,
                                        contentDescription = state.currentLabel,
                                        modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)),
                                        contentScale = ContentScale.Crop,
                                    )
                                } else {
                                    Icon(Sym.Android, null, Modifier.size(22.dp), tint = cs.onSurfaceVariant)
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = state.currentLabel?.takeIf { it.isNotBlank() } ?: state.currentPkg.orEmpty(),
                                    style = ty.titleSmall,
                                    color = cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val subLine = buildString {
                                    state.currentPkg?.takeIf { it.isNotBlank() }?.let { append(it) }
                                    if (state.currentCacheBytes > 0L) {
                                        if (isNotEmpty()) append(" · ")
                                        append(Sweep.formatSize(state.currentCacheBytes))
                                    }
                                }
                                if (subLine.isNotEmpty()) {
                                    Text(
                                        text = subLine,
                                        style = ty.bodySmall,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    // Live step detail under the app info.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LoadingIndicator(Modifier.size(18.dp), color = cs.primary)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = phaseLabel(resCtx, state.phase),
                            style = ty.bodyMedium,
                            color = cs.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    // Footer row: counters on left + soft-red pill Cancel button on right.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(
                                text = resCtx.getString(R.string.sweep_auto_cleared_count, state.cleared),
                                style = ty.labelMedium,
                                color = cs.onSurface,
                            )
                            Text(
                                text = resCtx.getString(R.string.sweep_auto_left, left, state.total),
                                style = ty.labelSmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                        Button(
                            onClick = onCancel,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cs.errorContainer,
                                contentColor = cs.onErrorContainer,
                            ),
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                        ) {
                            Icon(Sym.Close, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = resCtx.getString(R.string.sweep_auto_cancel),
                                style = ty.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun phaseLabel(resCtx: Context, phase: CacheCleaner.Phase): String = when (phase) {
    CacheCleaner.Phase.OPENING_APP_INFO -> resCtx.getString(R.string.sweep_auto_phase_opening)
    CacheCleaner.Phase.FINDING_STORAGE -> resCtx.getString(R.string.sweep_auto_phase_finding_storage)
    CacheCleaner.Phase.OPENING_STORAGE -> resCtx.getString(R.string.sweep_auto_phase_opening_storage)
    CacheCleaner.Phase.FINDING_CACHE_BTN -> resCtx.getString(R.string.sweep_auto_phase_finding_cache)
    CacheCleaner.Phase.CLICKING_CLEAR_CACHE -> resCtx.getString(R.string.sweep_auto_phase_clearing)
    CacheCleaner.Phase.CONFIRMING_DIALOG -> resCtx.getString(R.string.sweep_auto_phase_confirming)
    CacheCleaner.Phase.ALREADY_EMPTY -> resCtx.getString(R.string.sweep_auto_phase_empty)
    CacheCleaner.Phase.IDLE, CacheCleaner.Phase.DONE -> resCtx.getString(R.string.sweep_auto_working)
}

private suspend fun loadAppIconBitmap(ctx: Context, pkg: String): ImageBitmap? = withContext(Dispatchers.IO) {
    runCatching {
        val drawable: Drawable = ctx.packageManager.getApplicationIcon(pkg)
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bmp))
        bmp.asImageBitmap()
    }.getOrNull()
}
