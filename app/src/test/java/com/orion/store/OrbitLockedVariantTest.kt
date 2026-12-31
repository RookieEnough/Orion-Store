package com.orion.store

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.imageDecoderEnabled
import coil3.request.allowHardware
import com.orion.store.data.*
import com.orion.store.ui.*
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Issue #437: with a locked variant, files that Orbit's own APK filter leaves out stay out of the choice. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class OrbitLockedVariantTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val models = ViewModelStore()
    private val savedSettings = Store.settings.value
    private val savedData = Store.data.value

    /** Settings are shared by all tests in the run, so they go back to what they were. */
    @After fun tearDown() {
        models.clear()
        Store.settings.update { savedSettings }
        Store.data.update { savedData }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private val lock = Settings(lockVariant = true, preferredVariant = "ARMv8a")
    private fun file(flavor: String, abi: String) = if (flavor == "github") "YTDLnis-1.9.2-$abi-release-github.apk" else "YTDLnis-1.9.2-$flavor-$abi-release.apk"
    private val release = CatalogProcessor.Release("v1.9.2", "", false, "2026-12-20T00:00:00Z",
        listOf("izzy", "fdroid", "github").flatMap { f -> listOf("arm64-v8a", "armeabi-v7a", "x86_64").map { file(f, it) } }.map { Triple(it, "https://example.com/$it", 1_000L) })
    private fun version(filter: String) = Orbit.versionsOf(OrbitApp(Orbit.PREFIX + "ytdlnis", "https://github.com/deniscerri/ytdlnis", apkFilter = filter), listOf(release)).single()
    private fun urls(list: List<AppVariant>) = list.map { it.name }

    @Test fun theFilterDecidesTheFlavorAndTheLockTheArchitecture() {
        val github = version("YTDLnis.*github")
        assertEquals(3, github.variants.size); assertEquals(6, github.secondaryVariants.size)
        assertEquals(file("github", "arm64-v8a"), lockedVariantPick(github.variants, github.secondaryVariants, lock, FormFactor.PHONE, strictFilter = true)?.name)
        assertNull("a catalog app still asks", lockedVariantPick(github.variants, github.secondaryVariants, lock, FormFactor.PHONE))

        // The github build ranks above fdroid, but the user asked for fdroid
        val fdroid = version("YTDLnis.*fdroid")
        val (shown, hidden) = lockedPickerSplit(fdroid.variants, fdroid.secondaryVariants, lock, FormFactor.PHONE, strictFilter = true)
        assertEquals(listOf(file("fdroid", "arm64-v8a")), urls(shown))
        assertEquals("nothing becomes unreachable", 8, hidden.size)

        // Two flavors pass the filter: the user still chooses, between those two only
        val two = version("fdroid|izzy")
        assertNull(lockedVariantPick(two.variants, two.secondaryVariants, lock, FormFactor.PHONE, strictFilter = true))
        assertEquals(setOf(file("fdroid", "arm64-v8a"), file("izzy", "arm64-v8a")), urls(lockedPickerSplit(two.variants, two.secondaryVariants, lock, FormFactor.PHONE, strictFilter = true).first).toSet())

        // The filter keeps no build of the locked architecture: show what it keeps, not a build it left out
        val x86 = version("github.*").let { v -> v.copy(variants = v.variants.filter { "x86" in it.name || "v7a" in it.name }) }
        assertEquals(urls(x86.variants), urls(lockedPickerSplit(x86.variants, x86.secondaryVariants, lock, FormFactor.PHONE, strictFilter = true).first))
    }

    private fun pump(ms: Long = 500) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)); rule.mainClock.advanceTimeBy(ms) }

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    private fun tapDownload(id: String, v: VersionOption): MainViewModel {
        SingletonImageLoader.setUnsafe { ImageLoader.Builder(it).allowHardware(false).imageDecoderEnabled(false).build() }
        val vm = MainViewModel(ApplicationProvider.getApplicationContext<Application>()).also { models.put("vm", it) }
        // Wi-Fi only, without Wi-Fi: Download stops at the question about mobile data, which names the file it was going to fetch
        vm.set { it.copy(soundEnabled = false, wifiOnly = true, lockVariant = true, preferredVariant = "ARMv8a") }
        val app = AppItem(id = id, name = "YTDLnis", packageName = "com.example.ytdlnis437", latestVersion = "1.9.2", downloadUrl = v.variants.first().url, availableVersions = listOf(v))
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalVm provides vm, LocalS provides vm.s, LocalD provides vm.d, LocalWidthClass provides WidthClass.COMPACT) {
                OrionTheme(vm.s) { Surface { DetailScreen(vm, app) } }
            }
        }
        pump()
        rule.onAllNodesWithText("Download").onFirst().performClick()
        pump(); pump()
        return vm
    }
    private fun pickerOpen() = rule.onAllNodesWithText("Device architecture").fetchSemanticsNodes().isNotEmpty()

    @Test fun orbitDownloadsTheOnlyMatchWithoutAsking() {
        val vm = tapDownload(Orbit.PREFIX + "ytdlnis", version("YTDLnis.*github"))
        assertEquals("https://example.com/" + file("github", "arm64-v8a"), vm.wifiAsk?.second)
        assertTrue(!pickerOpen())
    }

    @Test fun orbitPickerKeepsFilteredFilesHidden() {
        val vm = tapDownload(Orbit.PREFIX + "ytdlnis", version("fdroid|izzy"))
        assertNull(vm.wifiAsk); assertTrue(pickerOpen())
        rule.onNodeWithText("Show all APKs (7 hidden)").assertExists()
    }

    @Test fun catalogAppsStillAskAboutTheFlavor() {
        val vm = tapDownload("ytdlnis-437", version("YTDLnis.*github"))
        assertNull(vm.wifiAsk); assertTrue(pickerOpen())
        rule.onNodeWithText("Show all APKs (6 hidden)").assertExists()
    }
}
