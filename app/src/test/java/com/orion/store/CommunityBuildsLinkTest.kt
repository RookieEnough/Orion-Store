package com.orion.store

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.orion.store.data.*
import com.orion.store.ui.MainViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** Issue #417: the catalog lists only a few files of a repository many apps share, and the page of every other app said there was no link. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class CommunityBuildsLinkTest {
    private val store = ViewModelStore()

    @After fun clear() = store.clear()

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(o: Any, name: String): T = o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o) as T

    @Test fun appMissingFromTheCatalogListGetsItsLinkFromTheHost() {
        val vm = MainViewModel(ApplicationProvider.getApplicationContext<Application>())
        store.put("vm", vm)
        assertTrue("the default is what hid the link", vm.s.stableOnly)
        val path = "grininja/community-builds"
        fun file(n: String) = Triple(n, "https://gitlab.com/x/$n", 1_000L)
        // What the catalog has: files of other apps only
        val catalog = listOf(CatalogProcessor.Release("latest", "Morphe APKs", false, "2026-12-15T00:51:10Z", listOf(file("youtube-universal-morphe-v21.35.448.apk"))))
        val (h1, h2) = OrionDataPlane.shardOf(path)
        val repo = field<Any>(vm, "repo")
        val epoch = field<Long>(repo, "bucketEpoch")
        field<ConcurrentHashMap<String, Any>>(repo, "bucketCache")["$epoch|${Defaults.DATA_BASE}releases/$h1/$h2.json"] = mapOf(path to catalog)
        // What GitLab has
        val live = catalog + CatalogProcessor.Release("latest", "Morphe APKs", false, "2026-12-27T20:38:54Z", listOf(file("telegram-universal-morphe-patches-v13.4.6.apk")))
        val key = "gitlab:gitlab.com:$path"
        field<ConcurrentHashMap<String, Any>>(vm, "upstreamRepoResults")[key] = live
        field<ConcurrentHashMap<String, Any>>(vm, "upstreamRepoChecked")[key] = System.currentTimeMillis()

        val telegram = AppItem(id = "telegram-revanced", name = "Telegram Morphe", packageName = "org.telegram.messenger", repoUrl = "https://gitlab.com/Grininja/community-builds",
            gitlabRepo = "Grininja/community-builds", releaseKeyword = "telegram")
        vm.upd { it.copy(importedApps = listOf(telegram)) }

        val url = CoroutineScope(Dispatchers.Main).async { vm.ensureReleaseUrl(telegram) }
        val end = System.currentTimeMillis() + 15_000
        while (!url.isCompleted && System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)); Thread.sleep(10) }

        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        assertEquals("https://gitlab.com/x/telegram-universal-morphe-patches-v13.4.6.apk", url.getCompleted())
        // The page reads the stored app, so the result has to be applied as well
        assertEquals("13.4.6", vm.d.importedApps.single().version)
    }

    @Test fun emptyCachedUpstreamResultDoesNotMarkMissingAppAsUpstreamResolved() {
        val vm = MainViewModel(ApplicationProvider.getApplicationContext<Application>())
        store.put("vm2", vm)
        val path = "grininja/community-builds"
        fun file(n: String) = Triple(n, "https://gitlab.invalid/x/$n", 1_000L)
        val catalog = listOf(CatalogProcessor.Release("latest", "Morphe APKs", false, "2026-12-15T00:51:10Z", listOf(file("youtube-universal-morphe-v21.35.448.apk"))))
        val (h1, h2) = OrionDataPlane.shardOf(path)
        val repo = field<Any>(vm, "repo")
        val epoch = field<Long>(repo, "bucketEpoch")
        field<ConcurrentHashMap<String, Any>>(repo, "bucketCache")["$epoch|${Defaults.DATA_BASE}releases/$h1/$h2.json"] = mapOf(path to catalog)
        // Simulate an earlier cached result for the shared repo that did not include Telegram (offline/non-routable domain)
        val key = "gitlab:gitlab.invalid:$path"
        field<ConcurrentHashMap<String, Any>>(vm, "upstreamRepoResults")[key] = emptyList<CatalogProcessor.Release>()
        field<ConcurrentHashMap<String, Any>>(vm, "upstreamRepoChecked")[key] = System.currentTimeMillis()

        val telegram = AppItem(id = "telegram-revanced", name = "Telegram Morphe", packageName = "org.telegram.messenger", repoUrl = "https://gitlab.invalid/Grininja/community-builds",
            gitlabRepo = "Grininja/community-builds", gitlabDomain = "gitlab.invalid", releaseKeyword = "telegram")
        vm.upd { it.copy(importedApps = listOf(telegram)) }

        val url = CoroutineScope(Dispatchers.Main).async { vm.ensureReleaseUrl(telegram) }
        val end = System.currentTimeMillis() + 15_000
        while (!url.isCompleted && System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)); Thread.sleep(10) }

        val resolved = field<MutableSet<String>>(vm, "libraryUpstreamResolved")
        assertTrue("telegram-revanced must not be locked as upstream-resolved when no version was found", "telegram-revanced" !in resolved)
    }
}
