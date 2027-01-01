package com.orion.store

import com.orion.store.data.SOURCE_LAG_DAYS
import com.orion.store.data.parseSourceLag
import org.junit.Assert.*
import org.junit.Test

class SourceLagTest {
    private fun release(created: String, published: String, vararg assets: Pair<String, String>) = """
        {"tag_name":"v1.1.3","html_url":"https://github.com/o/r/releases/tag/v1.1.3",
         "created_at":"$created","published_at":"$published",
         "assets":[${assets.joinToString(",") { (n, d) -> """{"name":"$n","browser_download_url":"https://github.com/o/r/releases/download/v1.1.3/$n","updated_at":"$d"}""" }}]}
    """.trimIndent()

    @Test fun apkMonthsNewerThanTheTaggedCommitIsFlagged() {
        // Tag points at a commit from September, the APK is uploaded in late December
        val lag = parseSourceLag(release("2026-09-05T10:00:00Z", "2026-12-27T10:00:00Z", "app-1.1.3.apk" to "2026-12-27T10:05:00Z"))
        assertNotNull(lag)
        assertEquals(113L, lag!!.days)
        assertEquals("https://github.com/o/r/releases/tag/v1.1.3", lag.url)
    }

    @Test fun releaseBuiltFromItsOwnCommitIsNotFlagged() {
        assertNull(parseSourceLag(release("2026-12-27T09:00:00Z", "2026-12-27T10:00:00Z", "app.apk" to "2026-12-27T10:05:00Z")))
    }

    @Test fun shortGapBelowTheThresholdIsNotFlagged() {
        val published = java.time.Instant.parse("2026-09-05T10:00:00Z").plus(java.time.Duration.ofDays(SOURCE_LAG_DAYS - 1)).toString()
        assertNull(parseSourceLag(release("2026-09-05T10:00:00Z", published, "app.apk" to published)))
    }

    @Test fun apkReuploadedLaterToAnOldReleaseCounts() {
        val lag = parseSourceLag(release("2026-09-05T10:00:00Z", "2026-09-05T11:00:00Z", "app.apk" to "2026-12-27T10:00:00Z"))
        assertNotNull(lag)
    }

    @Test fun onlyInstallableFilesDecide() {
        // A checksum re-uploaded months later says nothing about the APK
        assertNull(parseSourceLag(release("2026-09-05T10:00:00Z", "2026-09-05T11:00:00Z",
            "app.apk" to "2026-09-05T11:00:00Z", "app.apk.sha256" to "2026-12-27T10:00:00Z")))
    }

    @Test fun releaseWithoutApksOrDatesIsIgnored() {
        assertNull(parseSourceLag(release("2026-09-05T10:00:00Z", "2026-12-27T10:00:00Z", "notes.txt" to "2026-12-27T10:00:00Z")))
        assertNull(parseSourceLag(release("", "2026-12-27T10:00:00Z", "app.apk" to "2026-12-27T10:00:00Z")))
        assertNull(parseSourceLag("not json"))
    }
}
