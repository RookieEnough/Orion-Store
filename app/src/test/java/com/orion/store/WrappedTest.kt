package com.orion.store

import com.orion.store.data.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar

class WrappedTest {
    private fun ts(year: Int, monthOneBased: Int, day: Int = 12, hour: Int = 12): Long =
        Calendar.getInstance().apply {
            clear()
            set(year, monthOneBased - 1, day, hour, 0, 0)
        }.timeInMillis

    @Test fun monthKeysAndRolloverHandleYearBoundary() {
        val nov = ts(2026, 11, 15)
        val dec = ts(2026, 12, 1)
        val jan = ts(2026, 1, 5)
        assertEquals("2026-11", yearMonthKey(nov))
        assertEquals("2026-12", yearMonthKey(dec))
        assertEquals("2026-01", yearMonthKey(jan))

        assertEquals("2026-11", previousMonthKey("2026-12"))
        assertEquals("2025-12", previousMonthKey("2026-01"))
        assertNull(previousMonthKey("invalid"))
        assertNull(previousMonthKey("2026-13"))
    }

    @Test fun tracksAllSixMonthlyMetricsAndPreventsDoubleCounting() {
        val t0 = ts(2026, 11, 10, 10)
        val nextDay = ts(2026, 11, 11, 10)
        var s = Settings().ensureWrappedBaseline()

        // 1. Watch 3 ads (>= 30s apart): 3 * 40 XP + unlocks "Backer"
        s = s.incrementAdWatch(t0)
        s = s.incrementAdWatch(t0 + Xp.AD_GAP_MS)
        s = s.incrementAdWatch(t0 + 2 * Xp.AD_GAP_MS)

        // 2. Downloads: 2 distinct apps added to library (+10 XP each), duplicate download of app_a in same month does not inflate count
        s = s.recordMonthlyDownload("app_a", newInLibrary = true, now = t0)
        s = s.recordMonthlyDownload("app_a", newInLibrary = false, now = nextDay)
        s = s.recordMonthlyDownload("app_b", newInLibrary = true, now = nextDay)

        // 3. App submissions (+100 XP) vs leaderboard submission (no app submitted count) vs change request (+100 XP)
        s = s.registerSubmission(nextDay, isApp = true)
        s = s.registerSubmission(nextDay, isApp = false) // Leaderboard entry: grants 100 XP, does not count as app submission
        s = s.registerChangeRequest(nextDay)

        // 4. Mini-game XP (+45) + unlocked badges across Quest, Dino, Tier, Secret
        s = s.addGameXP(45.0, nextDay)
        s = s.unlockBadge("Dino Rookie", nextDay)
        s = s.unlockBadge("Bronze Wings", nextDay)
        s = s.unlockLegend(nextDay)
        s = s.withDevUnlocked(true, nextDay)
        // Toggling Dev Mode off and back on cannot double-award "Dev Mode"
        s = s.withDevUnlocked(false, nextDay + 1_000)
        s = s.withDevUnlocked(true, nextDay + 2_000)

        val stats = s.monthlyWrapped["2026-11"]
        assertNotNull(stats)
        // XP = 3*40 (ads) + 2*10 (downloads) + 2*100 (app + leaderboard subs) + 100 (change request) + 45 (game) = 485
        assertEquals(485L, stats!!.xpEarned)
        assertEquals(3, stats.adsWatched)
        assertEquals(2, stats.appsDownloaded)
        assertEquals(listOf("app_a", "app_b"), stats.downloadedAppIds)
        assertEquals(1, stats.appsSubmitted)
        assertEquals(1, stats.appChangesSubmitted)
        assertEquals(
            listOf("Backer", "Dino Rookie", "Bronze Wings", "Legend", "Dev Mode"),
            stats.unlockedBadges,
        )
    }

