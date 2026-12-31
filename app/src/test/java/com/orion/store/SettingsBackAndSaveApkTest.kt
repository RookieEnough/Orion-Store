package com.orion.store

import android.app.Application
import android.os.Environment
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.imageDecoderEnabled
import coil3.request.allowHardware
import com.orion.store.data.*
import com.orion.store.platform.Downloads
import com.orion.store.ui.*
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

/** #439: the optional back arrow also shows in Settings. #379: a downloaded APK can be saved to Downloads before it is installed. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class SettingsBackAndSaveApkTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val models = ViewModelStore()
    private val savedSettings = Store.settings.value
    private val savedData = Store.data.value
    private val name = "demo-379-1.0.0.apk"
    private val demo = AppItem(id = "demo-379", name = "Demo", packageName = "com.example.demo379", latestVersion = "1.0.0", downloadUrl = "https://example.com/$name")
    private val save = "Export APK to Downloads"

    @After fun tearDown() {
        models.clear()
        Store.settings.update { savedSettings }
        Store.data.update { savedData }
        runCatching { Downloads.file(name)?.delete() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun pump(ms: Long = 800) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        rule.mainClock.advanceTimeBy(ms)
    }

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    private fun createVm(): MainViewModel {
        SingletonImageLoader.setUnsafe { ImageLoader.Builder(it).allowHardware(false).imageDecoderEnabled(false).build() }
        return MainViewModel(ApplicationProvider.getApplicationContext<Application>()).also { vm ->
            models.put("vm", vm)
            vm.set { it.copy(soundEnabled = false) }
        }
    }

    private fun show(vm: MainViewModel, content: @Composable () -> Unit) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val s by vm.settings.collectAsState()
            val d by vm.data.collectAsState()
            CompositionLocalProvider(LocalVm provides vm, LocalS provides s, LocalD provides d, LocalWidthClass provides WidthClass.COMPACT) {
                OrionTheme(s) { Surface { content() } }
            }
        }
        pump()
    }

    private fun arrows() = rule.onAllNodesWithContentDescription("Back").fetchSemanticsNodes().size

    @Test fun settingsShowTheArrowOnlyWhenItIsTurnedOn() {
        val vm = createVm()
        vm.set { it.copy(showDetailBackArrow = false) }
        vm.open(Overlay.SETTINGS)
        show(vm) { SettingsScreen(vm) }
        assertEquals(0, arrows())
        vm.set { it.copy(showDetailBackArrow = true) }
        pump()
        assertEquals(1, arrows())
    }

    @Test fun theArrowLeavesAPageThenSettings() {
        val vm = createVm()
        vm.set { it.copy(showDetailBackArrow = true) }
        vm.open(Overlay.SETTINGS)
        vm.settingsMenu = "network"
        show(vm) { SettingsScreen(vm) }
        rule.onNodeWithContentDescription("Back").performClick()
        pump(); pump()
        assertEquals("none", vm.settingsMenu)
        assertTrue(Overlay.SETTINGS in vm.overlays)
        rule.onNodeWithContentDescription("Back").performClick()
        pump()
        assertFalse(Overlay.SETTINGS in vm.overlays)
    }

    private fun publicCopies() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        .listFiles { f: File -> f.name.startsWith("demo-379") }.orEmpty().toList()

    private fun staged(vm: MainViewModel): File {
        Downloads.attach(ApplicationProvider.getApplicationContext())
        publicCopies().forEach { it.delete() }
        return Downloads.file(name)!!.also { f -> f.writeText("apk bytes"); vm.upd { it.copy(readyToInstall = mapOf(demo.id to name)) } }
    }

    private fun waitForCopy() { repeat(100) { if (publicCopies().any { it.length() > 0 }) { pump(100); return }; Thread.sleep(20); pump(20) } }

    @Test fun aReadyApkIsSavedFromTheAppPageAndCanStillBeInstalled() {
        val vm = createVm(); val file = staged(vm)
        show(vm) { DetailScreen(vm, demo) }
        rule.onNodeWithContentDescription(save).performClick()
        waitForCopy()
        assertEquals(listOf("apk bytes"), publicCopies().map { it.readText() })
        assertTrue("Install needs the file", file.exists())
        assertEquals(name, vm.d.readyToInstall[demo.id])
    }

    @Test fun aReadyApkIsSavedFromTheDownloadsSheetEvenWhenItsAppIsUnknown() {
        val vm = createVm(); val file = staged(vm)
        show(vm) { DownloadsSheet(vm) {} }
        pump()
        rule.onNodeWithContentDescription(save).performClick()
        waitForCopy()
        assertEquals(1, publicCopies().size)
        assertTrue(file.exists())
    }

    @Test fun anApkLeftOverAfterItsInstallIsStillMoved() {
        val vm = createVm(); val file = staged(vm)
        vm.upd { it.copy(readyToInstall = emptyMap()) }
        vm.exportApk(demo, name)
        repeat(100) { if (file.exists()) { Thread.sleep(20); pump(20) } }
        assertEquals(1, publicCopies().size)
        assertFalse(file.exists())
    }
}
