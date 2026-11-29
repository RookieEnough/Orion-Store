package com.orion.store

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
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

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class RelayClickTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun pump(ms: Long = 300) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        rule.mainClock.advanceTimeBy(ms)
    }

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @Test fun clickingRelayAppOpensDetailWithoutCrash() {
        SingletonImageLoader.setUnsafe {
            ImageLoader.Builder(it).allowHardware(false).imageDecoderEnabled(false).build()
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val summary = ShizuAppSummary(
            slug = "hail",
            name = "Hail",
            description = "Freeze Android apps using Shizuku.",
            categorySlug = "apps",
            packageName = "com.aistra.hail",
            url = "https://github.com/aistra0528/Hail",
            authorName = "aistra0528",
            isRecommended = true,
            stars = 4200,
        )
        val cats = listOf(ShizuCategoryNode(slug = "apps", name = "Apps", appCount = 1))
        vm.shizuCache = ShizuCache(fetchedAt = System.currentTimeMillis(), apps = listOf(summary), categories = cats)
        vm.set { it.copy(storeLayout = "modern", soundEnabled = false) }
        rule.mainClock.autoAdvance = false

        rule.setContent {
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides vm.s,
                LocalD provides vm.d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(vm.s) {
                    Surface {
                        RelayTab(vm, PaddingValues(0.dp))
                        vm.selectedApp?.let { selected ->
                            DetailScreen(vm, selected)
                        }
                    }
                }
            }
        }
        pump(400)

        rule.onAllNodesWithText("Hail").onFirst().performClick()
        pump(400)

        assertEquals("shizu:hail", vm.selectedApp?.id)
        rule.onAllNodesWithText("About this app").onFirst().assertIsDisplayed()

        // Simulate asynchronous detail fetch completing while DetailScreen is open
        val detail = ShizuAppDetail(
            slug = "hail",
            name = "Hail",
            description = "Freeze Android apps using Shizuku.",
            fullDescription = "Hail freezes and hides apps without root using Shizuku.",
            categorySlug = "apps",
            packageName = "com.aistra.hail",
            versionName = "1.8.0",
            url = "https://github.com/aistra0528/Hail",
            authorName = "aistra0528",
            usageMarkdown = "## Shizuku Usage\nUses **UserService** to disable packages.",
            changelog = "### v1.8.0\nImproved Shizuku binder handling.",
            downloads = listOf(
                ShizuDownload(
                    apkUrl = "https://example.com/Hail-v1.8.0-arm64-v8a.apk",
                    abi = "arm64-v8a",
                    size = 4_200_000L,
                    primary = true,
                )
            ),
        )
        vm.selectedApp = ShizuRepo.toAppItem(summary, detail, cats)
        pump(400)

        rule.onAllNodesWithText("How it uses Shizuku").onFirst().assertIsDisplayed()
        rule.onAllNodesWithText("What's new").onFirst().assertIsDisplayed()
    }
}
