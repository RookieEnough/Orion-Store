package com.orion.store.ui

import android.content.Context
import android.os.Build
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.unit.sp
import com.orion.store.R
import com.orion.store.data.CustomPalette
import com.orion.store.data.Defaults
import com.orion.store.data.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

val Safe = Color(0xFF10B981)
val Caution = Color(0xFFF59E0B)

fun previewScheme(theme: String, palette: String, custom: List<CustomPalette> = emptyList()): ColorScheme = palette(palette, custom).scheme(theme)

/** Material You ships no dusk tones: lift the dynamic dark surfaces toward onSurface so dusk stays a softer, distinct dark. */
private fun ColorScheme.dusk(): ColorScheme {
    fun l(c: Color, k: Float) = lerp(c, onSurface, k)
    return copy(background = l(surface, .07f), surface = l(surface, .07f), surfaceDim = l(surface, .07f), surfaceContainerLowest = l(surfaceContainerLowest, .05f),
        surfaceContainerLow = l(surfaceContainerLow, .08f), surfaceContainer = l(surfaceContainer, .08f), surfaceContainerHigh = l(surfaceContainerHigh, .09f),
        surfaceContainerHighest = l(surfaceContainerHighest, .1f), surfaceVariant = l(surfaceVariant, .1f), surfaceBright = l(surfaceBright, .1f))
}

/** Bundled Google Sans Flex faces for authentic Material 3 Expressive typography. */
val GoogleSansFlex = FontFamily(
    Font(R.font.gsf_regular, FontWeight.Normal),
    Font(R.font.gsf_medium, FontWeight.Medium),
    Font(R.font.gsf_bold, FontWeight.SemiBold),
    Font(R.font.gsf_bold, FontWeight.Bold),
    Font(R.font.gsf_display, FontWeight.ExtraBold),
)

val GoogleSansFlexDisplay = FontFamily(
    Font(R.font.gsf_bold, FontWeight.Bold),
    Font(R.font.gsf_display, FontWeight.ExtraBold),
    Font(R.font.gsf_display, FontWeight.Black),
)

/** Downloads Google Fonts TTFs once into filesDir/fonts (css2 serves TTF to non-browser agents), then builds a variable-weight family. */
object Fonts {
    private val http by lazy { OkHttpClient() }
    private val weights = listOf(400, 500, 600, 700)

    @OptIn(ExperimentalTextApi::class)
    private fun family(files: List<Pair<Int, File>>) = FontFamily(files.map { (w, f) ->
        if (Build.VERSION.SDK_INT >= 26) Font(f, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w))) else Font(f, FontWeight(w))
    })

    /** Already-downloaded families resolve synchronously, so the first frame uses the right font instead of reflowing a beat later. */
    fun cached(ctx: Context, id: String, s: Settings): FontFamily? = when {
        id == "googleSansFlex" -> GoogleSansFlex
        id == "systemDefault" -> FontFamily.Default
        id.startsWith("custom:") -> null
        else -> weights.map { it to File(ctx.filesDir, "fonts/${id}_$it.ttf") }.takeIf { l -> l.all { it.second.length() > 0 } }?.let(::family)
    }

    suspend fun load(ctx: Context, id: String, s: Settings): FontFamily? = withContext(Dispatchers.IO) {
        runCatching {
            if (id == "googleSansFlex") return@runCatching GoogleSansFlex
            if (id == "systemDefault") return@runCatching FontFamily.Default
            if (id.startsWith("custom:")) return@runCatching s.customFonts.firstOrNull { "custom:${it.id}" == id }?.let { File(it.path) }?.takeIf { it.exists() }?.let { f -> FontFamily(Font(f)) }
            val name = Defaults.FONTS.firstOrNull { it.first == id }?.second ?: return@runCatching null
            val dir = File(ctx.filesDir, "fonts").apply { mkdirs() }
            val cached = weights.map { it to File(dir, "${id}_$it.ttf") }
            if (cached.all { it.second.length() > 0 }) return@runCatching family(cached)
            val css = http.newCall(Request.Builder().url("https://fonts.googleapis.com/css2?family=${name.replace(' ', '+')}:wght@${weights.joinToString(";")}").build()).execute().use { it.body.string() }
            val urls = Regex("""font-weight:\s*(\d+);[\s\S]*?url\((https://[^)]+\.ttf)\)""").findAll(css).associate { it.groupValues[1].toInt() to it.groupValues[2] }
            val got = weights.mapNotNull { w ->
                val u = urls[w] ?: urls.values.firstOrNull() ?: return@mapNotNull null
                val f = File(dir, "${id}_$w.ttf")
                if (f.length() == 0L) http.newCall(Request.Builder().url(u).build()).execute().use { r -> r.body.byteStream().use { i -> f.outputStream().use { i.copyTo(it) } } }
                w to f
            }
            got.takeIf { it.isNotEmpty() }?.let(::family)
        }.getOrNull()
    }
}

val LocalFontScale = androidx.compose.runtime.compositionLocalOf { 1f }