    @Test fun theRecapOpensOncePerMonthOnLaunch() {
        // Launching on 2 January opens December's recap; marking it seen (what the auto-open does) stops it recurring that week.
        val dec = ts(2026, 12, 18)
        var s = Settings().ensureWrappedBaseline().recordMonthlyDownload("app_a", newInLibrary = true, now = dec)
        val jan2 = ts(2027, 1, 2, 9)
        assertEquals("2026-12", s.wrappedMonthToPrompt(jan2))
        s = s.markWrappedSeen("2026-12")
        assertNull(s.wrappedMonthToPrompt(jan2))
        assertNull(s.wrappedMonthToPrompt(ts(2027, 1, 6, 9)))
        // Next month end the following month's recap comes up by itself
        s = s.recordMonthlyDownload("app_b", newInLibrary = true, now = ts(2027, 1, 20))
        assertEquals("2027-01", s.wrappedMonthToPrompt(ts(2027, 2, 1, 8)))
    }
    @Test fun wrappedEntryLivesOnlyInTheWeekAfterAMonthEnds() {
        // Month end: December 2026 recap exists. The entry belongs on screen during 1-7 January, and nowhere else.
        val withDec = Settings().ensureWrappedBaseline()
            .recordMonthlyDownload("app_a", newInLibrary = true, now = ts(2026, 12, 20))
        assertTrue(withDec.wrappedEntryVisible(ts(2027, 1, 1, 9)))
        assertTrue(withDec.wrappedEntryVisible(ts(2027, 1, 7, 23)))
        assertFalse(withDec.wrappedEntryVisible(ts(2027, 1, 8, 0)))
        assertFalse(withDec.wrappedEntryVisible(ts(2027, 1, 20, 12)))
        // A month with no activity has no recap to show
        val quiet = Settings().ensureWrappedBaseline()
        assertFalse(quiet.wrappedEntryVisible(ts(2027, 1, 3, 12)))
        // Developer override keeps it visible on demand, even in the middle of the month or with no recap at all
        assertTrue(withDec.copy(wrappedAlwaysVisible = true).wrappedEntryVisible(ts(2027, 1, 25, 12)))
        assertTrue(quiet.copy(wrappedAlwaysVisible = true).wrappedEntryVisible(ts(2027, 6, 10, 12)))
        // The launch prompt follows the same window, so a hidden entry is never announced
        assertNotNull(withDec.wrappedMonthToPrompt(ts(2027, 1, 2, 10)))
        assertNull(withDec.wrappedMonthToPrompt(ts(2027, 1, 12, 10)))
    }
    @Test fun wrappedHistoryIsBoundedSoSettingsStaySmall() {
        // Settings is serialised whole on every change: without retention the month map and the id list grow forever.
        var s = Settings().ensureWrappedBaseline()
        for (m in 0 until 30) {
            val month = 2024 + (m / 12)
            s = s.recordMonthlyDownload("app_$m", newInLibrary = true, now = ts(month, (m % 12) + 1, 15))
        }
        assertEquals(24, s.monthlyWrapped.size)
        assertFalse("2024-01" in s.monthlyWrapped.keys)
        assertTrue("2026-01" in s.monthlyWrapped.keys)

        // A month keeps its unique-download counter, while the id list used to de-duplicate is capped
        var s2 = Settings().ensureWrappedBaseline()
        val nov = ts(2026, 11, 15)
        for (i in 0 until 520) s2 = s2.recordMonthlyDownload("bulk_$i", newInLibrary = true, now = nov)
        val stats = s2.monthlyWrapped.getValue("2026-11")
        assertEquals(520, stats.appsDownloaded)
        assertEquals(500, stats.downloadedAppIds.size)
    }

    @Test fun wrappedPromptIsShownOncePerMonth() {
        val dec = ts(2026, 12, 4)
        var s = Settings().ensureWrappedBaseline()
            .recordMonthlyDownload("app_a", newInLibrary = true, now = ts(2026, 11, 20))
        assertEquals("2026-11", s.wrappedMonthToPrompt(dec))
        s = s.markWrappedPrompted("2026-11")
        assertNull(s.wrappedMonthToPrompt(dec))
        // Opening it afterwards still counts as seen, and never prompts that month again
        s = s.markWrappedSeen("2026-11")
        assertNull(s.wrappedMonthToPrompt(dec))
        // A month without activity is never offered
        val nov = ts(2026, 11, 2)
        assertEquals(null, s.markWrappedSeen("2026-10").wrappedMonthToPrompt(nov))
    }
    @Test fun sameAppDownloadedInNextMonthCountsSeparatelyForNextMonth() {
        val nov = ts(2026, 11, 20)
        val dec = ts(2026, 12, 3)
        var s = Settings().ensureWrappedBaseline()
        s = s.recordMonthlyDownload("org.fdroid.app", newInLibrary = true, now = nov)
        s = s.recordMonthlyDownload("org.fdroid.app", newInLibrary = false, now = dec)

        assertEquals(1, s.monthlyWrapped["2026-11"]?.appsDownloaded)
        assertEquals(10L, s.monthlyWrapped["2026-11"]?.xpEarned)
        assertEquals(1, s.monthlyWrapped["2026-12"]?.appsDownloaded)
        assertEquals(0L, s.monthlyWrapped["2026-12"]?.xpEarned)
    }

