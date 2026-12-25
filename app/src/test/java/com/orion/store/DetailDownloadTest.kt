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
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.imageDecoderEnabled
import coil3.request.allowHardware
import com.orion.store.data.*
import com.orion.store.ui.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Issue #338: Download on an app that is not installed goes straight to the version shown, not to the version list. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class DetailDownloadTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun pump(ms: Long = 500) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        rule.mainClock.advanceTimeBy(ms)
    }

    private fun release(type: String, version: String, date: String) = VersionOption(
        type, version, date,
        listOf("arm64-v8a", "armeabi-v7a").map { AppVariant(it, "https://example.com/$version-$it.apk", 1_000L, "demo-$version-$it.apk") },
        tag = "v$version",
    )

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @Test fun downloadOpensTheFilesOfTheShownVersion() {
        SingletonImageLoader.setUnsafe {
            ImageLoader.Builder(it).allowHardware(false).imageDecoderEnabled(false).build()
        }
        val vm = MainViewModel(ApplicationProvider.getApplicationContext<Application>())
        vm.set { it.copy(soundEnabled = false) }
        // The beta is listed first, so taking the first entry instead of the shown one would be caught.
        val demo = AppItem(
            id = "demo-338", name = "Demo", packageName = "com.example.demo338", latestVersion = "2.0.0",
            downloadUrl = "https://example.com/2.0.0-arm64-v8a.apk",
            availableVersions = listOf(
                release("Beta", "3.0.0-beta1", "2026-12-20T00:00:00Z"),
                release("Stable", "2.0.0", "2026-12-10T00:00:00Z"),
                release("Stable", "1.0.0", "2026-11-10T00:00:00Z"),
            ),
        )
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides vm.s,
                LocalD provides vm.d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(vm.s) { Surface { DetailScreen(vm, demo) } }
            }
        }
        pump()

        rule.onAllNodesWithText("Download").onFirst().performClick()
        pump()

        assertEquals(0, rule.onAllNodesWithText("Choose your release channel").fetchSemanticsNodes().size)
        rule.onNodeWithText("Device architecture").assertExists()
        // Once in the page's Version cell, once as the picker's target
        assertEquals(2, rule.onAllNodesWithText("2.0.0").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("3.0.0-beta1").fetchSemanticsNodes().size)
    }
}
