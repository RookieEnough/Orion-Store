package com.orion.store

import com.orion.store.data.AppItem
import com.orion.store.data.AppVariant
import com.orion.store.data.CatalogProcessor
import com.orion.store.data.InstalledBuild
import com.orion.store.data.Orbit
import com.orion.store.data.OrbitApp
import com.orion.store.platform.PkgInfo
import com.orion.store.data.Settings
import com.orion.store.data.VersionOption
import com.orion.store.data.availableUpdates
import com.orion.store.data.hasAvailableUpdate
import com.orion.store.data.toItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Releases whose name or files do not line up with the version the phone reports. Names and numbers are the real ones. */
class UpdateVersionMismatchTest {
    private fun release(v: String, date: String, tag: String = "", type: String = "Stable") =
        VersionOption(type, v, date, listOf(AppVariant("arm64-v8a", "https://example.com/$v.apk", name = "app-$v-arm64-v8a.apk")), tag)
    private fun app(vararg v: VersionOption) = AppItem(id = "nagram", name = "Nagram", packageName = "xyz.nextalone.nagram", latestVersion = v.first().version, availableVersions = v.toList())

    private val v1261 = release("13.2.2.1261", "2026-11-30T08:48:53Z", "1261")
    private val v1268 = release("13.4.6.1268", "2026-12-30T14:50:56Z", "1268")
    private val nagram = app(v1268, v1261)

    // region #435: Nagram's release is 13.4.6.1268, its APK says versionName 13.4.6 and versionCode 1268
    @Test fun aReleaseNamedWithItsVersionCodeIsNotOfferedAgainOnceInstalled() {
        assertFalse(hasAvailableUpdate(nagram, "13.4.6", installedVersionCode = 1268))
        // Also with the record an install leaves behind
        assertFalse(hasAvailableUpdate(nagram, "13.4.6", build = InstalledBuild("13.4.6", offered = "13.4.6.1268"), installedVersionCode = 1268))
    }

    @Test fun theUpdatesListDropsItToo() {
        val s = Settings(installedVersions = mapOf("nagram" to "13.4.6"))
        val now = java.time.Instant.parse("2026-12-31T12:00:00Z").toEpochMilli()
        fun offered(code: Long, name: String) = availableUpdates(listOf(nagram), s.copy(installedVersions = mapOf("nagram" to name)), now,
            mapOf("xyz.nextalone.nagram" to PkgInfo(true, name, versionCode = code))).map { it.id }
        assertEquals(emptyList<String>(), offered(1268, "13.4.6"))
        assertEquals(listOf("nagram"), offered(1261, "13.2.2"))
    }

    @Test fun aNewerBuildOfTheSameVersionIsStillOffered() {
        val rebuilt = app(release("13.4.6.1270", "2027-01-02T00:00:00Z", "1270"), v1268, v1261)
        assertTrue(hasAvailableUpdate(rebuilt, "13.4.6", installedVersionCode = 1268))
        assertFalse(hasAvailableUpdate(rebuilt, "13.4.6", installedVersionCode = 1270))
        assertTrue(hasAvailableUpdate(nagram, "13.2.2", installedVersionCode = 1261))
        // The installed build left the list: nothing proves it is the same one
        assertTrue(hasAvailableUpdate(app(v1268), "13.4.6", installedVersionCode = 1267))
    }

    @Test fun aVersionEndingInZeroMatchesAsWell() {
        assertFalse(hasAvailableUpdate(app(release("13.0.0.1255", "2026-10-25", "1255")), "13.0.0", installedVersionCode = 1255))
    }

    @Test fun aReleaseNamedOnlyByItsVersionCodeMatchesAsWell() {
        // Orbit reads the version from the tag, which is just "1268"
        val orbit = app(release("1268", "2026-12-30", "1268"), release("1261", "2026-11-30", "1261"))
        assertFalse(hasAvailableUpdate(orbit, "13.4.6", installedVersionCode = 1268))
        assertTrue(hasAvailableUpdate(orbit, "13.2.2", installedVersionCode = 1261))
    }

    @Test fun aSmallPatchNumberIsNeverTakenForAVersionCode() {
        assertTrue(hasAvailableUpdate(app(release("1.2.1", "2026-12-30")), "1.2", installedVersionCode = 1))
        assertTrue(hasAvailableUpdate(app(release("1.2.7", "2026-12-30")), "1.2", installedVersionCode = 7))
    }
    // endregion

    // region #403: from 7.0.1 on every Helper for Morphe release also has a debug APK, and GitHub lists that one first
    private fun helper(v: String, date: String, debug: Boolean = true) = CatalogProcessor.Release("v$v", "Release v$v", false, date,
        listOfNotNull("apk-download-helper-v$v-debug.apk".takeIf { debug }, "apk-download-helper-v$v.apk").map { Triple(it, "https://example.com/$it", 1L) })
    private val helperReleases = listOf(helper("7.5.0", "2026-12-22"), helper("7.3.1", "2026-12-14"), helper("7.0.1", "2026-11-25"), helper("7.0.0", "2026-11-25", debug = false))
    private fun entry(latest: Boolean) = OrbitApp("orbit:helper", "https://github.com/rushiranpise/helper-for-morphe", verifyLatestTag = latest)

    @Test fun aDebugApkBesideTheReleaseDoesNotHideTheRelease() {
        for (latest in listOf(false, true)) {
            val versions = Orbit.versionsOf(entry(latest), helperReleases)
            assertEquals("verifyLatestTag=$latest", listOf("7.5.0", "7.3.1", "7.0.1", "7.0.0"), versions.map { it.version })
            assertEquals("7.5.0", entry(latest).copy(versions = versions).toItem().latestVersion)
        }
    }

    @Test fun aReleaseWithOnlyADebugApkStaysHidden() {
        val only = CatalogProcessor.Release("v8.0.0", "Release v8.0.0", false, "2026-12-30", listOf(Triple("helper-v8.0.0-debug.apk", "https://example.com/d.apk", 1L)))
        assertEquals("7.5.0", Orbit.versionsOf(entry(true), listOf(only) + helperReleases).first().version)
    }
    // endregion
}