    @Test fun cosmeticUnlockAddsCosmeticXpAndBadgeToCurrentMonth() {
        val nov = ts(2026, 11, 14)
        // User starts with 49/50 on neon and 50/50? Wait: pre-populate 49/50 neon, 50/50 gold?
        // Actually neon + gold both needed for "Icon Collector": give 50/50 gold and 49/50 neon BEFORE baseline
        var s = Settings(
            adWatchCount = 99,
            unlockTarget = "neon",
            unlockProgress = mapOf("gold" to 100, "neon" to 49),
        ).ensureWrappedBaseline()

        // 50th ad for "neon" completes both neon+gold -> unlocks "Icon Collector" (+150 XP) and "Merge Tamer" (Wait: ad 100!)
        s = s.incrementAdWatch(nov)
        val stats = s.monthlyWrapped["2026-11"]!!
        assertEquals(Xp.AD.toLong() + Xp.COSMETIC.toLong(), stats.xpEarned)
        assertTrue("Icon Collector" in stats.unlockedBadges)
    }

    @Test fun preUpgradeBadgesAreNotBackfilledIntoCurrentMonth() {
        val dec = ts(2026, 12, 5)
        // Simulate pre-upgrade user who already earned Backer (3 ads) and Legend before Wrapped existed
        val preUpgrade = Settings(
            adWatchCount = 4,
            isLegend = true,
            wrappedSnapshotInitialized = false,
        )
        val synced = preUpgrade.ensureWrappedBaseline()
        assertTrue(synced.wrappedSnapshotInitialized)
        assertTrue(synced.monthlyWrapped.isEmpty())
        assertTrue("Backer" in synced.wrappedSnapshotBadges)
        assertTrue("Legend" in synced.wrappedSnapshotBadges)

        // Watching ad 5 and 6 unlocks "Supernova" -> ONLY Supernova counts in 2026-12
        val after = synced.incrementAdWatch(dec).incrementAdWatch(dec + Xp.AD_GAP_MS)
        assertEquals(listOf("Supernova"), after.monthlyWrapped["2026-12"]?.unlockedBadges)
    }

    @Test fun automaticPromptTriggersOncePerCompletedPriorMonth() {
        val nov = ts(2026, 11, 22)
        val dec = ts(2026, 12, 1)
        val jan = ts(2027, 1, 2)

        var s = Settings().ensureWrappedBaseline().incrementAdWatch(nov)
        // While still in November, no popup (2026-10 had no activity)
        assertNull(s.wrappedMonthToPrompt(nov))

        // On December 1st, 2026-11 is ready
        assertEquals("2026-11", s.wrappedMonthToPrompt(dec))

        // Once prompted, does not repeat on subsequent app opens in December
        val prompted = s.markWrappedPrompted("2026-11")
        assertNull(prompted.wrappedMonthToPrompt(dec))

        // Closing Wrapped marks seen; still does not re-trigger
        val seen = prompted.markWrappedSeen("2026-11")
        assertNull(seen.wrappedMonthToPrompt(dec))
        assertTrue("2026-11" in seen.wrappedSeenMonths)

        // Activity in December prompts cleanly in January
        val decActive = seen.registerSubmission(dec)
        assertEquals("2026-12", decActive.wrappedMonthToPrompt(jan))
    }

    @Test fun monthlyWrappedJsonRoundTripPreservesAllFields() {
        val nov = ts(2026, 11, 18)
        val s = Settings().ensureWrappedBaseline()
            .incrementAdWatch(nov)
            .recordMonthlyDownload("app1", true, nov)
            .registerSubmission(nov)
            .registerChangeRequest(nov)
            .unlockBadge("Dino Rookie", nov)
            .markWrappedSeen("2026-11")

        val jsonCodec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val encoded = jsonCodec.encodeToString(Settings.serializer(), s)
        val decoded = jsonCodec.decodeFromString(Settings.serializer(), encoded)
        assertEquals(s.monthlyWrapped, decoded.monthlyWrapped)
        assertEquals(s.wrappedSnapshotInitialized, decoded.wrappedSnapshotInitialized)
        assertEquals(s.wrappedSnapshotBadges, decoded.wrappedSnapshotBadges)
        assertEquals(s.wrappedSeenMonths, decoded.wrappedSeenMonths)
    }

    @Test fun closingLiveMonthPreviewDoesNotSuppressFutureAutoPrompt() {
        val nov = ts(2026, 11, 22)
        val dec = ts(2026, 12, 1)

        val s = Settings().ensureWrappedBaseline().incrementAdWatch(nov)
        // Previewing an in-progress month mid-month must NOT mark it as finished/seen
        val afterPreviewClose = s.markCompletedWrappedSeen("2026-11", nov)
        assertFalse("2026-11" in afterPreviewClose.wrappedSeenMonths)
        assertEquals("2026-11", afterPreviewClose.wrappedMonthToPrompt(dec))

        // Once December arrives and November is completed, closing marks it seen
        val afterFinalClose = afterPreviewClose.markCompletedWrappedSeen("2026-11", dec)
        assertTrue("2026-11" in afterFinalClose.wrappedSeenMonths)
        assertNull(afterFinalClose.wrappedMonthToPrompt(dec))
    }
}
