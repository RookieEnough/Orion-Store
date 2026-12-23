package com.orion.store

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.orion.store.data.*
import com.orion.store.ui.Store
import com.orion.store.ui.MainViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Issue #396: handing an installed app to Orbit and taking it back, including the sync that reads the phone in between. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class OrbitHandOffTest {
    private val models = ViewModelStore()

    /** Stops the view model's background work, so it does not run on into the next test. */
    @After fun stop() { models.clear(); shadowOf(Looper.getMainLooper()).idle() }

    private fun waitFor(what: String, check: () -> Boolean) {
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            if (check()) return
            Thread.sleep(50)
        }
        throw AssertionError("Timed out: $what")
    }

    @Test fun handOffAndRemovalSurviveTheInstalledSync() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val pkg = "com.example.demo396"
        shadowOf(ctx.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg; versionName = "1.0.0"
            applicationInfo = ApplicationInfo().apply { packageName = pkg; name = "Demo"; flags = ApplicationInfo.FLAG_INSTALLED }
        })
        val version = VersionOption("Stable", "1.0.0", "2026-12-01", listOf(AppVariant("Universal", "https://example.com/demo.apk", 1L, "demo.apk")), "v1.0.0")
        val app = AppItem(id = "demo-396", name = "Demo", packageName = pkg, repoUrl = "https://github.com/example/demo396", version = "1.0.0", latestVersion = "1.0.0", availableVersions = listOf(version))
        // The entry exists already, without a package, so the hand off reuses it and needs no network.
        val entry = Orbit.fromCatalogApp(app, 1L)!!.copy(packageName = null)
        val vm = MainViewModel(ctx).also { models.put("vm", it) }
        Store.data.update { it.copy(importedApps = listOf(app), orbit = listOf(entry)) }
        vm.set { it.copy(installedVersions = mapOf(app.id to "1.0.0"), resolvedPackageNames = mapOf(app.id to pkg)) }
        waitFor("data") { vm.d.orbit.isNotEmpty() && vm.d.importedApps.isNotEmpty() }

        vm.handOffCatalogToOrbit(app)
        // Only the sync writes a build record here, so one appearing means the sync has run.
        waitFor("sync after hand off") { entry.id in vm.s.installedBuilds }
        assertEquals("1.0.0", vm.s.installedVersions[entry.id])
        assertFalse(app.id in vm.s.installedVersions)
        assertTrue(vm.s.appManage.isEmpty())

        vm.orbitRemove(entry.id)
        waitFor("sync after removal") { app.id in vm.s.installedBuilds && app.id in vm.s.installedVersions }
        assertEquals("1.0.0", vm.s.installedVersions[app.id])
        assertTrue(isManaged(app.id, vm.s))
        assertTrue(vm.s.orbitHandOffs.isEmpty())
    }
}
