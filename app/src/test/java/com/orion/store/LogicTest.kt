package com.orion.store

import com.orion.store.data.*
import com.orion.store.platform.ApkInsights
import com.orion.store.platform.AppTracker
import com.orion.store.platform.Verifier
import com.orion.store.ui.bundleIssueBody
import com.orion.store.ui.cleanPermName
import com.orion.store.ui.isProfane
import com.orion.store.ui.webSettingsImport

import org.junit.Assert.*
import org.junit.Test

class LogicTest {
    @Test fun verifierCommands() {
        // Every destructive command must stay scoped to the current user: a bare pm disable/uninstall would hit all users and can brick.
        (listOf(Verifier.DISABLE_CMD, Verifier.UNINSTALL_CMD) + Verifier.RESTORE_CMDS).forEach { assertTrue(it, "--user 0" in it && it.endsWith(Verifier.PKG)) }
        // Uninstall keeps the APK (-k), so Revert's install-existing can bring the component back
        assertTrue(" -k " in Verifier.UNINSTALL_CMD)
        assertTrue(Verifier.RESTORE_CMDS.first().contains("install-existing") && Verifier.RESTORE_CMDS.last().startsWith("pm enable"))
        // Documented global keys, set to their off values
        assertEquals("0", Verifier.GLOBALS.toMap()["package_verifier_enable"])
        assertEquals("0", Verifier.GLOBALS.toMap()["verifier_verify_adb_installs"])
        assertEquals("-1", Verifier.GLOBALS.toMap()["package_verifier_user_consent"])
    }

    @Test fun verifierRefusal() {
        // Success lines are not refusals
        assertNull(Verifier.refusal("Package com.google.android.verifier new state: disabled-user\n"))
        assertNull(Verifier.refusal("Success\n\n"))
        // pm prints why it refused; the popup shows that reason
        assertEquals("Cannot disable a protected package: com.google.android.verifier",
            Verifier.refusal("Exception occurred while executing 'disable-user':\njava.lang.SecurityException: Cannot disable a protected package: com.google.android.verifier\n"))
        assertEquals("Failure [DELETE_FAILED_INTERNAL_ERROR]", Verifier.refusal("Failure [DELETE_FAILED_INTERNAL_ERROR]"))
        assertEquals("Shell cannot change component state", Verifier.refusal("Error: Shell cannot change component state."))
    }

    @Test fun verifierScope() {
        val data = "Package [com.google.android.verifier]\n    codePath=/data/app/~~x/com.google.android.verifier-y"
        val system = "Package [com.google.android.verifier]\n    codePath=/system/priv-app/Verifier"
        val gone = "Unable to find package: com.google.android.verifier"
        assertEquals(Verifier.Home.DATA, Verifier.home(data))
        assertEquals(Verifier.Home.SYSTEM, Verifier.home(system))
        assertEquals(Verifier.Home.NONE, Verifier.home(gone))
        val dataSteps = Verifier.secureSteps(data, gone)
        assertTrue(dataSteps.first().startsWith("cmd appops set ${Verifier.PKG}"))
        assertTrue(dataSteps.contains(Verifier.DISABLE_CMD) && dataSteps.contains(Verifier.UNINSTALL_CMD))
        assertTrue(Verifier.secureSteps(system, gone).none { it == Verifier.UNINSTALL_CMD })
        val absent = Verifier.secureSteps(gone, gone)
        assertTrue(absent.none { it.startsWith("pm ") || it.startsWith("cmd appops") })
        assertEquals(3, absent.size)
        (dataSteps + absent).forEach {
            assertFalse(it.contains("adb shell"))
            assertFalse(it.contains("safetycore"))
            assertFalse(it.contains("set_sync_disabled"))
        }
        val files = Orbit.channelFiles("""<a href="https://cdn.example/files/App-1.2.apk">x</a>""")
        assertEquals("App-1.2.apk", files.single().second)
    }

    @Test fun apkFrameworksAndTrackers() {
        val flutter = listOf("lib/arm64-v8a/libflutter.so", "lib/arm64-v8a/libapp.so", "classes.dex")
        assertEquals(listOf("Flutter"), ApkInsights.frameworks(flutter, emptySet()))
        val rn = listOf("lib/arm64-v8a/libreactnativejni.so", "lib/arm64-v8a/libhermes.so")
        assertEquals(listOf("React Native (Hermes)", "Kotlin"), ApkInsights.frameworks(rn, setOf("kotlin/collections")))
        assertEquals(listOf("Unity (IL2CPP)"), ApkInsights.frameworks(listOf("lib/armeabi-v7a/libunity.so", "lib/armeabi-v7a/libil2cpp.so"), emptySet()))
        assertEquals(listOf("Jetpack Compose", "Kotlin"), ApkInsights.frameworks(listOf("classes.dex"), setOf("androidx/compose/runtime/internal", "kotlin")))
        // A package that merely starts with the same letters is not the framework
        assertTrue(ApkInsights.frameworks(listOf("classes.dex"), setOf("kotlinx/coroutines")).isEmpty())
        assertEquals(setOf("AppsFlyer" to "Attribution", "Google AdMob" to "Ads"),
            ApkInsights.trackers(setOf("com/appsflyer/internal", "com/google/android/gms/ads/rewarded", "com/example/app")).toSet())
        assertTrue(ApkInsights.trackers(setOf("com/appsflyerclone", "io/branchy")).isEmpty())
        assertEquals("FFmpeg", ApkInsights.knownLib("libavcodec.so")); assertNull(ApkInsights.knownLib("libzzz.so"))
        assertEquals("Code", ApkInsights.sizeGroup("classes2.dex")); assertEquals("Resources", ApkInsights.sizeGroup("resources.arsc"))
        assertEquals("Native libraries", ApkInsights.sizeGroup("lib/x86_64/liba.so")); assertEquals("Other", ApkInsights.sizeGroup("META-INF/CERT.RSA"))
        assertEquals("14", ApkInsights.androidName(34)); assertEquals("12L", ApkInsights.androidName(32)); assertEquals("10", ApkInsights.androidName(29)); assertEquals("16", ApkInsights.androidName(36))
        assertEquals("Read contacts", ApkInsights.permLabel("android.permission.READ_CONTACTS"))
    }