private fun TextStyle.f(ff: FontFamily?, scale: Float = 1f): TextStyle {
    var out = if (ff == null) this else copy(fontFamily = ff)
    if (scale != 1f) {
        out = out.copy(
            fontSize = if (out.fontSize.isSp) out.fontSize * scale else out.fontSize,
            lineHeight = if (out.lineHeight.isSp) out.lineHeight * scale else out.lineHeight,
        )
    }
    return out
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun typography(ff: FontFamily?, scale: Float = 1f) = Typography().run {
    Typography(
        displayLarge.f(ff, scale), displayMedium.f(ff, scale), displaySmall.f(ff, scale), headlineLarge.f(ff, scale), headlineMedium.f(ff, scale), headlineSmall.f(ff, scale),
        titleLarge.f(ff, scale), titleMedium.f(ff, scale), titleSmall.f(ff, scale), bodyLarge.f(ff, scale), bodyMedium.f(ff, scale), bodySmall.f(ff, scale), labelLarge.f(ff, scale), labelMedium.f(ff, scale), labelSmall.f(ff, scale),
        displayLargeEmphasized.f(ff, scale), displayMediumEmphasized.f(ff, scale), displaySmallEmphasized.f(ff, scale), headlineLargeEmphasized.f(ff, scale), headlineMediumEmphasized.f(ff, scale),
        headlineSmallEmphasized.f(ff, scale), titleLargeEmphasized.f(ff, scale), titleMediumEmphasized.f(ff, scale), titleSmallEmphasized.f(ff, scale), bodyLargeEmphasized.f(ff, scale),
        bodyMediumEmphasized.f(ff, scale), bodySmallEmphasized.f(ff, scale), labelLargeEmphasized.f(ff, scale), labelMediumEmphasized.f(ff, scale), labelSmallEmphasized.f(ff, scale),
    )
}

/** Material 3 Expressive Google Sans Flex typography for editorial surfaces like Orion Wrapped. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun expressiveTypography(scale: Float = 1f): Typography = typography(GoogleSansFlex, scale).run {
    copy(
        displayLargeEmphasized = displayLargeEmphasized.copy(fontFamily = GoogleSansFlexDisplay, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.5).sp),
        displayMediumEmphasized = displayMediumEmphasized.copy(fontFamily = GoogleSansFlexDisplay, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.4).sp),
        displaySmallEmphasized = displaySmallEmphasized.copy(fontFamily = GoogleSansFlexDisplay, fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp),
        headlineLargeEmphasized = headlineLargeEmphasized.copy(fontFamily = GoogleSansFlexDisplay, fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp),
        headlineMediumEmphasized = headlineMediumEmphasized.copy(fontFamily = GoogleSansFlexDisplay, fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp),
        headlineSmallEmphasized = headlineSmallEmphasized.copy(fontFamily = GoogleSansFlexDisplay, fontWeight = FontWeight.Bold),
        titleLargeEmphasized = titleLargeEmphasized.copy(fontFamily = GoogleSansFlex, fontWeight = FontWeight.Bold),
    )
}

/** "Disable Animations": every M3 and Orion motion token snaps. */
private object InstantMotion : MotionScheme {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = snap()
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OrionTheme(s: Settings, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val follow = s.theme == "system" && !s.isOled
    val theme = when {
        follow -> if (androidx.compose.foundation.isSystemInDarkTheme()) "dark" else "light"
        s.isOled -> "oled"
        else -> s.theme
    }
    val dyn = s.materialYouEnabled && Build.VERSION.SDK_INT >= 31
    // Theme objects are remembered: fresh instances on every Settings change re-ran the whole tree through these static locals.
    val colors = remember(theme, dyn, s.palette, s.customPalettes) {
        if (!dyn) palette(s.palette, s.customPalettes).scheme(theme) else (if (theme == "light") dynamicLightColorScheme(ctx) else dynamicDarkColorScheme(ctx)).let {
            when (theme) {
                "oled" -> it.copy(background = Color.Black, surface = Color.Black, surfaceDim = Color.Black, surfaceContainerLowest = Color.Black, surfaceContainerLow = lerp(Color.Black, it.surfaceContainerLow, .5f))
                "dusk" -> it.dusk()
                else -> it
            }
        }
    }
    val first = remember { Fonts.cached(ctx, s.appFont, s) }
    val ff by produceState(first, s.appFont, s.customFonts) { value = Fonts.load(ctx, s.appFont, s) }
    val fontScale = (s.fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(0.80f, 1.35f)
    val type = remember(ff, fontScale) { typography(ff, fontScale) }
    val motion = remember(s.disableAnimations) { if (s.disableAnimations) InstantMotion else MotionScheme.expressive() }
    // Bar icons follow Orion's own theme, not the system's: a dark Orion on a light-mode phone kept dark icons on a dark page
    val view = androidx.compose.ui.platform.LocalView.current; val light = colors.isLight
    if (!view.isInEditMode) androidx.compose.runtime.SideEffect {
        (view.context as? android.app.Activity)?.window?.let { w ->
            androidx.core.view.WindowCompat.getInsetsController(w, view).run { isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light }
        }
    }
    CompositionLocalProvider(LocalFontScale provides fontScale) {
        MaterialExpressiveTheme(colorScheme = colors, motionScheme = motion, typography = type, content = content)
    }
}

val ColorScheme.isLight get() = background.luminanceApprox() > .5f
private fun Color.luminanceApprox() = .299f * red + .587f * green + .114f * blue
