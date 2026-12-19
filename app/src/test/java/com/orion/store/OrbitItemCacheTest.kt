package com.orion.store

import com.orion.store.data.AppVariant
import com.orion.store.data.OrbitApp
import com.orion.store.data.OrbitItemCache
import com.orion.store.data.Settings
import com.orion.store.data.VersionOption
import com.orion.store.data.daysFor
import com.orion.store.data.toItem
import com.orion.store.data.withCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Orbit entries are turned into store items once, and again only when something they are made of changes. */
class OrbitItemCacheTest {
    private val now = java.time.Instant.parse("2026-12-10T12:00:00Z").toEpochMilli()
    private val day = 86_400_000L

    private fun release(v: String, date: String, type: String = "Stable") =
        VersionOption(version = v, date = date, type = type, variants = listOf(AppVariant(arch = "Universal", url = "https://example.com/$v.apk")))
    private fun entry(n: Int, vararg v: VersionOption) = OrbitApp("orbit:$n", "https://github.com/o/app$n", name = "App $n", versions = v.toList())
    private val orbit = List(3) { entry(it, release("1.1.0", "2026-12-08"), release("1.0.0", "2026-11-01")) }

    @Test fun nothingIsBuiltAgainWhenADownloadStartsOrAnAppIsInstalled() {
        val cache = OrbitItemCache(); val first = cache.items(orbit, Settings(), now)
        val later = Settings(appStreams = mapOf("orbit:0" to "Stable", "catalog" to "Beta"), installedVersions = mapOf("orbit:1" to "1.0.0"))
        assertSame(first, cache.items(orbit, later, now))
    }

    @Test fun onlyTheChangedEntryIsBuiltAgain() {
        val cache = OrbitItemCache(); val before = cache.items(orbit, Settings(), now).list
        val changed = orbit.toMutableList().also { it[1] = it[1].copy(name = "Renamed") }
        val after = cache.items(changed, Settings(), now)
        assertSame(before[0], after.list[0]); assertSame(before[2], after.list[2])
        assertEquals("Renamed", after.byId["orbit:1"]?.name)
        assertEquals(listOf("orbit:0", "orbit:2"), cache.items(orbit - orbit[1], Settings(), now).list.map { it.id })
    }

    @Test fun releaseSettingsStillDecideWhatIsOffered() {
        val pre = listOf(entry(1, release("2.0.0-beta1", "2026-12-09", "Beta"), release("1.0.0", "2026-11-01")))
        val cache = OrbitItemCache()
        for (s in listOf(Settings(), Settings(orbitIncludePre = true), Settings(orbitIncludePre = true, appStreams = mapOf("orbit:1" to "Beta")), Settings(orbitMinAgeDays = 7), Settings()))
            assertEquals(pre[0].toItem(s.daysFor(pre[0]), s.orbitStreamOf(pre[0]), now, s.orbitIncludePre), cache.items(pre, s, now).list.single())
    }

    @Test fun aReleaseWaitingOutItsAgeShowsUpOnTheRightDay() {
        val cache = OrbitItemCache(); val s = Settings(orbitMinAgeDays = 3)
        val early = cache.items(orbit, s, now)
        assertEquals("1.0.0", early.list[0].latestVersion)
        assertSame(early, cache.items(orbit, s, now + 3_600_000L))
        val ripe = cache.items(orbit, s, now + day)
        assertNotSame(early, ripe)
        assertEquals("1.1.0", ripe.list[0].latestVersion)
    }

    @Test fun aFinishedCheckKeepsWhatTheUserEdited() {
        val checked = orbit[0].copy(versions = listOf(release("2.0.0", "2026-12-10")), checkedAt = now, name = "From source", downloads = 7)
        val edited = orbit[0].copy(name = "My name", tags = listOf("mine"), paused = true)
        val merged = edited.withCheck(checked)!!
        assertEquals(edited.copy(versions = checked.versions, checkedAt = now, downloads = 7), merged)
        assertNull(edited.copy(url = "https://github.com/o/other").withCheck(checked))
        assertNull(edited.copy(includePre = true).withCheck(checked))
    }
}
