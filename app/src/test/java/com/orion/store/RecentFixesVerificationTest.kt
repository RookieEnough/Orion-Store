package com.orion.store

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipeDown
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** End-to-end verification tests for recent fixes (#416 toggle, #407 Lightbox, #418 manifest/deepLink/share, #387/#390 menu). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class RecentFixesVerificationTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val models = ViewModelStore()
    private val savedSettings = Store.settings.value
    private val savedData = Store.data.value

    @After fun tearDown() {
        models.clear()
        Store.settings.update { savedSettings }
        Store.data.update { savedData }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun pump(ms: Long = 400) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        rule.mainClock.advanceTimeBy(ms)
    }

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    private fun createVm(): MainViewModel {
        SingletonImageLoader.setUnsafe {
            ImageLoader.Builder(it).allowHardware(false).imageDecoderEnabled(false).build()
        }
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        return MainViewModel(ctx).also {
            models.put("vm-${System.nanoTime()}", it)
            it.set { s -> s.copy(soundEnabled = false) }
        }
    }

    @Test fun detailBackArrowDefaultsOffAndFollowsSetting() {
        val vm = createVm()
        assertEquals(false, Settings().showDetailBackArrow)
        val demo = AppItem(
            id = "demo-back",
            name = "BackDemo",
            packageName = "com.example.backdemo",
            latestVersion = "1.0.0",
            githubRepo = "example/backdemo",
        )
        vm.selectedApp = demo
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val s by vm.settings.collectAsState()
            val d by vm.data.collectAsState()
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides s,
                LocalD provides d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(s) { Surface { DetailScreen(vm, demo) } }
            }
        }
        pump()
        assertEquals(0, rule.onAllNodesWithContentDescription("Back").fetchSemanticsNodes().size)

        vm.set { it.copy(showDetailBackArrow = true) }
        pump()
        rule.onNodeWithContentDescription("Back").assertExists().performClick()
        pump()
        assertNull(vm.selectedApp)
    }

    @Test fun detailOverflowMenuCopiesPackageVersionAndShowsRepoAction() {
        val vm = createVm()
        val demo = AppItem(
            id = "demo-menu",
            name = "MenuDemo",
            packageName = "com.example.menucheck",
            latestVersion = "2.1.0",
            githubRepo = "example/menudemo",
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
        val cm = ApplicationProvider.getApplicationContext<Application>()
            .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        rule.onNodeWithContentDescription("More options").performClick()
        pump()
        rule.onNodeWithText("Open source repository").assertExists()
        rule.onNodeWithText("Copy package name").performClick()
        pump()
        assertEquals("com.example.menucheck", cm.primaryClip?.getItemAt(0)?.text?.toString())

        rule.onNodeWithContentDescription("More options").performClick()
        pump()
        rule.onNodeWithText("Copy version").performClick()
        pump()
        assertEquals("MenuDemo v2.1.0", cm.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test fun lightboxRespectsImmersiveSettingAndTogglesChromeOnTap() {
        val vm = createVm()
        vm.set { it.copy(immersive = false) }
        var closed = false
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides vm.s,
                LocalD provides vm.d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(vm.s) {
                    Lightbox(listOf("https://example.com/1.png", "https://example.com/2.png"), 0) { closed = true }
                }
            }
        }
        pump()
        // With immersive OFF (#407), Close button and page indicator stay visible immediately.
        rule.onNodeWithContentDescription("Close").assertExists()
        rule.onNodeWithText("1 / 2").assertExists()

        // Tapping screenshot toggles bars & chrome off (allow double-tap timeout + fadeOut).
        rule.onNodeWithContentDescription("Screenshot 1").performTouchInput { click(center) }
        pump(1200)
        assertEquals(0, rule.onAllNodesWithContentDescription("Close").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("1 / 2").fetchSemanticsNodes().size)

        // Tapping again restores Close button and counter, and clicking Close invokes onClose.
        rule.onNodeWithContentDescription("Screenshot 1").performTouchInput { click(center) }
        pump(1200)
        rule.onNodeWithContentDescription("Close").assertExists().performClick()
        pump()
        assertTrue(closed)
    }

    @Test fun lightboxStartsHiddenWhenImmersiveAndSupportsPullToDismiss() {
        val vm = createVm()
        vm.set { it.copy(immersive = true, disableAnimations = true) }
        var closed = false
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides vm.s,
                LocalD provides vm.d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(vm.s) {
                    Lightbox(listOf("https://example.com/1.png", "https://example.com/2.png"), 0) { closed = true }
                }
            }
        }
        pump()
        assertEquals(0, rule.onAllNodesWithContentDescription("Close").fetchSemanticsNodes().size)
        // Single tap reveals chrome when immersive started true
        rule.onNodeWithContentDescription("Screenshot 1").performTouchInput { click(center) }
        pump(500)
        rule.onNodeWithContentDescription("Close").assertExists()

        // Pulling down past 96dp threshold dismisses Lightbox (#416)
        rule.onNodeWithContentDescription("Screenshot 1").performTouchInput { swipeDown(startY = 200f, endY = 900f, durationMillis = 250) }
        pump(300)
        assertTrue("Expected pull-down swipe to close Lightbox", closed)
    }

    @Test fun lookAndFeelToggleFlipsShowDetailBackArrow() {
        val vm = createVm()
        vm.settingsMenu = "visuals"
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val s by vm.settings.collectAsState()
            val d by vm.data.collectAsState()
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides s,
                LocalD provides d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(s) { Surface { SettingsScreen(vm) } }
            }
        }
        pump(800)
        val row = rule.onNodeWithText("Back arrow on app pages")
        row.assertExists()
        row.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        pump(300)
        assertTrue("Expected Look & feel toggle to enable showDetailBackArrow", vm.s.showDetailBackArrow)
    }

    @Test fun obtainiumAddLinksResolveInManifestDeepLinkAndShareSheet() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val target = "https://github.com/IacobIonut01/ReFra"
        val addUri = Uri.parse("obtainium://add/$target")
        val viewIntent = Intent(Intent.ACTION_VIEW, addUri).addCategory(Intent.CATEGORY_BROWSABLE)
        val activities = ctx.packageManager.queryIntentActivities(viewIntent, 0)
        // Robolectric's parsed merged manifest should match OrionActivity for obtainium://add
        val matched = activities.any { it.activityInfo?.name?.endsWith("OrionActivity") == true }
        assertTrue("Expected OrionActivity to handle obtainium://add, got: ${activities.map { it.activityInfo?.name }}", matched)

        val vm = createVm()
        vm.deepLink(addUri)
        assertEquals(Tab.ORBIT, vm.tab)
        assertEquals(target, vm.orbitIncoming?.singleOrNull()?.url)

        vm.orbitIncoming = null
        vm.tab = Tab.ANDROID
        // Ensure whenLoaded runs immediately in handleSharedText
        Store.data.update { it.copy(apps = listOf(AppItem(id = "seed", name = "Seed", packageName = "com.seed.app"))) }
        pump()
        vm.handleSharedText("https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/$target")
        pump()
        assertEquals(Tab.ORBIT, vm.tab)
        assertNotNull(vm.orbitIncoming)
        assertEquals(target, vm.orbitIncoming?.singleOrNull()?.url)
    }

    @Test fun obtainiumOpenAndRefreshActOnAppsInOrbit() {
        val one = OrbitApp("orbit:one", "https://github.com/a/one", name = "One", packageName = "com.a.one")
        // Added by link: the package is only known from the installed APK
        val two = OrbitApp("orbit:two", "https://github.com/a/two", name = "Two")
        val vm = createVm()
        Store.data.update { it.copy(orbit = listOf(one, two)) }
        vm.set { it.copy(resolvedPackageNames = it.resolvedPackageNames + (two.id to "com.a.two")) }
        fun link(l: String) { vm.selectedApp = null; vm.tab = Tab.ANDROID; vm.deepLink(Uri.parse(l)) }

        link("obtainium://open?id=com.a.one")
        assertEquals(Tab.ORBIT, vm.tab); assertEquals(one.id, vm.selectedApp?.id)
        link("obtainium://open?id=com.a.two")
        assertEquals(two.id, vm.selectedApp?.id)
        // Not in Orbit, or no id: stays where the user was
        listOf("obtainium://open?id=com.a.three", "obtainium://open", "obtainium://refresh?id=com.a.three").forEach {
            link(it)
            assertEquals(it, Tab.ANDROID, vm.tab); assertNull(it, vm.selectedApp); assertEquals(it, false, vm.orbitRefreshing)
        }
        assertNull(vm.orbitIncoming)

        link("obtainium://refresh?id=com.a.one")
        assertEquals(Tab.ORBIT, vm.tab); assertTrue(vm.orbitRefreshing)
        val vmAll = createVm()
        vmAll.tab = Tab.ANDROID
        vmAll.deepLink(Uri.parse("obtainium://refresh"))
        assertEquals(Tab.ORBIT, vmAll.tab); assertTrue(vmAll.orbitRefreshing)
    }

    @Test fun dockCoachNeverSoftLocksAndSwipeUpSwitchesImmediately() {
        val vm = createVm()
        vm.set {
            it.copy(
                navDock = "pill",
                dock2Enabled = true,
                doubleDockGuideSeen = false,
                aiButton = true,
                dockStyle = "stacked",
                disableAnimations = true,
            )
        }
        vm.navShown = false
        vm.activeDock = 0
        vm.dockCoach = true
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val s by vm.settings.collectAsState()
            val d by vm.data.collectAsState()
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides s,
                LocalD provides d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(s) { OrionRoot(vm) }
            }
        }
        pump(600)
        // AI star hides while coach is active so it cannot overlap the coach card (#419).
        assertEquals(0, rule.onAllNodesWithContentDescription("Orion AI").fetchSemanticsNodes().size)
        // Tapping Got it dismisses the coach cleanly and marks it seen.
        rule.onNodeWithText("Got it").assertExists().performClick()
        pump(300)
        assertEquals(false, vm.dockCoach)
        assertTrue(vm.s.doubleDockGuideSeen)

        // Re-open coach and drag upward directly on the coach card without lifting (simulates OS gesture cancellation mid-drag).
        vm.dockCoach = true
        vm.activeDock = 0
        pump(400)
        rule.onNodeWithText("Swipe up on the dock to switch").performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(0f, -120f))
            cancel()
        }
        pump(300)
        assertEquals(1, vm.activeDock)
        assertEquals(false, vm.dockCoach)
        // AI star returns once the coach closes.
        assertEquals(1, rule.onAllNodesWithContentDescription("Orion AI").fetchSemanticsNodes().size)

        // Swiping down directly on the pill dock returns to dock 0 before pointer-up too.
        rule.onNodeWithText("Orbit").performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 120f))
            cancel()
        }
        pump(300)
        assertEquals(0, vm.activeDock)
    }

    @Test fun dockActionSettingsAndProfileHideMatchingHeaderIcon() {
        assertEquals("profile", Settings().withDockAction("profile").dockAction)
        val vm = createVm()
        vm.set {
            it.copy(
                navDock = "pill",
                dock2Enabled = true,
                doubleDockGuideSeen = true,
                dockAction = "none",
                userProfile = UserProfile(name = "Rookie"),
                disableAnimations = true,
            )
        }
        vm.navTo(Tab.ANDROID)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val s by vm.settings.collectAsState()
            val d by vm.data.collectAsState()
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides s,
                LocalD provides d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(s) { OrionRoot(vm) }
            }
        }
        pump(500)
        assertEquals(1, rule.onAllNodesWithContentDescription("Settings", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(1, rule.onAllNodesWithContentDescription("Profile", useUnmergedTree = true).fetchSemanticsNodes().size)

        vm.set { it.withDockAction("settings") }
        pump(500)
        assertEquals(1, rule.onAllNodesWithContentDescription("Settings", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(1, rule.onAllNodesWithContentDescription("Profile", useUnmergedTree = true).fetchSemanticsNodes().size)
        rule.onNodeWithContentDescription("Settings", useUnmergedTree = true).performClick()
        pump(300)
        assertTrue(Overlay.SETTINGS in vm.overlays)
        vm.close(Overlay.SETTINGS)
        pump(300)

        vm.set { it.withDockAction("profile") }
        pump(500)
        assertEquals(1, rule.onAllNodesWithContentDescription("Settings", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(1, rule.onAllNodesWithContentDescription("Profile", useUnmergedTree = true).fetchSemanticsNodes().size)
        rule.onNodeWithContentDescription("Profile", useUnmergedTree = true).performClick()
        pump(300)
        assertTrue(Overlay.PROFILE_STATS in vm.overlays)
    }

    @Test fun obtainiumSubmissionUsesGuidedStepUi() {
        val vm = createVm()
        vm.navTo(Tab.ANDROID)
        vm.set { it.copy(disableAnimations = true, submissionCount = 3, adWatchCount = 70) }
        seedSubmissionDraftForTest(
            repoUrl = "",
            name = "",
            author = "",
            description = "",
            icon = "",
            packageName = "",
            mode = "obtainium",
            obtainiumJson = """{"id":"com.example.demo","url":"https://github.com/owner/demo-app","name":"Demo App"}""",
            oIcon = "https://example.com/icon.png",
            oKeyword = "arm64",
            oDesc = "Clean demo app",
        )
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val s by vm.settings.collectAsState()
            val d by vm.data.collectAsState()
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides s,
                LocalD provides d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(s) { SubmissionSheet(vm) {} }
            }
        }
        pump(600)
        rule.onNodeWithText("Step 1 of 4").assertExists()
        rule.onNodeWithText("Obtainium export").assertExists()
        rule.onNodeWithText("Obtainium JSON detected.").assertExists()
        assertEquals(0, rule.onAllNodesWithText("How it appears").fetchSemanticsNodes().size)

        rule.onNodeWithText("Continue").performClick()
        pump(400)
        rule.onNodeWithText("Step 2 of 4").assertExists()
        rule.onNodeWithText("How it appears").assertExists()
        clearSubmissionDraftForTest()
    }

    @Test fun bottomSearchHeaderShowsOrionStore() {
        val vm = createVm()
        vm.navTo(Tab.ANDROID)
        vm.set { it.copy(dockAction = "search", disableAnimations = true, doubleDockGuideSeen = true) }
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val s by vm.settings.collectAsState()
            val d by vm.data.collectAsState()
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides s,
                LocalD provides d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(s) { Header(vm) }
            }
        }
        pump(300)
        rule.onNodeWithText("Orion Store").assertExists()
    }

    @Test fun metrolistRefusalShowsCustomMessageAndOpensMusicCategoryOnOk() {
        val vm = createVm()
        vm.navTo(Tab.ORBIT)
        vm.set { it.copy(disableAnimations = true, seenOrbitHello = true, doubleDockGuideSeen = true) }
        vm.orbitRefuse(Orbit.refused("https://github.com/mostafaalagamy/Metrolist", "Metrolist")!!)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val s by vm.settings.collectAsState()
            val d by vm.data.collectAsState()
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides s,
                LocalD provides d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(s) { OrionRoot(vm) }
            }
        }
        pump(500)
        rule.onNodeWithText("Orion does not want Metrolist to be added on Orion.").assertExists()
        rule.onNodeWithText("OK").performClick()
        pump(400)
        assertNull(vm.orbitRefusal)
        assertEquals(Tab.ANDROID, vm.tab)
        assertEquals("Music", vm.d.tab(Tab.ANDROID.key()).category)
    }

    @Test fun orbitSwipeSelectionSupportsSelectAllAndBatchRemove() {
        val vm = createVm()
        val apps = listOf(
            OrbitApp("orbit:a", "https://github.com/a/alpha", name = "Alpha"),
            OrbitApp("orbit:b", "https://github.com/b/beta", name = "Beta"),
            OrbitApp("orbit:c", "https://github.com/c/gamma", name = "Gamma"),
        )
        Store.data.update { it.copy(orbit = apps) }
        vm.navTo(Tab.ORBIT)
        vm.set { it.copy(disableAnimations = true, seenOrbitHello = true, doubleDockGuideSeen = true) }
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val s by vm.settings.collectAsState()
            val d by vm.data.collectAsState()
            CompositionLocalProvider(
                LocalVm provides vm,
                LocalS provides s,
                LocalD provides d,
                LocalWidthClass provides WidthClass.COMPACT,
            ) {
                OrionTheme(s) { OrionRoot(vm) }
            }
        }
        pump(500)
        rule.onNodeWithText("Alpha").performTouchInput {
            down(centerLeft + androidx.compose.ui.geometry.Offset(10f, 0f))
            moveBy(androidx.compose.ui.geometry.Offset(260f, 0f))
            up()
        }
        pump(400)
        rule.onNodeWithText("1 selected").assertExists()
        rule.onNodeWithText("Select all").assertExists().performClick()
        pump(300)
        rule.onNodeWithText("3 selected").assertExists()
        assertEquals(0, rule.onAllNodesWithText("Select all").fetchSemanticsNodes().size)
        rule.onNodeWithText("Remove selected").performClick()
        pump(400)
        assertEquals(0, vm.d.orbit.size)
    }
}