    @Test fun elfAlignment() {
        fun elf64(vararg aligns: Long): ByteArray {
            val b = java.nio.ByteBuffer.allocate(64 + 56 * aligns.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1))
            b.putLong(0x20, 64); b.putShort(0x36, 56); b.putShort(0x38, aligns.size.toShort())
            aligns.forEachIndexed { i, a -> b.putInt(64 + 56 * i, 1); b.putLong(64 + 56 * i + 0x30, a) }
            return b.array()
        }
        assertEquals(16_384L, ApkInsights.elfLoadAlign(elf64(65_536, 16_384)))
        assertEquals(4_096L, ApkInsights.elfLoadAlign(elf64(16_384, 4_096)))
        assertNull(ApkInsights.elfLoadAlign(ByteArray(80)))
        // Program headers cut off by the read limit: what was read still counts, nothing crashes
        assertEquals(65_536L, ApkInsights.elfLoadAlign(elf64(65_536, 4_096).copyOf(64 + 56 + 10)))
    }

    @Test fun dexTypeTable() {
        val names = listOf("Lcom/appsflyer/AppsFlyerLib;", "I", "Lkotlin/Unit;", "LTopLevel;")
        val data = java.io.ByteArrayOutputStream(); val offs = ArrayList<Int>()
        val dataStart = 0x70 + names.size * 8
        names.forEach { n -> offs += dataStart + data.size(); data.write(n.length); data.write(n.toByteArray()); data.write(0) }
        val b = java.nio.ByteBuffer.allocate(dataStart + data.size()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("dex\n035\u0000".toByteArray())
        b.putInt(0x38, names.size); b.putInt(0x3C, 0x70); b.putInt(0x40, names.size); b.putInt(0x44, 0x70 + names.size * 4)
        offs.forEachIndexed { i, o -> b.putInt(0x70 + 4 * i, o); b.putInt(0x70 + names.size * 4 + 4 * i, i) }
        b.position(dataStart); b.put(data.toByteArray())
        val pk = HashSet<String>()
        assertEquals(3, ApkInsights.dexPackages(b.array(), pk))
        assertEquals(setOf("com/appsflyer", "kotlin"), pk)
        assertEquals(0, ApkInsights.dexPackages(ByteArray(200), HashSet()))
    }

    @Test fun versions() {
        assertEquals("1.2.3", normalizeVersion("v1.2.3-beta+5"))
        assertTrue(compareVersions("1.10", "1.9") > 0)
        assertEquals(0, compareVersions("1.0", "1.0.0"))
        assertEquals(0, compareVersions(null, "1.0"))
        assertTrue(isSameVersion("v2.0", "2.0-rc"))
        assertTrue(isStoreUpdateAvailable("1.5.5", "1.6.0"))
        assertFalse(shouldForceStoreUpdate("1.5.5", "1.5.5"))
    }

    @Test fun imageLinks() {
        assertNull(explainRejectedImageLink("https://example.com/a.png"))
        assertNull(explainRejectedImageLink("https://raw.githubusercontent.com/o/r/main/x"))
        assertEquals("Link must start with http:// or https://", explainRejectedImageLink("ftp://x/a.png"))
        assertNotNull(explainRejectedImageLink("https://example.com/page"))
        assertEquals("https://raw.githubusercontent.com/o/r/main/s.png", sanitizeGitHubImageUrl("https://github.com/o/r/blob/main/s.png"))
        assertEquals("https://x.com/a.png", sanitizeGitHubImageUrl("https://x.com/a.png"))
        assertEquals("https://play-lh.googleusercontent.com/abc=h720-rw", optimizedImageUrl("https://play-lh.googleusercontent.com/abc=w526-h296", null, 720))
        assertEquals("https://play-lh.googleusercontent.com/abc=w256-h256-rw", optimizedImageUrl("https://play-lh.googleusercontent.com/abc", 256, 256))
        assertTrue(optimizedImageUrl("https://raw.githubusercontent.com/o/r/main/s.png", null, 720).startsWith("https://wsrv.nl/?url="))
    }

    @Test fun repoParsing() {
        assertEquals(RepoSource("github", "o/app", "o", "app"), parseRepoSource("https://github.com/o/app.git"))
        assertEquals(RepoSource("github", "o/app", "o", "app"), parseRepoSource("https://github.com/o/app/tree/main/src"))
        assertEquals(RepoSource("gitlab", "g/sub/app", "g", "app", "gitlab.com"), parseRepoSource("https://gitlab.com/g/sub/app/-/releases"))
        assertEquals("codeberg", parseRepoSource("https://codeberg.org/o/r")?.provider)
        assertNull(parseRepoSource("https://example.com/o/r"))
        assertNull(parseRepoSource("https://github.com/o"))
        assertEquals("com.foo.bar", extractPackageName("android {\n  namespace = \"x.y\"\n  defaultConfig { applicationId \"com.foo.bar\" }\n}"))
        assertEquals("org.x", extractPackageName("<manifest package=\"org.x\">"))
        assertEquals("My Cool App", humanizeRepoName("my-cool_app.git"))
        assertEquals("my-app-2", slugId("  My App 2!! "))
    }

    @Test fun submissionUrls() {
        val u = submissionIssueUrl("[]", 2, "Foo", "1.5.5")
        assertTrue(u.startsWith("https://github.com/RookieEnough/Orion-Data/issues/new?title="))
        assertTrue(enc("App Submission [2 Apps] - Foo") in u)
        val body = bundleIssueBody("T", "D", "fa-bolt", "c", listOf("a", "zz"), listOf(AppItem(id = "a", name = "A", packageName = "p.a")), null)
        assertTrue("- **A** (`a`) · `p.a`" in body)
        assertTrue("- zz" in body)
        assertFalse("Submitted by" in body)
        assertFalse("\n\n" in body)
    }

    @Test fun submissionIssueUrlPercentEncodesAsterisks() {
        assertEquals("%2Aalpha%2A", enc("*alpha*"))
        val u = submissionIssueUrl("[]", 1, "App*", "1.0.0")
        assertTrue(u.contains("%2A"))
        assertFalse("App*" in u.substringAfter("?title="))
    }

    @Test fun categories() {
        val music = AppItem(id = "m", name = "Tunes", description = "Listen to your album collection", category = "Music")
        val media = AppItem(id = "v", name = "Cinema", description = "Watch movies and videos", category = "Media")
        val tool = AppItem(id = "t", name = "Box", category = "Utilities", tags = listOf("Privacy"))
        assertTrue(appMatchesCategoryFilter(music, "Music"))
        assertFalse(appMatchesCategoryFilter(music, "Media"))
        assertFalse(appMatchesCategoryFilter(music, "Movies"))
        assertTrue(appMatchesCategoryFilter(media, "Media"))
        assertTrue(appMatchesCategoryFilter(media, "Movies"))
        assertTrue(appMatchesCategoryFilter(tool, "privacy")) // tag, case-insensitive
        assertTrue(appMatchesCategoryFilter(tool, "Utility")) // plural normalizes to canonical Utility
        assertTrue(appMatchesCategoryFilter(tool, "Utilities"))
        assertFalse(appMatchesCategoryFilter(tool, "Music"))
        val cards = homepageCategoryCards(listOf(music, media, tool, tool.copy(id = "t2")))
        assertEquals(1, cards.first { it.label == "Music" }.count)
        assertEquals(1, cards.first { it.label == "Media" }.count)
        assertEquals(2, cards.first { it.label == "Utility" }.count)
        assertEquals(listOf("All", "Media", "Music", "Utility"), availableFilterCategories(listOf(music, media, tool)))
        assertEquals(listOf("All", "Utility", "Media", "Music"), availableFilterCategories(listOf(music, media, tool, tool.copy(id = "t2"))))
    }

    @Test fun catalogCacheRoundTrip() {
        val c = CatalogCache(listOf(AppItem(id = "a", name = "A", variants = listOf(AppVariant("ARM64", "https://x/a.apk", 42)))), null, "GitHub")
        assertEquals(c, json.decodeFromString(CatalogCache.serializer(), json.encodeToString(CatalogCache.serializer(), c)))
    }

    @Test fun carryVersionsKeepsDownloadCount() {
        // A mirror that answered once, then a refresh that could not read it: the storefront keeps the last known total
        val old = CatalogProcessor.processItem(
            AppItem(id = "a", name = "A", githubRepo = "o/r", downloadCount = 1234),
            mapOf("o/r" to listOf(CatalogProcessor.Release("v2", "v2", false, "2026-12-01T00:00:00Z",
                listOf(Triple("a.apk", "https://x/a.apk", 42L)), downloads = 1234))),
        )
        assertTrue(old.downloadCount != null && old.availableVersions.isNotEmpty())
        val fresh = AppItem(id = "a", name = "A", githubRepo = "o/r")
        val carried = CatalogProcessor.carryVersions(listOf(fresh), listOf(old)).single()
        assertEquals(1234L, carried.downloadCount)
        assertEquals(old.availableVersions, carried.availableVersions)
        // A fresh pass that has its own count still wins
        val replaced = CatalogProcessor.carryVersions(
            listOf(fresh.copy(downloadCount = 99, availableVersions = old.availableVersions)),
            listOf(old),
        ).single()
        assertEquals(99L, replaced.downloadCount)
    }

    @Test fun webCarryOver() {
        val s = webSettingsImport("""{"state":{"adWatchCount":42,"unlockedBadges":["Dino Rookie"],"theme":"dark","isLegend":true},"version":0}""", Settings())
        assertEquals(42, s.adWatchCount); assertEquals(listOf("Dino Rookie"), s.unlockedBadges); assertEquals("dark", s.theme); assertTrue(s.isLegend)
        // A clashing field type drops to the identity fields, which still carry the profile counters
        val f = webSettingsImport("""{"state":{"adWatchCount":7,"unlockedBadges":{"bad":1}}}""", Settings())
        assertEquals(7, f.adWatchCount)
        assertEquals(Settings(), webSettingsImport("not json", Settings()))
    }

    @Test fun releaseNotes() {
        val body = "# Orion Store 2.1.5\r\n\r\nIntro text.\r\n\r\n> **Updating?** Install over it.\r\n\r\n## 🔄 Hands-Free Updates\r\n\r\n" +
            "* **Updates That Install Themselves:** Turn on **Auto-update apps** in Settings.\r\n* **Safe by Design:** Checks every download.\r\n\r\n---\r\n\r\n" +
            "### Fixes\r\n- Fixed apps showing as unavailable. Your list is kept.\r\n- See [the docs](https://x.y) for `more`.\r\n## Empty section\r\n"
        val s = releaseHighlights(body)
        assertEquals(listOf("🔄 Hands-Free Updates", "Fixes"), s.map { it.title })
        assertEquals(listOf("Updates That Install Themselves", "Safe by Design"), s[0].items)
        assertEquals(listOf("Fixed apps showing as unavailable", "See the docs for more"), s[1].items)
        assertTrue(releaseHighlights("- " + "word ".repeat(40)).single().items.single().let { it.length <= 90 && it.endsWith("…") })
        val r = parseReleases("""[{"tag_name":"v2.0.5","name":"Orion-RE : The Labyrinth Update","published_at":"2026-10-14T06:47:22Z","html_url":"u","body":"- Fix"},{"draft":true,"tag_name":"x"}]""")
        assertEquals(1, r.size); assertEquals("2.0.5", r[0].version); assertEquals("The Labyrinth Update", r[0].name); assertEquals(1_791_960_442_000L, r[0].publishedAt)
    }

    @Test fun cleanNotes() {
        val md = "## What's Changed\r\n* **Fix** crash on `start` by @dev in https://github.com/a/b/pull/3 :tada:\r\n- [x] See [docs](https://x.y)\r\n![shot](https://i.png)\r\n" +
            "| a | b |\r\n```\r\ncode\r\n```\r\n## Fixes\r\n- Faster boot\r\n\r\n**Full Changelog**: https://github.com/a/b/compare/v1...v2\r\n## New Contributors\r\n* @x made it\r\nsha256 0123456789abcdef0123456789abcdef"
        assertEquals("• Fix crash on start\n• See docs\n\n## Fixes\n• Faster boot", cleanNotes(md))
    }

    @Test fun antiFarming() {
        val t = 1_790_000_000_000L
        // Ads: 30 s apart at least, AD_DAILY per rolling day, then nothing until the oldest falls out of the window
        var s = Settings()
        s = s.incrementAdWatch(t); assertEquals(1, s.adWatchCount)
        s = s.incrementAdWatch(t + 1_000); assertEquals(1, s.adWatchCount)
        repeat(30) { s = s.incrementAdWatch(t + (it + 1) * Xp.AD_GAP_MS) }
        assertEquals(Xp.AD_DAILY, s.adWatchCount); assertNotNull(s.adBlockReason(t + 40 * Xp.AD_GAP_MS))
        assertNull(s.adBlockReason(t + Xp.DAY_MS + 1)); assertEquals(Xp.AD_DAILY + 1, s.incrementAdWatch(t + Xp.DAY_MS + 1).adWatchCount)
        // Game XP: 50 per run, GAME_DAILY per day, resets the next day
        var g = Settings(); repeat(20) { g = g.addGameXP(1e9, t) }
        assertEquals(Xp.GAME_DAILY, g.gameXP); assertEquals(Xp.GAME_DAILY + 50, g.addGameXP(80.0, t + Xp.DAY_MS).gameXP)
        // Imports and leaderboard: a hand-edited save fails, real progress passes
        assertTrue(Xp.plausible(Settings(adWatchCount = 300, gameXP = 2_000, submissionCount = 12), t))
        assertFalse(Xp.plausible(Settings(adWatchCount = 999_999), t)); assertFalse(Xp.plausible(Settings(adWatchCount = -1), t))
        assertFalse(Xp.plausible(Settings(submissionCount = 1, changeRequestCount = 5), t))
    }

    @Test fun channelPackages() {
        val cs = AppItem(id = "cs", name = "CloudStream", packageName = "com.lagradost.cloudstream3")
        val installed = listOf("com.lagradost.cloudstream3.prerelease", "com.lagradost.cloudstream3.plugins.manager", "com.lagradost.cloudstream3x", "com.lagradost.cloudstream3.beta2")
        val c = packageCandidates(cs, null, installed)
        assertTrue("com.lagradost.cloudstream3.prerelease" in c); assertTrue("com.lagradost.cloudstream3.beta2" in c)
        assertFalse("com.lagradost.cloudstream3.plugins.manager" in c); assertFalse("com.lagradost.cloudstream3x" in c)
        assertEquals("com.lagradost.cloudstream3", c[0]); assertEquals("x.y", packageCandidates(cs, "x.y").first())
    }

    @Test fun aiAnswers() {
        val a = com.orion.store.platform.OrionAi.parse("<think>hmm</think>Try Metrolist [3] or ViMusic [7, 9]. **Both** are free.")
        assertEquals("Try Metrolist or ViMusic. Both are free.", a.reply); assertEquals(listOf(3, 7, 9), a.picks)
        val apps = listOf(AppItem(id = "m", name = "Metrolist", category = "Music", description = "YouTube Music client"), AppItem(id = "k", name = "Keyboard", category = "Tools"))
        assertEquals(listOf(0), com.orion.store.platform.OrionAi.matches(apps, "I want to listen to songs for free", 5))
        assertTrue(com.orion.store.platform.OrionAi.matches(apps, "hey whats orion", 5).isEmpty())
    }

    @Test fun managedAndIgnored() {
        val a = AppItem(id = "a", name = "A", latestVersion = "2.0")
        val s = Settings(installedVersions = mapOf("a" to "1.0"), installSources = mapOf("a" to "com.android.vending"))
        assertEquals(listOf(a), availableUpdates(listOf(a), s, 0))
        val skip = s.copy(skipOtherStores = true)
        assertTrue(availableUpdates(listOf(a), skip, 0).isEmpty())
        assertTrue(isManaged("a", skip.withManaged("a", true)))
        assertFalse(isManaged("a", s.withManaged("a", false)))
        assertTrue(s.withManaged("a", false).withManaged("a", true).appManage.isEmpty())
        assertTrue(isManaged("a", skip.copy(installSources = mapOf("a" to "com.google.android.packageinstaller"))))
        val now = 10L * ONE_WEEK_MS
        assertTrue(isUpdateIgnored(a, s.ignoreUpdate("a", "week", null, now), now + 1000))
        assertFalse(isUpdateIgnored(a, s.ignoreUpdate("a", "week", null, now), now + ONE_WEEK_MS))
        assertTrue(isUpdateIgnored(a, s.ignoreUpdate("a", "version", "v2.0", now), now))
        assertFalse(isUpdateIgnored(a.copy(latestVersion = "2.1"), s.ignoreUpdate("a", "version", "2.0", now), now))
    }

    @Test fun categoryWholeWords() {
        val budget = AppItem(id = "b", name = "Pocket Budget", description = "Track expenses with a simple tracker", category = "Utility")
        val player = AppItem(id = "p", name = "Tunes", description = "Offline music player and YouTube stream", category = "Music")
        assertFalse(appMatchesCategoryFilter(budget, "Music"))
        assertFalse(appMatchesCategoryFilter(player, "Media"))
        assertFalse(appMatchesCategoryFilter(player, "Movies"))
        assertTrue(appMatchesCategoryFilter(player, "Music"))
    }

    @Test fun installFailures() {
        assertTrue("uninstall" in installFailureText("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Package x signatures do not match]", "X").second)
        assertTrue("Secure Folder" in installFailureText("INSTALL_FAILED_UPDATE_INCOMPATIBLE", "X").second)
        assertEquals("Phone storage is full", installFailureText("INSTALL_FAILED_INSUFFICIENT_STORAGE", "X").first)
        assertTrue("INSTALL_FAILED_WEIRD" in installFailureText("Failure [INSTALL_FAILED_WEIRD]", "X").second)
    }

    @Test fun misc() {
        assertEquals(1, Xp.level(60)); assertEquals(2, Xp.level(61)); assertEquals(10, Xp.level(1185)); assertEquals(9, Xp.level(1184))
        assertEquals(30, Xp.level(14355)); assertEquals(50, Xp.level(55125)); assertEquals(Xp.start(50), 55125L)
        assertTrue(isProfane("b4d guy", listOf("bad")))
        assertFalse(isProfane("good", listOf("bad")))
        assertEquals("FINE LOCATION", cleanPermName("android.permission.ACCESS_FINE_LOCATION"))
    }

    @Test fun betaInstallIsNotAnUpdateFromStable() {
        val beta = VersionOption("Beta", "20261020", variants = listOf(AppVariant("Universal", "u")))
        val stable = VersionOption("Stable", "1.5.0", variants = listOf(AppVariant("Universal", "s")))
        val app = AppItem(id = "x", availableVersions = listOf(stable, beta))
        // Installed the Beta (names itself 1.4.2) through Orion: no update on its own channel, a new Beta is one
        assertFalse(hasAvailableUpdate(app, "1.4.2", "Beta", InstalledBuild("1.4.2", "20261020")))
        assertTrue(hasAvailableUpdate(app.copy(availableVersions = listOf(stable, beta.copy(version = "20261101"))), "1.4.2", "Beta", InstalledBuild("1.4.2", "20261020")))
        // No record: an exact catalog name still counts as that build
        assertFalse(hasAvailableUpdate(app, "20261020", "Beta"))
        assertTrue(hasAvailableUpdate(app, "1.4.0", "Stable"))
    }

    @Test fun readmeScreenshotsSkipBadgesAndResolvePaths() {
        val md = """
            <img src="fastlane/metadata/android/en-US/images/icon.png" alt="logo" width="96">
            [![Build](https://github.com/o/r/actions/workflows/ci.yml/badge.svg)](x) ![Downloads](https://img.shields.io/github/downloads/o/r/total)
            [<img src="https://fdroid.gitlab.io/artwork/badge/get-it-on.png" height="80">](https://f-droid.org)
            ![Home screen](./docs/home.png) ![](https://github.com/o/r/blob/main/art/settings.jpg)
            <img src="docs/screenshot_player.webp">
        """.trimIndent()
        val raw = "https://raw.githubusercontent.com/o/r/main"
        val imgs = readmeImages(md, raw)
        assertEquals(listOf("$raw/docs/home.png", "$raw/docs/screenshot_player.webp", "$raw/art/settings.jpg"), pickScreenshots(imgs))
        assertEquals("$raw/fastlane/metadata/android/en-US/images/icon.png", pickReadmeIcon(imgs))
    }

    @Test fun orbitReadsObtainiumAndSources() {
        val extra = "{" + "\"apkFilterRegEx\": \"web-release\", \"includePrereleases\": true" + "}"
        val export = kotlinx.serialization.json.buildJsonObject {
            put("apps", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.buildJsonObject {
                put("id", kotlinx.serialization.json.JsonPrimitive("app.organicmaps")); put("url", kotlinx.serialization.json.JsonPrimitive("https://github.com/organicmaps/organicmaps"))
                put("name", kotlinx.serialization.json.JsonPrimitive("Organic Maps")); put("additionalSettings", kotlinx.serialization.json.JsonPrimitive(extra))
            })))
        }.toString()
        val o = Orbit.parseImport(export, 0).single()
        assertEquals("app.organicmaps", o.packageName); assertEquals("web-release", o.apkFilter); assertTrue(o.includePre)
        val link = "obtainium://app/%7B%22id%22%3A%22com.example.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fexample%2Fapp%22%2C%22author%22%3A%22example%22%2C%22name%22%3A%22Example%22%7D"
        assertEquals("https://github.com/example/app", Orbit.parseImport(link, 0).single().url)
        assertEquals(OrbitSource.FDROID, Orbit.sourceOf("https://f-droid.org/en/packages/org.fossify.gallery/"))
        assertEquals(OrbitSource.IZZY, Orbit.sourceOf("https://apt.izzysoft.de/fdroid/index/apk/com.foo.bar"))
        assertEquals(OrbitSource.APK, Orbit.sourceOf("https://example.com/files/app-1.2.apk?x=1"))
        assertEquals(OrbitSource.WEB, Orbit.sourceOf("https://example.com/download"))
        assertEquals(OrbitSource.UPTODOWN, Orbit.sourceOf("https://facebook.en.uptodown.com/android"))
        assertEquals(OrbitSource.APKMIRROR, Orbit.sourceOf("https://www.apkmirror.com/apk/google-inc/youtube/"))
        assertEquals(OrbitSource.APK, Orbit.sourceOf("https://example.com/files/app.xapk"))
        assertEquals(OrbitSource.APK, Orbit.sourceOf("https://example.com/files/app.apkm"))
        assertEquals(OrbitSource.APKPURE, Orbit.sourceOf("https://apkpure.com/youtube/com.google.android.youtube"))
        assertEquals("com.google.android.youtube", Orbit.apkPurePackage("https://apkpure.com/youtube/com.google.android.youtube"))
        assertEquals(OrbitSource.APTOIDE, Orbit.sourceOf("https://youtube.en.aptoide.com/app"))
        assertEquals(OrbitSource.SOURCEFORGE, Orbit.sourceOf("https://sourceforge.net/projects/example/files"))
        assertEquals(OrbitSource.ITCH, Orbit.sourceOf("https://nkmusic.itch.io/bharat-apps-store"))
        assertEquals(OrbitSource.FARSROID, Orbit.sourceOf("https://www.farsroid.com/example"))
        assertEquals(OrbitSource.LITEAPKS, Orbit.sourceOf("https://liteapks.com/example"))
        assertEquals(OrbitSource.APK4FREE, Orbit.sourceOf("https://apk4free.net/example"))
        assertEquals(OrbitSource.COOLAPK, Orbit.sourceOf("https://www.coolapk.com/apk/com.example"))
        assertEquals(OrbitSource.SOURCEHUT, Orbit.sourceOf("https://git.sr.ht/~user/app"))
        val itch = """<div class="upload"><a data-upload_id="16053471" class="button download_btn">Download</a><strong title="Bharat_apps_store.apk" class="name">Bharat_apps_store.apk</strong> <span class="file_size"><span>31 MB</span></span></div>"""
        val row = Orbit.itchUploads(itch).single()
        assertEquals("Bharat_apps_store.apk", row.first)
        assertEquals("16053471", row.second)
        assertEquals(31L * (1L shl 20), row.third)
        val mirror = """<span class="infoSlide-name">Version:</span><span class="infoSlide-value">1.9.44                    </span><span class="infoSlide-name">File size:</span><span class="infoSlide-value">31.94 MB</span>"""
        assertEquals(Orbit.humanBytes("31.94 MB"), Orbit.apkMirrorVersionSizes(mirror)["1.9.44"])
        assertEquals(Orbit.humanBytes("31.94 MB"), Orbit.apkMirrorSize(mirror))
        assertEquals("Orbit can't maintain ReVanced apps. Follow Morphe instead.", Orbit.refused("https://github.com/revanced/revanced-manager"))
        assertEquals("Orbit can't maintain Metrolist. Follow ArchiveTune or BiTChord instead.", Orbit.refused("https://github.com/mostafaalagamy/Metrolist", "Metrolist"))
        assertEquals(null, Orbit.refused("https://github.com/MorpheApp/morphe", "Morphe"))
        assertEquals(null, Orbit.refused("https://github.com/MorpheApp/MicroG-RE", "MicroG RE", "app.revanced.android.gms", "MorpheApp"))
        assertEquals(null, Orbit.refused("", "", "app.revanced.android.gms"))
        assertEquals(OrbitSource.APPGALLERY, Orbit.sourceOf("https://appgallery.huawei.com/app/C106580399"))
        assertEquals("C106580399", Orbit.appGalleryId("https://appgallery.huawei.com/app/C106580399"))
        assertEquals("C106580399", Orbit.appGalleryId("https://appgallery.huawei.com/#/app/C106580399"))
        assertEquals(OrbitSource.JENKINS, Orbit.sourceOf("https://ci.example.com/job/myapp/"))
        assertEquals(OrbitSource.TELEGRAM, Orbit.sourceOf("https://t.me/s/SomeChannel"))
        assertEquals(OrbitSource.DISCORD, Orbit.sourceOf("https://discord.com/app"))
        assertEquals(OrbitSource.DISCORD, Orbit.sourceOf("https://cdn.discordapp.com/attachments/1/2/app.apk"))
        assertEquals(OrbitSource.FDROID, Orbit.sourceOf("https://mirror.example.org/packages/org.foo.bar"))
        val bundle = Orbit.versionsOf(o.copy(apkFilter = ""), listOf(com.orion.store.data.CatalogProcessor.Release("1.4", "", false, "", listOf(Triple("app.xapk", "https://x/app.xapk", 9L), Triple("app.apkm", "https://x/app.apkm", 8L)))))
        assertEquals(listOf("https://x/app.xapk", "https://x/app.apkm"), bundle.single().variants.map { it.url })
        assertEquals(listOf("base.apk", "split_config.arm64_v8a.apk", "split_config.xxhdpi.apk"), com.orion.store.platform.Bundles.choose(
            listOf("split_config.armeabi_v7a.apk", "split_config.arm64_v8a.apk", "split_config.hdpi.apk", "split_config.xxhdpi.apk", "base.apk"), listOf("arm64-v8a"), 480))
        assertEquals(12L * (1L shl 20), Orbit.apkMirrorSize("File size: 12 MB"))
        val tagged = Orbit.parseImport("""{"apps":[{"id":"com.foo","url":"https://github.com/a/b","name":"B","categories":["Tools"]}]}""", 0).single()
        assertEquals(listOf("Tools"), tagged.tags)
        val rel = listOf(CatalogProcessor.Release("v2.0-beta", "", true, "2026-10-02T00:00:00Z", listOf(Triple("app-2.0-web-release.apk", "u3", 1L))),
            CatalogProcessor.Release("v1.9", "", false, "2026-09-01T00:00:00Z", listOf(Triple("app-1.9-web-release.apk", "u1", 1L), Triple("app-1.9-google-release.apk", "u2", 1L))))
        val v = Orbit.versionsOf(o, rel)
        assertEquals(listOf("2.0", "1.9"), v.map { it.version }); assertEquals(listOf("u1"), v[1].variants.map { it.url })
        assertEquals(listOf("1.9"), Orbit.versionsOf(o.copy(includePre = false), rel).map { it.version })
        val night = CatalogProcessor.Release("nightly", "", true, "2026-11-01", listOf(Triple("app-nightly.apk", "https://x/app-nightly.apk", 1L)))
        assertEquals("Nightly", Orbit.versionsOf(o.copy(includePre = false, apkFilter = ""), listOf(night)).single().type)
        val tracked = Orbit.parseImport("""{"apps":[{"id":"com.foo","url":"https://github.com/a/c","name":"C","additionalSettings":"{\"trackOnly\":true,\"minimumUpdateAgeDays\":2}"}]}""", 0).single()
        assertTrue(tracked.trackOnly); assertEquals(2, tracked.minAgeDays)
        assertEquals(2, Orbit.importMinAge("""{"settings":{"minimumUpdateAgeDays":2},"apps":[]}"""))
        val held = OrbitApp("orbit:x", "https://github.com/a/b", versions = listOf(
            VersionOption("Stable", "2", "2026-11-11"), VersionOption("Stable", "1", "2026-11-01")))
        val now = java.time.LocalDate.parse("2026-11-11").atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals(listOf("1"), held.offered(2, now).map { it.version })
        val asset = """{"assets":[{"name":"app.apk","url":"https://api.github.com/repos/o/r/releases/assets/5"}]}"""
        assertEquals("https://api.github.com/repos/o/r/releases/assets/5", githubAssetApiUrl(json.parseToJsonElement(asset), "app.apk"))

        // Revera multi-variant & architecture detection
        assertEquals("ARMv7a", CatalogProcessor.determineArch("Revera-1.0.8-ARMv7.apk"))
        assertEquals("ARMv8a", CatalogProcessor.determineArch("Revera-1.0.8-ARMv8.apk"))
        assertEquals("TV", CatalogProcessor.determineArch("Revera-1.0.8-TV.apk"))
        assertEquals("Universal", CatalogProcessor.determineArch("Revera-1.0.8-universal.apk"))
        assertEquals("Universal", CatalogProcessor.determineArch("Brave.apk"))
        assertEquals("Universal", CatalogProcessor.determineArch("Alarm-2.0.apk"))
        assertEquals("Universal", CatalogProcessor.determineArch("App-x86_64.apk"))
        assertEquals("ARMv7a", CatalogProcessor.determineArch("App-arm-release.apk"))
        assertEquals("TV", CatalogProcessor.determineArch("SmartTube-arm64-tv.apk"))
        assertEquals("ARMv8a", CatalogProcessor.determineArch("MJ PDF v3.2.1 APK (ARM 64, supports 99% of phones)"))
        assertEquals("ARMv7a", CatalogProcessor.determineArch("MJ PDF v3.2.1 APK (armeabi-v7a)"))
        val reveraAssets = listOf(
            Triple("Revera-1.0.8-ARMv7.apk", "https://x/armv7.apk", 100L),
            Triple("Revera-1.0.8-ARMv8.apk", "https://x/armv8.apk", 110L),
            Triple("Revera-1.0.8-TV.apk", "https://x/tv.apk", 105L),
            Triple("Revera-1.0.8-universal.apk", "https://x/uni.apk", 200L)
        )
        val reveraRel = CatalogProcessor.Release("v1.0.8", "Revera 1.0.8", false, "2026-11-20", reveraAssets)
        val reveraOpts = Orbit.versionsOf(OrbitApp("orbit:revera", "https://github.com/caruno-git/Revera"), listOf(reveraRel)).single()
        assertEquals(4, reveraOpts.variants.size)
        assertEquals(listOf("ARMv7a", "ARMv8a", "TV", "Universal"), reveraOpts.variants.map { it.arch })
        assertEquals(listOf("Revera-1.0.8-ARMv7.apk", "Revera-1.0.8-ARMv8.apk", "Revera-1.0.8-TV.apk", "Revera-1.0.8-universal.apk"), reveraOpts.variants.map { it.name })

        // Issue 212: Nightly in release title & release title filter
        assertEquals("Nightly", CatalogProcessor.detectStream("Bravearm64.apk", "v1.102.3", false, "Nightly v1.102.3"))
        assertEquals("Beta", CatalogProcessor.detectStream("Bravearm64.apk", "v1.101.47", false, "Beta v1.101.47"))
        val braveReleases = listOf(
            CatalogProcessor.Release("v1.102.3", "Nightly v1.102.3", false, "2026-11-12", listOf(Triple("Brave.apk", "u1", 1L))),
            CatalogProcessor.Release("v1.99.57", "Release v1.99.57", false, "2026-11-01", listOf(Triple("Brave.apk", "u2", 1L)))
        )
        val braveFiltered = Orbit.versionsOf(OrbitApp("orbit:brave", "https://github.com/brave/brave-browser", releaseFilter = "^Release v"), braveReleases)
        assertEquals(listOf("1.99.57"), braveFiltered.map { it.version })
        val braveVerified = Orbit.versionsOf(OrbitApp("orbit:brave", "https://github.com/brave/brave-browser", verifyLatestTag = true, includePre = false), braveReleases)
        assertEquals(listOf("1.99.57"), braveVerified.map { it.version })

        // findTwins performance index
        val testOrbit = listOf(OrbitApp("orbit:rev", "https://github.com/caruno-git/Revera", packageName = "com.caruno.revera"))
        val testApps = listOf(AppItem(id = "revera", packageName = "com.caruno.revera", repoUrl = "https://github.com/caruno-git/Revera"))
        val twinMap = Orbit.findTwins(testOrbit, testApps)
        assertEquals("revera", twinMap["orbit:rev"]?.id)
    }

    @Test fun actionableInstallFailures() {
        assertTrue(isActionableInstallFailure("INSTALL_FAILED_NO_MATCHING_ABIS: Failed to extract native libraries, res=-113"))
        assertTrue(isActionableInstallFailure("INSTALL_FAILED_VERSION_DOWNGRADE"))
        assertTrue(isActionableInstallFailure("INSTALL_FAILED_INSUFFICIENT_STORAGE"))
        assertFalse(isActionableInstallFailure("INSTALL_FAILED_ABORTED: User rejected permissions"))
        assertFalse(isActionableInstallFailure("INSTALL_CANCELED"))
    }

    @Test fun variantLabels() {
        assertEquals("ARMv7a", variantLabel(AppVariant("ARMv7", "u", name = "Revera-1.0.8-ARMv7.apk")))
        assertEquals("ARMv7a", variantLabel(AppVariant("ARMv7", "u", name = "orion-store-armv7_signed-v2.apk")))
        assertEquals("Universal", variantLabel(AppVariant("Universal", "u", name = "app-universal.apk")))
        assertEquals("TV", variantLabel(AppVariant("TV", "u", name = "Revera-1.0.8-android-tv.apk")))
        assertEquals("ARMv8a", variantLabel(AppVariant("ARM64", "u", name = "app-arm64-v8a_release.apk")))
        assertEquals("Universal", variantLabel(AppVariant("Universal", "https://x/Brave.apk", name = "Brave-1.99.57.apk")))
        assertEquals("Universal", variantLabel(AppVariant("Universal", "https://x/", name = "")))
        assertEquals("ARMv8a", variantLabel(AppVariant("ARM64", "https://x/", name = "")))
        assertEquals("ARMv7a", variantLabel(AppVariant("ARMv7", "https://x/", name = "")))

        // Sibling APKs sharing one arch append only the distinguishing flavor; non-colliding APKs stay strict arch names
        val deck = listOf(
            AppVariant("Universal", "u1", name = "DroidDeck-0.7.11-antutu.apk"),
            AppVariant("Universal", "u2", name = "DroidDeck-0.7.11-ludashi.apk"),
            AppVariant("Universal", "u3", name = "DroidDeck-0.7.11-pubg.apk"),
            AppVariant("Universal", "u4", name = "DroidDeck-0.7.11.apk"),
            AppVariant("ARM64", "u5", name = "DroidDeck_0.7.11-arm64-v8a.apk"),
            AppVariant("TV", "u6", name = "DroidDeck-0.7.11-tv.apk"),
        )
        assertEquals("Universal · antutu", variantLabel(deck[0], deck))
        assertEquals("Universal · ludashi", variantLabel(deck[1], deck))
        assertEquals("Universal · pubg", variantLabel(deck[2], deck))
        assertEquals("Universal · default", variantLabel(deck[3], deck))
        assertEquals("ARMv8a", variantLabel(deck[4], deck))
        assertEquals("TV", variantLabel(deck[5], deck))
    }

    @Test fun installableAndPickedVariants() {
        val sha = AppVariant("ARM64", "https://x/app-arm64.apk.sha256", name = "app-arm64.apk.sha256")
        val jsonAsset = AppVariant("Universal", "https://x/output-metadata.json", name = "output-metadata.json")
        val txt = AppVariant("Universal", "https://x/changelog.txt", name = "changelog.txt")
        val apk = AppVariant("ARM64", "https://x/app-arm64.apk", name = "app-arm64.apk")
        val armv7 = AppVariant("ARMv7", "https://x/app-armv7.apk", name = "app-armv7.apk")
        val apks = AppVariant("Universal", "https://x/app-universal.apks", name = "app-universal.apks")
        val extless = AppVariant("ARM64", "https://example.org/latest/download", name = "")
        assertFalse(isInstallableVariant(sha))
        assertFalse(isInstallableVariant(jsonAsset))
        assertFalse(isInstallableVariant(txt))
        assertTrue(isInstallableVariant(apk))
        assertTrue(isInstallableVariant(apks))
        assertTrue(isInstallableVariant(extless))

        // Locked preference wins when available
        val lockedSettings = Settings(lockVariant = true, preferredVariant = "ARMv7")
        assertEquals(armv7, pickVariant(listOf(sha, apk, armv7, apks), lockedSettings, "ARM64", listOf("arm64-v8a", "armeabi-v7a")))
        // When locked variant is missing, falls back to device ABI without picking non-APK
        val noArmv7 = listOf(sha, apk, apks)
        assertEquals(apk, pickVariant(noArmv7, lockedSettings, "ARM64", listOf("arm64-v8a")))
        // Unlocked picks recommended ABI
        assertEquals(apk, pickVariant(listOf(sha, armv7, apk), Settings(), "ARM64", listOf("arm64-v8a", "armeabi-v7a")))
    }

    @Test fun sourceRepoUrlResolution() {
        val android = AppItem(id = "a", platform = Platform.ANDROID, downloadUrl = "https://github.com/o/r", repoUrl = null)
        assertNull(sourceRepoUrl(android))
        val androidRepo = android.copy(repoUrl = "https://github.com/o/custom")
        assertEquals("https://github.com/o/custom", sourceRepoUrl(androidRepo))
        val legacyTv = AppItem(id = "tv", platform = Platform.TV, downloadUrl = "https://github.com/o/tvapp/releases", repoUrl = null)
        assertEquals("https://github.com/o/tvapp", sourceRepoUrl(legacyTv))
    }

    @Test fun orbitApplyReleasesAndAssetPlus() {
        val initial = OrbitApp(
            id = "orbit:demo",
            url = "https://github.com/o/demo",
            name = "Demo",
            versions = listOf(VersionOption("Stable", "1.0.0", variants = listOf(AppVariant("Universal", "https://x/demo.apk", name = "demo.apk")))),
        )
        val nonApkRelease = CatalogProcessor.Release(
            tag = "v2.0.0", name = "2.0.0", prerelease = false, date = "2026-11-26T00:00:00Z",
            assets = listOf(Triple("notes.txt", "https://x/notes.txt", 10L)),
        )
        val unmatched = Orbit.applyReleases(initial, listOf(nonApkRelease), now = 123L, keepEmptyFallback = true)
        assertEquals("1.0.0", unmatched.versions.first().version)
        assertEquals("No APK matched in the latest releases", unmatched.error)
        assertEquals(123L, unmatched.checkedAt)

        val apkRelease = CatalogProcessor.Release(
            tag = "v2.0.0", name = "2.0.0", prerelease = false, date = "2026-11-26T00:00:00Z",
            assets = listOf(Triple("demo-2.0.0.apk", "https://x/demo-2.0.0.apk", 42L)), downloads = 99L,
        )
        val matched = Orbit.applyReleases(unmatched, listOf(apkRelease), now = 456L, keepEmptyFallback = true)
        assertEquals("2.0.0", matched.versions.first().version)
        assertNull(matched.error)
        assertEquals(99L, matched.downloads)

        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"assets":[{"name":"app+foss-arm64.apk","url":"https://api.github.com/repos/o/d/releases/assets/77"}]}"""
        )
        assertEquals("https://api.github.com/repos/o/d/releases/assets/77", githubAssetApiUrl(payload, "app+foss-arm64.apk"))
    }

    @Test fun catalogSortOptions() {
        val a = AppItem(id = "a", name = "Alpha", stars = 10, downloadCount = 500, availableVersions = listOf(VersionOption("Stable", "1.0", "2026-11-01")))
        val b = AppItem(id = "b", name = "Beta", stars = 250, downloadCount = 100, availableVersions = listOf(VersionOption("Stable", "1.0", "2026-11-20")))
        val c = AppItem(id = "c", name = "Gamma", stars = null, downloadCount = 2000, availableVersions = listOf(VersionOption("Stable", "1.0", "2026-11-10")))
        val list = listOf(a, b, c)
        assertEquals(listOf("b", "a", "c"), CatalogProcessor.search("", "All", SortOption.MOST_STARRED, list).map { it.id })
        assertEquals(listOf("c", "a", "b"), CatalogProcessor.search("", "All", SortOption.MOST_DOWNLOADED, list).map { it.id })
        assertEquals(listOf("b", "c", "a"), CatalogProcessor.search("", "All", SortOption.RECENTLY_UPDATED, list).map { it.id })
        assertEquals(listOf("a", "b", "c"), CatalogProcessor.search("", "All", SortOption.NAME_ASC, list).map { it.id })
        assertEquals(listOf("c", "b", "a"), CatalogProcessor.search("", "All", SortOption.NEWEST, list).map { it.id })
    }

    @Test fun preReleaseStreams() {
        val storeApp = AppItem(
            id = "demo",
            availableVersions = listOf(
                VersionOption("Stable", "1.2.0", "2026-11-01"),
                VersionOption("Beta", "1.3.0-beta1", "2026-11-20"),
            ),
        )
        assertEquals("Stable", Settings(includePreReleases = false).streamFor(storeApp))
        assertEquals("Beta", Settings(includePreReleases = true).streamFor(storeApp))
        // StableOnly always overrides includePreReleases
        assertEquals("Stable", Settings(stableOnly = true, includePreReleases = true).streamFor(storeApp))
        // When Stable is newer than Beta, Stable still wins even with pre-releases enabled
        val newerStable = AppItem(
            id = "demo2",
            availableVersions = listOf(
                VersionOption("Stable", "2.0.0", "2026-11-25"),
                VersionOption("Beta", "1.9.0-beta1", "2026-11-10"),
            ),
        )
        assertEquals("Stable", Settings(includePreReleases = true).streamFor(newerStable))

        // Orbit global pre-release unlocks pre-release releases even if per-app flag is off
        val o = OrbitApp(id = "orbit:demo", url = "https://github.com/o/demo", includePre = false)
        val rels = listOf(
            CatalogProcessor.Release("v2.0.0-beta1", "2.0 beta", prerelease = true, date = "2026-11-25T00:00:00Z", assets = listOf(Triple("app-beta.apk", "https://x/b.apk", 10L))),
            CatalogProcessor.Release("v1.0.0", "1.0", prerelease = false, date = "2026-11-01T00:00:00Z", assets = listOf(Triple("app.apk", "https://x/a.apk", 10L))),
        )
        assertEquals(listOf("1.0.0"), Orbit.versionsOf(o, rels, globalIncludePre = false).map { it.version })
        val unlocked = Orbit.versionsOf(o, rels, globalIncludePre = true)
        assertEquals(listOf("2.0.0" to "Beta", "1.0.0" to "Stable"), unlocked.map { it.version to it.type })
        val item = o.copy(versions = unlocked).toItem(allowPre = true)
        assertEquals("Beta", Settings(orbitIncludePre = true).streamFor(item))
        assertEquals("2.0.0", preferredVersion(item, Settings(orbitIncludePre = true).streamFor(item)))
    }

    @Test fun orbitCustomIconAndPublishGaps() {
        assertTrue(isLocalMediaUri("file:///data/user/0/com.orion.store/files/orbit_icons/a.png"))
        assertTrue(isLocalMediaUri("/storage/emulated/0/icon.png"))
        assertFalse(isLocalMediaUri("https://example.org/icon.png"))
        assertNull(explainRejectedImageLink("https://github.com/user-attachments/assets/abc-123"))
        assertNotNull(explainRejectedImageLink("https://private-user-images.githubusercontent.com/1/2.png"))

        val base = OrbitApp(
            id = "orbit:demo",
            url = "https://github.com/o/demo",
            name = "Demo",
            about = "Desc",
            packageName = "com.o.demo",
            icon = "file:///tmp/icon.png",
        )
        assertTrue(Orbit.publishGaps(base, allowNoShots = false).any { "public icon" in it })
        assertTrue(Orbit.publishGaps(base, allowNoShots = false).any { "screenshot" in it })
        val publicIcon = base.copy(icon = "https://github.com/o.png")
        assertTrue(Orbit.publishGaps(publicIcon, allowNoShots = true).isEmpty())
        assertEquals("", Orbit.catalogJson(base)["icon"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
    }

    @Test fun appGalleryFetch() = kotlinx.coroutines.runBlocking {
        val detail = Orbit.appGalleryApp("C106580399")
        assertNotNull(detail)
        assertEquals("GBox", detail?.name)
        assertEquals("com.gbox.android", detail?.packageName)
        assertTrue(detail!!.version.isNotEmpty())
        assertTrue(detail.size > 0)
        assertTrue(detail.url.startsWith("https://"))
        assertTrue(detail.icon.startsWith("https://"))

        val app = Orbit.probe("https://appgallery.huawei.com/app/C106580399", HostTokens(), System.currentTimeMillis())
        assertEquals("GBox", app.name)
        assertEquals("com.gbox.android", app.packageName)
        assertTrue(app.versions.isNotEmpty())
        assertEquals(detail.version, app.versions.first().version)
        assertTrue(app.versions.first().variants.first().url.startsWith("https://"))
    }

    @Test fun defaultsMirrorUrlsAligned() {
        assertEquals(4, Defaults.CONFIG_URLS.size)
        assertEquals(Defaults.CONFIG_URLS.size, Defaults.APPS_URLS.size)
        assertEquals(Defaults.CONFIG_URLS.size, Defaults.MIRROR_URLS.size)
        assertEquals(Defaults.CONFIG_URLS.size, Defaults.MIRROR_LABELS.size)
        assertEquals(listOf("GitHub", "GitLab", "Codeberg", "JSDelivr"), Defaults.MIRROR_LABELS)
        assertEquals("https://gitlab.com/Grininja/orion-data/-/raw/main/config.json", Defaults.CONFIG_URLS[1])
        assertEquals("https://codeberg.org/RookieZ/Orion-Data/raw/branch/main/config.json", Defaults.CONFIG_URLS[2])
        assertEquals("https://raw.githubusercontent.com/RookieEnough/Orion-Data/data/apps.json", Defaults.APPS_URLS[0])
        assertEquals("https://gitlab.com/Grininja/orion-data/-/raw/data/apps.json", Defaults.APPS_URLS[1])
        assertEquals("https://codeberg.org/RookieZ/Orion-Data/raw/branch/data/apps.json", Defaults.APPS_URLS[2])
        assertEquals("https://cdn.jsdelivr.net/gh/RookieEnough/Orion-Data@data/apps.json", Defaults.APPS_URLS[3])
        assertEquals("https://raw.githubusercontent.com/RookieEnough/Orion-Data/data/mirror.json", Defaults.MIRROR_URLS[0])
        assertEquals("https://gitlab.com/Grininja/orion-data/-/raw/data/mirror.json", Defaults.MIRROR_URLS[1])
        assertEquals("https://codeberg.org/RookieZ/Orion-Data/raw/branch/data/mirror.json", Defaults.MIRROR_URLS[2])
        assertEquals("https://cdn.jsdelivr.net/gh/RookieEnough/Orion-Data@data/mirror.json", Defaults.MIRROR_URLS[3])
    }

    @Test fun mirrorFallbackStaysOnSingleHost() = kotlinx.coroutines.runBlocking {
        var trapHits = 0
        var h0ConfigMode = "ok"
        var h0AppsMode = "ok"
        var h0MirrorMode = "ok"
        val hits = mutableListOf<String>()

        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        fun respond(ex: com.sun.net.httpserver.HttpExchange, code: Int, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        val mirrorJson = """{"owner/demo":[{"tag_name":"v1.0.0","name":"1.0.0","prerelease":false,"published_at":"2026-01-01T00:00:00Z","assets":[{"name":"demo.apk","browser_download_url":"https://example.org/demo.apk","size":1048576,"download_count":10}]}]}"""
        fun cfgJson(tag: String) = """{"appsJsonUrl":"http://127.0.0.1:$port/trap/apps.json","mirrorJsonUrl":"http://127.0.0.1:$port/trap/mirror.json","announcement":"$tag"}"""
        val appsJsonH0 = """[{"id":"app0","name":"FromH0"}]"""
        val appsJsonH1 = """[{"id":"app1","name":"FromH1"}]"""

        server.createContext("/") { ex ->
            val p = ex.requestURI.path
            hits += p
            when {
                p.startsWith("/trap/") -> { trapHits++; respond(ex, 500, "trap") }
                p == "/h0/config.json" -> when (h0ConfigMode) {
                    "ok" -> respond(ex, 200, cfgJson("cfg0"))
                    "badjson" -> respond(ex, 200, "{not valid")
                    else -> respond(ex, 500, "err")
                }
                p == "/h0/apps.json" -> when (h0AppsMode) {
                    "ok" -> respond(ex, 200, appsJsonH0)
                    "obj" -> respond(ex, 200, """{"error":"not array"}""")
                    "badjson" -> respond(ex, 200, "[broken")
                    else -> respond(ex, 404, "missing")
                }
                p == "/h0/mirror.json" -> when (h0MirrorMode) {
                    "ok" -> respond(ex, 200, mirrorJson)
                    "badjson" -> respond(ex, 200, "<html>502</html>")
                    "arr" -> respond(ex, 200, "[]")
                    "slow" -> { Thread.sleep(1500); respond(ex, 200, mirrorJson) }
                    else -> respond(ex, 500, "err")
                }
                p == "/h1/config.json" -> respond(ex, 200, cfgJson("cfg1"))
                p == "/h1/apps.json" -> respond(ex, 200, appsJsonH1)
                p == "/h1/mirror.json" -> respond(ex, 200, mirrorJson)
                else -> respond(ex, 404, "404")
            }
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.start()
        try {
            val loopback = java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val client = okhttp3.OkHttpClient.Builder()
                .dns { listOf(loopback) }
                .connectTimeout(400, java.util.concurrent.TimeUnit.MILLISECONDS)
                .readTimeout(400, java.util.concurrent.TimeUnit.MILLISECONDS)
                .callTimeout(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build()
            val cfgUrls = listOf("http://host0.test:$port/h0/config.json", "http://host1.test:$port/h1/config.json")
            val appsUrls = listOf("http://host0.test:$port/h0/apps.json", "http://host1.test:$port/h1/apps.json")
            val mirrorUrls = listOf("http://host0.test:$port/h0/mirror.json", "http://host1.test:$port/h1/mirror.json")
            val labels = listOf("Host0", "Host1")

            suspend fun load() = Repository.loadCatalogFromHosts(cfgUrls, appsUrls, mirrorUrls, labels, ts = "1", configClient = client, catalogClient = client, starsEnabled = false)

            // 1. Healthy Host0 ignores config.appsJsonUrl / config.mirrorJsonUrl
            val ok0 = load()!!
            assertEquals("Host0", ok0.source)
            assertEquals("cfg0", ok0.config?.announcement)
            assertEquals(1, (ok0.rawApps as kotlinx.serialization.json.JsonArray).size)
            assertTrue(ok0.mirror!!.containsKey("owner/demo"))
            assertEquals(0, trapHits)

            // 2. Host0 mirror HTTP 500 -> fails over cleanly to Host1 (all 3 from Host1)
            h0MirrorMode = "500"; hits.clear()
            val fbMirror500 = load()!!
            assertEquals("Host1", fbMirror500.source)
            assertEquals("cfg1", fbMirror500.config?.announcement)
            assertTrue("/h1/apps.json" in hits && "/h1/mirror.json" in hits)
            assertEquals(0, trapHits)

            // 3. Host0 mirror invalid JSON / non-object / timeout -> fails over cleanly to Host1
            for (mode in listOf("badjson", "arr", "slow")) {
                h0MirrorMode = mode
                val fb = load()!!
                assertEquals("mode=$mode", "Host1", fb.source)
                assertEquals("cfg1", fb.config?.announcement)
                assertTrue(fb.mirror!!.containsKey("owner/demo"))
            }

            // 4. Host0 apps invalid JSON / object / 404 -> fails over to Host1
            h0MirrorMode = "ok"
            for (mode in listOf("404", "badjson", "obj")) {
                h0AppsMode = mode
                val fb = load()!!
                assertEquals("appsMode=$mode", "Host1", fb.source)
                assertEquals("cfg1", fb.config?.announcement)
            }

            // 5. Host0 config error -> fails over to Host1
            h0AppsMode = "ok"; h0ConfigMode = "badjson"
            assertEquals("Host1", load()!!.source)
            assertEquals(0, trapHits)

            // 6. All hosts broken -> null (loadCatalog falls back to embedded local_apps.json)
            val allDead = Repository.loadCatalogFromHosts(
                listOf("http://127.0.0.1:$port/h0/config.json"),
                listOf("http://127.0.0.1:$port/h0/apps.json"),
                listOf("http://127.0.0.1:$port/h0/mirror.json"),
                listOf("Host0"), ts = "2", configClient = client, catalogClient = client, starsEnabled = false,
            )
            assertNull(allDead)
        } finally {
            server.stop(0)
        }
    }

    @Test fun autoLogDeduplicatesAndPrunes() {
        val log = listOf(
            AutoResult("microg-re", "MicroG-RE", "7.3.3", ok = false, error = "Android asked to confirm this one.", at = 100L),
            AutoResult("microg-re", "MicroG-RE", "7.3.3", ok = false, error = "Android asked to confirm this one.", at = 200L),
            AutoResult("microg-re", "MicroG-RE", "7.4.0", ok = false, error = "Android asked to confirm this one.", at = 300L),
            AutoResult("other-app", "Other App", "1.0.0", ok = false, error = "Timeout", at = 150L),
        )
        val merged = mergeAutoLog(log, emptyList())
        assertEquals(2, merged.size)
        assertEquals("other-app", merged[0].appId)
        assertEquals("microg-re", merged[1].appId)
        assertEquals("7.4.0", merged[1].version)

        // App already updated manually or skipped should be pruned while unresolved newer failure stays
        val s = Settings(
            installedVersions = mapOf("microg-re" to "7.2.0", "other-app" to "1.0.0"),
            autoSkip = emptySet(),
        )
        val pruned = pruneAutoLog(log, s)
        assertEquals(listOf("microg-re"), pruned.map { it.appId })
        assertEquals("7.4.0", pruned.single().version)
    }

    @Test fun forcedVmMobileDataPrompt() {
        val vmOptional = forcedVm("mobile_data_confirm", null, null, canScan = false, canInstall = false, exported = false, exportPath = null, scanProgress = 0f, stats = null, canDismiss = true)
        assertEquals(listOf("confirm-mobile", "retry-wifi", "wait-wifi"), vmOptional.actions.map { it.id })
        assertFalse(vmOptional.showProgress)
        assertTrue(vmOptional.showVersionRow)

        val vmForced = forcedVm("mobile_data_confirm", null, null, canScan = false, canInstall = false, exported = false, exportPath = null, scanProgress = 0f, stats = null, canDismiss = false)
        assertEquals(listOf("confirm-mobile", "retry-wifi"), vmForced.actions.map { it.id })
    }

    @Test fun storeAppToOrbitConversion() {
        val catalogApp = AppItem(
            id = "demo-gh", name = "Demo", description = "Cool app", icon = "https://example.com/i.png",
            version = "1.2.0", latestVersion = "1.2.0", downloadUrl = "https://github.com/org/demo/releases/download/v1.2.0/app.apk",
            githubRepo = "org/demo", releaseKeyword = "foss", packageName = "com.example.demo",
            category = "Utility", tags = listOf("FOSS"), platform = "Android", author = "Org",
            availableVersions = listOf(VersionOption("Stable", "1.2.0", "2026-01-01", listOf(AppVariant("ARM64", "https://example.com/a.apk", 1024L, "app-foss.apk")), "v1.2.0")),
        )
        val o = Orbit.fromCatalogApp(catalogApp, 1000L)!!
        assertEquals("https://github.com/org/demo", o.url)
        assertEquals("foss", o.apkFilter)
        assertEquals("com.example.demo", o.packageName)
        assertEquals(1, o.versions.size)
        assertSame(o, Orbit.findForCatalog(listOf(o), catalogApp))
    }

    @Test fun dataPlaneShardMatchesBackendVectors() {
        fun shard(k: String) = OrionDataPlane.shardOf(k).let { "${it.first}/${it.second}" }
        assertEquals("88/4c", shard("fossifyorg/contacts"))
        assertEquals("7b/b7", shard("T8RIN/ImageToolbox"))
        assertEquals("bb/00", shard("t8rin/imagetoolbox"))
        assertEquals("53/41", shard("grininja/community-builds"))
        assertEquals("a7/9c", shard("elastic-rock/keepscreenon"))
    }

    @Test fun releasesFromBucketDecodesPrefixAndOverrides() {
        val bucketJson = kotlinx.serialization.json.Json.parseToJsonElement(
            """
            {
              "owner/demo": {
                "p": "https://github.com/owner/demo/releases/download/",
                "r": [
                  {
                    "t": "v2.0.0",
                    "n": "Release 2.0",
                    "p": 0,
                    "d": 1735689600,
                    "b": "",
                    "a": [
                      {"n": "demo-arm64.apk", "s": 2048, "u": "", "c": 120},
                      {"n": "checksums.txt", "s": 64, "u": "", "c": 5}
                    ]
                  },
                  {
                    "t": "v2.1.0-beta1",
                    "n": "",
                    "p": 1,
                    "d": 1735776000,
                    "b": "custom-tag/",
                    "a": [
                      {"n": "app+signed.apk", "s": 4096, "u": "https://cdn.example.com/app%2Bsigned.apk", "c": 42}
                    ]
                  }
                ]
              }
            }
            """.trimIndent()
        )
        val rels = CatalogProcessor.releasesFromBucket("owner/demo", bucketJson)
        assertEquals(2, rels.size)
        assertEquals("v2.0.0", rels[0].tag)
        assertFalse(rels[0].prerelease)
        assertEquals(1, rels[0].assets.size)
        assertEquals("https://github.com/owner/demo/releases/download/v2.0.0/demo-arm64.apk", rels[0].assets[0].first.let { rels[0].assets[0].second })
        assertEquals(120L, rels[0].downloads)

        assertEquals("v2.1.0-beta1", rels[1].tag)
        assertEquals("v2.1.0-beta1", rels[1].name)
        assertTrue(rels[1].prerelease)
        assertEquals("https://cdn.example.com/app%2Bsigned.apk", rels[1].assets[0].second)
    }

    @Test fun carryVersionsDoesNotOverwriteUpdatedSizeOrVersion() {
        val staleOption = VersionOption("Stable", "1.0.0", "2026-01-01", listOf(AppVariant("Universal", "https://example.com/1.0.apk", 10_000_000L, "app.apk")), "v1.0.0")
        val cachedOld = listOf(
            AppItem(id = "app-ver-bump", name = "A", version = "1.0.0", latestVersion = "1.0.0", size = "9.5 MB", downloadUrl = "https://example.com/1.0.apk", availableVersions = listOf(staleOption)),
            AppItem(id = "app-size-sync", name = "B", version = "2.0.0", latestVersion = "2.0.0", size = "10.0 MB", downloadUrl = "https://example.com/2.0.apk", availableVersions = listOf(staleOption.copy(version = "2.0.0"))),
            AppItem(id = "app-unchanged", name = "C", version = "3.0.0", latestVersion = "3.0.0", size = "12.0 MB", downloadUrl = "https://example.com/3.0.apk", availableVersions = listOf(staleOption.copy(version = "3.0.0"))),
            AppItem(id = "app-raw-offline", name = "D", version = "4.0.0", latestVersion = "4.0.0", size = "15.0 MB", downloadUrl = "https://example.com/4.0.apk", availableVersions = listOf(staleOption.copy(version = "4.0.0"))),
        )
        val freshFromData = listOf(
            AppItem(id = "app-ver-bump", name = "A", version = "1.1.0", latestVersion = "1.1.0", size = "14.2 MB", downloadUrl = "#"),
            AppItem(id = "app-size-sync", name = "B", version = "2.0.0", latestVersion = "2.0.0", size = "18.4 MB", downloadUrl = "#"),
            AppItem(id = "app-unchanged", name = "C", version = "3.0.0", latestVersion = "3.0.0", size = "12.0 MB", downloadUrl = "#"),
            AppItem(id = "app-raw-offline", name = "D", version = "Latest", latestVersion = "Latest", size = "", downloadUrl = "#"),
        )
        val merged = CatalogProcessor.carryVersions(freshFromData, cachedOld).associateBy { it.id }

        // Version updated in apps.json -> keep fresh version & size, clear stale availableVersions
        assertEquals("1.1.0", merged["app-ver-bump"]!!.version)
        assertEquals("14.2 MB", merged["app-ver-bump"]!!.size)
        assertTrue(merged["app-ver-bump"]!!.availableVersions.isEmpty())

        // Same version but updated size in apps.json -> keep fresh size, clear stale availableVersions
        assertEquals("18.4 MB", merged["app-size-sync"]!!.size)
        assertTrue(merged["app-size-sync"]!!.availableVersions.isEmpty())

        // Same version AND same size -> preserve carried availableVersions
        assertEquals("12.0 MB", merged["app-unchanged"]!!.size)
        assertEquals(1, merged["app-unchanged"]!!.availableVersions.size)

        // Raw fallback ("Latest" / empty size) -> restore cached offline release data
        assertEquals("4.0.0", merged["app-raw-offline"]!!.version)
        assertEquals("15.0 MB", merged["app-raw-offline"]!!.size)
        assertEquals(1, merged["app-raw-offline"]!!.availableVersions.size)
    }

    @Test fun failDownloadClearsStatusAndMagiskMergesNormalizedIds() {
        val started = DataState()
            .startDownload("magisk:test", "f.zip", "f.zip")
            .updateDownload("magisk:test", 42f, "RUNNING")
        val failed = started.failDownload("magisk:test")
        assertTrue(failed.activeDownloads.isEmpty())
        assertTrue(failed.persistedDownloads.isEmpty())
        assertNull(failed.downloadStatus["magisk:test"])
        assertNull(failed.downloadProgress["magisk:test"])

        val v2 = """{"modules":[{"id":"Bye-Blur","name":"Bye Blur","version":"v3","versionCode":3,"size":3679,"versions":[{"timestamp":1700000000,"version":"v3","versionCode":3,"zipUrl":"https://magisk-modules-alt-repo.github.io/json-v2/modules/Bye-Blur/v3_3.zip"}]}]}"""
        val v1 = """{"modules":[{"id":"ByeBlur","stars":99,"notes_url":"https://raw.githubusercontent.com/Magisk-Modules-Alt-Repo/Bye-Blur/main/README.md","zip_url":"https://github.com/Magisk-Modules-Alt-Repo/Bye-Blur/archive/main.zip"}]}"""
        val merged = MagiskRepo.mergeRepos(v2, v1)
        assertEquals(1, merged.size)
        assertEquals("Bye-Blur", merged.single().id)
        assertEquals(3679L, merged.single().size)
        assertEquals(99, merged.single().stars)
        assertEquals("https://raw.githubusercontent.com/Magisk-Modules-Alt-Repo/json-v2/main/modules/a/b.zip",
            MagiskRepo.fallbackZipUrl("https://magisk-modules-alt-repo.github.io/json-v2/modules/a/b.zip"))
    }

    @Test fun platformChangeRequestAndPayload() {
        assertEquals(Platform.TV, canonicalPlatform("  tV "))
        assertEquals(Platform.ANDROID, canonicalPlatform("android"))
        assertEquals(Platform.PC, canonicalPlatform("PC"))
        assertNull(canonicalPlatform("iOS"))
        assertTrue(changeFields(Platform.ANDROID).any { it.key == "platform" })

        val app = AppItem(id = "demo", name = "Demo", platform = Platform.ANDROID)
        val platformPayload = appUpdatePayloadJson(app, "platform", Platform.TV)
        assertEquals("{\n  \"id\": \"demo\",\n  \"platform\": \"TV\"\n}", platformPayload)
        val namePayload = appUpdatePayloadJson(app, "name", "Demo 2")
        assertTrue("\"platform\": \"Android\"" in namePayload)
        assertTrue("\"name\": \"Demo 2\"" in namePayload)
    }

    @Test fun tvRepoDetectionHelpers() {
        val commented = """<manifest><!-- LEANBACK_LAUNCHER --><application><intent-filter><category android:name="android.intent.category.LAUNCHER"/></intent-filter></application></manifest>"""
        val clean = stripXmlComments(commented)
        assertFalse("LEANBACK_LAUNCHER" in clean)
        assertEquals(2, moduleRank(clean, preferTv = true))
        assertEquals(0, moduleRank(clean, preferTv = false))
        assertEquals(3, moduleRank("<manifest><application/></manifest>", preferTv = true))

        assertEquals("tv", tvKeywordFromAssetNames(listOf("AuraMusicTV-1.0.apk", "AuraMusic.apk")))
        assertEquals("tv", tvKeywordFromAssetNames(listOf("SmartTv.apk")))
        assertNull(tvKeywordFromAssetNames(listOf("activity-release.apk")))

        assertTrue(isTvImage("https://example.com/screen-tv.png", ""))
        assertFalse(isTvImage("https://example.com/apple-tv.png", "Apple TV"))
    }

    @Test fun bravePackageSeparationAndDevPrereleases() {
        val braveNightly = AppItem(id = "brave-nightly", name = "Brave Nightly", packageName = "com.brave.browser")
        val nightlyCands = packageCandidates(braveNightly, resolved = "com.brave.browser", installed = listOf("com.brave.browser", "com.brave.browser_nightly"))
        assertTrue("com.brave.browser_nightly" in nightlyCands)
        assertFalse("com.brave.browser" in nightlyCands)

        val braveStable = AppItem(id = "brave", name = "Brave", packageName = "com.brave.browser")
        val stableCands = packageCandidates(braveStable, null, installed = listOf("com.brave.browser_nightly"), excluded = setOf("com.brave.browser_nightly"))
        assertFalse("com.brave.browser_nightly" in stableCands)

        assertEquals("Beta", CatalogProcessor.detectStream("Morphe-1.33.0-dev.1.apk", "v1.33.0-dev.1", prerelease = false))
        assertEquals("Beta", CatalogProcessor.detectStream("Morphe-1.33.0-dev2.apk", "v1.33.0-dev2", prerelease = false))
        assertEquals("Stable", CatalogProcessor.detectStream("device-helper-1.32.0.apk", "v1.32.0", prerelease = false))
    }

    @Test fun pcOsFilteringHiddenAppsAndInstallFlags() {
        val winApp = AppItem(id = "w", platform = Platform.PC, downloadUrl = "https://x/app-setup.exe")
        val macApp = AppItem(id = "m", platform = Platform.PC, downloadUrl = "https://x/app.dmg")
        val linApp = AppItem(id = "l", platform = Platform.PC, variants = listOf(AppVariant("x64", "https://x/app.AppImage")))
        assertTrue(matchesPcOs(winApp, "All") && matchesPcOs(winApp, "Windows"))
        assertFalse(matchesPcOs(winApp, "Linux"))
        assertTrue(matchesPcOs(macApp, "macOS"))
        assertTrue(matchesPcOs(linApp, "Linux"))

        val updApp = AppItem(id = "demo-upd", packageName = "com.demo.upd", version = "2.0.0", latestVersion = "2.0.0")
        val baseSettings = Settings(installedVersions = mapOf("demo-upd" to "1.0.0"))
        assertEquals(listOf("demo-upd"), availableUpdates(listOf(updApp), baseSettings, 1000L).map { it.id })
        assertTrue(availableUpdates(listOf(updApp), baseSettings.hideApp("demo-upd"), 1000L).isEmpty())
        assertEquals(listOf("demo-upd"), availableUpdates(listOf(updApp), baseSettings.hideApp("demo-upd").unhideApp("demo-upd"), 1000L).map { it.id })

        val args = installArgs(listOf("currentuser"), 34, " -i com.orion.store")
        assertTrue("--user current" in args)
        val tmpDir = java.nio.file.Files.createTempDirectory("orion-space").toFile()
        try {
            assertTrue(hasEnoughSpaceForDownload(java.io.File(tmpDir, "missing"), tmpDir, minBytes = 1024L))
            assertFalse(hasEnoughSpaceForDownload(tmpDir, tmpDir, minBytes = Long.MAX_VALUE))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test fun normalizeVersionDropsParenthesizedBuildMetadata() {
        assertEquals("17.3.0", normalizeVersion("17.3.0(17306000)"))
        assertEquals("17.3.0", normalizeVersion("v17.3.0 (17306000)"))
        assertEquals("4.3.4.4445", normalizeVersion("4.3.4-4445(12)"))
        assertEquals("1.2.3", normalizeVersion("1.2.3[456]"))
        assertTrue(compareVersions("17.4.0", "17.3.0(17306000)") > 0)
        assertTrue(isSameVersion("17.3.0", "17.3.0(17306000)"))
    }

    @Test fun multiWordReleaseKeywordMatchesAcrossAssetAndTitle() {
        val braveNightly = AppItem(id = "brave", name = "Brave nightly", githubRepo = "brave/brave-browser", releaseKeyword = "brave nightly")
        val mirror = mapOf(
            "brave/brave-browser" to listOf(
                CatalogProcessor.Release("v1.102.60", "Nightly v1.102.60", false, "2026-12-02T00:00:00Z",
                    listOf(Triple("BraveMonoarm64.apk", "https://github.com/brave/brave-browser/releases/download/v1.102.60/BraveMonoarm64.apk", 100L))),
                CatalogProcessor.Release("v1.102.61", "Beta v1.102.61", false, "2026-12-03T00:00:00Z",
                    listOf(Triple("BraveMonoarm64.apk", "https://github.com/brave/brave-browser/releases/download/v1.102.61/BraveMonoarm64.apk", 100L))),
            )
        )
        val processed = CatalogProcessor.processItem(braveNightly, mirror)
        assertEquals("1.102.60", processed.latestVersion)
        assertTrue(processed.downloadUrl.contains("v1.102.60"))
    }

    @Test fun multiAppRepoScopesReleasesByPackageName() {
        val docScanner = AppItem(id = "oss-documentscanner", name = "OSS DocumentScanner", githubRepo = "ossappscollective/OSS-DocumentScanner", packageName = "com.akylas.documentscanner", releaseKeyword = "release")
        val mirror = mapOf(
            "ossappscollective/oss-documentscanner" to listOf(
                CatalogProcessor.Release("com.akylas.cardwallet/android/github/2.00.2/91", "OSS Card Wallet(android): v2.00.2 Build 91", false, "2026-12-03T00:00:00Z",
                    listOf(Triple("app-arm64-v8a-release.apk", "https://github.com/ossappscollective/OSS-DocumentScanner/releases/download/com.akylas.cardwallet%2Fandroid%2Fgithub%2F2.00.2%2F91/app-arm64-v8a-release.apk", 100L))),
                CatalogProcessor.Release("com.akylas.documentscanner/android/github/2.00.1/167", "OSS Document Scanner(android): v2.00.1 Build 167", false, "2026-12-02T00:00:00Z",
                    listOf(Triple("app-arm64-v8a-release.apk", "https://github.com/ossappscollective/OSS-DocumentScanner/releases/download/com.akylas.documentscanner%2Fandroid%2Fgithub%2F2.00.1%2F167/app-arm64-v8a-release.apk", 100L))),
                CatalogProcessor.Release("v2.00.0", "Legacy release", false, "2026-11-30T00:00:00Z",
                    listOf(Triple("app-arm64-v8a-release.apk", "https://github.com/ossappscollective/OSS-DocumentScanner/releases/download/v2.00.0/app-arm64-v8a-release.apk", 100L))),
            )
        )
        val processed = CatalogProcessor.processItem(docScanner, mirror)
        assertEquals("2.00.1", processed.latestVersion)
        assertTrue(processed.downloadUrl.contains("com.akylas.documentscanner"))
        // Dotted numeric version tags (v2.00.0) are not filtered out as unrelated package IDs
        val scopedTags = CatalogProcessor.filterByPackage(mirror.values.first(), docScanner.packageName).map { it.tag }
        assertEquals(listOf("com.akylas.documentscanner/android/github/2.00.1/167", "v2.00.0"), scopedTags)
    }

    @Test fun selfHostedForgejoAndGiteaSourceDetection() {
        val forgejo = parseRepoSource("https://forgejo.example.org/alice/demo")
        assertNotNull(forgejo)
        assertEquals("forgejo", forgejo!!.provider)
        assertEquals("forgejo.example.org", forgejo.domain)
        assertEquals("alice/demo", forgejo.repoPath)
        assertEquals(OrbitSource.FORGEJO, Orbit.sourceOf("https://forgejo.example.org/alice/demo"))
        assertEquals(OrbitSource.FORGEJO, Orbit.sourceOf("https://gitea.example.org/alice/demo"))
        assertEquals(OrbitSource.FORGEJO, Orbit.sourceOf("https://git.disroot.org/alice/demo"))
        assertEquals(OrbitSource.CODEBERG, Orbit.sourceOf("https://codeberg.org/alice/demo"))
    }

    @Test fun trackOnlyOrbitKeepsAnnouncementReleasesWithoutApks() {
        val track = OrbitApp(id = "orbit:demo", url = "https://github.com/a/b", name = "Demo", trackOnly = true)
        val rel = listOf(CatalogProcessor.Release("v2.1.0", "Announcement v2.1.0", false, "2026-12-03T00:00:00Z", emptyList(), notes = "Web update"))
        val updated = Orbit.applyReleases(track, rel, now = 1000L)
        assertNull(updated.error)
        assertEquals(1, updated.versions.size)
        assertEquals("2.1.0", updated.versions[0].version)
        assertTrue(updated.versions[0].variants.isEmpty())
    }

    @Test fun versionCodeDowngradeDetection() {
        assertTrue(isVersionCodeDowngrade(100L, 120L))
        assertFalse(isVersionCodeDowngrade(120L, 120L))
        assertFalse(isVersionCodeDowngrade(130L, 120L))
        assertFalse(isVersionCodeDowngrade(0L, 120L))
        assertFalse(isVersionCodeDowngrade(100L, null))
    }

    @Test fun orbitPreReleaseStreamIgnoresStaleStablePin() {
        val o = OrbitApp(id = "orbit:pre-pin", url = "https://github.com/o/pre", packageName = "com.o.pre")
        val rels = listOf(
            CatalogProcessor.Release("v2.0.0-beta1", "2.0 beta", prerelease = true, date = "2026-12-02T00:00:00Z", assets = listOf(Triple("app-beta.apk", "https://x/b.apk", 10L))),
            CatalogProcessor.Release("v1.0.0", "1.0", prerelease = false, date = "2026-12-01T00:00:00Z", assets = listOf(Triple("app.apk", "https://x/a.apk", 10L))),
        )
        val updated = Orbit.applyReleases(o, rels, now = 1000L, globalIncludePre = true)
        val pinnedStableSettings = Settings(
            orbitIncludePre = true,
            appStreams = mapOf("orbit:pre-pin" to "Stable"),
            installedVersions = mapOf("orbit:pre-pin" to "1.0.0"),
        )
        val item = updated.toItem(pinnedStableSettings.daysFor(updated), pinnedStableSettings.orbitStreamOf(updated), allowPre = true)
        assertEquals("Beta", pinnedStableSettings.streamFor(item))
        assertEquals(listOf("orbit:pre-pin"), availableUpdates(listOf(item), pinnedStableSettings, 1000L).map { it.id })
    }

    @Test fun preReleaseChannelTracksBuildIterationsAcrossStableReleases() {
        assertTrue(compareVersions("2.9.1-dev.3", "2.9.1-dev2") > 0)
        assertTrue(compareVersions("1.4.0-beta.2", "1.4.0-beta.1") > 0)
        assertTrue(compareVersions("2.9.1", "2.9.1-rc.2") > 0)
        assertFalse(isSameVersion("2.9.1-dev.3", "2.9.1-dev2"))

        val entry = OrbitApp(id = "orbit:demo-pre", url = "https://github.com/example/app", packageName = "com.example.app")
        val rels = listOf(
            CatalogProcessor.Release("v2.10.2", "v2.10.2", prerelease = false, date = "2026-12-03T09:00:00Z", assets = listOf(Triple("app-2.10.2.apk", "https://x/2102.apk", 100L))),
            CatalogProcessor.Release("v2.10.1", "v2.10.1", prerelease = false, date = "2026-12-02T20:00:00Z", assets = listOf(Triple("app-2.10.1.apk", "https://x/2101.apk", 100L))),
            CatalogProcessor.Release("v2.9.1-dev.3", "v2.9.1-dev.3", prerelease = true, date = "2026-12-01T19:00:00Z", assets = listOf(Triple("app-2.9.1-dev.3.apk", "https://x/dev3.apk", 100L))),
            CatalogProcessor.Release("v2.9.1-dev.2", "v2.9.1-dev.2", prerelease = true, date = "2026-12-01T16:00:00Z", assets = listOf(Triple("app-2.9.1-dev.2.apk", "https://x/dev2.apk", 100L))),
        )
        val cachedWithPre = Orbit.applyReleases(entry, rels, now = 1000L, globalIncludePre = true)

        // Installed 2.9.1-dev2 + Orbit pre-releases ON -> detects 2.9.1-dev.3 Beta update (even with newer 2.10.2 Stable present)
        val preOn = Settings(
            orbitIncludePre = true,
            installedVersions = mapOf(entry.id to "2.9.1-dev2"),
            installedBuilds = mapOf(entry.id to InstalledBuild("2.9.1-dev2", "2.9.1")),
        )
        val preItem = cachedWithPre.toItem(preOn.daysFor(cachedWithPre), preOn.orbitStreamOf(cachedWithPre), allowPre = true)
        assertEquals("Beta", preOn.orbitStreamOf(cachedWithPre))
        assertEquals("Beta", preOn.streamFor(preItem))
        assertTrue(hasAvailableUpdate(preItem, "2.9.1-dev2", preOn.streamFor(preItem), preOn.installedBuilds[entry.id]))
        assertEquals("2.9.1-dev.3", preferredVersionOption(preItem, preOn.streamFor(preItem))?.displayVersion())
        assertEquals("2.9.1-dev.3" to "Beta", downloadVersionMeta(preItem, null, preOn.streamFor(preItem)))
        assertEquals(listOf(entry.id), availableUpdates(listOf(preItem), preOn, 1000L).map { it.id })

        // Same version (2.9.1-dev3) already installed -> no false update
        val onLatestBeta = preOn.copy(
            installedVersions = mapOf(entry.id to "2.9.1-dev3"),
            installedBuilds = mapOf(entry.id to InstalledBuild("2.9.1-dev3", "2.9.1-dev.3")),
        )
        assertFalse(hasAvailableUpdate(preItem, "2.9.1-dev3", onLatestBeta.streamFor(preItem), onLatestBeta.installedBuilds[entry.id]))

        // Turning Orbit pre-releases OFF immediately hides Beta from version picker & switches update target to Stable
        val preOff = preOn.copy(orbitIncludePre = false)
        val stableItem = cachedWithPre.toItem(preOff.daysFor(cachedWithPre), preOff.orbitStreamOf(cachedWithPre), allowPre = false)
        assertTrue(stableItem.availableVersions.all { it.type == "Stable" })
        assertEquals("Stable", preOff.streamFor(stableItem))
        assertEquals("2.10.2", preferredVersionOption(stableItem, preOff.streamFor(stableItem))?.displayVersion())
        assertTrue(hasAvailableUpdate(stableItem, "2.9.1-dev2", preOff.streamFor(stableItem), preOff.installedBuilds[entry.id]))
    }

    @Test fun postDashSuffixVersionsRankAndDetectUpdates() {
        // Numbered prereleases (Artefact: 3.0.0-beta.11 -> 3.0.0-beta.12)
        assertTrue(compareVersions("3.0.0-beta.12", "3.0.0-beta.11") > 0)
        assertTrue(compareVersions("3.0.0", "3.0.0-beta.12") > 0)
        assertFalse(isSameVersion("3.0.0-beta.11", "3.0.0-beta.12"))

        val artefact = AppItem(
            id = "artefact",
            packageName = "com.example.artefact",
            latestVersion = "3.0.0-beta.12",
            availableVersions = listOf(
                VersionOption("Beta", "3.0.0-beta.12", "2026-12-03", listOf(AppVariant("Universal", "https://x/a12.apk")))
            ),
        )
        assertTrue(hasAvailableUpdate(artefact, "3.0.0-beta.11", "Beta"))
        assertFalse(hasAvailableUpdate(artefact, "3.0.0-beta.12", "Beta"))

        // Alphanumeric post-dash build tags (NagramXTurbo: v13.2.2-T112 -> v13.2.2-T115)
        assertTrue(compareVersions("v13.2.2-T115", "v13.2.2-T112") > 0)
        assertTrue(compareVersions("13.2.2", "v13.2.2-T115") > 0)
        assertFalse(isSameVersion("v13.2.2-T112", "v13.2.2-T115"))
        assertFalse(isSameVersion("13.2.2", "v13.2.2-T115"))

        val nagramTagOnly = VersionOption("Stable", "13.2.2", "2026-12-03", listOf(AppVariant("Universal", "https://x/n.apk")), "v13.2.2-T115")
        assertEquals("13.2.2-T115", nagramTagOnly.displayVersion())

        val nagram = AppItem(
            id = "nagramx-turbo",
            packageName = "nu.gpu.nagram",
            latestVersion = "v13.2.2-T115",
            availableVersions = listOf(nagramTagOnly),
        )
        assertTrue(hasAvailableUpdate(nagram, "v13.2.2-T112", "Stable"))
        assertTrue(hasAvailableUpdate(nagram, "v13.2.2-T112", "Stable", InstalledBuild("v13.2.2-T112", "13.2.2-T112")))
        assertFalse(hasAvailableUpdate(nagram, "v13.2.2-T115", "Stable"))
    }

    @Test fun rebuildWithSameVersionTriggersUpdateWhenReleaseDateIsNewer() {
        val rebuiltApp = AppItem(
            id = "demo-rebuild",
            name = "Demo Rebuild",
            author = "Example",
            latestVersion = "21.23.492",
            availableVersions = listOf(
                VersionOption("Stable", "21.23.492", "2026-12-03", listOf(AppVariant("Universal", "https://example.com/app.apk")))
            ),
        )
        val olderBuild = InstalledBuild("21.23.492", "21.23.492", "2026-12-01")
        assertTrue(hasAvailableUpdate(rebuiltApp, "21.23.492", "Stable", olderBuild))
        assertEquals("2026-12-01 → 2026-12-03", formatUpdateTransition("21.23.492", "21.23.492", olderBuild, "2026-12-03"))

        val sameBuild = InstalledBuild("21.23.492", "21.23.492", "2026-12-03")
        assertFalse(hasAvailableUpdate(rebuiltApp, "21.23.492", "Stable", sameBuild))
    }

    @Test fun categoryFiltersDoNotRepeatMusicOrUtilityAppsAcrossUnrelatedCategories() {
        val musicPlayer = AppItem(
            id = "yt-music-client",
            name = "Sample Music",
            category = "Music",
            description = "A Material You YouTube Music streaming player with offline downloads, backup, and developer tools",
        )
        val movieApp = AppItem(
            id = "cinema-stream",
            name = "Cinema Stream",
            category = "Media",
            description = "Watch movies and TV streams without ads",
        )
        val utilityTool = AppItem(
            id = "cleaner",
            name = "Cleaner",
            category = "Utilities",
            description = "Privacy safe cleanup manager",
        )
        val apps = listOf(musicPlayer, movieApp, utilityTool)

        assertTrue(appMatchesCategoryFilter(musicPlayer, "Music"))
        assertFalse(appMatchesCategoryFilter(musicPlayer, "Media"))
        assertFalse(appMatchesCategoryFilter(musicPlayer, "Movies"))
        assertFalse(appMatchesCategoryFilter(musicPlayer, "Utility"))
        assertFalse(appMatchesCategoryFilter(musicPlayer, "Utilities"))
        assertFalse(appMatchesCategoryFilter(musicPlayer, "Privacy"))
        assertFalse(appMatchesCategoryFilter(musicPlayer, "Development"))

        assertTrue(appMatchesCategoryFilter(movieApp, "Media"))
        assertTrue(appMatchesCategoryFilter(movieApp, "Movies"))
        assertTrue(appMatchesCategoryFilter(utilityTool, "Utility"))

        val filterCats = availableFilterCategories(apps)
        assertEquals(listOf("All", "Media", "Music", "Utility"), filterCats)
        assertEquals(listOf("Media", "Music", "Utility"), homepageCategoryCards(apps).map { it.label })
    }

    @Test fun alternativePackageSourcesMatchSamePackageExcludingSelf() {
        val piko = AppItem(id = "ig-piko", name = "Instagram Piko", packageName = "com.instagram.android", author = "Piko")
        val hush = AppItem(id = "ig-hush", name = "HushGram", packageName = "com.instagram.android", author = "SysAdminDoc")
        val orbitCopy = OrbitApp(id = "orbit:ig", url = "https://github.com/example/ig", name = "Insta Orbit", packageName = "com.instagram.android").toItem()
        val other = AppItem(id = "yt", name = "YouTube", packageName = "com.google.android.youtube")
        val alts = alternativePackageSources(piko, listOf(piko, orbitCopy, hush, other))
        assertEquals(listOf("ig-hush", "orbit:ig"), alts.map { it.id })
        assertTrue(alternativePackageSources(AppItem(id = "nopkg", name = "NoPkg"), listOf(piko, hush)).isEmpty())
    }

    @Test fun orbitMetadataFallbackAndReleaseNotesExtraction() {
        assertEquals(
            "Awesome Android client",
            Orbit.cleanRepoMetaDescription("Awesome Android client. Contribute to org/app development by creating an account on GitHub.", "org/app"),
        )
        assertEquals(
            "",
            Orbit.cleanRepoMetaDescription("Contribute to org/app development by creating an account on GitHub.", "org/app"),
        )

        val forgejo = AppItem(id = "fg", repoUrl = "https://forgejo.example.org/alice/demo")
        assertEquals(
            "https://forgejo.example.org/api/v1/repos/alice/demo/releases/tags/v1.0.0" to "body",
            releaseNotesApi(forgejo, "v1.0.0"),
        )

        val ghHtml = """
            <html><body>
              <div data-test-selector="body-content">
                <div class="markdown-body my-3">
                  <h3>Highlights</h3>
                  <ul><li>Added material theme</li><li>Fixed crashes</li></ul>
                </div>
              </div>
            </body></html>
        """.trimIndent()
        val parsed = extractGithubWebReleaseNotes(ghHtml)
        assertNotNull(parsed)
        assertTrue("Added material theme" in parsed!!)
        assertTrue("Fixed crashes" in parsed)

        val atomEntry = """
            <entry>
              <title>v2.0.0</title>
              <content type="html">&lt;h2&gt;What&#39;s New&lt;/h2&gt;&lt;ul&gt;&lt;li&gt;Dark icon fix&lt;/li&gt;&lt;/ul&gt;</content>
            </entry>
        """.trimIndent()
        val atomParsed = Orbit.parseAtomEntryNotes(atomEntry)
        assertNotNull(atomParsed)
        assertTrue("What's New" in atomParsed!!)
        assertTrue("Dark icon fix" in atomParsed)

        val rel = CatalogProcessor.Release("v2.0.0", "v2.0.0", false, "2026-12-03T00:00:00Z", listOf(Triple("app.apk", "https://x/app.apk", 10L)), notes = atomParsed)
        val vo = Orbit.versionsOf(OrbitApp(id = "orbit:demo", url = "https://github.com/o/r"), listOf(rel)).single()
        assertTrue("Dark icon fix" in vo.notes)

        val obtainJson = json.parseToJsonElement("""{
            "id": "com.example.obtain",
            "name": "ObtainApp",
            "author": "Dev",
            "url": "https://github.com/o/r",
            "icon": "https://example.com/icon.png",
            "description": "Custom description"
        }""").let { it as kotlinx.serialization.json.JsonObject }
        val imported = Orbit.fromObtainium(obtainJson, 1000L)!!
        assertEquals("https://example.com/icon.png", imported.icon)
        assertEquals("Custom description", imported.about)
    }

    @Test fun debloatPackageValidationAndRestoreCommands() {
        assertNull(AppTracker.validateDebloatPackage(""))
        assertNull(AppTracker.validateDebloatPackage("   "))
        assertNull(AppTracker.validateDebloatPackage("null"))
        assertNull(AppTracker.validateDebloatPackage("com.bad;rm -rf /"))
        assertEquals("com.miui.analytics", AppTracker.validateDebloatPackage(" com.miui.analytics "))

        val cmds = AppTracker.debloatEnableCommands("com.miui.analytics")
        assertEquals("pm enable --user 0 com.miui.analytics", cmds[0])
        assertEquals("pm default-state --user 0 com.miui.analytics", cmds[1])
        assertEquals("pm enable com.miui.analytics", cmds[2])
        assertEquals("cmd package install-existing --user 0 com.miui.analytics", cmds[3])
    }

    @Test fun onDemandMarketMatchesFulfilledRequestsAndParsesIssues() {
        val demandPkg = AppDemand("d1", "LocalSend", packageName = "org.localsend.localsend_app")
        val demandRepo = AppDemand("d2", "Custom Name", repoUrl = "https://github.com/alice/my-app")
        val demandName = AppDemand("d3", "Breeze")
        val catalog = listOf(
            AppItem(id = "ls", name = "LocalSend", packageName = "org.localsend.localsend_app"),
            AppItem(id = "ma", name = "My App", githubRepo = "alice/my-app"),
        )
        val matched = matchFulfilledDemands(listOf(demandPkg, demandRepo, demandName), catalog)
        assertEquals(listOf("d1" to "ls", "d2" to "ma"), matched.map { it.first.id to it.second.id })

        val issueUrl = onDemandIssueUrl(demandPkg)
        assertTrue(issueUrl.startsWith("https://github.com/RookieEnough/Orion-Store/issues/new?labels=on-demand&title="))

        val raw = """[
            {"number":10,"title":"[OnDemand] Cool App","body":"**App Name:** Cool App\n**Package Name:** `com.cool.app`\n**Source / Repo:** https://github.com/a/cool\n\n**Notes:**\nNeed offline mode","html_url":"https://github.com/RookieEnough/Orion-Store/issues/10","reactions":{"total_count":5},"created_at":"2026-12-04T10:00:00Z"},
            {"number":11,"title":"[OnDemand] Top App","body":"**App Name:** Top App","html_url":"https://github.com/RookieEnough/Orion-Store/issues/11","reactions":{"total_count":12},"created_at":"2026-12-04T11:00:00Z"}
        ]"""
        val parsed = parseOnDemandIssues(raw)
        assertEquals(2, parsed.size)
        assertEquals("Top App", parsed[0].name)
        assertEquals(12, parsed[0].votes)
        assertEquals("com.cool.app", parsed[1].packageName)
        assertEquals("Need offline mode", parsed[1].notes)
    }
}
