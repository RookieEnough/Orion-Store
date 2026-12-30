package com.orion.store

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.imageDecoderEnabled
import coil3.request.allowHardware
import com.orion.store.data.*
import com.orion.store.platform.AppTracker
import com.orion.store.platform.Downloads
import com.orion.store.ui.*
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

/** Issue #426: MicroG 8 is `app.morphe.android.gms`, and builds patched before it still need `app.revanced.android.gms`. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class MicroGTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val models = ViewModelStore()

    /** Stops the view model's background work, so it does not run on into the next test. */
    @After fun stop() { models.clear(); shadowOf(Looper.getMainLooper()).idle() }

    private fun model() = MainViewModel(app).also { models.put("vm", it) }

    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val newPush = "app.morphe.android.c2dm.permission.RECEIVE"
    private val oldPush = "app.revanced.android.c2dm.permission.RECEIVE"

    private fun pump(ms: Long = 500) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        rule.mainClock.advanceTimeBy(ms)
    }

    private fun pkg(name: String, vararg permissions: String) = PackageInfo().apply {
        packageName = name; versionName = "1.0"
        applicationInfo = ApplicationInfo().also { it.packageName = name; it.flags = ApplicationInfo.FLAG_INSTALLED }
        requestedPermissions = arrayOf(*permissions)
    }

    private fun install(name: String, vararg permissions: String) = shadowOf(app.packageManager).installPackage(pkg(name, *permissions))

    /** A file Android reads as an APK of [name] that asks for [permissions]. */
    private fun apk(name: String, vararg permissions: String): File {
        val f = File(app.cacheDir, "$name.apk").apply { writeBytes(byteArrayOf(0x50, 0x4B, 3, 4) + ByteArray(200)) }
        shadowOf(app.packageManager).setPackageArchiveInfo(f.absolutePath, pkg(name, *permissions))
        return f
    }

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    private fun dialogsAfterDownload(): Int {
        SingletonImageLoader.setUnsafe { ImageLoader.Builder(it).allowHardware(false).imageDecoderEnabled(false).build() }
        val vm = model()
        vm.set { it.copy(soundEnabled = false) }
        val item = AppItem(id = "youtube-revanced", name = "YouTube Morphe", packageName = "app.morphe.android.youtube", latestVersion = "21.0",
            downloadUrl = "https://example.com/youtube.apk")
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalVm provides vm, LocalS provides vm.s, LocalD provides vm.d, LocalWidthClass provides WidthClass.COMPACT) {
                OrionTheme(vm.s) { Surface { DetailScreen(vm, item) } }
            }
        }
        pump()
        rule.onAllNodesWithText("Download").onFirst().performClick()
        pump()
        return rule.onAllNodesWithText("MicroG required").fetchSemanticsNodes().size
    }

    @Test fun downloadAsksForMicroGWhenThereIsNone() = assertEquals(1, dialogsAfterDownload())

    @Test fun downloadAcceptsTheNewMicroG() { install(MICROG_NEW); assertEquals(0, dialogsAfterDownload()) }

    @Test fun downloadAcceptsTheOldMicroG() { install(MICROG_OLD); assertEquals(0, dialogsAfterDownload()) }

    @Test fun aBuildNamesTheMicroGItNeeds() {
        assertEquals(MICROG_NEW, microGNeeded(listOf("android.permission.INTERNET", newPush)))
        assertEquals(MICROG_OLD, microGNeeded(listOf(oldPush)))
        // An ordinary Google app uses Play services
        assertNull(microGNeeded(listOf("com.google.android.c2dm.permission.RECEIVE")))
        assertNull(microGNeeded(emptyList()))
    }

    @Test fun theDownloadedFileIsCheckedAgainstTheInstalledMicroG() {
        val tracker = AppTracker(app)
        val photos = apk("app.morphe.android.apps.photos", oldPush); val youtube = apk("app.morphe.android.youtube", newPush)
        install(MICROG_NEW)
        assertEquals(MICROG_OLD, tracker.missingMicroG(photos))
        assertNull(tracker.missingMicroG(youtube))
        install(MICROG_OLD)
        assertNull(tracker.missingMicroG(photos))
    }

    @Test fun nothingIsSaidWhenItWouldNotHelp() {
        val tracker = AppTracker(app)
        // MicroG itself, and an app without MicroG
        assertNull(tracker.missingMicroG(apk(MICROG_NEW, newPush)))
        assertNull(tracker.missingMicroG(apk("com.example.plain", "android.permission.INTERNET")))
        // An update that needs the same MicroG as the version already in use
        install("app.morphe.android.youtube", oldPush)
        assertNull(tracker.missingMicroG(apk("app.morphe.android.youtube", oldPush)))
        // An update that moves to the new MicroG does say so
        assertEquals(MICROG_NEW, tracker.missingMicroG(apk("app.morphe.android.youtube", newPush)))
    }

    @Test fun installStopsWithTheMicroGDialog() {
        val vm = model()
        vm.set { it.copy(soundEnabled = false) }
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        install(MICROG_NEW)
        val f = Downloads.file("photos-test.apk")!!
        f.parentFile?.mkdirs(); f.writeBytes(byteArrayOf(0x50, 0x4B, 3, 4) + ByteArray(200))
        shadowOf(app.packageManager).setPackageArchiveInfo(f.absolutePath, pkg("app.morphe.android.apps.photos", oldPush))
        try {
            vm.installFile(AppItem(id = "google-photos-revanced", name = "Photos Morphe", packageName = "app.morphe.android.apps.photos"), f.name)
            repeat(100) { if (vm.installIssue == null) { Thread.sleep(20); pump(50) } }
            assertEquals("Photos Morphe needs another MicroG", vm.installIssue?.title)
            assertEquals(MICROG_OLD, vm.installIssue?.microG)
            assertEquals(f.name, vm.installIssue?.retry)
        } finally { f.delete() }
    }
}
