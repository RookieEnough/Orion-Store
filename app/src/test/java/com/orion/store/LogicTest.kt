package com.orion.store

import com.orion.store.data.*
import com.orion.store.platform.ApkInsights
import com.orion.store.platform.AppTracker
import com.orion.store.platform.PkgInfo
import com.orion.store.platform.Verifier
import com.orion.store.ui.bundleIssueBody
import com.orion.store.ui.cleanPermName
import com.orion.store.ui.isProfane
import com.orion.store.ui.webSettingsImport

import org.junit.Assert.*
import org.junit.Test

class LogicTest {
    @Test fun tvInTheProductNameIsNotATvBuild() {
        fun variants(name: String, repo: String, vararg files: String): List<AppVariant> = CatalogProcessor.processItem(
            AppItem(id = repo, name = name, githubRepo = repo),
            mapOf(repo to listOf(CatalogProcessor.Release("v1.1.2", "v1.1.2", false, "2026-11-09T00:00:00Z", files.map { Triple(it, "https://x/$it", 40L) }))),
        ).availableVersions.single().variants
        // "TV" is part of the product name here
        val own = variants("OwnTV Mobile", "o/own", "OwnTV-Mobile-v1.1.2.apk", "OwnTV-Mobile-x86_64-v1.1.2.apk")
        assertEquals(2, own.size)
        assertTrue(own.all { variantFormFactor(it) == FormFactor.PHONE })
        // A real TV build next to the app name is still one
        val audify = variants("Audify", "o/audify", "AudifyTV-1.9.6.apk")
        assertEquals(FormFactor.TV, variantFormFactor(audify.single()))
        // Variants that were saved before the product field existed keep the file name judgement
        assertEquals(FormFactor.TV, variantFormFactor(AppVariant(name = "OwnTV-Mobile-v1.1.2.apk")))
        assertEquals("OwnTV", CatalogProcessor.productTvWords("OwnTV Mobile"))
        assertEquals("", CatalogProcessor.productTvWords("Foo TV"))
    }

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
        assertEquals("am force-stop ${Verifier.PKG}", dataSteps.first())
        assertTrue(dataSteps.any { it.startsWith("cmd appops set ${Verifier.PKG}") })
        assertTrue(dataSteps.contains(Verifier.DISABLE_CMD) && dataSteps.contains(Verifier.UNINSTALL_CMD))
        assertTrue(dataSteps.contains("pm suspend --user 0 ${Verifier.PKG}"))
        assertTrue(Verifier.secureSteps(system, gone).none { it == Verifier.UNINSTALL_CMD })
        val absent = Verifier.secureSteps(gone, gone)
        assertTrue(absent.none { it.startsWith("pm ") || it.startsWith("cmd appops") || it.startsWith("am ") })
        assertEquals(4, absent.size)
        assertTrue(absent.contains("settings put global upload_apk_enable 0"))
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

    @Test fun installedAppKeepsFreshCatalogFieldsAndLastKnownReleases() {
        val option = VersionOption("Stable", "1.1.2", "2026-11-01", listOf(AppVariant("Universal", "https://example.com/a.apk", 10_000_000L, "a.apk")), "v1.1.2")
        val old = AppItem(
            id = "a", name = "Old name", icon = "https://example.com/old.png", description = "old", screenshots = listOf("https://example.com/old-shot.png"),
            version = "1.1.2", latestVersion = "1.1.2", size = "9.5 MB", downloadUrl = "https://example.com/a.apk", variants = option.variants,
            availableVersions = listOf(option), downloadCount = 77, releaseNotes = "notes", stars = 5,
        )
        val fresh = AppItem(id = "a", name = "New name", icon = "https://example.com/new.png", description = "new", screenshots = listOf("https://example.com/new-shot.png"), stars = 9)
        val kept = CatalogProcessor.keepReleaseState(fresh, old)
        // Catalog fields come from the fresh entry
        assertEquals("https://example.com/new.png", kept.icon)
        assertEquals("New name", kept.name); assertEquals("new", kept.description)
        assertEquals(listOf("https://example.com/new-shot.png"), kept.screenshots)
        assertEquals(9, kept.stars)
        // Release state is the last known one
        assertEquals(old.availableVersions, kept.availableVersions); assertEquals(old.variants, kept.variants)
        assertEquals("1.1.2", kept.version); assertEquals("1.1.2", kept.latestVersion)
        assertEquals("9.5 MB", kept.size); assertEquals("https://example.com/a.apk", kept.downloadUrl)
        assertEquals(77L, kept.downloadCount); assertEquals("notes", kept.releaseNotes)
        // Without a fresh star count the last known one stays
        assertEquals(5, CatalogProcessor.keepReleaseState(fresh.copy(stars = null), old).stars)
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

    @Test fun anOlderBuildIsNeverOfferedAsAnUpdate() {
        // The catalog/Orbit listing still names 3.5.5 while the phone runs 3.5.6. A versionCode on that older option used to
        // flip it into an update ("3.5.6 -> 3.5.5").
        val app = AppItem(
            id = "orion-store", name = "Orion Store", packageName = "com.orion.store", latestVersion = "3.5.5",
            availableVersions = listOf(
                VersionOption("Stable", "3.5.5", "2026-12-01T00:00:00Z", listOf(AppVariant("Universal", "https://x/orion.apk", 100L, "orion.apk")), tag = "v3.5.5", versionCode = 48L),
            ),
        )
        val s = Settings(installedVersions = mapOf("orion-store" to "3.5.6"))
        val pkg = mapOf("com.orion.store" to PkgInfo(installed = true, version = "3.5.6", versionCode = 47L, lastUpdateTime = 1_000L))
        assertFalse(hasAvailableUpdateForSettings(app, s, installedPkgs = pkg))
        assertEquals(emptyList<AppItem>(), availableUpdates(listOf(app), s, 1L, pkg))
        // Same verdict with a recorded build in place
        val withBuild = s.copy(installedBuilds = mapOf("orion-store" to InstalledBuild("3.5.6", "3.5.6", "", lastUpdateTime = 2_000L)))
        assertFalse(hasAvailableUpdateForSettings(app, withBuild, installedPkgs = pkg))
        // A newer build is still an update
        assertTrue(hasAvailableUpdateForSettings(app.copy(availableVersions = listOf(app.availableVersions.first().copy(version = "3.5.7", tag = "v3.5.7"))), s))
    }

    @Test fun secondaryApksAreNeverRecommended() {
        // Cromite's Hide extra APKs drawer listed arm64_SystemWebView.apk with the blue Recommended badge, because the
        // architecture check ran on the filtered-out files too. Secondary files keep the compatibility hint only.
        assertEquals(true to true, archCompat("ARMv8a", "ARMv8a", listOf("arm64-v8a")))
        assertEquals(true to false, secondaryArchCompat("ARMv8a", "ARMv8a", listOf("arm64-v8a")))
        assertEquals(true to false, secondaryArchCompat("Universal", "Unknown", emptyList()))
        // The compatibility half is untouched, so "May not be compatible" still shows for a foreign architecture
        assertEquals(false to false, secondaryArchCompat("x86", "ARMv8a", listOf("arm64-v8a")))
        assertEquals(archCompat("ARMv7a", "ARMv8a", emptyList()).first, secondaryArchCompat("ARMv7a", "ARMv8a", emptyList()).first)
    }

    @Test fun everyRegexLiteralCompilesOnAndroidsStricterEngine() {
        // Android compiles patterns with ICU, which rejects a bare `}` (desktop java.util.regex tolerates it). One such
        // pattern threw PatternSyntaxException from a file's class initialiser, which surfaced as "could not auto-detect
        // repo metadata" on every device, and then as a crash. Robolectric cannot reproduce it, so audit the sources.
        val root = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).firstOrNull { it.isDirectory }
            ?: return // run from a directory without sources: nothing to check
        val literal = Regex("Regex\\(\\s*\"\"\"(?:.|\\n)*?\"\"\"|Regex\\(\"[^\"\\n]*\"\\)")
        val bad = mutableListOf<String>()
        root.walkTopDown().filter { it.extension == "kt" }.forEach { f ->
            val text = f.readText()
            literal.findAll(text).forEach { m ->
                var body = m.value
                    .removePrefix("Regex(").trim()
                    .removeSurrounding("\"\"\"")
                    .removeSuffix(")")
                body = body.removeSurrounding("\"")
                // Kotlin ${...} templates are code, not pattern text
                var probe = body
                var guard = 0
                while (probe.contains("\${") && guard++ < 50) {
                    val start = probe.indexOf("\${")
                    var depth = 0; var j = start + 1; var end = -1
                    while (j < probe.length) {
                        if (probe[j] == '{') depth++
                        else if (probe[j] == '}') { depth--; if (depth == 0) { end = j; break } }
                        j++
                    }
                    if (end < 0) break
                    probe = probe.substring(0, start) + "T" + probe.substring(end + 1)
                }
                var i = 0
                // `\p{L}` / `\P{Lu}` are legal: their braces are part of a Unicode property reference, not a quantifier.
                val props = Regex("""\\\\?[pP]\{[^}]*\}""").findAll(probe).map { it.range }.toList()
                while (i < probe.length) {
                    val c = probe[i]
                    if (c == '\\') { i += 2; continue }
                    if (props.any { i in it }) { i++; continue }
                    if (c == '{' && !Regex("""^\{\d+(,\d*)?\}""").containsMatchIn(probe.substring(i))) { bad += "${f.name}: $body"; break }
                    if (c == '}' && !Regex("""\{\d+(,\d*)?$""").containsMatchIn(probe.substring(0, i))) { bad += "${f.name}: $body"; break }
                    i++
                }
            }
        }
        assertTrue("Bare braces break Android's ICUs regex engine: $bad", bad.isEmpty())
    }

    @Test fun detectFailureReasonUnwrapsLinkageErrors() {
        // ExceptionInInitializerError carries no message; the class that actually failed is in its cause.
        val core = IllegalStateException("boom")
        val wrapped = ExceptionInInitializerError(core)
        assertEquals("ExceptionInInitializerError <- IllegalStateException: boom", detectFailureReason(wrapped))
        assertEquals("IllegalStateException: boom", detectFailureReason(core))
        assertTrue(detectFailureReason(OutOfMemoryError()).startsWith("OutOfMemoryError"))
    }

    @Test fun packageDetectionResolvesVariablesAndInterpolation() {
        // Many repos write `namespace = SOME_CONSTANT` or `applicationId = "$base.android"`. Detection used to see only
        // quoted literals, so those repos came back with no package at all.
        val kts = """
            android {
                namespace = MY_APP_ID
                defaultConfig {
                    applicationId = "${'$'}baseSuffix.android.gms"
                }
            }
        """.trimIndent()
        assertEquals("org.example.app", resolveGradleNamespace(kts, mapOf("MY_APP_ID" to "org.example.app")))
        assertEquals("app.revanced.android.gms", resolveGradleApplicationId(kts, mapOf("baseSuffix" to "app.revanced")))
        // Unresolvable identifiers stay unresolved instead of inventing a package
        assertNull(resolveGradleNamespace("namespace = UNKNOWN_ID", emptyMap()))
        // Literal forms keep working
        assertEquals("com.plain.app", resolveGradleApplicationId("""applicationId "com.plain.app""""))
        // `applicationIdSuffix` is not mistaken for `applicationId`
        assertNull(resolveGradleApplicationId("""applicationIdSuffix = ".debug""""))
    }

    @Test fun sameVersionRebuildRowComesOnlyFromAConfirmedVerdict() {
        // Patched builds keep the same version name, so a rebuild row is decided purely by release dates. That verdict is
        // made once from upstream data and published as-is, so mirror writes or screen re-warms cannot make it flash.
        val patched = AppItem(
            id = "youtube-morphe", name = "YouTube Morphe", packageName = "app.morphe.android.youtube",
            gitlabRepo = "Grininja/community-builds", latestVersion = "21.30.216",
            availableVersions = listOf(
                VersionOption("Stable", "21.30.216", "2026-12-06T00:00:00Z",
                    listOf(AppVariant("Universal", "https://x/a.apk", 100L, "a.apk", date = "2026-12-06T00:00:00Z")), tag = "v21.30.216"),
            ),
        )
        val s = Settings(
            installedVersions = mapOf("youtube-morphe" to "21.30.216"), enableRebuildDateCheck = true,
            installedBuilds = mapOf("youtube-morphe" to InstalledBuild("21.30.216", "21.30.216", "2026-12-01T00:00:00Z", lastUpdateTime = 1_000L)),
        )
        assertTrue(hasAvailableUpdateForSettings(patched, s))
        val inst = s.installedVersions.getValue("youtube-morphe")
        val stamp = installedBuildStamp(s.installedBuilds["youtube-morphe"])
        // No verdict yet (data came from a mirror): nothing is shown
        assertEquals(emptyList<AppItem>(), availableUpdates(listOf(patched), s, 1L))
        // Confirmed rebuild for the build on the phone: the row is shown
        val yes = mapOf("youtube-morphe" to RebuildVerdict(inst, stamp, true))
        assertEquals(listOf("youtube-morphe"), availableUpdates(listOf(patched), s, 1L, rebuildVerdicts = yes).map { it.id })
        // A verdict made for a different installed build no longer applies
        assertEquals(emptyList<AppItem>(), availableUpdates(listOf(patched), s, 1L, rebuildVerdicts = mapOf("youtube-morphe" to RebuildVerdict("21.30.215", stamp, true))))
        // And a verdict that found no newer rebuild stays quiet
        assertEquals(emptyList<AppItem>(), availableUpdates(listOf(patched), s, 1L, rebuildVerdicts = mapOf("youtube-morphe" to RebuildVerdict(inst, stamp, false))))
    }

    @Test fun updateRowNamesTheVersionItInstalls() {
        // The row used to resolve its own "to" version. When the channel resolved differently at render time it printed the
        // installed version back at the user ("3.5.5 -> 3.5.5") for an app that had a real update, and for apps listed by
        // both Orion Library and Orbit it printed that with nothing new at all.
        val app = AppItem(
            id = "demo", name = "Demo", latestVersion = "2.0.0",
            availableVersions = listOf(
                VersionOption("Beta", "2.0.0", "2026-12-01T00:00:00Z", listOf(AppVariant("Universal", "https://x/2.apk", 100L, "2.apk")), tag = "v2.0.0-beta.1"),
                VersionOption("Stable", "1.0.0", "2026-11-01T00:00:00Z", listOf(AppVariant("Universal", "https://x/1.apk", 90L, "1.apk")), tag = "v1.0.0"),
            ),
        )
        val onPre = Settings(installedVersions = mapOf("demo" to "1.0.0"), includePreReleases = true, stableOnly = false)
        assertEquals("Beta", onPre.streamFor(app))
        assertEquals("2.0.0-beta.1", offeredUpdateVersion(app, onPre))
        assertTrue(hasAvailableUpdateForSettings(app, onPre))
        // Stable only: the row names the stable build, never the installed one by accident
        val stableOnly = onPre.copy(includePreReleases = false, stableOnly = true)
        assertEquals("1.0.0", offeredUpdateVersion(app, stableOnly))
        assertFalse(hasAvailableUpdateForSettings(app, stableOnly))
    }

    @Test fun storeChannelRanksPreReleasesProperly() {
        // The store's own update check must see beta.2 as newer than beta.1, and the release as newer than its pre-releases.
        assertTrue(compareStoreVersion("3.6.0-beta.1", "3.6.0-beta.2") < 0)
        assertTrue(compareStoreVersion("3.6.0-beta.2", "3.6.0-beta.1") > 0)
        assertTrue(compareStoreVersion("3.6.0-beta.10", "3.6.0-beta.9") > 0)
        assertTrue(compareStoreVersion("3.6.0-beta.2", "3.6.0") < 0)
        assertTrue(compareStoreVersion("3.6.0", "3.6.0-beta.2") > 0)
        assertTrue(compareStoreVersion("3.5.7", "3.6.0-beta.1") < 0)
        assertTrue(compareStoreVersion("3.6.0-rc.1", "3.6.0-beta.2") > 0)
        assertEquals(0, compareStoreVersion("3.6.0-beta.1", "3.6.0-beta.1"))
        assertEquals(0, compareStoreVersion("3.6", "3.6.0"))
        // The channel helper: a beta user is offered the next beta and the final release, never a downgrade
        assertTrue(isStoreUpdateAvailable("3.6.0-beta.1", "3.6.0-beta.2"))
        assertTrue(isStoreUpdateAvailable("3.6.0-beta.2", "3.6.0"))
        assertFalse(isStoreUpdateAvailable("3.6.0", "3.6.0-beta.2"))
        assertFalse(isStoreUpdateAvailable("3.6.0-beta.2", "3.6.0-beta.1"))
        // Stable builds keep behaving exactly as before
        assertTrue(isStoreUpdateAvailable("3.5.6", "3.5.7"))
        assertFalse(isStoreUpdateAvailable("3.5.7", "3.5.7"))
    }

    @Test fun orionDataConfigCarriesTheBetaChannel() {
        val raw = """
            {"latestStoreVersion":"3.5.7","minStoreVersion":"2.0.0",
             "storeDownloadUrl":"https://github.com/RookieEnough/Orion-Store/releases/download/3.5.7/app-release.apk",
             "storeBeta":{"enabled":true,"latestVersion":"3.6.0-beta.1",
               "downloadUrl":"https://github.com/RookieEnough/Orion-Store/releases/download/3.6.0-beta.1/app-release.apk",
               "notesUrl":"https://github.com/RookieEnough/Orion-Store/releases/tag/3.6.0-beta.1"}}
        """.trimIndent()
        val c = json.decodeFromString<StoreConfig>(raw)
        assertEquals("3.6.0-beta.1", c.storeBeta?.latestVersion)
        assertTrue(c.storeBeta?.enabled == true)
        assertTrue(c.storeBeta!!.downloadUrl.endsWith("3.6.0-beta.1/app-release.apk"))
        // Absent block: the toggle still exists; nothing beta is offered
        val plain = json.decodeFromString<StoreConfig>("""{"latestStoreVersion":"3.5.7"}""")
        assertNull(plain.storeBeta)
        assertNull(plain.storeBeta?.latestVersion?.ifEmpty { null })
        // Beta off by default, so a fresh install never follows pre-releases
        assertFalse(Settings().storeBeta)
    }

    @Test fun anOfferRecordedAboveTheInstalledVersionDoesNotHideTheUpdate() {
        // 3.2.1 was installed outside Orion while only 3.2.2 is listed; the recorded offer was stamped with the newest listing.
        val app = AppItem(
            id = "mj-pdf-reader", name = "Mj Pdf Reader", packageName = "com.gitlab.mudlej.MjPdfReader", latestVersion = "3.2.2",
            availableVersions = listOf(
                VersionOption("Stable", "3.2.2", "2026-12-07T00:00:00Z", listOf(AppVariant("Universal", "https://x/mj.apk", 100L, "mj.apk")), tag = "V3.2.2"),
            ),
        )
        val build = InstalledBuild("3.2.1", "3.2.2", "", lastUpdateTime = 1_000L)
        val s = Settings(installedVersions = mapOf("mj-pdf-reader" to "3.2.1"), installedBuilds = mapOf("mj-pdf-reader" to build))
        assertNull(installedAs(app, "3.2.1", build))
        assertTrue(hasAvailableUpdateForSettings(app, s))
        // The same stamp on the matching version is still the build on the phone
        assertEquals("3.2.2", installedAs(app, "3.2.2", build.copy(versionName = "3.2.2"))?.displayVersion())
    }

    @Test fun variantFormFactorFromFileName() {
        assertEquals(FormFactor.PHONE, variantFormFactor(AppVariant(name = "Audify-1.9.6.apk")))
        assertEquals(FormFactor.TV, variantFormFactor(AppVariant(name = "AudifyTV-1.9.6.apk")))
        assertEquals(FormFactor.TV, variantFormFactor(AppVariant(name = "app-android-tv-arm64.apk")))
        assertEquals(FormFactor.WATCH, variantFormFactor(AppVariant(name = "AudifyWear-1.9.6.apk")))
        assertEquals(FormFactor.PHONE, variantFormFactor(AppVariant(name = "Settings-1.0.apk")))
    }

    @Test fun formFactorFirstThenRecommended() {
        val phone = AppVariant(name = "Audify-1.9.6.apk"); val tv = AppVariant(name = "AudifyTV-1.9.6.apk")
        val list = listOf(phone to (true to true), tv to (true to true))
        assertEquals(tv, applyFormFactor(list, FormFactor.TV).first().first)
        assertEquals(listOf(true, false), applyFormFactor(list, FormFactor.TV).map { it.second.second })
        val only = listOf(phone to (true to true))
        assertEquals(only, applyFormFactor(only, FormFactor.TV))
    }

    @Test fun anOfferPublishedYearsBeforeTheInstalledBuildIsNotAnUpdate() {
        // Appwatcher: 1.10 is a 2018 release, Play ships 1.7.0 today. The number alone made Orion offer that old tag.
        val app = AppItem(
            id = "appwatcher", name = "App Watcher", packageName = "com.appwatcher",
            latestVersion = "1.10", availableVersions = listOf(
                VersionOption("Stable", "1.10", "2018-05-20T00:00:00Z", listOf(AppVariant("Universal", "https://x/w.apk", 1L, "w.apk")), tag = "1.10"),
            ),
        )
        val installedMs = 1_764_000_000_000L // late 2025
        assertFalse(hasAvailableUpdate(app, "1.7.0", installedLastUpdateTime = installedMs))
        assertTrue(offerPredatesInstalled("2018-05-20T00:00:00Z", installedMs))
        // A release that merely ships later than the project published it is still an update
        val fresh = app.copy(
            latestVersion = "1.8.0",
            availableVersions = listOf(VersionOption("Stable", "1.8.0", "2025-11-01T00:00:00Z", listOf(AppVariant("Universal", "https://x/w.apk", 1L, "w.apk")), tag = "1.8.0")),
        )
        assertTrue(hasAvailableUpdate(fresh, "1.7.0", installedLastUpdateTime = installedMs))
        assertFalse(offerPredatesInstalled("2025-11-01T00:00:00Z", installedMs))
        // No known install date: unchanged behaviour
        assertFalse(offerPredatesInstalled("2018-05-20T00:00:00Z", 0L))
    }

    @Test fun storedProvenanceKeepsARelayInstallOnTheRelayListing() {
        // The row used to drift back to the catalog page minutes later, because a sync re-guessed ownership from versions.
        val catalogApp = AppItem(id = "shizucallrecorder", name = "ShizuCall Recorder", packageName = "com.kitsumed.shizucallrecorder")
        val relayApp = AppItem(id = "shizu:kitsumed/ShizuCallRecorder", name = "ShizuCallRecorder", packageName = "com.kitsumed.shizucallrecorder")
        val pkg = "com.kitsumed.shizucallrecorder"
        val group = listOf(catalogApp, relayApp)
        // Provenance wins over every record-based guess, in both directions
        assertEquals(relayApp.id, resolveOwnedAppId(group, pkg, "2.0.0", Settings(installProvenance = mapOf(pkg to relayApp.id)), null))
        assertEquals(catalogApp.id, resolveOwnedAppId(group, pkg, "2.0.0", Settings(installProvenance = mapOf(pkg to catalogApp.id)), null))
        // Even when both listings carry an install record, the stored provenance decides the My Apps row
        val both = mergeCatalogTwins(listOf(catalogApp), listOf(relayApp), setOf(catalogApp.id, relayApp.id), emptySet(), mapOf(pkg to relayApp.id))
        assertEquals(relayApp.id, both.single().id)
        val catalogRow = mergeCatalogTwins(listOf(catalogApp), listOf(relayApp), setOf(catalogApp.id, relayApp.id), emptySet(), mapOf(pkg to catalogApp.id))
        assertEquals(catalogApp.id, catalogRow.single().id)
    }
    @Test fun theListingThatHoldsTheDownloadKeepsTheInstallRecord() {
        // Installing from Relay used to record the install on the catalog entry, so My Apps then opened the catalog page.
        val catalogApp = AppItem(id = "shizucallrecorder", name = "ShizuCall Recorder", packageName = "com.kitsumed.shizucallrecorder")
        val relayApp = AppItem(id = "shizu:kitsumed/ShizuCallRecorder", name = "ShizuCallRecorder", packageName = "com.kitsumed.shizucallrecorder")
        val group = listOf(catalogApp, relayApp)
        assertEquals(relayApp.id, resolveOwnedAppId(group, "com.kitsumed.shizucallrecorder", "2.0.0", Settings(), null, setOf(relayApp.id)))
        assertEquals(catalogApp.id, resolveOwnedAppId(group, "com.kitsumed.shizucallrecorder", "2.0.0", Settings(), null, setOf(catalogApp.id)))
        // No local record to prefer: the existing version heuristics decide, as before
        assertNull(resolveOwnedAppId(group, "com.kitsumed.shizucallrecorder", "2.0.0", Settings(), null, emptySet()))
    }
    @Test fun attachedPrereleaseStaysInTheTagVersion() {
        assertEquals("1.27.1a.29", CatalogProcessor.extractVersion("v1.27.1a.29"))
        assertEquals("1.2.3a1", CatalogProcessor.extractVersion("v1.2.3a1"))
        assertEquals("2.0.0", CatalogProcessor.extractVersion("v2.0.0"))
        assertEquals("1.2.3", CatalogProcessor.extractVersion("app-1.2.3-arm64-v8a.apk"))
        assertEquals("1.2.3", CatalogProcessor.extractVersion("v1.2.3-beta.1"))
        // The installed version name equals the version taken from the tag, so there is no update to itself, and the next one is newer
        assertEquals(0, compareVersions("1.27.1a.29", CatalogProcessor.extractVersion("v1.27.1a.29")))
        assertTrue(compareVersions("1.27.1a.30", "1.27.1a.29") > 0)
        val item = CatalogProcessor.processItem(
            AppItem(id = "c", name = "C", githubRepo = "o/c"),
            mapOf("o/c" to listOf(
                CatalogProcessor.Release("v1.27.1a.29", "v1.27.1a.29", false, "2026-10-29T00:00:00Z", listOf(Triple("c.apk", "https://x/c29.apk", 40L))),
                CatalogProcessor.Release("v1.27.1a.28", "v1.27.1a.28", false, "2026-10-08T00:00:00Z", listOf(Triple("c.apk", "https://x/c28.apk", 40L))),
            )),
        )
        assertEquals(listOf("1.27.1a.29", "1.27.1a.28"), item.availableVersions.map { it.version })
    }

    @Test fun relayInstalledAppOpensTheRelayListing() {
        val catalogApp = AppItem(id = "shizucallrecorder", name = "ShizuCall Recorder", packageName = "com.kitsumed.shizucallrecorder", category = "Utility")
        val relayApp = AppItem(id = "shizu:kitsumed/ShizuCallRecorder", name = "ShizuCallRecorder", packageName = "com.kitsumed.shizucallrecorder", category = "Communication")
        // Installed from Relay: the row must be the Relay listing, so the page it opens matches the icon it shows.
        val relayInstalled = mergeCatalogTwins(listOf(catalogApp), listOf(relayApp), setOf("shizu:kitsumed/ShizuCallRecorder"))
        assertEquals("shizu:kitsumed/ShizuCallRecorder", relayInstalled.single().id)
        // Installed from Apps: catalog identity stays, with the Relay icon as before
        val catalogInstalled = mergeCatalogTwins(listOf(catalogApp), listOf(relayApp), setOf("shizucallrecorder"))
        assertEquals("shizucallrecorder", catalogInstalled.single().id)
        assertEquals("Communication", catalogInstalled.single().category)
        // Downloading from Relay then installing (records under the Relay id only) must keep a row at all: My Apps hides an
        // entry that carries no record, so the listing that has them has to be the one chosen.
        val downloadedThenInstalled = mergeCatalogTwins(listOf(catalogApp), listOf(relayApp), setOf("shizu:kitsumed/ShizuCallRecorder"), setOf("shizu:kitsumed/ShizuCallRecorder"))
        assertEquals("shizu:kitsumed/ShizuCallRecorder", downloadedThenInstalled.single().id)
        // A catalog download with the install later recorded under the catalog id keeps the catalog row
        val catalogDownloaded = mergeCatalogTwins(listOf(catalogApp), listOf(relayApp), setOf("shizucallrecorder"), setOf("shizucallrecorder"))
        assertEquals("shizucallrecorder", catalogDownloaded.single().id)
    }

    @Test fun latestVersionIsAnchoredToReleaseDatesNotVersionNumbers() {
        // AppWatcher numbers its 2018 prerelease 1.23 while the current line is 1.7.x, and only the newest release (1.7.0)
        // ships an .aab, so the newest installable build is 1.4.7. Ranking by number offered the 2018 build as "latest".
        val versions = listOf(
            VersionOption("Stable", "1.4.7", "2024-08-01T00:00:00Z", tag = "v1.4.7"),
            VersionOption("Beta", "1.23", "2018-03-01T00:00:00Z", tag = "v1.23"),
        )
        assertEquals("1.4.7", newestVersionOption(versions)?.displayVersion())
        val app = AppItem(id = "appwatcher", name = "AppWatcher", availableVersions = versions, latestVersion = "1.4.7")
        val onCurrent = Settings(includePreReleases = true, orbitIncludePre = true, installedVersions = mapOf("appwatcher" to "1.7.0"))
        assertEquals("Stable", onCurrent.streamFor(app))
        assertFalse(hasAvailableUpdateForSettings(app, onCurrent))
        // A real update is still offered to someone on an older build
        assertTrue(hasAvailableUpdateForSettings(app, onCurrent.copy(installedVersions = mapOf("appwatcher" to "1.4.6"))))
    }

    @Test fun relayCatalogTwinsMergeIntoOneMyAppsRow() {
        // A Relay build of an app the catalog also lists must not become a second entry: one row, the Relay icon and
        // category, with the catalog entry keeping install/update state. Relay-only apps join My Apps as themselves.
        val catalogApp = AppItem(id = "shizucallrecorder", name = "ShizuCallRecorder", packageName = "com.kitsumed.shizucallrecorder", category = "Utility", icon = "https://x/black.png")
        val relayTwin = AppItem(id = "shizu:kitsumed/ShizuCallRecorder", name = "ShizuCallRecorder", packageName = "com.kitsumed.shizucallrecorder", category = "Communication", icon = "https://x/green.png", shizukuUsage = "root")
        val relayOnly = AppItem(id = "shizu:d4rken-org/porter", name = "Porter", packageName = "d4rken.porter", category = "Shizuku implementations", icon = "https://x/porter.png")
        val merged = mergeCatalogTwins(listOf(catalogApp), listOf(relayTwin, relayOnly))
        assertEquals(listOf("shizucallrecorder", "shizu:d4rken-org/porter"), merged.map { it.id })
        val row = merged.first()
        assertEquals("https://x/green.png", row.icon)
        assertEquals("Communication", row.category)
        assertEquals("root", row.shizukuUsage)
        assertEquals("com.kitsumed.shizucallrecorder", row.packageName)
        // No Relay data: the catalog is handed back untouched
        assertEquals(listOf(catalogApp), mergeCatalogTwins(listOf(catalogApp), emptyList()))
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

    @Test fun iconCandidatesPreferStoreMetadataOverLauncherMipmaps() {
        val c = iconCandidates("app")
        assertEquals("fastlane/metadata/android/en-US/images/icon.png", c[0])
        assertEquals("metadata/en-US/images/icon.png", c[1])
        assertTrue(c.indexOf("metadata/en-US/images/icon.png") < c.indexOf("app/src/main/res/mipmap-xxxhdpi/ic_launcher.webp"))
        assertTrue(c.indexOf("app/src/main/res/mipmap-xxxhdpi/ic_launcher.png") < c.indexOf("app/src/main/res/mipmap-xxxhdpi/ic_launcher.webp"))
        assertTrue(c.indexOf("app/src/main/res/mipmap-xxxhdpi/ic_launcher.webp") < c.indexOf("app/src/main/res/mipmap-xxhdpi/ic_launcher.png"))
        assertEquals(c.size, c.toSet().size)
        assertTrue(iconCandidates().containsAll(ICON_PATHS))
        assertTrue("other/src/main/res/mipmap-xxxhdpi/ic_launcher.png" in iconCandidates("other"))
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

    @Test fun orbitReadsObtainiumInvertedApkFilterAndLinkFilter() {
        val extra = "{\"apkFilterRegEx\": \"\\\\barm\\\\b|x86|x64\", \"invertAPKFilter\": true, \"customLinkFilterRegex\": \"BETA\"}"
        val export = kotlinx.serialization.json.buildJsonObject {
            put("apps", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.buildJsonObject {
                put("id", kotlinx.serialization.json.JsonPrimitive("com.example.beta")); put("url", kotlinx.serialization.json.JsonPrimitive("https://example.org/beta/"))
                put("name", kotlinx.serialization.json.JsonPrimitive("Example")); put("additionalSettings", kotlinx.serialization.json.JsonPrimitive(extra))
            })))
        }.toString()
        val o = Orbit.parseImport(export, 0).single()
        assertTrue(o.apkFilterInvert); assertEquals("BETA", o.linkFilter); assertEquals("\\barm\\b|x86|x64", o.apkFilter)
        val files = listOf("Example-BETA-arm.apk", "Example-BETA-x86.apk", "Example-BETA-x64.apk", "Example-BETA-arm64.apk")
        val rel = com.orion.store.data.CatalogProcessor.Release("1.2.3", "", false, "", files.map { Triple(it, "https://example.org/$it", 1L) })
        assertEquals(listOf("Example-BETA-arm64.apk"), Orbit.versionsOf(o, listOf(rel)).single().variants.map { it.name })
        assertEquals(listOf("Example-BETA-arm.apk", "Example-BETA-x86.apk", "Example-BETA-x64.apk"), Orbit.versionsOf(o.copy(apkFilterInvert = false), listOf(rel)).single().variants.map { it.name })
        val back = Orbit.parseImport(Orbit.export(listOf(o)), 0).single()
        assertTrue(back.apkFilterInvert); assertEquals("BETA", back.linkFilter)
        assertFalse(Orbit.sameEntry(o, o.copy(id = "other", apkFilterInvert = false)))
        assertFalse(Orbit.sameEntry(o, o.copy(id = "other", linkFilter = "")))
        assertFalse(Orbit.parseImport(export.replace("invertAPKFilter", "unrelated"), 0).single().apkFilterInvert)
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
        assertEquals("Orion does not want Metrolist to be added on Orion.", Orbit.refused("https://github.com/mostafaalagamy/Metrolist", "Metrolist"))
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
        assertEquals("x86_64", CatalogProcessor.determineArch("App-x86_64.apk"))
        assertEquals("ARMv7a", CatalogProcessor.determineArch("App-arm-release.apk"))
        // Issue 337: TV builds keep their ABI; camelCase TV names are still TV form factor
        assertEquals("ARMv8a", CatalogProcessor.determineArch("SmartTube-arm64-tv.apk"))
        assertEquals("ARMv8a", CatalogProcessor.determineArch("BitChordTV-v1.10.1_arm64-v8a.apk"))
        assertEquals("ARMv8a", CatalogProcessor.determineArch("SonaraTV-v2.2.1_arm64-v8a.apk"))
        assertEquals("ARMv8a", CatalogProcessor.determineArch("Mangayomi-v0.9.97-android-tv-arm64-v8a.apk"))
        assertEquals("TV", CatalogProcessor.determineArch("BitChordTV-v1.10.1.apk"))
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

    @Test fun bucketSidecarsDropped() {
        // Issue 338: .apk.sha256/.idsig sidecars must not enter releases or inflate download counts
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"o/r":{"p":"https://x/","r":[
              {"t":"v1","d":1700000000,"a":[{"n":"app.apk","s":100,"c":5},{"n":"app.apk.sha256","s":10,"c":50},{"n":"app.apk.idsig","s":10,"c":7}]},
              {"t":"v0","d":1690000000,"a":[{"n":"app.apk.sha256","s":10,"c":9}]}
            ]}}"""
        )
        val releases = CatalogProcessor.releasesFromBucket("o/r", payload)
        assertEquals(1, releases.size)
        assertEquals(listOf("app.apk"), releases.single().assets.map { it.first })
        assertEquals(5L, releases.single().downloads)
    }

    @Test fun flavorRankingWithinArch() {
        // Issue 337: alphabetical order made debug the default and put fdroid sizes on the card
        assertTrue(CatalogProcessor.flavorRank("app-release.apk") < CatalogProcessor.flavorRank("app-debug.apk"))
        assertTrue(CatalogProcessor.flavorRank("app-universal.apk") < CatalogProcessor.flavorRank("app-fdroid.apk"))
        assertTrue(CatalogProcessor.flavorRank("SimpMusic-full-arm64-v8a.apk") < CatalogProcessor.flavorRank("SimpMusic-foss-arm64-v8a.apk"))
        // Jellyfin shape: every flavor is Universal, libre is its fdroid flavor, debug must go last
        val jelly = CatalogProcessor.processItem(
            AppItem(id = "jellyfin", name = "Jellyfin", githubRepo = "jellyfin/jellyfin-android"),
            mapOf("jellyfin/jellyfin-android" to listOf(CatalogProcessor.Release("v2.7.3", "v2.7.3", false, "2026-12-01T00:00:00Z",
                listOf(
                    Triple("jellyfin-android-v2.7.3-libre-debug.apk", "https://x/ld.apk", 329L),
                    Triple("jellyfin-android-v2.7.3-libre-release.apk", "https://x/lr.apk", 85L),
                    Triple("jellyfin-android-v2.7.3-proprietary-debug.apk", "https://x/pd.apk", 343L),
                    Triple("jellyfin-android-v2.7.3-proprietary-release.apk", "https://x/pr.apk", 94L),
                )))),
        )
        assertEquals(
            listOf("jellyfin-android-v2.7.3-proprietary-release.apk", "jellyfin-android-v2.7.3-libre-release.apk",
                "jellyfin-android-v2.7.3-libre-debug.apk", "jellyfin-android-v2.7.3-proprietary-debug.apk"),
            jelly.variants.map { it.name },
        )
        assertEquals("https://x/pr.apk", jelly.downloadUrl)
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

        // Issue 337: the disambiguator must not repeat the base label
        val uni = listOf(
            AppVariant("Universal", "u1", name = "app-release-universal.apk"),
            AppVariant("Universal", "u2", name = "app-release-all.apk"),
            AppVariant("Universal", "u3", name = "app-release-fdroid.apk"),
        )
        assertEquals("Universal", variantLabel(uni[0], uni))
        assertEquals("Universal", variantLabel(uni[1], uni))
        assertEquals("Universal · fdroid", variantLabel(uni[2], uni))

        // Issue 337: a TV build with an ABI still labels as TV, distinct from the phone flavor
        val chord = listOf(
            AppVariant("ARMv8a", "u1", name = "BitChord-v1.10.1_arm64-v8a.apk"),
            AppVariant("ARMv8a", "u2", name = "BitChordTV-v1.10.1_arm64-v8a.apk"),
        )
        assertEquals("ARMv8a", variantLabel(chord[0], chord))
        assertEquals("TV", variantLabel(chord[1], chord))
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

        // Issue 337: the lock must not silently choose between flavors sharing the locked arch
        val foss = AppVariant("ARMv8a", "https://x/app-foss-arm64-v8a.apk", name = "app-foss-arm64-v8a.apk")
        val full = AppVariant("ARMv8a", "https://x/app-full-arm64-v8a.apk", name = "app-full-arm64-v8a.apk")
        val lockV8 = Settings(lockVariant = true, preferredVariant = "ARMv8a")
        assertNull(lockedVariantPick(listOf(foss, full), emptyList(), lockV8))
        assertEquals(full, lockedVariantPick(listOf(full, armv7), emptyList(), lockV8))
        // Keyword-filtered secondary builds also force the picker
        assertNull(lockedVariantPick(listOf(full), listOf(foss), lockV8))
        // Lock off never auto-picks
        assertNull(lockedVariantPick(listOf(full), emptyList(), Settings(preferredVariant = "ARMv8a")))
        // A lone TV build matching the locked arch is not a silent phone download
        val tvBuild = AppVariant("ARMv8a", "https://x/BitChordTV-v1.10.1_arm64-v8a.apk", name = "BitChordTV-v1.10.1_arm64-v8a.apk")
        assertNull(lockedVariantPick(listOf(tvBuild), emptyList(), lockV8))

        // Locked picker shows locked-arch builds from primary and secondary, flavor-ranked;
        // other arches hide in the extra section
        val univ = AppVariant("Universal", "https://x/app-universal.apk", name = "app-universal.apk")
        val sec = AppVariant("ARMv8a", "https://x/app-fdroid-arm64-v8a.apk", name = "app-fdroid-arm64-v8a.apk")
        val (shownLocked, hiddenLocked) = lockedPickerSplit(listOf(foss, armv7, full, univ), listOf(sec), lockV8)
        assertEquals(listOf(full, foss, sec), shownLocked)
        assertEquals(listOf(armv7, univ), hiddenLocked)
        // Secondary duplicates of a primary build never appear twice
        assertEquals(listOf(armv7), lockedPickerSplit(listOf(full, armv7), listOf(full), lockV8).second)
        // Keyword inversion: the listing keyword kept only fdroid builds primary and pushed the
        // standard build into secondary. The locked picker must surface the standard build first,
        // and Download must not silently take the fdroid flavor.
        val fdroidV8 = AppVariant("ARMv8a", "https://x/app-arm64-v8a-fdroid-release.apk", name = "app-arm64-v8a-fdroid-release.apk")
        val defaultV8 = AppVariant("ARMv8a", "https://x/app-arm64-v8a-release.apk", name = "app-arm64-v8a-release.apk")
        val fdroidUniv = AppVariant("Universal", "https://x/app-fdroid-release.apk", name = "app-fdroid-release.apk")
        val (shownInv, hiddenInv) = lockedPickerSplit(listOf(fdroidV8, fdroidUniv), listOf(defaultV8, univ), lockV8)
        assertEquals(listOf(defaultV8, fdroidV8), shownInv)
        assertEquals(listOf(fdroidUniv, univ), hiddenInv)
        assertNull(lockedVariantPick(listOf(fdroidV8), listOf(defaultV8), lockV8))
        // A lone locked-arch build sitting in secondary is shown, not hidden, but never auto-picked
        val (shownSecOnly, hiddenSecOnly) = lockedPickerSplit(listOf(armv7, univ), listOf(defaultV8), lockV8)
        assertEquals(listOf(defaultV8), shownSecOnly)
        assertEquals(listOf(armv7, univ), hiddenSecOnly)
        assertNull(lockedVariantPick(listOf(armv7), listOf(defaultV8), lockV8))
        // Secondary builds of other arches do not block a single unambiguous primary pick
        assertEquals(full, lockedVariantPick(listOf(full), listOf(armv7), lockV8))
        // No locked-arch build anywhere: full primary list shows, never an empty picker
        val secOther = AppVariant("x86_64", "https://x/app-x86_64.apk", name = "app-x86_64.apk")
        val (shownNone, hiddenNone) = lockedPickerSplit(listOf(armv7, univ), listOf(secOther), lockV8)
        assertEquals(listOf(armv7, univ), shownNone)
        assertEquals(listOf(secOther), hiddenNone)
        // Lock off: everything primary shows, secondary stays hidden as before
        val (shownOff, hiddenOff) = lockedPickerSplit(listOf(foss, armv7), listOf(sec), Settings(preferredVariant = "ARMv8a"))
        assertEquals(listOf(foss, armv7), shownOff)
        assertEquals(listOf(sec), hiddenOff)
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

    @Test fun searchFindsEveryWordOfTheQueryInAnyOrder() {
        val a = AppItem(id = "battery-tool", name = "Cell Watch", description = "Shows the battery level of your Bluetooth devices")
        val b = AppItem(id = "notes", name = "Notes", description = "Plain notes, no Bluetooth")
        val c = AppItem(id = "bluetooth-battery", name = "Bluetooth Battery", description = "Battery of earbuds")
        val list = listOf(a, b, c)
        fun ids(q: String) = CatalogProcessor.search(q, "All", SortOption.HOME, list).map { it.id }
        // The words are not side by side in the description of a, which the old phrase search missed
        assertEquals(listOf("bluetooth-battery", "battery-tool"), ids("bluetooth battery"))
        assertEquals(listOf("bluetooth-battery", "battery-tool"), ids("battery bluetooth"))
        assertEquals(listOf("bluetooth-battery", "battery-tool"), ids("  BLUETOOTH   battery "))
        // A word that no app has leaves nothing, and one word behaves as before
        assertEquals(emptyList<String>(), ids("bluetooth keyboard"))
        assertEquals(listOf("bluetooth-battery", "battery-tool", "notes"), ids("bluetooth"))
        assertEquals(listOf("notes"), ids("notes"))
        assertEquals(3, ids("").size)
    }

    @Test fun preReleaseStreams() {
        val storeApp = AppItem(
            id = "demo",
            availableVersions = listOf(
                VersionOption("Stable", "1.2.0", "2026-11-01"),
                VersionOption("Beta", "1.3.0-beta1", "2026-11-20"),
            ),
        )
        assertTrue(Settings().stableOnly)
        assertEquals("Stable", Settings().streamFor(storeApp))
        assertEquals("Stable", Settings(includePreReleases = false).streamFor(storeApp))
        assertEquals("Beta", Settings(includePreReleases = true, stableOnly = false).streamFor(storeApp))
        // StableOnly always overrides includePreReleases for Orion Library
        assertEquals("Stable", Settings(stableOnly = true, includePreReleases = true).streamFor(storeApp))
        // When Stable is newer than Beta, Stable still wins even with pre-releases enabled
        val newerStable = AppItem(
            id = "demo2",
            availableVersions = listOf(
                VersionOption("Stable", "2.0.0", "2026-11-25"),
                VersionOption("Beta", "1.9.0-beta1", "2026-11-10"),
            ),
        )
        assertEquals("Stable", Settings(includePreReleases = true, stableOnly = false).streamFor(newerStable))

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
            patches = listOf("custom-patch"),
            latestVersion = "21.23.492",
            availableVersions = listOf(
                VersionOption("Stable", "21.23.492", "2026-12-03T18:00:00Z", listOf(AppVariant("Universal", "https://example.com/app.apk")), tag = "latest")
            ),
        )
        val olderBuild = InstalledBuild("21.23.492", "21.23.492", "2026-12-01T12:00:00Z", lastUpdateTime = 1_000L, sourceAppId = "demo-rebuild")
        assertTrue(hasAvailableUpdate(rebuiltApp, "21.23.492", "Stable", olderBuild))
        assertEquals("2026-12-01 → 2026-12-03", formatUpdateTransition("21.23.492", "21.23.492", olderBuild, "2026-12-03T18:00:00Z"))

        val sameBuild = InstalledBuild("21.23.492", "21.23.492", "2026-12-03T18:00:00Z", lastUpdateTime = 2_000L, sourceAppId = "demo-rebuild")
        assertFalse(hasAvailableUpdate(rebuiltApp, "21.23.492", "Stable", sameBuild))
    }

    @Test fun liteApksLinkIsSignedBeforeTheReferer() {
        // Three hours after the Unix time 0 is 10800; base64 twice, "=" escaped
        assertEquals("https://cdn.example/x.apk?token=TVRBNE1EQT0%3D#https://liteapks.com/app", Orbit.liteApksSigned("https://cdn.example/x.apk#https://liteapks.com/app", 0))
        assertEquals("https://cdn.example/x.apk?token=TVRBNE1EQT0%3D", Orbit.liteApksSigned("https://cdn.example/x.apk", 0))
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

    @Test fun packageRecordedForAnotherEntryIsNotInstalledHere() {
        val base = AppItem(id = "base", name = "Base", packageName = "com.music.base")
        val fork = AppItem(id = "fork", name = "Fork", packageName = "com.music.base")
        val other = AppItem(id = "other", name = "Other", packageName = "com.other")
        val s = Settings(installedVersions = mapOf("base" to "1.11.1"))
        val catalog = listOf(base, fork, other)
        assertTrue(packageHeldByAnotherEntry(fork, s, catalog))
        assertFalse(packageHeldByAnotherEntry(base, s, catalog))
        assertFalse(packageHeldByAnotherEntry(other, s, catalog))
        // Nothing recorded for the package: the entry may still be the one on the phone.
        assertFalse(packageHeldByAnotherEntry(fork, Settings(), catalog))
        // Once the fork has its own record it is installed, whatever else lists the package.
        assertFalse(packageHeldByAnotherEntry(fork, Settings(installedVersions = mapOf("base" to "1.11.1", "fork" to "1.11.1")), catalog))
        // The package the fork's own APK named wins over the one the catalog lists.
        assertFalse(packageHeldByAnotherEntry(fork, s.copy(resolvedPackageNames = mapOf("fork" to "com.music.fork")), catalog))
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

    @Test fun versionOrderingCorpusTaxonomyAndComparatorLaws() {
        val pairs = listOf(
            Triple("1.2.3", "1.2.4", -1),
            Triple("2.0", "2.0.0", 0),
            Triple("v1.4.0", "1.4", 0),
            Triple("7", "10", -1),
            Triple("r9", "r12", -1),
            Triple("2024.11.05", "2024.11.5", 0),
            Triple("2024.11.05", "2024.12.01", -1),
            Triple("1.0.0+build5", "1.0.0", 0),
            Triple("1.0.0+build5", "1.0.0+build9", 0),
            Triple("1.2.3-alpha", "1.2.3-beta", -1),
            Triple("1.2.3-beta.2", "1.2.3-beta.11", -1),
            Triple("3.0.0-beta.11", "3.0.0-beta.12", -1),
            Triple("1.2.3-rc1", "1.2.3-rc.1", 0),
            Triple("1.2.3-rc", "1.2.3-rc.1", -1),
            Triple("1.2.3-dev.9", "1.2.3-alpha.1", -1),
            Triple("1.2.3a1", "1.2.3", -1),
            Triple("1.2.3", "1.2.3a", -1),
            Triple("1.2.3a", "1.2.3b", -1),
            Triple("v13.2.2-T112", "v13.2.2-T115", -1),
            Triple("v13.2.2-rc.9", "v13.2.2-T112", -1),
            Triple("v13.2.2-T115", "13.2.2", -1),
            Triple("12.46.1", "12.46.1-prod.01", 0),
            Triple("1.5.0 Final", "1.5.0-stable", 0),
            Triple("1.5.0", "1.5.0-hotfix.1", -1),
            Triple("5.7.0", "5.7.0_83", -1),
            Triple("5.7.0_83", "5.7.0_84", -1),
            Triple("2.1.0 (arm64)", "2.1.0", 0),
            Triple("app-v4.2.1-release", "4.2.1", 0),
            Triple("1.2.3-beta.99", "1.2.3-rc.1", -1),
            Triple("1.2.3-rc.9", "1.2.3", -1),
            Triple("1.2.3-hotfix.1", "1.2.3_83", -1),
            Triple("202612051430", "202612051500", -1),
            Triple("1.0.0-alpha.1", "1.0.0-alpha.01", 0),
            Triple("v2.0.0-beta.2", "2.0.0-beta.1", 1),
        )
        pairs.forEach { (a, b, expectedSign) ->
            val cmp = compareVersions(a, b)
            assertEquals("compareVersions($a, $b)", expectedSign, Integer.signum(cmp))
            assertEquals("antisymmetry($b, $a)", -expectedSign, Integer.signum(compareVersions(b, a)))
            assertEquals("reflexive($a)", 0, compareVersions(a, a))
            assertEquals("reflexive($b)", 0, compareVersions(b, b))
        }

        // Strict weak ordering / TimSort stability across all corpus tokens + real edge strings
        val allVersions = (pairs.flatMap { listOf(it.first, it.second) } + listOf(
            "Latest", "Pre-release", "v0.5.5j", "v0.5.5k", "2.1.4+fork.102.moshinda", "2.1.4+fork.103.moshinda",
            "6.0.8.11_DE-1.57.0-beta10", "6.0.8.11_DE-1.57.1-beta10", "1.102.2-t6cac91817-g8c99ed49d", "v13.4.0-release.1",
        )).distinct()
        val sorted = allVersions.sortedWith(::compareVersions)
        assertEquals(allVersions.size, sorted.size)
        for (i in sorted.indices) {
            for (j in i until minOf(sorted.size, i + 10)) {
                assertTrue("Expected sorted[${sorted[i]}] <= sorted[${sorted[j]}]", compareVersions(sorted[i], sorted[j]) <= 0)
            }
        }

        // Companion 5.7.0_83 versionCode bridge
        val underscoreApp = AppItem(
            id = "u-demo",
            latestVersion = "5.7.0_83",
            availableVersions = listOf(VersionOption("Stable", "5.7.0_83", "2026-12-01", listOf(AppVariant("Universal", "https://x/a.apk")))),
        )
        assertFalse(hasAvailableUpdate(underscoreApp, "5.7.0", "Stable", installedVersionCode = 83L))
        assertTrue(hasAvailableUpdate(underscoreApp, "5.7.0", "Stable", installedVersionCode = 82L))
    }

    @Test fun xPikoProdSuffixAndPendingCommit() {
        assertEquals(0, compareVersions("12.46.1", "12.46.1-prod.01"))
        assertEquals(0, compareVersions("12.46.1-prod.01", "12.46.1"))

        val piko = AppItem(
            id = "twitter-revanced",
            name = "X Piko",
            author = "crimera",
            packageName = "com.twitter.android",
            gitlabRepo = "Grininja/community-builds",
            releaseKeyword = "x-new",
            latestVersion = "12.46.1",
            availableVersions = listOf(
                VersionOption(
                    "Stable",
                    "12.46.1",
                    "2026-12-04T15:02:00Z",
                    listOf(AppVariant("Universal", "https://x/x-new-universal-piko-patches-v12.46.1-prod.01.apk", 132_599_173L, "x-new-universal-piko-patches-v12.46.1-prod.01.apk", date = "2026-12-04T15:02:00Z")),
                    tag = "latest",
                )
            ),
        )
        // Before PR #273 fix: -prod.01 differed from 12.46.1; now equal and not flagged when matching size/build
        assertFalse(
            hasAvailableUpdate(
                piko,
                installed = "12.46.1-prod.01",
                stream = "Stable",
                build = InstalledBuild("12.46.1-prod.01", "12.46.1", "2026-12-04T15:02:00Z", lastUpdateTime = 1_796_400_000_000L, sourceAppId = "twitter-revanced", variantKey = "Universal", apkSize = 132_599_173L),
                installedApkSize = 132_599_173L,
            )
        )

        // Pending commit with expectedVersionName="12.46.1" succeeds when PM reports "12.46.1-prod.01"
        val pending = PendingBuildInstall(
            packageName = "com.twitter.android",
            appId = "twitter-revanced",
            expectedVersionName = "12.46.1",
            targetReleaseDate = "2026-12-04T15:02:00Z",
            variantKey = "Universal",
            downloadedApkSize = 132_599_173L,
            previousLastUpdateTime = 1_000L,
            startedAtMs = 5_000L,
        )
        val rec = reconcileInstalledBuild(
            appId = "twitter-revanced",
            freshVersion = "12.46.1-prod.01",
            freshLastUpdateTime = 2_000L,
            freshApkSize = 132_599_173L,
            freshIsSplit = false,
            installerPkg = "com.android.packageinstaller",
            existing = InstalledBuild("12.46.1-prod.01", "12.46.1", "2026-12-01T10:00:00Z", lastUpdateTime = 1_000L, sourceAppId = "twitter-revanced"),
            pendingForPackage = listOf(pending),
            now = 10_000L,
        )
        assertTrue(rec.matchedPending)
        assertEquals("2026-12-04T15:02:00Z", rec.build.releaseDate)
        assertEquals(2_000L, rec.build.lastUpdateTime)
        assertFalse(hasAvailableUpdate(piko, "12.46.1-prod.01", "Stable", rec.build))
    }

    @Test fun previewOfferStampedOverStableInstallDoesNotHideTheUpdate() {
        // InstalledBuild.offered is stamped from the newest build offered on the active channel. Turning pre-releases on
        // therefore writes a preview (7.4.1) over a phone that still holds the stable 7.4.0, and reading that stamp back
        // as "the build we installed" hid every preview update for any app whose channel has previews: the version list
        // showed 7.4.1-dev.8 while the page kept saying Open (MicroG-RE, and any repo structured like it).
        val microG = AppItem(
            id = Orbit.idFor("https://github.com/WSTxda/MicroG-RE"),
            name = "MicroG-RE",
            packageName = "app.revanced.android.gms",
            githubRepo = "WSTxda/MicroG-RE",
            latestVersion = "7.4.1",
            version = "7.4.1",
            availableVersions = listOf(
                VersionOption("Beta", "7.4.1", "2026-12-04T11:36:16Z",
                    listOf(AppVariant("ARMv8a", "https://x/microg-7.4.1-dev.8-noicon-arm64-v8a.apk", 46_175_374L, "microg-7.4.1-dev.8-noicon-arm64-v8a.apk", date = "2026-12-04T11:36:16Z")),
                    tag = "7.4.1-dev.8"),
                VersionOption("Stable", "7.4.0", "2026-11-25T18:09:06Z",
                    listOf(AppVariant("ARMv8a", "https://x/microg-7.4.0-noicon-arm64-v8a.apk", 45_927_168L, "microg-7.4.0-noicon-arm64-v8a.apk", date = "2026-11-25T18:09:06Z")),
                    tag = "7.4.0"),
            ),
        )
        val settings = Settings(orbitIncludePre = true, installedVersions = mapOf(microG.id to "7.4.0"))
        // A preview stamped as the offer must never be read as the installed build; the stable option is the real one
        val previewStamp = InstalledBuild("7.4.0", "7.4.1", "", lastUpdateTime = 1_796_000_000_000L, apkSize = 45_927_168L)
        assertEquals("7.4.0", installedAs(microG, "7.4.0", previewStamp)?.displayVersion())
        assertTrue(hasAvailableUpdate(microG, "7.4.0", "Beta", previewStamp, installedVersionCode = 2_407_400L, settings = settings))
        assertTrue(hasAvailableUpdate(microG, "7.4.0", "Beta", InstalledBuild("7.4.0", "7.4.1-dev.8", ""), settings = settings))

        // The honest record still resolves the same build, so previews stay offered against a stable install
        val stableStamp = InstalledBuild("7.4.0", "7.4.0", "2026-11-25T18:09:06Z", lastUpdateTime = 1_796_000_000_000L, apkSize = 45_927_168L)
        assertEquals("7.4.0", installedAs(microG, "7.4.0", stableStamp)?.displayVersion())
        assertTrue(hasAvailableUpdate(microG, "7.4.0", "Beta", stableStamp, settings = settings))

        // The preview really is installed: nothing newer exists, so no update is invented
        assertFalse(hasAvailableUpdate(microG, "7.4.1-dev.8", "Beta", InstalledBuild("7.4.1-dev.8", "7.4.1", ""), settings = settings))

        // A catalog whose labels are not the phone's version name still resolves through the recorded offer
        val dated = AppItem(
            id = "dated",
            availableVersions = listOf(
                VersionOption("Beta", "20261101", variants = listOf(AppVariant("Universal", "u2"))),
                VersionOption("Beta", "20261020", variants = listOf(AppVariant("Universal", "u"))),
                VersionOption("Stable", "1.5.0", variants = listOf(AppVariant("Universal", "s"))),
            ),
        )
        val datedBuild = InstalledBuild("1.4.2", "20261020")
        assertEquals("20261020", installedAs(dated, "1.4.2", datedBuild)?.displayVersion())
        assertTrue(hasAvailableUpdate(dated, "1.4.2", "Beta", datedBuild))
    }

    @Test fun sameVersionRebuildReconcileAndFallbackLifecycle() {
        val morphe = AppItem(
            id = "youtube-revanced",
            name = "YouTube Morphe",
            packageName = "app.morphe.android.youtube",
            gitlabRepo = "Grininja/community-builds",
            latestVersion = "21.30.216",
            availableVersions = listOf(
                VersionOption(
                    "Stable",
                    "21.30.216",
                    "2026-12-04T18:00:00Z",
                    listOf(AppVariant("Universal", "https://x/yt.apk", 144_000_000L, "youtube-universal-morphe-v21.30.216.apk", date = "2026-12-04T18:00:00Z")),
                    tag = "latest",
                )
            ),
        )
        val oldBuild = InstalledBuild("21.30.216", "21.30.216", "2026-12-04T14:00:00Z", lastUpdateTime = 1_796_390_000_000L, sourceAppId = "youtube-revanced", variantKey = "Universal", apkSize = 144_000_000L)
        // Newer rebuild on the exact same UTC day still flags even if byte size matches
        assertTrue(hasAvailableUpdate(morphe, "21.30.216", "Stable", oldBuild, installedApkSize = 144_000_000L))

        val pending = PendingBuildInstall("app.morphe.android.youtube", "youtube-revanced", "21.30.216", "2026-12-04T18:00:00Z", "Universal", 144_000_000L, 1_796_390_000_000L, startedAtMs = 1_796_408_000_000L)
        // Cancelled install: lastUpdateTime unchanged -> pending NOT committed, update stays available
        val cancelled = reconcileInstalledBuild("youtube-revanced", "21.30.216", 1_796_390_000_000L, 144_000_000L, false, "com.android.packageinstaller", oldBuild, listOf(pending), 1_796_408_500_000L)
        assertFalse(cancelled.matchedPending)
        assertEquals("2026-12-04T14:00:00Z", cancelled.build.releaseDate)
        assertTrue(hasAvailableUpdate(morphe, "21.30.216", "Stable", cancelled.build))

        // Intervening foreign-store install during live pending window -> rejected
        val intervened = reconcileInstalledBuild("youtube-revanced", "21.30.216", 1_796_408_100_000L, 144_000_000L, false, "com.android.vending", oldBuild, listOf(pending), 1_796_408_500_000L)
        assertFalse(intervened.matchedPending)
        assertEquals("", intervened.build.releaseDate)

        // Successful install: lastUpdateTime advances + apkSize matches -> commits new timestamp & clears update
        val committed = reconcileInstalledBuild("youtube-revanced", "21.30.216", 1_796_408_100_000L, 144_000_000L, false, "com.android.packageinstaller", oldBuild, listOf(pending), 1_796_408_500_000L)
        assertTrue(committed.matchedPending)
        assertEquals("2026-12-04T18:00:00Z", committed.build.releaseDate)
        assertFalse(hasAvailableUpdate(morphe, "21.30.216", "Stable", committed.build))

        // No recorded release date: nothing to compare against, so the build counts as up to date. Guessing from APK size
        // or install time used to flag rebuilds that were not there, and those rows stuck around.
        val remoteEpoch = parseReleaseEpochMs("2026-12-04T18:00:00Z")
        val skewedTime = remoteEpoch - 86_400_000L
        assertFalse(hasAvailableUpdate(morphe, "21.30.216", "Stable", InstalledBuild("21.30.216", "21.30.216", "", skewedTime), installedLastUpdateTime = skewedTime, installedApkSize = 144_000_000L))
        assertFalse(hasAvailableUpdate(morphe, "21.30.216", "Stable", InstalledBuild("21.30.216", "21.30.216", "", skewedTime), installedLastUpdateTime = skewedTime, installedApkSize = 140_000_000L))
        assertFalse(hasAvailableUpdate(morphe, "21.30.216", "Stable", InstalledBuild("21.30.216", "21.30.216", "", remoteEpoch - 60_000L), installedLastUpdateTime = remoteEpoch - 60_000L, installedApkSize = 140_000_000L))
    }

    @Test fun multiListingVariantForeignStoreAndRecoveryControls() {
        val arm64Var = AppVariant("ARM64", "https://x/app-arm64.apk", 50_000L, "app-arm64.apk", date = "2026-12-01T10:00:00Z")
        val uniVar = AppVariant("Universal", "https://x/app-uni.apk", 80_000L, "app-universal.apk", date = "2026-12-04T12:00:00Z")
        val multiVarApp = AppItem(
            id = "listing-a",
            packageName = "com.example.shared",
            patches = listOf("p"),
            latestVersion = "2.0.0",
            availableVersions = listOf(VersionOption("Stable", "2.0.0", "2026-12-04T12:00:00Z", listOf(uniVar, arm64Var), tag = "latest")),
        )
        val armBuild = InstalledBuild("2.0.0", "2.0.0", "2026-12-01T10:00:00Z", lastUpdateTime = 5_000L, sourceAppId = "listing-a", variantKey = "ARMv8a")
        // Re-uploading Universal does not falsely flag an installed ARMv8a variant
        assertFalse(hasAvailableUpdate(multiVarApp, "2.0.0", "Stable", armBuild, deviceArch = "Universal"))

        // Listing B never inherits Listing A's recorded release date, so it has no date to compare and stays quiet: the
        // same package is already installed, and claiming a rebuild for the twin listing was a phantom update.
        val listingB = multiVarApp.copy(id = "listing-b")
        assertFalse(hasAvailableUpdate(listingB, "2.0.0", "Stable", armBuild.copy(lastUpdateTime = 1_000L), installedLastUpdateTime = 1_000L))

        // Foreign store guard suppresses unowned Play Store installs while allowing local/ADB installers
        assertTrue(isForeignStoreManagedPatchedBuild(multiVarApp, "com.android.vending", null))
        assertFalse(isForeignStoreManagedPatchedBuild(multiVarApp, "com.android.shell", null))
        assertFalse(isForeignStoreManagedPatchedBuild(multiVarApp, "com.android.vending", armBuild))
        assertFalse(hasAvailableUpdate(multiVarApp, "2.0.0", "Stable", build = InstalledBuild("2.0.0", "2.0.0", "2026-12-01T00:00:00Z", lastUpdateTime = 1_000L, sourceAppId = ""), installerPkg = "com.android.vending"))
        assertTrue(hasAvailableUpdate(multiVarApp, "2.0.0", "Stable", build = InstalledBuild("2.0.0", "2.0.0", "2026-12-01T00:00:00Z", lastUpdateTime = 1_000L, sourceAppId = ""), installerPkg = "com.android.packageinstaller"))

        // v3.5.4 -> v3.5.5 migration: lastUpdateTime == 0L stamps device timestamp in place without wiping valid releaseDate
        val migrated = reconcileInstalledBuild("listing-a", "2.0.0", 99_000L, 50_000L, false, "", InstalledBuild("2.0.0", "2.0.0", "2026-12-01T10:00:00Z", 0L), emptyList(), 100_000L)
        assertFalse(migrated.matchedPending)
        assertEquals(99_000L, migrated.build.lastUpdateTime)
        assertEquals("2026-12-01T10:00:00Z", migrated.build.releaseDate)

        // Remote kill switch disables same-version rebuild flags immediately without mutating saved data
        assertFalse(hasAvailableUpdate(multiVarApp, "2.0.0", "Stable", armBuild.copy(releaseDate = "2026-11-01T00:00:00Z"), enableRebuildDateCheck = false))

        // Manual reset clears rebuild tracking fields while preserving installedVersions
        val reset = Settings(installedVersions = mapOf("listing-a" to "2.0.0"), installedBuilds = mapOf("listing-a" to armBuild)).resetRebuildTracking()
        assertEquals("2.0.0", reset.installedVersions["listing-a"])
        assertEquals("", reset.installedBuilds["listing-a"]?.releaseDate)
        assertEquals(0L, reset.installedBuilds["listing-a"]?.lastUpdateTime)
        assertEquals(CURRENT_REBUILD_TRACKING_VERSION, reset.storedRebuildTrackingVersion)

        // compareReleases deterministic tie-breaker cascade
        val vOlderDate = VersionOption("Stable", "1.0.0+build1", "2026-12-01T10:00:00Z", tag = "v1.0.0+build1", id = 10L)
        val vNewerDate = VersionOption("Stable", "1.0.0+build2", "2026-12-01T12:00:00Z", tag = "v1.0.0+build2", id = 11L)
        assertEquals(listOf(vNewerDate, vOlderDate), listOf(vOlderDate, vNewerDate).sortedWith(::compareReleases))
    }

    @Test fun orionStoreSameVersionNeverFlagsUpdateAndStableOnlyDefaultsOnForLibrary() {
        val orionRelease = VersionOption(
            type = "Stable",
            version = "3.5.4",
            date = "2026-12-04T14:46:11Z",
            variants = listOf(AppVariant("Universal", "https://github.com/RookieEnough/Orion-Store/releases/download/3.5.4/app-release.apk", 12_080_415L, "app-release.apk", date = "2026-12-04T14:41:39Z")),
            tag = "3.5.4",
        )
        val orionLibraryApp = AppItem(
            id = "orion-store",
            name = "Orion Store",
            author = "RookieEnough",
            packageName = "com.orion.store",
            repoUrl = "https://github.com/RookieEnough/Orion-Store",
            githubRepo = "RookieEnough/Orion-Store",
            latestVersion = "3.5.4",
            availableVersions = listOf(orionRelease),
        )
        val orionOrbitApp = OrbitApp(
            id = "orbit:github/rookieenough/orion-store",
            url = "https://github.com/RookieEnough/Orion-Store",
            name = "Orion Store",
            packageName = "com.orion.store",
            versions = listOf(orionRelease),
        ).toItem()

        val staleBuildSettings = Settings(
            installedVersions = mapOf(
                orionLibraryApp.id to "3.5.4",
                orionOrbitApp.id to "3.5.4",
            ),
            installedBuilds = mapOf(
                orionLibraryApp.id to InstalledBuild("3.5.3", "3.5.3", "2026-12-03T14:06:49Z", lastUpdateTime = 1_000L),
                orionOrbitApp.id to InstalledBuild("3.5.4", "3.5.4", "2026-12-03T00:00:00Z", lastUpdateTime = 1_000L),
            ),
        )
        assertFalse(hasAvailableUpdateForSettings(orionLibraryApp, staleBuildSettings))
        assertFalse(hasAvailableUpdateForSettings(orionOrbitApp, staleBuildSettings))

        // Orbit per-app and global pre-releases remain active even with default Library stableOnly = true
        val preOrbit = OrbitApp(
            id = "orbit:demo-pre",
            url = "https://github.com/o/demo",
            includePre = true,
            versions = listOf(
                VersionOption("Beta", "2.0.0-beta1", "2026-12-04T00:00:00Z", tag = "v2.0.0-beta1"),
                VersionOption("Stable", "1.0.0", "2026-12-01T00:00:00Z", tag = "v1.0.0"),
            ),
        )
        assertEquals("Beta", Settings().streamFor(preOrbit.toItem(allowPre = true)))
        assertEquals("Beta", Settings(installedVersions = mapOf(preOrbit.id to "2.0.0-beta1")).orbitStreamOf(preOrbit))
    }

    @Test fun sessionPopupBudgetAllowsOnlyOneOnboardingPromptPerLaunch() {
        val budget = SessionPopupBudget()
        assertTrue(budget.tryConsume())
        assertFalse(budget.tryConsume())
        assertFalse(budget.tryConsume())
    }

    @Test fun x86AndX64VariantsClassifiedProperlyWithoutCollidingWithUniversal() {
        assertEquals("x86_64", CatalogProcessor.determineArch("app-x86_64-release.apk"))
        assertEquals("x86_64", CatalogProcessor.determineArch("x64_ChromePublic.apk"))
        assertEquals("x86", CatalogProcessor.determineArch("app-x86-release.apk"))
        assertEquals("ARMv8a", CatalogProcessor.determineArch("arm64_ChromePublic.apk"))
        assertEquals("Universal", CatalogProcessor.determineArch("app-release.apk"))

        val x64 = AppVariant("Universal", "https://example.com/x64_ChromePublic.apk", 334_000_000L, "x64_ChromePublic.apk")
        val arm64 = AppVariant("ARMv8a", "https://example.com/arm64_ChromePublic.apk", 309_000_000L, "arm64_ChromePublic.apk")
        val univ = AppVariant("Universal", "https://example.com/app-release.apk", 88_000_000L, "app-release.apk")
        assertEquals("x86_64", variantLabel(x64, listOf(x64, univ, arm64)))
        assertEquals("Universal", variantLabel(univ, listOf(x64, univ, arm64)))
        assertFalse(archCompat(CatalogProcessor.determineArch(x64.name), "arm64-v8a", listOf("arm64-v8a", "armeabi-v7a")).first)

        // Cromite-style release processing ranks ARMv8a ahead of x86_64 so header size reflects compatible build
        val cromiteRel = CatalogProcessor.Release(
            tag = "v153.0.8010.37",
            name = "153",
            prerelease = false,
            date = "2026-12-04T00:00:00Z",
            assets = listOf(
                Triple("x64_ChromePublic.apk", "https://example.com/x64_ChromePublic.apk", 350_000_000L),
                Triple("arm_ChromePublic.apk", "https://example.com/arm_ChromePublic.apk", 240_000_000L),
                Triple("arm64_ChromePublic.apk", "https://example.com/arm64_ChromePublic.apk", 320_000_000L),
            ),
        )
        val processed = CatalogProcessor.processItem(
            AppItem(id = "cromite", githubRepo = "uazo/cromite", releaseKeyword = "ChromePublic"),
            mapOf("uazo/cromite" to listOf(cromiteRel)),
        )
        assertEquals("ARMv8a", processed.variants.first().arch)
        assertEquals("arm64_ChromePublic.apk", processed.variants.first().name)
        assertEquals(CatalogProcessor.formatSize(320_000_000L), processed.size)
    }

    @Test fun sidecarAssetsAreNeverInstallable() {
        // Issue #4164: repos publish signature/checksum files next to the APK. They carry "apk" in the
        // name, so they used to pass the asset filter, rank as "Universal" and become the app's download
        // link and its published size (Obtainium ships 12 of them next to 4 real APKs).
        assertFalse(CatalogProcessor.isInstallerAsset("app-release.apk.sha256"))
        assertFalse(CatalogProcessor.isInstallerAsset("app-release.apk.idsig"))
        assertFalse(CatalogProcessor.isInstallerAsset("app-release.apk.sig"))
        assertFalse(CatalogProcessor.isInstallerAsset("app-release.apk.sha256.sig"))
        assertFalse(CatalogProcessor.isInstallerAsset("output-metadata.json"))
        assertFalse(CatalogProcessor.isInstallerAsset(null, "https://x/app-release.apk.md5"))
        assertTrue(CatalogProcessor.isInstallerAsset("app-release.apk"))
        assertTrue(CatalogProcessor.isInstallerAsset("bundle.xapk"))
        assertFalse(CatalogProcessor.isInstallerAsset(""))
        assertTrue(CatalogProcessor.isInstallerAsset(null, "https://example.org/latest/download"))

        // The single JSON choke point every mirror and live API response goes through drops them, so no
        // tier, picker or download counter can see a checksum.
        val parsed = CatalogProcessor.releasesFrom(json.parseToJsonElement(
            """[{"tag_name":"v1.7.5","name":"v1.7.5","prerelease":false,"published_at":"2026-11-23T19:41:54Z","assets":[
                 {"name":"app-fdroid-release.apk.idsig","browser_download_url":"https://x/app-fdroid-release.apk.idsig","download_count":251,"size":275994},
                 {"name":"app-fdroid-release.apk.sha256","browser_download_url":"https://x/app-fdroid-release.apk.sha256","download_count":217,"size":65},
                 {"name":"app-fdroid-release.apk","browser_download_url":"https://x/app-fdroid-release.apk","download_count":38324,"size":92933557}]}]"""))
        assertEquals(listOf("app-fdroid-release.apk"), parsed.single().assets.map { it.first })
        assertEquals(38324L, parsed.single().downloads)

        // A release that only carries sidecars is not a release with an installable file.
        assertTrue(CatalogProcessor.releasesFrom(json.parseToJsonElement(
            """[{"tag_name":"v1","assets":[{"name":"app.apk.sha256","browser_download_url":"https://x/app.apk.sha256","download_count":1,"size":65}]}]""")).isEmpty())
    }

    @Test fun checksumsNeverBecomeThePublishedDownloadLink() {
        val rel = CatalogProcessor.Release(
            tag = "v1.7.5", name = "v1.7.5", prerelease = false, date = "2026-11-23T19:41:54Z",
            assets = listOf(
                Triple("app-fdroid-release.apk.idsig", "https://x/app-fdroid-release.apk.idsig", 275_994L),
                Triple("app-fdroid-release.apk.sha256", "https://x/app-fdroid-release.apk.sha256", 65L),
                Triple("app-fdroid-release.apk", "https://x/app-fdroid-release.apk", 92_933_557L),
            ),
        )
        val processed = CatalogProcessor.processItem(
            AppItem(id = "obtainium", githubRepo = "ImranR98/Obtainium", releaseKeyword = "fdroid"),
            mapOf("imranr98/obtainium" to listOf(rel)),
        )
        assertEquals(listOf("app-fdroid-release.apk"), processed.variants.map { it.name })
        assertEquals("https://x/app-fdroid-release.apk", processed.downloadUrl)
        assertEquals(CatalogProcessor.formatSize(92_933_557L), processed.size)
    }

    @Test fun versionPinnedReleaseKeywordFallsBackToItsStem() {
        // Issue #4164: "nextplayer-v0.14.1" stopped matching the day upstream tagged v0.21.0, and the app
        // answered "No downloadable release link found" while its release was perfectly healthy.
        val rel = CatalogProcessor.Release(
            tag = "v0.21.0", name = "v0.21.0", prerelease = false, date = "2026-11-14T16:03:53Z",
            assets = listOf(
                Triple("nextplayer-v0.21.0-arm64-v8a.apk", "https://x/np-arm64.apk", 20_639_817L),
                Triple("nextplayer-v0.21.0-armeabi-v7a.apk", "https://x/np-armv7.apk", 19_393_157L),
                Triple("nextplayer-v0.21.0-universal.apk", "https://x/np-univ.apk", 64_869_074L),
                Triple("nextplayer-v0.21.0-x86_64.apk", "https://x/np-x64.apk", 24_791_555L),
            ),
        )
        val mirror = mapOf("anilbeesetti/nextplayer" to listOf(rel))
        val pinned = CatalogProcessor.processItem(
            AppItem(id = "nextplayer", githubRepo = "anilbeesetti/nextplayer", releaseKeyword = "nextplayer-v0.14.1"), mirror)
        assertEquals("0.21.0", pinned.latestVersion)
        assertEquals("nextplayer-v0.21.0-universal.apk", pinned.variants.first().name)
        assertEquals(CatalogProcessor.formatSize(64_869_074L), pinned.size)

        // A keyword that does match is used verbatim: the stem is a fallback, never a widening.
        val exact = CatalogProcessor.processItem(
            AppItem(id = "nextplayer", githubRepo = "anilbeesetti/nextplayer", releaseKeyword = "arm64"), mirror)
        assertEquals(listOf("nextplayer-v0.21.0-arm64-v8a.apk"), exact.variants.map { it.name })

        // A wrong keyword with no version to drop still resolves to nothing, instead of silently offering
        // a build that may belong to another app.
        val wrong = CatalogProcessor.processItem(
            AppItem(id = "nextplayer", githubRepo = "anilbeesetti/nextplayer", releaseKeyword = "phone"), mirror)
        assertEquals("#", wrong.downloadUrl)
        assertTrue(wrong.variants.isEmpty())

        // x86_64 is a real label now and ranks below the ARM splits, so a phone still gets a phone build.
        assertEquals("x86_64", CatalogProcessor.determineArch("nextplayer-v0.21.0-x86_64.apk"))
        assertEquals(listOf("nextplayer-v0.21.0-universal.apk", "nextplayer-v0.21.0-arm64-v8a.apk",
            "nextplayer-v0.21.0-armeabi-v7a.apk", "nextplayer-v0.21.0-x86_64.apk"),
            pinned.variants.map { it.name })
    }

    @Test fun emptyCatalogPayloadPreservesExistingStore() {
        assertTrue(CatalogProcessor.shouldKeepExistingCatalog(null, 25))
        assertTrue(CatalogProcessor.shouldKeepExistingCatalog(kotlinx.serialization.json.JsonArray(emptyList()), 25))
        assertFalse(CatalogProcessor.shouldKeepExistingCatalog(kotlinx.serialization.json.JsonArray(emptyList()), 0))
        val bogusArray = kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonObject(emptyMap()), kotlinx.serialization.json.JsonPrimitive("bad")))
        assertFalse(CatalogProcessor.shouldKeepExistingCatalog(bogusArray, 25))
        assertTrue(CatalogProcessor.process(bogusArray, emptyMap()).isEmpty())
    }

    @Test fun multiSourceTokensResolveByAppThenSpecificRepoThenGlobalAndStayOutOfExport() {
        val tokens = HostTokens(
            github = "gh_global",
            gitlab = "gl_global",
            codeberg = "cb_global",
            repoTokens = mapOf(
                "https://github.com/org-a" to "gh_org_a",
                "https://github.com/org-a/repo-1" to "gh_repo_1",
                "org-b/repo-2" to "gl_repo_2",
            ),
        )
        // Explicit per-app token wins over repo rule and global host token
        assertEquals("gh_app", Orbit.resolveTokenForUrl("https://github.com/org-a/repo-1", tokens, appToken = "gh_app"))
        // Most specific repo rule beats owner rule and global token
        assertEquals("gh_repo_1", Orbit.resolveTokenForUrl("https://github.com/org-a/repo-1", tokens))
        // GitHub API download URL normalizes to the same repo scope for AssetAuth
        assertEquals("gh_repo_1", Orbit.resolveTokenForUrl("https://api.github.com/repos/org-a/repo-1/releases/assets/99", tokens))
        // Owner-scoped rule covers sibling repos under that org
        assertEquals("gh_org_a", Orbit.resolveTokenForUrl("https://github.com/org-a/repo-2", tokens))
        // owner/repo shorthand matches GitLab/other hosts too
        assertEquals("gl_repo_2", Orbit.resolveTokenForUrl("https://gitlab.com/org-b/repo-2", tokens))
        // Unmatched repos fall back cleanly to host default
        assertEquals("gh_global", Orbit.resolveTokenForUrl("https://github.com/other/repo", tokens))
        assertEquals("gl_global", Orbit.resolveTokenForUrl("https://gitlab.com/other/proj", tokens))
        assertEquals("cb_global", Orbit.resolveTokenForUrl("https://codeberg.org/other/repo", tokens))

        // Export never leaks per-app token secrets
        val secretEntry = OrbitApp(id = "orbit:github/org-a/repo-1", url = "https://github.com/org-a/repo-1", name = "Private", token = "super_secret_pat")
        assertFalse("super_secret_pat" in Orbit.export(listOf(secretEntry)))
    }

    @Test fun globalTokensOnlyGoToExactOfficialHosts() {
        val tokens = HostTokens(github = "gh_tok", gitlab = "gl_tok", codeberg = "cb_tok")
        // Official hosts still receive their matching global token
        assertEquals("gh_tok", Orbit.resolveTokenForUrl("https://github.com/a/b", tokens))
        assertEquals("gh_tok", Orbit.resolveTokenForUrl("https://www.github.com/a/b", tokens))
        assertEquals("gh_tok", Orbit.resolveTokenForUrl("https://api.github.com/repos/a/b/releases", tokens))
        assertEquals("gl_tok", Orbit.resolveTokenForUrl("https://gitlab.com/a/b", tokens))
        assertEquals("gl_tok", Orbit.resolveTokenForUrl("https://www.gitlab.com/a/b", tokens))
        assertEquals("cb_tok", Orbit.resolveTokenForUrl("https://codeberg.org/a/b", tokens))
        // Lookalike and self-hosted domains never receive global host tokens
        listOf(
            "https://gitlab.evil.example/a/b",
            "https://notgitlab.example/a/b",
            "https://git.evil.example/a/b",
            "https://gitea.evil.example/a/b",
            "https://forgejo-evil.example/a/b",
            "https://evil.example/a/b",
            "https://evilgithub.com/a/b",
            "https://fake-codeberg.org/a/b",
        ).forEach { url ->
            assertEquals("leaked token to $url", "", Orbit.resolveTokenForUrl(url, tokens))
        }
        assertNotEquals(OrbitSource.GITHUB, Orbit.sourceOf("https://evilgithub.com/a/b"))
        // Explicit per-host/repo rules still work on self-hosted instances
        val scoped = tokens.copy(repoTokens = mapOf("https://gitlab.company.example/team/app" to "self_tok"))
        assertEquals("self_tok", Orbit.resolveTokenForUrl("https://gitlab.company.example/team/app", scoped))
    }

    @Test fun resolveBundleAppsIncludesAddedExtrasForCoverAndHandlesRemovals() {
        val a = AppItem(id = "a", name = "App A")
        val b = AppItem(id = "b", name = "App B")
        val c = AppItem(id = "c", name = "App C")
        val d = AppItem(id = "d", name = "App D")
        val pool = listOf(a, b, c, d).associateBy { it.id }

        // Bundle created with 2 base apps + 2 extra apps added later resolves all 4 (e.g. for 2x2 cover)
        val merged = resolveBundleApps(listOf(a, b), emptyList(), listOf("c", "d", "a"), pool::get)
        assertEquals(listOf("a", "b", "c", "d"), merged.map { it.id })

        // Removing a base app while keeping extras leaves active apps intact
        val afterRemoval = resolveBundleApps(listOf(a, b), listOf("b"), listOf("c", "d"), pool::get)
        assertEquals(listOf("a", "c", "d"), afterRemoval.map { it.id })
    }

    @Test fun dateSnapshottingAppliesOnlyToPatchedRebuildsNotNormalVersionedApps() {
        val microG = AppItem(
            id = "microG-re",
            name = "MicroG-RE",
            author = "MorpheApp",
            packageName = "app.revanced.android.gms",
            repoUrl = "https://github.com/MorpheApp/MicroG-RE",
            githubRepo = "MorpheApp/MicroG-RE",
            latestVersion = "7.4.0",
            availableVersions = listOf(
                VersionOption(
                    "Stable",
                    "7.4.0",
                    "2026-11-26T00:00:00Z",
                    listOf(AppVariant("ARMv8a", "https://x/microg-7.4.0-noicon-arm64-v8a.apk", 45_927_168L, "microg-7.4.0-noicon-arm64-v8a.apk", date = "2026-11-26T00:00:00Z")),
                    tag = "7.4.0",
                )
            ),
        )
        val urvManager = AppItem(
            id = "urv-manager",
            name = "URV Manager",
            githubRepo = "Jman-Github/Universal-ReVanced-Manager",
            latestVersion = "2.1.0",
            availableVersions = listOf(
                VersionOption("Stable", "2.1.0", "2026-11-20T00:00:00Z", listOf(AppVariant("Universal", "https://x/universal-revanced-manager-v2.1.0.apk", 10_000_000L, "universal-revanced-manager-v2.1.0.apk", date = "2026-11-20T00:00:00Z")), tag = "v2.1.0")
            ),
        )
        val wikipedia = AppItem(
            id = "wikipedia",
            name = "Wikipedia",
            githubRepo = "wikimedia/apps-android-wikipedia",
            latestVersion = "2.7.50500",
            availableVersions = listOf(
                VersionOption("Stable", "2.7.50500", "2026-11-28T00:00:00Z", listOf(AppVariant("Universal", "https://x/app-alpha-universal-release.apk", 50_000_000L, "app-alpha-universal-release.apk", date = "2026-11-28T00:00:00Z")), tag = "latest")
            ),
        )
        assertFalse(isPatchedBuildApp(microG))
        assertFalse(isPatchedBuildApp(urvManager))
        assertFalse(isPatchedBuildApp(wikipedia))

        // Even with stale/blank releaseDate or earlier lastUpdateTime on the phone, same-version normal apps must NOT flag update
        val staleSettings = InstalledBuild("7.4.0", "7.4.0", "", lastUpdateTime = 1_000L, apkSize = 40_000_000L)
        assertFalse(hasAvailableUpdate(microG, "7.4.0", "Stable", staleSettings, installedLastUpdateTime = 1_000L, installedApkSize = 40_000_000L))
        assertFalse(hasAvailableUpdate(urvManager, "2.1.0", "Stable", InstalledBuild("2.1.0", "2.1.0", "2026-10-01T00:00:00Z")))
        assertFalse(hasAvailableUpdate(wikipedia, "2.7.50500", "Stable", InstalledBuild("2.7.50500", "2.7.50500", "")))

        // Non-comparable identical tag ("latest" vs "latest") must NOT loop when known != null
        val nonComparableApp = AppItem(
            id = "noncomp",
            githubRepo = "example/repo",
            latestVersion = "Latest",
            availableVersions = listOf(VersionOption("Stable", "Latest", "2026-12-01T00:00:00Z", tag = "latest")),
        )
        assertFalse(hasAvailableUpdate(nonComparableApp, "Latest", "Stable", InstalledBuild("Latest", "Latest", "")))
    }

    @Test fun detectStreamIgnoresArchSearchAndSourceSubstringsWhileCatchingRealPreReleases() {
        assertEquals("Stable", CatalogProcessor.detectStream("Spotube-android-all-arch.apk", "v6.1.0", false, "Spotube v6.1.0"))
        assertEquals("Stable", CatalogProcessor.detectStream("Compressor-1.7.0.apk", "1.7.0", false, ""))
        assertEquals("Stable", CatalogProcessor.detectStream("pdftoolkit-opensource-v1.3.225.apk", "v1.3.225", false, "PDFToolkit"))
        assertEquals("Stable", CatalogProcessor.detectStream("Cherrygram-11.6.0-arm64-v8a.apk", "11.6.0", false, "11.6.0 -force"))
        assertEquals("Stable", CatalogProcessor.detectStream("torrentsearch-v0.5.2.apk", "v0.5.2", false, ""))

        assertEquals("Beta", CatalogProcessor.detectStream("image-toolbox-4.3.0-rc05-arm64-v8a.apk", "4.3.0-rc05", true, ""))
        assertEquals("Beta", CatalogProcessor.detectStream("microg-7.4.1-dev.8-noicon-arm64-v8a.apk", "7.4.1-dev.8", true, ""))
        assertEquals("Beta", CatalogProcessor.detectStream("app-v1.0-pre.1.apk", "v1.0-pre.1", false, ""))
        assertEquals("Alpha", CatalogProcessor.detectStream("AnkiDroid-2.26.0alpha16.apk", "v2.26.0alpha16", true, ""))
        assertEquals("Nightly", CatalogProcessor.detectStream("App-nightly.apk", "2026.12.04-nightly", true, ""))
    }

    @Test fun orbitPreReleaseUpdatesStayIndependentAndKeywordHiddenApksStayReachable() {
        // Orbit pre-release updates must still be discovered even when Library stableOnly = true
        val o = OrbitApp(
            id = "orbit:demo-indep",
            url = "https://github.com/o/demo",
            includePre = false,
            versions = listOf(
                VersionOption("Beta", "2.0.0", "2026-12-04T00:00:00Z", tag = "v2.0.0-beta.1"),
                VersionOption("Stable", "1.9.0", "2026-11-20T00:00:00Z", tag = "v1.9.0"),
            ),
        )
        val settings = Settings(
            stableOnly = true,
            orbitIncludePre = true,
            installedVersions = mapOf(o.id to "1.9.0"),
        )
        val item = o.toItem(settings.daysFor(o), settings.orbitStreamOf(o), allowPre = o.includePre || settings.orbitIncludePre)
        assertTrue(hasAvailableUpdateForSettings(item, settings))

        // Issue #281: single-app releases keep keyword-filtered APKs as secondaryVariants while preserving default variants & size
        val obtainiumRel = CatalogProcessor.Release(
            tag = "v1.7.5",
            name = "v1.7.5",
            prerelease = false,
            date = "2026-11-23T00:00:00Z",
            assets = listOf(
                Triple("app-arm64-v8a-fdroid-release.apk", "https://x/app-arm64-v8a-fdroid-release.apk", 18_000_000L),
                Triple("app-armeabi-v7a-fdroid-release.apk", "https://x/app-armeabi-v7a-fdroid-release.apk", 17_000_000L),
                Triple("app-arm64-v8a-release.apk", "https://x/app-arm64-v8a-release.apk", 18_000_000L),
                Triple("app-x86_64-release.apk", "https://x/app-x86_64-release.apk", 20_000_000L),
            ),
        )
        val obtainium = CatalogProcessor.processItem(
            AppItem(id = "obtainium", githubRepo = "ImranR98/Obtainium", releaseKeyword = "fdroid-release"),
            mapOf("imranr98/obtainium" to listOf(obtainiumRel)),
        )
        assertEquals(2, obtainium.variants.size)
        assertTrue(obtainium.variants.all { "fdroid-release" in it.name })
        val secondary = obtainium.availableVersions.single().secondaryVariants
        assertEquals(listOf("app-arm64-v8a-release.apk", "app-x86_64-release.apk"), secondary.map { it.name })

        // Patched batch monorepos never leak unrelated apps' APKs into secondaryVariants
        val patchedBatch = CatalogProcessor.processItem(
            AppItem(id = "youtube-revanced", githubRepo = "MorpheApp/morphe-apks", releaseKeyword = "youtube", tags = listOf("patched")),
            mapOf("morpheapp/morphe-apks" to listOf(CatalogProcessor.Release(
                tag = "latest",
                name = "Morphe APKs",
                prerelease = false,
                date = "2026-12-04T00:00:00Z",
                assets = listOf(
                    Triple("youtube-universal-morphe-v21.apk", "https://x/yt.apk", 50_000_000L),
                    Triple("reddit-universal-morphe-v10.apk", "https://x/reddit.apk", 40_000_000L),
                ),
            ))),
        )
        assertTrue(patchedBatch.availableVersions.single().secondaryVariants.isEmpty())

        // Orbit apkFilter preserves filtered-out APKs in secondaryVariants too
        val orbitCromite = OrbitApp(id = "orbit:cromite", url = "https://github.com/uazo/cromite", apkFilter = "ChromePublic")
        val cromiteRel = CatalogProcessor.Release(
            tag = "v153",
            name = "153",
            prerelease = false,
            date = "2026-12-04T00:00:00Z",
            assets = listOf(
                Triple("arm64_ChromePublic.apk", "https://x/arm64_cp.apk", 300_000_000L),
                Triple("arm64_SystemWebView.apk", "https://x/arm64_wv.apk", 300_000_000L),
            ),
        )
        val orbitOpts = Orbit.versionsOf(orbitCromite, listOf(cromiteRel))
        assertEquals(listOf("arm64_ChromePublic.apk"), orbitOpts.single().variants.map { it.name })
        assertEquals(listOf("arm64_SystemWebView.apk"), orbitOpts.single().secondaryVariants.map { it.name })
    }

    @Test fun cromiteDateFallbackDoesNotOverrideRealSemver() {
        // Strict ISO dates remain ordered chronologically against each other while synthetic date fallbacks never beat explicit semver
        assertTrue(compareVersions("2026-02-01", "2026-01-29") > 0)
        assertTrue(compareVersions("2026-01-30", "2026-01-29") > 0)

        val cromiteRels = listOf(
            CatalogProcessor.Release(
                tag = "v153.0.8010.37-11507ac1061b5ea227806f5e84db5a57df6ccf6a",
                name = "",
                prerelease = false,
                date = "2026-09-15T11:51:14Z",
                assets = listOf(Triple("arm64_ChromePublic.apk", "https://example.com/153/arm64_ChromePublic.apk", 323_809_949L)),
            ),
            CatalogProcessor.Release(
                tag = "v153_beta",
                name = "",
                prerelease = true,
                date = "2026-09-08T11:00:17Z",
                assets = listOf(Triple("arm64_ChromePublic.apk", "https://example.com/153b/arm64_ChromePublic.apk", 320_000_000L)),
            ),
            CatalogProcessor.Release(
                tag = "v142_extensions_in_incognito",
                name = "",
                prerelease = false,
                date = "2025-11-20T00:00:00Z",
                assets = listOf(Triple("arm64_ChromePublic.apk", "https://example.com/142/arm64_ChromePublic.apk", 300_000_000L)),
            ),
            CatalogProcessor.Release(
                tag = "test_2640",
                name = "Only for #2640",
                prerelease = false,
                date = "2026-01-29T00:00:00Z",
                assets = listOf(Triple("arm64_ChromePublic.apk", "https://example.com/2640/arm64_ChromePublic.apk", 310_000_000L)),
            ),
        )
        val cromite = CatalogProcessor.processItem(
            AppItem(id = "cromite", name = "Cromite", githubRepo = "uazo/cromite", releaseKeyword = "ChromePublic"),
            mapOf("uazo/cromite" to cromiteRels),
        )
        assertEquals("153.0.8010.37", cromite.latestVersion)
        assertEquals(setOf("Stable", "Beta"), cromite.availableVersions.map { it.type }.toSet())

        // Qalculate-style single integer tag `v1` must not fall back to a date that outranks `0.2.3`
        val qalc = CatalogProcessor.processItem(
            AppItem(id = "qalculate", name = "Qalculate!", githubRepo = "jherkenhoff/qalculate-android"),
            mapOf(
                "jherkenhoff/qalculate-android" to listOf(
                    CatalogProcessor.Release("v0.2.3", "", false, "2026-08-11T00:00:00Z", listOf(Triple("app-arm64-v8a-release.apk", "https://x/023.apk", 10L))),
                    CatalogProcessor.Release("v1", "", false, "2024-07-31T00:00:00Z", listOf(Triple("qalculate-v1.apk", "https://x/v1.apk", 9L))),
                )
            ),
        )
        assertEquals("0.2.3", qalc.latestVersion)

        // Pure unversioned Nightly channel (tag="nightly") keeps chronological date ordering across streams
        val nightlyOpt = VersionOption("Nightly", "2026-12-05", "2026-12-05T12:00:00Z", tag = "nightly")
        val olderNightlyOpt = VersionOption("Nightly", "2026-12-04", "2026-12-04T12:00:00Z", tag = "nightly")
        val olderStableOpt = VersionOption("Stable", "1.0.0", "2026-11-01T12:00:00Z", tag = "v1.0.0")
        assertTrue(isSyntheticDateFallback(nightlyOpt))
        assertFalse(isSyntheticDateFallback(olderStableOpt))
        assertEquals(nightlyOpt, newestVersionOption(listOf(olderNightlyOpt, olderStableOpt, nightlyOpt)))
    }

    @Test fun libraryUpdatesStayIsolatedFromOrbitWhenPackagesOverlap() {
        val pkg = "com.bikram.obtainx"
        val libObtainX = AppItem(
            id = "obtainx",
            name = "ObtainX",
            githubRepo = "bikram-agarwal/ObtainX",
            packageName = pkg,
            version = "2.35.01",
            latestVersion = "2.35.01",
            availableVersions = listOf(
                VersionOption("Stable", "2.35.01", "2026-11-26T06:23:02Z", tag = "v2.35.01"),
            ),
        )
        val orbitObtainX = OrbitApp(
            id = "orbit:github/bikram-agarwal/obtainx",
            url = "https://github.com/bikram-agarwal/ObtainX",
            name = "ObtainX",
            packageName = pkg,
            versions = listOf(
                VersionOption("Beta", "2.36.0", "2026-12-05T06:18:42Z", listOf(AppVariant("ARMv8a", "https://x/2.36.apk", 27_000_000L, "ObtainX-v2.36.0-arm64-v8a.apk")), tag = "v2.36.0-Preview-304"),
                VersionOption("Stable", "2.35.01", "2026-11-26T06:23:02Z", listOf(AppVariant("ARMv8a", "https://x/2.35.apk", 26_000_000L, "ObtainX-v2.35.01-arm64-v8a.apk")), tag = "v2.35.01"),
            ),
        )
        val settings = Settings(
            stableOnly = true,
            includePreReleases = false,
            orbitIncludePre = true,
            installedVersions = mapOf(libObtainX.id to "2.36.0-Preview-303", orbitObtainX.id to "2.36.0-Preview-303"),
        )
        val orbitItem = orbitObtainX.toItem(settings.daysFor(orbitObtainX), settings.orbitStreamOf(orbitObtainX), allowPre = true)

        // Combined list still lets Orbit own the MyApps/Orbit update, while Library-only updates exclude Orbit completely
        val combined = availableUpdates(listOf(libObtainX, orbitItem), settings, 1000L)
        assertEquals(listOf(orbitObtainX.id), combined.map { it.id })
        val libraryOnly = availableUpdates(listOf(libObtainX), settings, 1000L)
        assertTrue(libraryOnly.isEmpty())

        // Once Orion Library merges upstream pre-releases & pre-releases are enabled, Library home gets its own Library item
        val libWithPre = libObtainX.copy(
            availableVersions = orbitObtainX.versions,
        )
        val preSettings = settings.copy(stableOnly = false, includePreReleases = true)
        val libraryPreUpdates = availableUpdates(listOf(libWithPre), preSettings, 1000L)
        assertEquals(listOf("obtainx"), libraryPreUpdates.map { it.id })
        assertEquals("Beta", preSettings.streamFor(libraryPreUpdates.single()))
        assertEquals("2.36.0-Preview-304", preferredVersionOption(libraryPreUpdates.single(), preSettings.streamFor(libraryPreUpdates.single()))?.displayVersion())
    }

    @Test fun orionLibraryMergesUpstreamPreReleasesAndWebPreTags() {
        // GitHub /releases HTML Pre-release pill extraction ignores prose mentions and captures exact encoded/decoded tags
        val ghHtml = """
            <div class="Box-body">
              <a href="/bikram-agarwal/ObtainX/releases/tag/v2.36.0-Preview-304">2.36.0-Preview-304</a>
              <span class="Label Label--warning Label--large v-align-text-bottom">Pre-release</span>
              <p>Text mentioning Pre-release inside changelog notes does not create false tags.</p>
              <a href="/bikram-agarwal/ObtainX/releases/tag/v2.35.01">2.35.01</a>
              <span class="Label Label--success">Latest</span>
            </div>
        """.trimIndent()
        assertEquals(setOf("v2.36.0-Preview-304"), Orbit.parseGithubReleasesPreTags(ghHtml))

        val atomXml = """
            <feed><entry>
              <link href="https://github.com/bikram-agarwal/ObtainX/releases/tag/v2.36.0-Preview-304"/>
              <title>2.36.0-Preview-304</title>
            </entry><entry>
              <link href="https://github.com/bikram-agarwal/ObtainX/releases/tag/v2.35.01"/>
              <title>2.35.01</title>
            </entry></feed>
        """.trimIndent()
        assertEquals(listOf("v2.36.0-Preview-304", "v2.35.01"), Orbit.parseAtomReleaseTags(atomXml))

        // Merging live upstream releases with Orion-Data shard unlocks pre-releases missing from static mirror shards
        val shard = listOf(
            CatalogProcessor.Release("v2.35.01", "2.35.01", false, "2026-11-26T06:23:02Z", listOf(Triple("ObtainX-v2.35.01-arm64-v8a.apk", "https://x/235.apk", 26_000_000L))),
        )
        val upstream = listOf(
            CatalogProcessor.Release("v2.36.0-Preview-304", "2.36.0-Preview-304", true, "2026-12-05T06:18:42Z", listOf(Triple("ObtainX-v2.36.0-arm64-v8a.apk", "https://x/236.apk", 27_000_000L))),
        )
        val merged = CatalogProcessor.mergeReleases(upstream, shard)
        val processed = CatalogProcessor.processItem(
            AppItem(id = "obtainx", name = "ObtainX", githubRepo = "bikram-agarwal/ObtainX"),
            mapOf("bikram-agarwal/obtainx" to merged),
        )
        assertEquals(setOf("Stable", "Beta"), processed.availableVersions.map { it.type }.toSet())
        val preSettings = Settings(stableOnly = false, includePreReleases = true)
        assertEquals("Beta", preSettings.streamFor(processed))
        assertEquals("2.36.0-Preview-304", preferredVersionOption(processed, preSettings.streamFor(processed))?.displayVersion())

        // Digit-prefixed `pre` token counts as Beta while `Compressor` stays Stable; debug alongside release APK stays Stable
        assertEquals("Beta", CatalogProcessor.detectStream("app-2.0pre1.apk", "v2.0pre1", false))
        assertEquals("Stable", CatalogProcessor.detectStream("Compressor-1.7.0.apk", "1.7.0", false))
        val mixedAssets = CatalogProcessor.processItem(
            AppItem(id = "mixed", name = "Mixed", githubRepo = "o/mixed"),
            mapOf(
                "o/mixed" to listOf(
                    CatalogProcessor.Release(
                        "v1.5.0",
                        "v1.5.0",
                        false,
                        "2026-12-01T00:00:00Z",
                        listOf(
                            Triple("app-debug.apk", "https://x/debug.apk", 10L),
                            Triple("app-arm64-v8a-release.apk", "https://x/release.apk", 20L),
                        ),
                    )
                )
            ),
        )
        assertEquals("Stable", mixedAssets.availableVersions.single().type)

        // Installed pre-release track is preserved when stableOnly is OFF even before global includePreReleases turns ON
        val alphaApp = AppItem(
            id = "seal",
            availableVersions = listOf(
                VersionOption("Stable", "1.13.1", "2026-10-01"),
                VersionOption("Alpha", "2.0.0-alpha.5", "2026-12-01"),
            ),
        )
        assertEquals("Alpha", Settings(stableOnly = false, includePreReleases = false, installedVersions = mapOf("seal" to "2.0.0-alpha.5")).streamFor(alphaApp))
        assertEquals("Stable", Settings(stableOnly = true, includePreReleases = false, installedVersions = mapOf("seal" to "2.0.0-alpha.5")).streamFor(alphaApp))

        // Restoring/migrating settings with includePreReleases = true never preserves stale stableOnly = true
        val restored = com.orion.store.ui.webSettingsImport("""{"state":{"includePreReleases":true}}""", Settings())
        assertTrue(restored.includePreReleases)
        assertFalse(restored.stableOnly)
    }

    @Test fun shardRefreshPreservesFresherUpstreamPreReleasesLikeRustDesk() {
        val shardOnly = CatalogProcessor.processItem(
            AppItem(id = "rustdesk-android", name = "RustDesk Android", packageName = "com.carriez.flutter_hbb", githubRepo = "rustdesk/rustdesk", releaseKeyword = "apk"),
            mapOf(
                "rustdesk/rustdesk" to listOf(
                    CatalogProcessor.Release("1.5.3", "", false, "2026-11-09T09:43:52Z", listOf(Triple("rustdesk-1.5.3-aarch64-signed.apk", "https://x/153.apk", 20_000_000L))),
                )
            ),
        )
        val upstreamMerged = CatalogProcessor.processItem(
            AppItem(id = "rustdesk-android", name = "RustDesk Android", packageName = "com.carriez.flutter_hbb", githubRepo = "rustdesk/rustdesk", releaseKeyword = "apk"),
            mapOf(
                "rustdesk/rustdesk" to listOf(
                    CatalogProcessor.Release("1.5.4", "", true, "2026-12-05T04:25:33Z", listOf(Triple("rustdesk-1.5.4-aarch64-signed.apk", "https://x/154.apk", 21_000_000L))),
                    CatalogProcessor.Release("1.5.3", "", false, "2026-11-09T09:43:52Z", listOf(Triple("rustdesk-1.5.3-aarch64-signed.apk", "https://x/153.apk", 20_000_000L))),
                )
            ),
        )
        val settings = Settings(stableOnly = false, includePreReleases = true, installedVersions = mapOf("rustdesk-android" to "1.5.3"))
        assertTrue(hasAvailableUpdateForSettings(upstreamMerged, settings))
        assertEquals("1.5.4", preferredVersionOption(upstreamMerged, settings.streamFor(upstreamMerged))?.displayVersion())

        // Subsequent shard-only process / prefetch passes must NEVER overwrite 1.5.4 Beta back down to 1.5.3 Stable
        val preserved = CatalogProcessor.preserveFresherStreams(shardOnly, upstreamMerged)
        assertTrue(hasAvailableUpdateForSettings(preserved, settings))
        assertEquals("1.5.4", preferredVersionOption(preserved, settings.streamFor(preserved))?.displayVersion())
        assertEquals(listOf("rustdesk-android"), availableUpdates(listOf(preserved), settings, 1000L).map { it.id })
    }

    @Test fun expandedAssetsHandlesLargeDigestBlocksAndIgnoresShaHexBytes() {
        val longSvgAndDigest = "<span>sha256:9be5518eb26e0b2b23c66a3725f400e8ce88aeaf00d9ec32b2291a44ce96f63b</span>" +
            "<clipboard-copy value=\"sha256:63b\">" + ("<svg><path d=\"" + "M0 0 ".repeat(450) + "\"/></svg>") + "</clipboard-copy>"
        val html = """
            <ul>
              <li class="Box-row">
                <a href="/MorpheApp/MicroG-RE/releases/download/7.4.1-dev.8/microg-7.4.1-dev.8-noicon-arm64-v8a.apk">microg-7.4.1-dev.8-noicon-arm64-v8a.apk</a>
                $longSvgAndDigest
                <span>44 MB</span>
                <span><relative-time datetime="2026-12-04T11:36:16Z">2026-12-04T11:36:16Z</relative-time></span>
              </li>
            </ul>
        """.trimIndent()
        val parsed = Orbit.parseExpandedAssets(html, allowZip = false)
        assertEquals(1, parsed.size)
        assertEquals("microg-7.4.1-dev.8-noicon-arm64-v8a.apk", parsed[0].first)
        assertEquals("https://github.com/MorpheApp/MicroG-RE/releases/download/7.4.1-dev.8/microg-7.4.1-dev.8-noicon-arm64-v8a.apk", parsed[0].second)
        assertEquals(44L * 1024L * 1024L, parsed[0].third)
    }

    @Test fun orbitShowsDevPrereleaseUpdateAboveStableWhenOrbitIncludePreEnabled() {
        val rels = listOf(
            CatalogProcessor.Release("7.4.1-dev.8", "7.4.1-dev.8", true, "2026-12-04T11:36:16Z", listOf(Triple("microg-7.4.1-dev.8-noicon-arm64-v8a.apk", "https://github.com/MorpheApp/MicroG-RE/releases/download/7.4.1-dev.8/microg-7.4.1-dev.8-noicon-arm64-v8a.apk", 46_000_000L))),
            CatalogProcessor.Release("7.4.1-dev.7", "7.4.1-dev.7", true, "2026-12-03T16:36:03Z", listOf(Triple("microg-7.4.1-dev.7-noicon-arm64-v8a.apk", "https://github.com/MorpheApp/MicroG-RE/releases/download/7.4.1-dev.7/microg-7.4.1-dev.7-noicon-arm64-v8a.apk", 46_000_000L))),
            CatalogProcessor.Release("7.4.0", "7.4.0", false, "2026-11-25T18:09:06Z", listOf(Triple("microg-7.4.0-noicon-arm64-v8a.apk", "https://github.com/MorpheApp/MicroG-RE/releases/download/7.4.0/microg-7.4.0-noicon-arm64-v8a.apk", 45_927_168L))),
        )
        val baseEntry = OrbitApp(
            id = Orbit.idFor("https://github.com/MorpheApp/MicroG-RE"),
            url = "https://github.com/MorpheApp/MicroG-RE",
            name = "MicroG-RE",
            packageName = "app.revanced.android.gms",
            apkFilter = "noicon",
            includePre = false,
        )
        val offEntry = Orbit.applyReleases(baseEntry, rels, now = 1000L, globalIncludePre = false)
        val offSettings = Settings(stableOnly = true, orbitIncludePre = false, installedVersions = mapOf(offEntry.id to "7.4.0"))
        val offItem = offEntry.toItem(offSettings.daysFor(offEntry), offSettings.orbitStreamOf(offEntry), allowPre = offEntry.includePre || offSettings.orbitIncludePre)
        assertFalse(hasAvailableUpdateForSettings(offItem, offSettings))

        val onEntry = Orbit.applyReleases(offEntry, rels, now = 2000L, globalIncludePre = true)
        val onSettings = offSettings.copy(orbitIncludePre = true)
        val onItem = onEntry.toItem(onSettings.daysFor(onEntry), onSettings.orbitStreamOf(onEntry), allowPre = onEntry.includePre || onSettings.orbitIncludePre)
        assertTrue(hasAvailableUpdateForSettings(onItem, onSettings))
        assertEquals("7.4.1-dev.8", preferredVersionOption(onItem, onSettings.streamFor(onItem))?.displayVersion())
        assertEquals(listOf(onEntry.id), availableUpdates(listOf(onItem), onSettings, 2000L).map { it.id })
    }

    @Test fun resolveGradleApplicationIdPrioritizesDefaultConfigOverSecondaryFlavor() {
        val rootGradle = """
            buildscript {
                ext.applicationNamespace = "com.google.android.gms"
                ext.basePackageName = "app.revanced"
            }
        """.trimIndent()
        val rootProps = parseGradleProperties(
            """
            # sample comment
            org.gradle.jvmargs=-Xmx4g
            propNamespace=org.example.prop
            """.trimIndent()
        ) + mapOf("applicationNamespace" to "com.google.android.gms", "basePackageName" to "app.revanced")
        val playServicesCoreGradle = """
            android {
                namespace "${'$'}applicationNamespace"
                defaultConfig {
                    applicationId "${'$'}{basePackageName}.android.gms"
                }
                productFlavors {
                    "user" {
                        applicationId = "org.microg.gms"
                    }
                }
            }
        """.trimIndent()
        assertEquals("app.revanced.android.gms", resolveGradleApplicationId(playServicesCoreGradle, rootProps))
        assertEquals("com.google.android.gms", resolveGradleNamespace(playServicesCoreGradle, rootProps))

        // Kotlin DSL extra[...] and unbraced $var remain supported without masking defaultConfig
        val kts = """
            val appPrefix = "io.sample"
            extra["suffix"] = "client"
            android {
                defaultConfig {
                    applicationId = "${'$'}appPrefix.${'$'}{suffix}"
                }
                productFlavors {
                    create("alt") {
                        applicationId = "io.sample.alt"
                    }
                }
            }
        """.trimIndent()
        assertEquals("io.sample.client", resolveGradleApplicationId(kts))

        // Flavor-only modules with no defaultConfig applicationId still fall back cleanly
        val flavorOnly = """
            android {
                productFlavors {
                    foss { applicationId "org.demo.foss" }
                }
            }
        """.trimIndent()
        assertEquals("org.demo.foss", resolveGradleApplicationId(flavorOnly, emptyMap()))
        assertEquals("org.example.prop", resolveGradleNamespace("""namespace "${'$'}propNamespace"""", rootProps))
        assertTrue(rootGradle.isNotBlank())
    }

    @Test fun availableUpdatesAndOrbitVersionsHandleResolvedPackageAndDebugApks() {
        val relMixed = CatalogProcessor.Release(
            tag = "v1.5.0",
            name = "1.5.0",
            prerelease = false,
            date = "2026-12-01T00:00:00Z",
            assets = listOf(
                Triple("app-debug.apk", "https://x/debug.apk", 10L),
                Triple("app-release.apk", "https://x/release.apk", 20L),
            ),
        )
        val mixedOrbitOpts = Orbit.versionsOf(OrbitApp(id = "orbit:mixed", url = "https://github.com/o/mixed"), listOf(relMixed))
        assertEquals("Stable", mixedOrbitOpts.single().type)

        // Even before backfill heals an older wrong-flavor Orbit entry, resolvedPackageNames keeps deduplication & updates intact
        val libMicroG = AppItem(
            id = "microG-re",
            name = "MicroG-RE",
            packageName = "app.revanced.android.gms",
            githubRepo = "MorpheApp/MicroG-RE",
            version = "7.4.0",
            latestVersion = "7.4.0",
            availableVersions = listOf(VersionOption("Stable", "7.4.0", "2026-11-25T18:09:06Z", tag = "7.4.0")),
        )
        val orbitMicroG = OrbitApp(
            id = "orbit:github.com/morpheapp/microg-re",
            url = "https://github.com/MorpheApp/MicroG-RE",
            name = "MicroG-RE",
            packageName = "org.microg.gms",
            versions = listOf(
                VersionOption("Beta", "7.4.1", "2026-12-04T11:36:16Z", listOf(AppVariant("ARMv8a", "https://x/dev8.apk", 46_000_000L, "microg-7.4.1-dev.8-noicon-arm64-v8a.apk")), tag = "7.4.1-dev.8"),
                VersionOption("Stable", "7.4.0", "2026-11-25T18:09:06Z", listOf(AppVariant("ARMv8a", "https://x/740.apk", 45_927_168L, "microg-7.4.0-noicon-arm64-v8a.apk")), tag = "7.4.0"),
            ),
        )
        val s = Settings(
            stableOnly = true,
            orbitIncludePre = true,
            installedVersions = mapOf(libMicroG.id to "7.4.0", orbitMicroG.id to "7.4.0"),
            resolvedPackageNames = mapOf(libMicroG.id to "app.revanced.android.gms", orbitMicroG.id to "app.revanced.android.gms"),
        )
        val orbitItem = orbitMicroG.toItem(s.daysFor(orbitMicroG), s.orbitStreamOf(orbitMicroG), allowPre = true)
        val updates = availableUpdates(listOf(libMicroG, orbitItem), s, 1000L)
        assertEquals(listOf(orbitMicroG.id), updates.map { it.id })
        assertEquals("7.4.1-dev.8", preferredVersionOption(updates.single(), s.streamFor(updates.single()))?.displayVersion())
    }

    @Test fun upstreamCheckTimestampsAndBuildCacheStayIsolatedAndConsistent() {
        val key = "orbit:test-check-${System.nanoTime()}"
        assertEquals(0L, Orbit.lastUpstreamCheckAt(key))
        Orbit.markUpstreamChecked(key, 123_456_789L)
        assertEquals(123_456_789L, Orbit.lastUpstreamCheckAt(key))

        val normal = AppItem(id = "norm-memo", name = "Normal App", latestVersion = "1.0.0")
        assertFalse(isPatchedBuildApp(normal))
        assertFalse(isPatchedBuildApp(normal))
        val patchedCopy = normal.copy(tags = listOf("patched"))
        assertTrue(isPatchedBuildApp(patchedCopy))
        assertFalse(isPatchedBuildApp(normal))

        val emptyState = com.orion.store.ui.cardStateOf(normal, Settings(), DataState(), emptyMap())
        assertEquals(com.orion.store.ui.CardState.NONE to 0f, emptyState)
    }

    @Test fun mergeReleasesPreservesMorpheMonorepoPerFileDatesSizesAndSplitsCleanly() {
        val shardReleases = listOf(
            CatalogProcessor.Release(
                tag = "latest",
                name = "Morphe APKs - 2026-12-06 15:29",
                prerelease = false,
                date = "2026-12-03T06:30:15Z",
                assets = listOf(Triple("youtube-universal-morphe-v21.30.216.apk", "https://gl/latest/youtube-universal-morphe-v21.30.216.apk", 144_452_459L)),
            ),
            CatalogProcessor.Release(
                tag = "latest",
                name = "Morphe APKs - 2026-12-06 15:29",
                prerelease = false,
                date = "2026-12-06T15:28:52Z",
                assets = listOf(Triple("youtube-universal-morphe-v21.23.492.apk", "https://gl/latest/youtube-universal-morphe-v21.23.492.apk", 140_796_272L)),
            ),
            CatalogProcessor.Release(
                tag = "latest",
                name = "Morphe APKs - 2026-12-06 15:29",
                prerelease = false,
                date = "2026-12-06T15:28:47Z",
                assets = listOf(
                    Triple("youtube-music-arm64-v8a-morphe-v9.35.54.apk", "https://gl/latest/youtube-music-arm64-v8a-morphe-v9.35.54.apk", 76_506_833L),
                    Triple("youtube-music-armeabi-v7a-morphe-v9.35.54.apk", "https://gl/latest/youtube-music-armeabi-v7a-morphe-v9.35.54.apk", 64_493_309L),
                ),
            ),
            CatalogProcessor.Release(
                tag = "latest",
                name = "Morphe APKs - 2026-12-06 15:29",
                prerelease = false,
                date = "2026-11-28T11:14:34Z",
                assets = listOf(Triple("twitch-universal-morphe-patches-v13.0.0.2.apk", "https://gl/latest/twitch-universal-morphe-patches-v13.0.0.2.apk", 57_576_478L)),
            ),
        )
        // Raw GitLab /releases payload carries the frozen creation timestamp (2026-11-28) and null asset sizes
        val rawGitlabLive = listOf(
            CatalogProcessor.Release(
                tag = "latest",
                name = "Morphe APKs - 2026-12-06 15:29",
                prerelease = false,
                date = "2026-11-28T10:23:37Z",
                assets = listOf(
                    Triple("youtube-universal-morphe-v21.23.492.apk", "https://gl/latest/youtube-universal-morphe-v21.23.492.apk", null),
                    Triple("youtube-universal-morphe-v21.30.216.apk", "https://gl/latest/youtube-universal-morphe-v21.30.216.apk", null),
                    Triple("youtube-music-arm64-v8a-morphe-v9.35.54.apk", "https://gl/latest/youtube-music-arm64-v8a-morphe-v9.35.54.apk", null),
                    Triple("youtube-music-armeabi-v7a-morphe-v9.35.54.apk", "https://gl/latest/youtube-music-armeabi-v7a-morphe-v9.35.54.apk", null),
                    Triple("twitch-universal-morphe-patches-v13.0.0.2.apk", "https://gl/latest/twitch-universal-morphe-patches-v13.0.0.2.apk", null),
                ),
            )
        )
        val merged = CatalogProcessor.mergeReleases(rawGitlabLive, shardReleases)
        val ytBase = AppItem(
            id = "youtube-revanced",
            name = "YouTube Morphe",
            repoUrl = "https://gitlab.com/Grininja/community-builds",
            gitlabRepo = "Grininja/community-builds",
            releaseKeyword = "youtube-universal",
            packageName = "app.morphe.android.youtube",
        )
        val musicBase = AppItem(
            id = "yt-music-revanced",
            name = "YT Music Morphe",
            repoUrl = "https://gitlab.com/Grininja/community-builds",
            gitlabRepo = "Grininja/community-builds",
            releaseKeyword = "music",
            packageName = "app.morphe.android.apps.youtube.music",
        )
        val ytItem = CatalogProcessor.processItem(ytBase, mapOf("grininja/community-builds" to merged))
        val musicItem = CatalogProcessor.processItem(musicBase, mapOf("grininja/community-builds" to merged))

        // Highest version (21.30.216) remains selected with its preserved Dec 03 date (not overwritten to Nov 28)
        assertEquals("21.30.216", ytItem.version)
        assertTrue(ytItem.availableVersions.first { it.displayVersion() == "21.30.216" }.date.startsWith("2026-12-03"))
        assertEquals(144_452_459L, ytItem.variants.single().size)
        // #338: the older stable build is kept as a rollback target instead of being collapsed away
        assertTrue(ytItem.availableVersions.any { it.displayVersion() == "21.23.492" })

        // YT Music keeps both arch APKs grouped with Dec 06 date
        assertEquals("9.35.54", musicItem.version)
        assertEquals(2, musicItem.variants.size)
        assertTrue(musicItem.availableVersions.first().date.startsWith("2026-12-06"))

        // Existing install from Dec 01 MUST still see updates after upstream sync
        val settings = Settings(
            installedVersions = mapOf(ytItem.id to "21.30.216", musicItem.id to "9.35.54"),
            installedBuilds = mapOf(
                ytItem.id to InstalledBuild("21.30.216", "21.30.216", "2026-12-01T00:00:00Z", sourceAppId = ytItem.id),
                musicItem.id to InstalledBuild("9.35.54", "9.35.54", "2026-12-04T00:00:00Z", sourceAppId = musicItem.id),
            ),
        )
        val verdicts = listOf(ytItem, musicItem).associate { a ->
            val inst = settings.installedVersions.getValue(a.id)
            a.id to RebuildVerdict(inst, installedBuildStamp(settings.installedBuilds[a.id]), true)
        }
        val updates = availableUpdates(listOf(ytItem, musicItem), settings, 1000L, rebuildVerdicts = verdicts)
        assertEquals(listOf("youtube-revanced", "yt-music-revanced"), updates.map { it.id })
    }

    @Test fun tagVersionOutranksMisleadingAssetFilename() {
        // Issue #324: WeatherMaster's v3.6.0 release ships a file named WeatherMaster.v5.6.0.apk
        // whose manifest is really 3.6.0. The filename used to win, so Orion offered that old build
        // as "5.6.0" over the real latest and Android refused the downgrade forever.
        val wm = CatalogProcessor.processItem(
            AppItem(id = "weathermaster", githubRepo = "PranshulGG/WeatherMaster"),
            mapOf("pranshulgg/weathermaster" to listOf(CatalogProcessor.Release(
                tag = "v3.6.0", name = "WeatherMaster v3.6.0", prerelease = false, date = "2026-06-30T04:37:06Z",
                assets = listOf(Triple("WeatherMaster.v5.6.0.apk", "https://x/WeatherMaster.v5.6.0.apk", 22_635_506L)),
            ))),
        )
        assertEquals(listOf("3.6.0"), wm.availableVersions.map { it.version })

        // 2FAS names its file TwoFas-6.1.0-41.apk: the trailing build number used to fold into
        // "6.1.0.41", a version no install can ever report, so the update could never clear.
        val twofas = CatalogProcessor.processItem(
            AppItem(id = "2fas-android", githubRepo = "twofas/2fas-android"),
            mapOf("twofas/2fas-android" to listOf(CatalogProcessor.Release(
                tag = "6.1.0", name = "6.1.0", prerelease = false, date = "2026-10-19T00:00:00Z",
                assets = listOf(Triple("TwoFas-6.1.0-41.apk", "https://x/TwoFas-6.1.0-41.apk", 61_500_372L)),
            ))),
        )
        assertEquals(listOf("6.1.0"), twofas.availableVersions.map { it.version })

        // Opencode Mobile tags v3.0.7+10200 and names the file with the same build number after a
        // dash. The tag's own version is 3.0.7; the filename's folded form is not a real version.
        val oc = CatalogProcessor.processItem(
            AppItem(id = "opencode-mobile", githubRepo = "EslamAsabry/opencode-mobile-next"),
            mapOf("eslamasabry/opencode-mobile-next" to listOf(CatalogProcessor.Release(
                tag = "v3.0.7+10200", name = "OpenCode Mobile 3.0.7+10200", prerelease = false, date = "2026-12-09T05:35:29Z",
                assets = listOf(Triple("opencode-mobile-3.0.7-10200-arm64-v8a.apk", "https://x/oc.apk", 36_796_466L)),
            ))),
        )
        assertEquals(listOf("3.0.7"), oc.availableVersions.map { it.version })

        // A repo whose tag carries no usable version still gets its version from the filename.
        val plain = CatalogProcessor.processItem(
            AppItem(id = "plain", githubRepo = "some/plain"),
            mapOf("some/plain" to listOf(CatalogProcessor.Release(
                tag = "release", name = "release", prerelease = false, date = "2026-12-01T00:00:00Z",
                assets = listOf(Triple("app-2.3.4.apk", "https://x/app-2.3.4.apk", 1_000L)),
            ))),
        )
        assertEquals(listOf("2.3.4"), plain.availableVersions.map { it.version })
    }

    @Test fun gitHashSuffixedVersionNameIsTheSameBuild() {
        // Issue #323: entinyGram bakes the git hash into its versionName ("13.4.6-71ffa46") while
        // its catalog version is the bare "13.4.6". The hash form parsed as an opaque Tier 3 tag
        // below the bare Tier 4, so the installed build read as older than its own release.
        assertEquals(0, compareVersions("13.4.6", "13.4.6-71ffa46"))
        assertEquals(0, compareVersions("13.4.6-71ffa46", "13.4.6"))
        assertTrue(isSameVersion("13.4.6", "13.4.6-71ffa46"))
        assertTrue(isSameVersion("13.4.6-71ffa46", "13.4.6"))
        // Non-hash opaque tags are not hashes and still rank below the bare release.
        assertTrue(compareVersions("13.4.6-T115", "13.4.6") < 0)
        assertTrue(compareVersions("13.4.6", "13.4.6-T115") > 0)
        assertFalse(isSameVersion("13.4.6", "13.4.6-T115"))
    }

    @Test fun codenameSuffixedVersionNameIsTheSameBuild() {
        // Issue #336: Meetube bakes the release codename into its versionName ("3.7.5 Saffron")
        // while the catalog offers the bare "3.7.5". The codename parsed as an opaque Tier 3 tag
        // below the bare Tier 4, so the installed build read as older than its own release.
        assertEquals(0, compareVersions("3.7.5", "3.7.5 Saffron"))
        assertEquals(0, compareVersions("3.7.5 Saffron", "3.7.5"))
        assertEquals(0, compareVersions("3.7.5", "3.7.5-Saffron"))
        assertEquals(0, compareVersions("3.7.5", "3.7.5_saffron"))
        assertEquals(0, compareVersions("3.7.5", "3.7.5-Saffron-Edition"))
        assertTrue(isSameVersion("3.7.5", "3.7.5 Saffron"))
        assertTrue(isSameVersion("3.7.5 Saffron", "3.7.5"))
        // A newer core still wins over a codename build.
        assertTrue(compareVersions("3.7.6", "3.7.5 Saffron") > 0)
        assertTrue(compareVersions("3.7.5 Saffron", "3.7.6") < 0)
        // Prerelease and post-release markers are not codenames.
        assertTrue(compareVersions("3.7.5-beta", "3.7.5") < 0)
        assertTrue(compareVersions("3.7.5", "3.7.5-beta") > 0)
        assertTrue(compareVersions("3.7.5a", "3.7.5") > 0)
        assertTrue(compareVersions("3.7.5-hotfix", "3.7.5") > 0)
        // Counter tags still order builds and rank below the bare release.
        assertTrue(compareVersions("13.2.2-T115", "13.2.2") < 0)
        assertFalse(isSameVersion("13.2.2", "13.2.2-T115"))
        assertTrue(compareVersions("13.2.2-T115", "13.2.2-T112") > 0)
    }

    @Test fun codenameInstallStampedWithCurrentOfferStillGetsTheUpdate() {
        // Issue #336, the other direction: Meetube 3.7.2 was installed from GitHub while the
        // catalog already offered 3.7.5, so the install record is stamped with 3.7.5. The
        // installed build reports "3.7.2 Snow": the codename parses as an opaque tag, not a
        // plain release, so the plain-release stamp guard never fired and the stamp posed as
        // the installed build, hiding the genuine 3.7.5 update.
        val app = AppItem(
            id = "meetube", name = "Meetube", packageName = "io.yash.meetube", latestVersion = "Latest",
            availableVersions = listOf(
                VersionOption("Stable", "3.7.5", "2026-12-09T15:40:16Z", listOf(AppVariant("Universal", "https://x/m375.apk", 100L, "MeeTube_3.7.5_universal.apk")), tag = "v3.7.5"),
                VersionOption("Stable", "3.7.2", "2026-12-07T16:28:24Z", listOf(AppVariant("Universal", "https://x/m372.apk", 100L, "MeeTube_3.7.2_universal.apk")), tag = "v3.7.2"),
            ),
        )
        val stamp = InstalledBuild("3.7.2 Snow", "3.7.5", "", lastUpdateTime = 1_000L)
        assertEquals("3.7.2", installedAs(app, "3.7.2 Snow", stamp)?.displayVersion())
        assertTrue(hasAvailableUpdate(app, "3.7.2 Snow", "Stable", stamp))
        // On the codename build of the current release itself, no phantom update.
        assertFalse(hasAvailableUpdate(app, "3.7.5 Saffron", "Stable"))
        assertFalse(hasAvailableUpdate(app, "3.7.5 Saffron", "Stable", InstalledBuild("3.7.5 Saffron", "3.7.5", "", lastUpdateTime = 1_000L)))
        // A stale stamp naming an older release does not misidentify a newer phone build.
        assertEquals("3.7.5", installedAs(app, "3.7.5 Saffron", InstalledBuild("3.7.2 Snow", "3.7.2", "", lastUpdateTime = 1_000L))?.displayVersion())
    }

    @Test fun buildStampedVersionNameIsTheSameBuild() {
        // Voice: the release tag folds the versionCode into the version ("26.12.3-5444789")
        // while the installed app reports plain "26.12.3". The folded core ranked the catalog
        // copy above the installed build forever.
        assertEquals(0, compareVersions("26.12.3-5444789", "26.12.3"))
        assertEquals(0, compareVersions("26.12.3", "26.12.3-5444789"))
        assertTrue(isSameVersion("26.12.3-5444789", "26.12.3"))
        // Small build tails are real build numbers and keep ordering.
        assertTrue(compareVersions("4.3.4-4445", "4.3.4") > 0)
        assertTrue(compareVersions("4.3.4-4446", "4.3.4-4445") > 0)
        assertTrue(compareVersions("4.3.4", "4.3.4-4445") < 0)
    }

    @Test fun rebuildReuploadWithSameSizeIsNotAnUpdate() {
        // Issue #323: the Morphe pipeline deletes and re-uploads a build's file on every rebuild,
        // so the upload date moves even when the artifact is unchanged. Messenger's file was
        // re-uploaded a day later at the exact same byte size, and the date check alone offered
        // everyone who had just installed it an "update" to the same build.
        val messenger = AppItem(
            id = "messenger-revanced", name = "Messenger Morphe", packageName = "com.facebook.orca",
            gitlabRepo = "Grininja/community-builds", latestVersion = "588.1.0.66.98",
            availableVersions = listOf(
                VersionOption("Stable", "588.1.0.66.98", "2026-12-09T20:18:01Z",
                    listOf(AppVariant("Universal", "https://x/m.apk", 111_984_196L, "messenger-universal-morphe-patches-v588.1.0.66.98.apk", date = "2026-12-09T20:18:01Z")),
                    tag = "v588.1.0.66.98"),
            ),
        )
        val s = Settings(
            installedVersions = mapOf("messenger-revanced" to "588.1.0.66.98"), enableRebuildDateCheck = true,
            installedBuilds = mapOf("messenger-revanced" to InstalledBuild(
                "588.1.0.66.98", "588.1.0.66.98", "2026-12-08T18:14:00Z", lastUpdateTime = 1_000L, apkSize = 111_984_196L)),
        )
        assertFalse(hasAvailableUpdateForSettings(messenger, s))
        // A served build of a different size is a genuinely different artifact: still an update.
        val bigger = messenger.copy(availableVersions = listOf(
            messenger.availableVersions.first().copy(variants = listOf(
                AppVariant("Universal", "https://x/m.apk", 112_000_000L, "messenger-universal-morphe-patches-v588.1.0.66.98.apk", date = "2026-12-09T20:18:01Z"))),
        ))
        assertTrue(hasAvailableUpdateForSettings(bigger, s))
        // A verified install receipt is exempt from the size guard: a genuine same-day rebuild
        // can share the byte count, and its newer date must still flag (existing behavior).
        val verified = s.copy(installedBuilds = mapOf("messenger-revanced" to InstalledBuild(
            "588.1.0.66.98", "588.1.0.66.98", "2026-12-08T18:14:00Z", lastUpdateTime = 1_000L,
            sourceAppId = "messenger-revanced", variantKey = "Universal", apkSize = 111_984_196L)))
        assertTrue(hasAvailableUpdateForSettings(messenger, verified))
    }

    @Test fun fileUploadedBeforeTheDownloadIsNotANewerRebuild() {
        // #417: the catalog still said Dec 06 when YT Music was downloaded on Dec 28, but the link already served the Dec 27 file.
        val music = AppItem(
            id = "yt-music-revanced", name = "YT Music Morphe", packageName = "app.morphe.android.apps.youtube.music",
            gitlabRepo = "Grininja/community-builds", latestVersion = "9.35.54",
            availableVersions = listOf(VersionOption("Stable", "9.35.54", "2026-12-27T20:10:56Z",
                listOf(AppVariant("ARM64", "https://x/m.apk", 86_034_734L, "youtube-music-arm64-v8a-morphe-v9.35.54.apk", date = "2026-12-27T20:10:56Z")), tag = "latest")),
        )
        val downloaded = parseReleaseEpochMs("2026-12-28T09:00:00Z")
        val pending = PendingBuildInstall(music.packageName!!, music.id, "9.35.54", "2026-12-06T15:28:47Z", "ARMv8a", 86_034_734L, 0L, downloaded + 60_000L, downloadedAtMs = downloaded)
        val build = reconcileInstalledBuild(music.id, "9.35.54", downloaded + 90_000L, 86_034_734L, false, "com.android.packageinstaller", null, listOf(pending), downloaded + 95_000L).build
        assertEquals(downloaded, build.downloadedAtMs)
        assertFalse(hasAvailableUpdate(music, "9.35.54", "Stable", build))
        // A file uploaded after the download is a real rebuild and still shows
        val rebuilt = music.copy(availableVersions = music.availableVersions.map { v ->
            v.copy(date = "2026-12-29T20:00:00Z", variants = v.variants.map { it.copy(date = "2026-12-29T20:00:00Z") })
        })
        assertTrue(hasAvailableUpdate(rebuilt, "9.35.54", "Stable", build))
        // Installs recorded before this field existed are judged as before
        assertTrue(hasAvailableUpdate(music, "9.35.54", "Stable", build.copy(downloadedAtMs = 0L)))

        // Revisions with their own tag have their own links: picking release.2 while release.3 is out must not hide release.3
        fun rev(n: Int, date: String) = VersionOption("Stable", "13.4.6", date,
            listOf(AppVariant("ARM64", "https://x/r$n.apk", 100L + n, "app-$n.apk", date = date)), tag = "v13.4.6-release.$n")
        val rel2 = rev(2, "2026-12-14T12:00:00Z"); val rel3 = rev(3, "2026-12-24T12:00:00Z")
        val older = InstalledBuild("13.4.6", "13.4.6", "2026-12-14T12:00:00Z", downloadedAtMs = downloaded)
        val plain = AppItem(id = "revisions", name = "Revisions", packageName = "a.b.c", latestVersion = "13.4.6", availableVersions = listOf(rel3, rel2))
        assertTrue(hasAvailableUpdate(plain, "13.4.6", "Stable", older))
        assertTrue(hasAvailableUpdate(plain.copy(tags = listOf("patched")), "13.4.6", "Stable", older))
        // The same when only the newer one is listed: the commit in the installed version tells them apart from a shared link
        assertTrue(hasAvailableUpdate(plain.copy(availableVersions = listOf(rel3)), "13.4.6-c402281", "Stable", older.copy(versionName = "13.4.6-c402281")))
    }

    @Test fun catalogThatStopsShortDoesNotListTheApp() {
        val list = listOf(CatalogProcessor.Release("latest", "Morphe APKs", false, "2026-12-15T00:51:10Z",
            listOf(Triple("youtube-universal-morphe-v21.35.448.apk", "https://x/yt.apk", 1L))))
        fun app(id: String, kw: String) = AppItem(id = id, gitlabRepo = "Grininja/community-builds", releaseKeyword = kw)
        assertTrue(CatalogProcessor.listsApp(app("youtube-revanced", "youtube-universal"), list))
        assertFalse(CatalogProcessor.listsApp(app("telegram-revanced", "telegram"), list))
        assertFalse(CatalogProcessor.listsApp(app("telegram-revanced", "telegram"), emptyList()))
        // Versions left over from an earlier session do not count as listed
        val stale = app("telegram-revanced", "telegram").copy(availableVersions = listOf(VersionOption("Stable", "13.4.4", "", emptyList())))
        assertFalse(CatalogProcessor.listsApp(stale, list))
    }

    @Test fun developerFlagBeatsBetaInTheReleaseName() {
        // #330 Flambo: tag v2.0.0-beta.1 and title "First Beta", but GitHub marks the release Latest (not pre-release).
        assertEquals("Stable", CatalogProcessor.detectStream("flambo.apk", "v2.0.0-beta.1", false, "Flambo 2.0 — First Beta", flagAuthoritative = true))
        // The same release marked pre-release stays Beta
        assertEquals("Beta", CatalogProcessor.detectStream("flambo.apk", "v2.0.0-beta.1", true, "Flambo 2.0 — First Beta", flagAuthoritative = true))
        // Sources without such a flag keep the name-based fallback, which is what protects Stable users there
        assertEquals("Beta", CatalogProcessor.detectStream("flambo.apk", "v2.0.0-beta.1", false, "Flambo 2.0 — First Beta"))
    }

    @Test fun shardRefreshKeepsTheWholeReleaseHistory() {
        // #338: stable history collapsed to one entry per stream, so rolling back to an older stable was impossible.
        fun stable(v: String, date: String) = VersionOption("Stable", v, date, listOf(AppVariant("Universal", "https://x/$v.apk", 1L, "a.apk")), tag = "v$v")
        val existing = AppItem(id = "app", name = "App", availableVersions = listOf(stable("2.0.0", "2026-12-01T00:00:00Z"), stable("1.0.0", "2026-06-01T00:00:00Z")))
        val fresh = AppItem(id = "app", name = "App", availableVersions = listOf(stable("3.0.0", "2026-12-10T00:00:00Z"), stable("2.5.0", "2026-12-05T00:00:00Z")))
        val merged = CatalogProcessor.preserveFresherStreams(fresh, existing)
        assertEquals(listOf("3.0.0", "2.5.0"), merged.availableVersions.map { it.displayVersion() })
        // A shard with no stable at all inherits the existing history instead of losing it
        val empty = AppItem(id = "app", name = "App", availableVersions = listOf(VersionOption("Beta", "4.0.0-beta.1", "2026-12-11T00:00:00Z", listOf(AppVariant("Universal", "https://x/b.apk", 1L, "b.apk")), tag = "v4")))
        val carried = CatalogProcessor.preserveFresherStreams(empty, existing)
        assertTrue(carried.availableVersions.count { it.type == "Stable" } == 2)
    }

    @Test fun anAppUpdatedElsewhereIsNotOfferedItsOwnVersion() {
        // #336: Komi Store (or the app itself) updated it; Orion still had the old version recorded and offered the update.
        val app = AppItem(id = "app", name = "App", packageName = "com.example.app", latestVersion = "2.0.0",
            availableVersions = listOf(VersionOption("Stable", "2.0.0", "2026-12-01T00:00:00Z", listOf(AppVariant("Universal", "https://x/2.apk", 1L, "a.apk")), tag = "v2.0.0")))
        val live = mapOf("com.example.app" to PkgInfo(installed = true, version = "2.0.0", versionCode = 2L, lastUpdateTime = 1_000L, baseApkSize = 1L, isSplit = false))
        // Recorded version is stale (1.0.0) but the phone already runs 2.0.0
        val s = Settings(installedVersions = mapOf("app" to "1.0.0"))
        assertFalse(hasAvailableUpdateForSettings(app, s, installedPkgs = live))
        // Without the live answer the stale record means nothing to offer against, either way it must not loop
        assertFalse(hasAvailableUpdateForSettings(app, s, installedOverride = "2.0.0"))
    }
    @Test fun orbitAndMyAppsLiveInTheSecondDockByDefault() {
        val (d1, d2) = Settings().resolvedDocks()
        assertEquals(listOf("android", "pc", "tv", "about"), d1)
        assertTrue("orbit" in d2)
        assertTrue("myapps" in d2)
        assertTrue("shizu" in d2 && "magisk" in d2)
        // Anyone who already arranged their docks keeps that arrangement, and unassigned tabs still land in their default dock
        val (c1, c2) = Settings(dock1Tabs = listOf("orbit", "android"), dock2Tabs = listOf("myapps")).resolvedDocks()
        assertTrue("orbit" in c1)
        assertTrue("myapps" in c2 && "shizu" in c2 && "magisk" in c2)
        assertTrue("pc" in c1 && "tv" in c1)
    }
    @Test fun tilesMatchWhatTheUpdatesLaneOffers() {
        // #309: a tile used to wear an Update pill for what the lane would never offer (ignored, hidden, track-only, other store).
        val now = 1_700_000_000_000L
        val app = AppItem(id = "app1", name = "App One", packageName = "com.example.one", latestVersion = "2.0.0")
        val ignored = Settings(
            installedVersions = mapOf("app1" to "1.0.0"),
            ignoredUpdates = mapOf("app1" to IgnoredUpdate(type = "never", version = "2.0.0", timestamp = now)),
        )
        assertTrue(availableUpdates(listOf(app), ignored, now).isEmpty())
        assertEquals(com.orion.store.ui.CardState.INSTALLED, com.orion.store.ui.cardStateOf(app, ignored, com.orion.store.data.DataState(), emptyMap(), now = now).first)
        val hidden = Settings(installedVersions = mapOf("app1" to "1.0.0"), hiddenApps = setOf("app1"))
        assertTrue(availableUpdates(listOf(app), hidden, now).isEmpty())
        assertEquals(com.orion.store.ui.CardState.INSTALLED, com.orion.store.ui.cardStateOf(app, hidden, com.orion.store.data.DataState(), emptyMap(), now = now).first)
        val trackOnly = app.copy(tags = listOf(TRACK_ONLY_TAG))
        assertEquals(com.orion.store.ui.CardState.INSTALLED, com.orion.store.ui.cardStateOf(trackOnly, Settings(installedVersions = mapOf("app1" to "1.0.0")), com.orion.store.data.DataState(), emptyMap(), now = now).first)
        // A normal managed install still shows the update
        val managed = Settings(installedVersions = mapOf("app1" to "1.0.0"))
        assertEquals(1, availableUpdates(listOf(app), managed, now).size)
        assertEquals(com.orion.store.ui.CardState.UPDATE, com.orion.store.ui.cardStateOf(app, managed, com.orion.store.data.DataState(), emptyMap(), now = now).first)
    }

    @Test fun longNotesClipAtAWholeLine() {
        val line = "• Added a high-performance Kotlin app drawer with icon packs"
        val md = List(60) { line }.joinToString("\n")
        val out = clipNotes(md, 2000)
        assertTrue(out.length <= 2001)
        assertTrue(out.endsWith("…"))
        assertTrue(out.removeSuffix("…").lines().all { it == line })
        assertEquals("short", clipNotes("short", 2000))
        // No trailing whitespace left where the cut landed
        assertFalse(out.removeSuffix("…").endsWith(" "))
    }

    @Test fun aRenamedPackageWarnsBeforeInstallingASecondApp() {
        // #332: package renamed upstream: Android installs beside the app instead of updating it.
        val installed = setOf("com.example.old")
        assertEquals("com.example.old", packageInstallsSideBySide("com.example.new", listOf("com.example.old"), { it in installed }))
        // The APK's package is the installed one: a normal update
        assertNull(packageInstallsSideBySide("com.example.old", listOf("com.example.old"), { it in installed }))
        // Nothing installed yet: a fresh install, no warning
        assertNull(packageInstallsSideBySide("com.example.new", listOf("com.example.new"), { false }))
        // A channel build of the same app is tracked on purpose: no warning even when only the stable package is installed
        assertNull(packageInstallsSideBySide("com.lagradost.cloudstream3.prerelease", listOf("com.lagradost.cloudstream3"), { it == "com.lagradost.cloudstream3" }))
        // A genuinely different id is still reported
        assertEquals("com.bytehamster.flowitgame", packageInstallsSideBySide("com.bytehamster.flowit", listOf("com.bytehamster.flowitgame"), { it == "com.bytehamster.flowitgame" }))        // Channel build: the APK package is itself installed, so this is an ordinary update
        assertNull(packageInstallsSideBySide("com.example.new", listOf("com.example.new", "com.example.old"), { it == "com.example.new" }))
    }
    @Test fun updateAllInstallsWhatIsAlreadyDownloaded() {
        // Reported: three updates were downloaded, then "Update all" did nothing because the old code filtered out anything
        // already in readyToInstall and only downloaded the rest.
        fun app(id: String, pkg: String) = AppItem(id = id, name = id, packageName = pkg)
        val yt = app("youtube-revanced", "app.morphe.android.youtube")
        val music = app("yt-music-revanced", "app.morphe.android.apps.youtube.music")
        val microg = app("microg", "app.revanced.android.gms")
        val plan = planUpdateAll(listOf(yt, music, microg), readyIds = listOf(yt.id, music.id, microg.id), downloadingIds = emptyList())
        assertEquals(listOf("youtube-revanced", "yt-music-revanced", "microg"), plan.install.map { it.id })
        assertTrue(plan.download.isEmpty())
        // Not downloaded yet: they go to the download side, and anything already downloading is left alone
        val mixed = planUpdateAll(listOf(yt, music, microg), readyIds = listOf(music.id), downloadingIds = listOf(microg.id))
        assertEquals(listOf("yt-music-revanced"), mixed.install.map { it.id })
        assertEquals(listOf("youtube-revanced"), mixed.download.map { it.id })
        // Duplicate entries from a merged listing cannot queue the same app twice
        val dupe = planUpdateAll(listOf(yt, yt.copy(name = "dupe")), readyIds = listOf(yt.id), downloadingIds = emptyList())
        assertEquals(1, dupe.install.size)
    }

    @Test fun obtainiumAddLinksCarryTheUrlAsAParameter() {
        // Obtainium documents add?url=<url> as the same link as add/<url>.
        val repo = "https://github.com/IacobIonut01/ReFra"
        val enc = "https%3A%2F%2Fgithub.com%2FIacobIonut01%2FReFra"
        fun urls(t: String) = Orbit.parseImport(t, 0).map { it.url }
        assertEquals(listOf(repo), urls("obtainium://add?url=$repo"))
        assertEquals(listOf(repo), urls("obtainium://add?url=$enc"))
        assertEquals(listOf(repo), urls("obtainium://add/?url=$enc"))
        assertEquals(listOf(repo), urls("obtainium://add?from=readme&url=$enc&x=1"))
        assertEquals(listOf(repo), urls("https://apps.obtainium.imranr.dev/redirect?r=obtainium://add?url=$enc"))
        val whole = java.net.URLEncoder.encode("obtainium://add?url=$enc", "UTF-8")
        assertEquals(listOf(repo), urls("https://apps.obtainium.imranr.dev/redirect?r=$whole&x=1"))
        // The page's own parameters stay, whichever form carries it.
        assertEquals(listOf("https://example.com/get?app=a&v=2"), urls("obtainium://add?url=https%3A%2F%2Fexample.com%2Fget%3Fapp%3Da%26v%3D2"))
        assertEquals(listOf("https://example.com/get?url=a"), urls("obtainium://add/https://example.com/get?url=a"))
        assertTrue(urls("obtainium://add?url=").isEmpty())
        assertTrue(urls("obtainium://add?name=x").isEmpty())
        assertTrue(urls("obtainium://address?url=$enc").isEmpty())
    }

    @Test fun obtainiumAppsLinksCarryAList() {
        val list = """[{"id":"com.a.one","url":"https://github.com/a/one","name":"One [beta]"},{"id":"com.b.two","url":"https://codeberg.org/b/two","name":"Two + more"}]"""
        val enc = java.net.URLEncoder.encode(list, "UTF-8").replace("+", "%20")
        val apps = Orbit.parseImport("obtainium://apps/$enc", 0)
        assertEquals(listOf("com.a.one", "com.b.two"), apps.map { it.packageName })
        assertEquals(listOf("One [beta]", "Two + more"), apps.map { it.name })
        // The same entries as pasting the list itself, in every form Obtainium takes.
        assertEquals(Orbit.parseImport(list, 0), apps)
        assertEquals(apps, Orbit.parseImport("obtainium://apps?url=$enc", 0))
        assertEquals(apps, Orbit.parseImport("https://apps.obtainium.imranr.dev/redirect?r=obtainium://apps/$enc", 0))
        val whole = java.net.URLEncoder.encode("obtainium://apps/$enc", "UTF-8")
        assertEquals(apps, Orbit.parseImport("https://apps.obtainium.imranr.dev/redirect?r=$whole&x=1", 0))
        assertEquals(apps, Orbit.parseImport("obtainium://apps/$list", 0))
        val one = java.net.URLEncoder.encode("""{"id":"com.a.one","url":"https://github.com/a/one"}""", "UTF-8")
        assertEquals("com.a.one", Orbit.parseImport("obtainium://app?url=$one", 0).single().packageName)
        assertTrue(Orbit.parseImport("obtainium://apps/%5B%5D", 0).isEmpty())
        assertTrue(Orbit.parseImport("obtainium://apps/%5B%7Bbroken%5D", 0).isEmpty())
        assertTrue(Orbit.parseImport("obtainium://apps/", 0).isEmpty())
    }

    @Test fun obtainiumLinksForOneRepoStaySeparateApps() {
        fun config(pkg: String, name: String, filter: String) = kotlinx.serialization.json.buildJsonObject {
            put("id", kotlinx.serialization.json.JsonPrimitive(pkg))
            put("url", kotlinx.serialization.json.JsonPrimitive("https://github.com/FiorenMas/Revanced-And-Revanced-Extended-Non-Root"))
            put("name", kotlinx.serialization.json.JsonPrimitive(name))
            put("additionalSettings", kotlinx.serialization.json.JsonPrimitive("{\"apkFilterRegEx\":\"$filter\"}"))
        }
        fun link(pkg: String, name: String, filter: String) = "obtainium://app/" + java.net.URLEncoder.encode(config(pkg, name, filter).toString(), "UTF-8")
        val yt = Orbit.parseImport(link("com.google.android.youtube", "YouTube", "youtube.*revanced"), 0).single()
        val music = Orbit.parseImport(link("com.google.android.apps.youtube.music", "YouTube Music", "music.*revanced"), 0).single()
        // #366-style report: two Add to Obtainium links from one repo used to share one id and overwrite each other.
        assertNotEquals(yt.id, music.id)
        assertEquals("https://github.com/FiorenMas/Revanced-And-Revanced-Extended-Non-Root", yt.url)
        assertEquals(music.url, yt.url)
        assertEquals("com.google.android.youtube", yt.packageName)
        assertEquals("youtube.*revanced", yt.apkFilter)
        // Re-adding the same link gives the same id
        assertEquals(yt.id, Orbit.parseImport(link("com.google.android.youtube", "YouTube", "youtube.*revanced"), 0).single().id)
        // A file holding both keeps both
        val bothJson = "{\"apps\":[" + config("com.google.android.youtube", "YouTube", "youtube.*revanced") + "," + config("com.google.android.apps.youtube.music", "YouTube Music", "music.*revanced") + "]}"
        assertEquals(2, Orbit.parseImport(bothJson, 0).size)
        // An entry saved before the split has the URL-only id and still counts as the same app
        val legacy = yt.copy(id = Orbit.idFor(yt.url))
        assertTrue(Orbit.sameEntry(legacy, yt))
        assertFalse(Orbit.sameEntry(legacy.copy(packageName = "com.example.other"), yt))
        assertFalse(Orbit.sameEntry(legacy.copy(apkFilter = "other.apk"), yt))
        assertFalse(Orbit.sameEntry(music, yt))
        // A plain repo link (no package, no filters) keeps the original URL-only id
        val plain = Orbit.parseImport("""{"apps":[{"url":"https://github.com/example/repo"}]}""", 0).single()
        assertEquals(Orbit.idFor("https://github.com/example/repo"), plain.id)
    }

    @Test fun installWarningCountsOnlyWhenThePackageLanded() {
        val pkg = com.orion.store.platform.PkgInfo(installed = true, version = "1.0", versionCode = 10, lastUpdateTime = 100L)
        // #issue: dexopt external-profile warning with exit code 1 after a successful install must not report failure
        assertTrue(com.orion.store.platform.installLanded(com.orion.store.platform.PkgInfo(false), pkg))
        assertTrue(com.orion.store.platform.installLanded(pkg, pkg.copy(versionCode = 11)))
        assertTrue(com.orion.store.platform.installLanded(pkg, pkg.copy(lastUpdateTime = 200L)))
        assertFalse(com.orion.store.platform.installLanded(null, pkg))
        assertFalse(com.orion.store.platform.installLanded(pkg, pkg))
        assertFalse(com.orion.store.platform.installLanded(pkg, com.orion.store.platform.PkgInfo(false)))
    }

    @Test fun freshSettingsUseStackedDocksAndMorphRefresh() {
        val s = Settings()
        assertEquals("stacked", s.dockStyle)
        assertEquals("morph", s.pullToRefreshCharacter)
    }

    @Test fun dateVersionWithReleaseSuffixIsTheSameBuild() {
        // #344 mpv-android: the APK's own versionName is v2026-09-17-release while the tag says 2026-09-17.
        assertEquals(0, compareVersions("2026-09-17", "2026-09-17-release"))
        assertEquals(0, compareVersions("v2026-09-17-release", "2026-09-17"))
        assertTrue(isSameVersion("2026-09-17-release", "2026-09-17"))
        assertTrue(compareVersions("2026-09-18", "2026-09-17-release") > 0)
        assertTrue(compareVersions("2026-09-16-release", "2026-09-17") < 0)
        val mpv = AppItem(
            id = "mpv-android", name = "mpv-android", packageName = "is.xyz.mpv", latestVersion = "2026-09-17",
            availableVersions = listOf(VersionOption("Stable", "2026-09-17", "2026-09-17T00:00:00Z",
                listOf(AppVariant("ARMv8a", "https://x/mpv.apk", 1L, "app-release.apk")), tag = "2026-09-17")),
        )
        assertFalse(hasAvailableUpdate(mpv, "v2026-09-17-release"))
        assertFalse(hasAvailableUpdate(mpv, "2026-09-17-release"))
        assertTrue(hasAvailableUpdate(mpv, "2026-09-16-release"))
    }

    @Test fun dateHelpersWorkWithoutJavaTime() {
        // #345: java.time is API 26+ and minSdk is 24; Android 7 crashed as soon as a release date was parsed.
        assertEquals(IsoTime.parseMillis("2026-12-04"), IsoTime.parseMillis("2026-12-04T00:00:00Z"))
        assertEquals(IsoTime.parseMillis("2026-12-04T15:02:00Z"), IsoTime.parseMillis("2026-12-04T15:02:00.000Z"))
        assertEquals(IsoTime.parseMillis("2026-12-04T15:02:00Z"), IsoTime.parseMillis("2026-12-04T20:32:00+05:30"))
        assertEquals(0L, IsoTime.parseMillis("not a date"))
        assertEquals("Mon, 22 Sep 2026 10:00:00 GMT".let { IsoTime.rfc1123Dotted(it) }, IsoTime.rfc1123Dotted("Mon, 22 Sep 2026 10:00:00 GMT"))
        assertNotNull(IsoTime.rfc1123Dotted("Mon, 22 Sep 2026 10:00:00 GMT"))
        assertEquals(10, IsoTime.daysSince("2026-12-01", IsoTime.parseMillis("2026-12-11T05:00:00Z")))
        assertNull(IsoTime.daysSince("bad", 0L))
        assertEquals(20261211, IsoTime.dailySeed(IsoTime.parseMillis("2026-12-11T12:00:00Z")))
    }

    @Test fun noJavaTimeInShippingCode() {
        // Guard for #345: java.time only exists from API 26. Any new call in a release-date path crashes Android 7.
        val root = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).firstOrNull { it.isDirectory } ?: return
        val offenders = mutableListOf<String>()
        root.walkTopDown().filter { it.extension == "kt" }.forEach { f ->
            f.readLines().forEachIndexed { i, line ->
                val t = line.trim()
                if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) return@forEachIndexed
                if ("java.time." in t) offenders += "${f.name}:${i + 1}: $t"
            }
        }
        assertTrue("java.time is API 26+, use IsoTime instead: $offenders", offenders.isEmpty())
    }
    @Test fun onlyThisUserAppliesEvenWithPerInstallOptions() {
        assertEquals(listOf("currentuser"), effectiveInstallOptions(null, true))
        assertEquals(listOf("grant", "currentuser"), effectiveInstallOptions(listOf("grant"), true))
        assertEquals(listOf("grant"), effectiveInstallOptions(listOf("grant"), false))
        assertEquals(emptyList<String>(), effectiveInstallOptions(null, false))
        assertTrue(installArgs(effectiveInstallOptions(listOf("grant"), true), 35, "").contains("--user current"))
    }

    @Test fun submissionFormFindsAnExistingCatalogEntry() {
        val catalog = listOf(
            AppItem(id = "playbridge", name = "PlayBridge", packageName = "com.playbridge", githubRepo = "someone/PlayBridge", platform = "Android"),
            AppItem(id = "auramusic", name = "AuraMusic", packageName = "com.auramusic.app", githubRepo = "other/AuraMusic", platform = "Android"),
        )
        assertEquals(listOf("playbridge"), catalogEntriesMatching(catalog, "someone/PlayBridge", null).map { it.id })
        assertEquals(listOf("playbridge"), catalogEntriesMatching(catalog, "/someone/PlayBridge/", "com.unrelated").map { it.id })
        assertEquals(listOf("auramusic"), catalogEntriesMatching(catalog, "other/typo", "com.auramusic.app").map { it.id })
        assertEquals(emptyList<AppItem>(), catalogEntriesMatching(catalog, "nobody/Nothing", null))
        val url = submissionIssueUrl("[]", 1, "PlayBridge TV", "3.5.8", "Already in the catalog as PlayBridge (Android)")
        assertTrue(java.net.URLDecoder.decode(url.substringAfter("body="), "UTF-8").contains("Already in the catalog as PlayBridge"))
    }
    @Test fun searchQueryNotPersisted() {
        // A search is session state: closing and reopening Orion lands back on home, not on stale results.
        // Category and sort are browse preferences and stay persisted.
        val state = DataState(tabs = mapOf("android" to TabViewState(query = "jellyfin", category = "Media")))
        val restored = json.decodeFromString(DataState.serializer(), json.encodeToString(DataState.serializer(), state))
        assertEquals("", restored.tab("android").query)
        assertEquals("Media", restored.tab("android").category)
        // State files written before this change still carry a saved query; it is ignored, not restored.
        val legacy = json.decodeFromString(DataState.serializer(), "{\"tabs\":{\"android\":{\"query\":\"jellyfin\",\"category\":\"Media\" } } }")
        assertEquals("", legacy.tab("android").query)
        assertEquals("Media", legacy.tab("android").category)
    }

    @Test fun tvInTheProductNameIsNotTheArchitectureLabel() {
        assertEquals("Universal", CatalogProcessor.determineArch("OwnTV-Mobile-v1.1.3.apk", "OwnTV"))
        assertEquals("x86_64", CatalogProcessor.determineArch("OwnTV-Mobile-x86_64-v1.1.3.apk", "OwnTV"))
        assertEquals("TV", CatalogProcessor.determineArch("OwnTV-v5.2.3-tv.apk", "OwnTV"))
        assertEquals("TV", CatalogProcessor.determineArch("OwnTV-Mobile-v1.1.3.apk"))
        val own = CatalogProcessor.processItem(
            AppItem(id = "o/own", name = "OwnTV Mobile", githubRepo = "o/own"),
            mapOf("o/own" to listOf(CatalogProcessor.Release("v1.1.3", "v1.1.3", false, "2026-11-09T00:00:00Z", listOf(Triple("OwnTV-Mobile-v1.1.3.apk", "https://x/a.apk", 40L))))),
        ).availableVersions.single().variants.single()
        assertEquals("Universal", own.arch)
        assertEquals("Universal", variantLabel(own))
    }

    @Test fun aStoredReadingOfTheSameReleaseDoesNotOutrankTheFreshOne() {
        fun opt(v: String, tag: String, date: String) = VersionOption("Stable", v, date, listOf(AppVariant("Universal", "https://x/$tag.apk", 1L, "a.apk")), tag = tag)
        val existing = AppItem(id = "chaka", name = "Chaka", availableVersions = listOf(
            opt("1.27.1", "v1.27.1a.29", "2026-10-29T00:00:00Z"), opt("1.27.1", "v1.27.1a.28", "2026-10-08T00:00:00Z")))
        val fresh = AppItem(id = "chaka", name = "Chaka", availableVersions = listOf(
            opt("1.27.1a.29", "v1.27.1a.29", "2026-10-29T00:00:00Z"), opt("1.27.1a.28", "v1.27.1a.28", "2026-10-08T00:00:00Z")))
        val merged = CatalogProcessor.preserveFresherStreams(fresh, existing)
        assertEquals(listOf("1.27.1a.29", "1.27.1a.28"), merged.availableVersions.map { it.version })
        val newer = AppItem(id = "chaka", name = "Chaka", availableVersions = listOf(opt("1.28.0", "v1.28.0", "2026-12-01T00:00:00Z")))
        val older = AppItem(id = "chaka", name = "Chaka", availableVersions = listOf(opt("1.27.0", "v1.27.0", "2026-09-01T00:00:00Z")))
        assertEquals("1.28.0", CatalogProcessor.preserveFresherStreams(older, newer).availableVersions.first().version)
    }

    @Test fun aDownloadLinkWithRawSpacesIsStillADownloadLink() {
        assertEquals("https://dl.example.dev/Photomath/Photomath%20v8.48.0%20(PREMIUM).apk#https://example.com/photomath.html",
            sanitizeDownloadUrl("https://dl.example.dev/Photomath/Photomath v8.48.0 (PREMIUM).apk#https://example.com/photomath.html"))
        assertEquals("https://dl.example.dev/App%20%5Bmod%5D.apk", sanitizeDownloadUrl("https://dl.example.dev/App [mod].apk"))
        assertEquals("https://dl.example.dev/a/š.apk", sanitizeDownloadUrl("https://dl.example.dev/a/š.apk"))
        assertEquals("https://dl.example.dev/Photomath/Photomath%20v8.47.1%20%28Premium%29.apk?token=ab%3D",
            sanitizeDownloadUrl("https://dl.example.dev/Photomath/Photomath%20v8.47.1%20%28Premium%29.apk?token=ab%3D"))
        assertEquals("#", sanitizeDownloadUrl("not a link"))
        assertEquals("#", sanitizeDownloadUrl("file:///sdcard/a b.apk"))
        assertEquals("#", sanitizeDownloadUrl("  "))
    }

    @Test fun extractVersionPreservesTagSuffixesAndRejectsAbiAndHashes() {
        assertEquals("1.7.5-tv8", CatalogProcessor.extractVersion("v1.7.5-tv8"))
        assertEquals("1.7.5-tv1", CatalogProcessor.extractVersion("v1.7.5-tv1"))
        assertEquals("4.3.4.4445", CatalogProcessor.extractVersion("4.3.4-4445"))
        assertEquals("153.0.8010.37", CatalogProcessor.extractVersion("v153.0.8010.37-11507ac1061b5ea227806f5e84db5a57df6ccf6a"))
        assertEquals("1.2.3", CatalogProcessor.extractVersion("app-1.2.3-arm64.apk"))
        assertEquals("1.2.3", CatalogProcessor.extractVersion("app-1.2.3-armv7.apk"))
        assertEquals("1.2.3", CatalogProcessor.extractVersion("app-1.2.3-x64.apk"))
        assertEquals("1.2.3", CatalogProcessor.extractVersion("app-1.2.3-x86.apk"))
        assertEquals("1.2.3", CatalogProcessor.extractVersion("app-1.2.3-v8.apk"))
        assertEquals("1.2.3", CatalogProcessor.extractVersion("app-1.2.3-api21.apk"))
        assertEquals(0, compareVersions("1.27.1a.29", CatalogProcessor.extractVersion("v1.27.1a.29")))
    }

    @Test fun isStoreUpdatePostponedSnoozesOptionalUpdatesOnly() {
        val now = 1_700_000_000_000L
        val future = now + STORE_UPDATE_SNOOZE_DAYS * 86_400_000L
        assertEquals(3, STORE_UPDATE_SNOOZE_DAYS)
        assertTrue(isStoreUpdatePostponed("3.5.9", "3.5.0", future, now))
        assertTrue(isStoreUpdatePostponed("3.5.9", null, future, now))
        assertFalse(isStoreUpdatePostponed("3.5.9", "3.5.0", now - 1L, now))
        assertFalse(isStoreUpdatePostponed("3.5.9", "3.6.0", future, now))
        // One-time cap: eligible before snoozing on 3.5.9, locked out after snoozing even once expired until updated off 3.5.9.
        assertTrue(canPostponeStoreUpdate("3.5.9", "3.5.0", ""))
        assertFalse(canPostponeStoreUpdate("3.5.9", "3.5.0", "3.5.9"))
        assertFalse(canPostponeStoreUpdate("3.5.9", "3.6.0", ""))
        assertTrue(canPostponeStoreUpdate("3.5.10", "3.5.0", "3.5.9"))
    }

    @Test fun initialVtWarningPageRespectsToggle() {
        val modded = AppItem(id = "yt-revanced", name = "YouTube ReVanced", author = "ReVanced")
        val normal = AppItem(id = "normal-app", name = "Normal App", author = "Dev")
        assertEquals(0, com.orion.store.ui.initialVtWarningPage(modded, skipWarnings = false, totalPages = 3))
        assertEquals(3, com.orion.store.ui.initialVtWarningPage(modded, skipWarnings = true, totalPages = 3))
        assertEquals(3, com.orion.store.ui.initialVtWarningPage(normal, skipWarnings = false, totalPages = 3))
    }

    @Test fun transferCatalogOwnershipCopiesInstallMetadataToOrbit() {
        val before = Settings(
            installedVersions = mapOf("cat1" to "1.2.0"),
            installedBuilds = mapOf("cat1" to InstalledBuild("1.2.0", "1.2.0", "2026-01-01")),
            installSources = mapOf("cat1" to "com.orion.store"),
            appStreams = mapOf("cat1" to "Beta"),
        )
        val after = transferCatalogOwnership(before, "cat1", "orbit:123")
        assertEquals("1.2.0", after.installedVersions["orbit:123"])
        assertEquals("1.2.0", after.installedBuilds["orbit:123"]?.versionName)
        assertEquals("com.orion.store", after.installSources["orbit:123"])
        assertEquals("Beta", after.appStreams["orbit:123"])
        assertFalse(isManaged("cat1", after))
        assertTrue(isManaged("orbit:123", after))
    }

    @Test fun x86_64DevicesMatchSplitsAndVariants() {
        val picked = com.orion.store.platform.Bundles.choose(
            listOf("base.apk", "split_config.arm64_v8a.apk", "split_config.x86_64.apk", "split_config.xxhdpi.apk"),
            abis = listOf("x86_64", "x86"),
            densityDpi = 480,
        )
        assertEquals(listOf("base.apk", "split_config.x86_64.apk", "split_config.xxhdpi.apk"), picked)
        assertTrue(archCompat("x86_64", "x86_64", listOf("x86_64", "x86")).first)
        assertFalse(archCompat("ARM64", "x86_64", listOf("x86_64", "x86")).first)
    }

    @Test fun liteApksFileNameAppendsApkSuffixWhenMissing() {
        assertEquals("Spotify-Mod.apk", Orbit.liteApksFileName("Spotify-Mod", "https://cdn.example/download/123"))
        assertEquals("app.xapk", Orbit.liteApksFileName("app.xapk", "https://cdn.example/file"))
        assertEquals("download", Orbit.liteApksFileName("download", "https://cdn.example/app.apk?token=1"))
    }

    @Test fun braveBetaDoesNotMapToNightlyOrStable() {
        val beta = AppItem(id = "brave-beta", name = "Brave Beta", packageName = "com.brave.browser")
        val cands = packageCandidates(beta, resolved = null)
        assertTrue(cands.contains("com.brave.browser_beta"))
        assertFalse(cands.contains("com.brave.browser"))
        assertFalse(cands.contains("com.brave.browser_nightly"))
    }

    @Test fun assetLeafDecodesAndTrimsEncodedWhitespace() {
        assertEquals("My App.apk", CatalogProcessor.assetLeaf("https://example.com/My%20App.apk%20"))
        assertTrue(CatalogProcessor.isInstallerAsset("https://example.com/My%20App.apk%20"))
        assertFalse(CatalogProcessor.isInstallerAsset("https://example.com/My%20App.apk.sha256%20"))
    }

    @Test fun lockedVariantPickAndSplitKeepTvBuildsSeparateOnPhones() {
        val phone = AppVariant("ARMv8a", "https://x/BitChord-v1.10.1_arm64-v8a.apk", 45L, "BitChord-v1.10.1_arm64-v8a.apk")
        val tv = AppVariant("ARMv8a", "https://x/BitChordTV-v1.10.1_arm64-v8a.apk", 44L, "BitChordTV-v1.10.1_arm64-v8a.apk")
        val locked = Settings(lockVariant = true, preferredVariant = "ARMv8a")
        // Phone: TV build does not trigger the picker against the lone phone ARMv8a build and sits in hidden extras.
        assertEquals(phone, lockedVariantPick(listOf(phone, tv), emptyList(), locked, FormFactor.PHONE))
        val (phoneShown, phoneHidden) = lockedPickerSplit(listOf(phone, tv), emptyList(), locked, FormFactor.PHONE)
        assertEquals(listOf(phone), phoneShown)
        assertEquals(listOf(tv), phoneHidden)
        // TV: TV build surfaces first in the primary list.
        val (tvShown, tvHidden) = lockedPickerSplit(listOf(phone, tv), emptyList(), locked, FormFactor.TV)
        assertEquals(listOf(tv), tvShown)
        assertEquals(listOf(phone), tvHidden)
    }

    @Test fun variantLabelStripsCompoundRedundantUniversalToken() {
        val full = AppVariant("Universal", "https://x/SimpMusic-full-universal.apk", 30L, "SimpMusic-full-universal.apk")
        val foss = AppVariant("Universal", "https://x/SimpMusic-foss-universal.apk", 28L, "SimpMusic-foss-universal.apk")
        val plain = AppVariant("Universal", "https://x/SimpMusic-universal.apk", 26L, "SimpMusic-universal.apk")
        val all = listOf(full, foss, plain)
        assertEquals("Universal · full", variantLabel(full, all))
        assertEquals("Universal · foss", variantLabel(foss, all))
        assertEquals("Universal · default", variantLabel(plain, all))
    }

    @Test fun gboardMorpheReleaseArm64SuffixMatchesCatalogVersion() {
        val asset = "gboard-universal-morphe-patches-v18.8.3.1022711984-release-arm64-v8a.apk"
        assertEquals("18.8.3.1022711984", CatalogProcessor.extractVersion(asset))
        assertEquals(0, compareVersions("18.8.3.1022711984-release-arm64-v8a", "18.8.3.1022711984"))
        assertEquals(0, compareVersions("v18.8.3.1022711984-release-arm64-v8a", "18.8.3.1022711984"))
        assertEquals(0, compareVersions("1.2.3-armeabi-v7a", "1.2.3"))
        assertEquals(0, compareVersions("app-v4.2.1-arm64-v8a", "4.2.1"))
        assertTrue(isSameVersion("18.8.3.1022711984-release-arm64-v8a", "18.8.3.1022711984"))
        val app = AppItem(
            id = "google-keyboard",
            name = "Gboard Morphe",
            packageName = "dev.jason.com.google.android.inputmethod.latin",
            gitlabRepo = "Grininja/community-builds",
            releaseKeyword = "gboard",
            version = "18.8.3.1022711984",
            latestVersion = "18.8.3.1022711984",
            availableVersions = listOf(
                VersionOption(
                    "Stable",
                    "18.8.3.1022711984",
                    "2026-11-28T10:23:37Z",
                    listOf(AppVariant("ARMv8a", "https://gitlab.example/$asset", 50_000_000L, asset, "2026-11-28T10:23:37Z")),
                    tag = "latest",
                )
            ),
        )
        assertFalse(hasAvailableUpdate(app, "18.8.3.1022711984-release-arm64-v8a"))
        assertFalse(hasAvailableUpdate(app, "18.8.3.1022711984-release-arm64-v8a", build = InstalledBuild("18.8.3.1022711984-release-arm64-v8a", "18.8.3.1022711984", "2026-11-28T10:23:37Z")))
    }

    @Test fun orionExtraRootsBundleParsesAllCertificates() {
        val pem = java.io.File("src/main/res/raw/orion_extra_roots.pem")
        assertTrue("Expected ${pem.absolutePath} to exist", pem.exists())
        val cf = java.security.cert.CertificateFactory.getInstance("X.509")
        val certs = pem.inputStream().use { cf.generateCertificates(it) }
        assertTrue("Expected bundled root certificates, got ${certs.size}", certs.size >= 10)
    }

    @Test fun tokenVaultRoundTripsWrongPassphraseAndTamper() {
        val src = Settings(
            githubToken = "ghp_secret_123",
            gitlabToken = "glpat_456",
            codebergToken = "cb_789",
            repoTokens = mapOf("github.com/org/private" to "ghp_scoped"),
        )
        assertTrue(TokenVault.hasTokens(src))
        assertFalse(TokenVault.hasTokens(Settings()))
        assertNull(TokenVault.encrypt(src, "   "))
        assertNull(TokenVault.encrypt(Settings(), "passphrase"))

        val bundle = TokenVault.encrypt(src, "correct horse battery staple")!!
        val restored = TokenVault.decrypt(bundle, "correct horse battery staple")
        assertEquals("ghp_secret_123", restored.githubToken)
        assertEquals("glpat_456", restored.gitlabToken)
        assertEquals("cb_789", restored.codebergToken)
        assertEquals("ghp_scoped", restored.repoTokens["github.com/org/private"])

        val applied = TokenVault.applyTokens(Settings(repoTokens = mapOf("gitlab.com/a/b" to "keep")), restored)
        assertEquals("ghp_secret_123", applied.githubToken)
        assertEquals("keep", applied.repoTokens["gitlab.com/a/b"])
        assertEquals("ghp_scoped", applied.repoTokens["github.com/org/private"])

        // Wrong passphrase must fail GCM verification
        assertTrue(runCatching { TokenVault.decrypt(bundle, "wrong password") }.isFailure)
        // Tampered ciphertext must fail GCM verification
        val rawCt = TokenVault.b64Decode(bundle.ct)
        rawCt[0] = (rawCt[0].toInt() xor 0xFF).toByte()
        val tampered = bundle.copy(ct = TokenVault.b64Encode(rawCt))
        assertTrue(runCatching { TokenVault.decrypt(tampered, "correct horse battery staple") }.isFailure)
    }

    @Test fun textFromAnotherAppStaysPlainText() {
        assertEquals("My_App_1.2.3-beta.apk", extractedApkName("My App", "1.2.3-beta"))
        assertEquals("App_.apk", extractedApkName("App", null))
        val odd = listOf("1.0\$(touch x)", "1.0`id`", "1; id", "1\" id \"", "1' id '", "../../x", "1\nid", "1 && id | id")
        odd.forEach { v -> assertTrue(extractedApkName("App", v), extractedApkName("App", v).matches(Regex("[A-Za-z0-9._-]+"))) }
        assertTrue(extractedApkName("a".repeat(500), "1".repeat(500)).length < 200)
        assertEquals("'/data/app/a b/base.apk'", shQuote("/data/app/a b/base.apk"))
        // A real shell hands every one of them back unchanged, as a single argument
        val sh = listOf("sh", "C:\\Program Files\\Git\\bin\\sh.exe").firstOrNull { cmd ->
            runCatching { ProcessBuilder(cmd, "-c", "exit 0").start().waitFor() == 0 }.getOrDefault(false)
        }
        org.junit.Assume.assumeTrue("POSIX sh available", sh != null)
        val dir = java.nio.file.Files.createTempDirectory("quote").toFile()
        try {
            odd.forEach { v ->
                // Pipe via stdin so Windows CreateProcess does not rewrite double quotes inside -c argv before POSIX sh parses them.
                val p = ProcessBuilder(sh!!).directory(dir).start()
                p.outputStream.use { it.write("printf '%s|' ${shQuote(v)}\n".toByteArray(Charsets.UTF_8)) }
                assertEquals("$v|", p.inputStream.bufferedReader().readText())
                assertEquals(0, p.waitFor())
            }
            assertEquals(0, dir.list()!!.size)
        } finally { dir.deleteRecursively() }
    }

    @Test fun magiskCompatibilityChecksApiAndTv() {
        val apiMod = MagiskModule(id = "mod_a", name = "Audio Fix", minApi = 28, maxApi = 34)
        assertEquals(MagiskCompat.COMPATIBLE, magiskCompatibility(apiMod, sdk = 33, isTv = false).status)
        assertEquals(MagiskCompat.UNSUPPORTED, magiskCompatibility(apiMod, sdk = 26, isTv = false).status)
        assertEquals(MagiskCompat.UNSUPPORTED, magiskCompatibility(apiMod, sdk = 35, isTv = false).status)

        val unknownMod = MagiskModule(id = "mod_b", name = "Tweaks", description = "General kernel tweak")
        assertEquals(MagiskCompat.UNKNOWN, magiskCompatibility(unknownMod, sdk = 34, isTv = false).status)
        assertEquals(MagiskCompat.UNKNOWN, magiskCompatibility(unknownMod, sdk = 34, isTv = true).status)

        val tvOk = MagiskModule(id = "tv_mod", name = "ATV Optimizer", description = "Built for Android TV leanback")
        assertEquals(MagiskCompat.COMPATIBLE, magiskCompatibility(tvOk, sdk = 33, isTv = true).status)

        val tvNo = MagiskModule(id = "fp_mod", name = "Fingerprint Boost", description = "Improves fingerprint sensor speed")
        assertEquals(MagiskCompat.UNSUPPORTED, magiskCompatibility(tvNo, sdk = 33, isTv = true).status)
    }

    @Test fun autoUpdateScopeFiltersCatalogAndOrbit() {
        val cat = AppItem(id = "newpipe", name = "NewPipe")
        val orb = AppItem(id = "orbit:abc123", name = "Custom App")
        val both = listOf(cat, orb)
        assertEquals(listOf(cat, orb), filterAutoUpdateApps(both, "both"))
        assertEquals(listOf(cat), filterAutoUpdateApps(both, "library"))
        assertEquals(listOf(orb), filterAutoUpdateApps(both, "orbit"))
    }

    @Test fun formatDownloadProgressIncludesMbAndPercent() {
        assertEquals("10.0 MB / 40.0 MB · 25%", formatDownloadProgress(10L * 1_048_576L, 40L * 1_048_576L, 25))
        assertEquals("5.0 MB", formatDownloadProgress(5L * 1_048_576L, 0L, -1))
        assertEquals("72%", formatDownloadProgress(0L, 0L, 72))
    }

    @Test fun effectiveThemeHonorsSystemDarkSelection() {
        val sysOled = Settings(theme = "system", isOled = false, systemDarkTheme = "oled")
        assertEquals("light", sysOled.effectiveTheme(systemDark = false))
        assertEquals("oled", sysOled.effectiveTheme(systemDark = true))
        assertTrue(sysOled.effectiveOled(systemDark = true))
        assertFalse(sysOled.effectiveOled(systemDark = false))

        val sysDusk = Settings(theme = "system", isOled = false, systemDarkTheme = "dusk")
        assertEquals("dusk", sysDusk.effectiveTheme(systemDark = true))
        assertFalse(sysDusk.effectiveOled(systemDark = true))
    }

    @Test fun firstTabKeyForDockAndQuickActions() {
        val s = Settings(dock2Enabled = true, dock1Tabs = listOf("android", "pc", "about"), dock2Tabs = listOf("orbit", "myapps"), hiddenTabs = listOf("android"))
        assertEquals("pc", firstTabKeyForDock(s, 0))
        assertEquals("orbit", firstTabKeyForDock(s, 1))

        assertEquals("none", s.dockAction)
        assertEquals("search", s.withDockAction("search").dockAction)
        assertEquals("submit", s.withDockAction("submit").dockAction)
        assertEquals("downloads", s.withDockAction("downloads").dockAction)
        assertEquals("none", s.withDockAction("invalid_action").dockAction)
    }

    @Test fun missingSubmissionFieldsDetectsOnlyUnfilledRequiredFields() {
        assertTrue(
            missingSubmissionFields(
                android = true, tv = false,
                repoUrl = "https://github.com/a/b", downloadUrl = "",
                name = "App", description = "Desc", icon = "https://icon",
                packageName = "com.a.b", shotsCount = 3, allowNoShots = false,
            ).isEmpty()
        )
        assertEquals(
            listOf(SubmissionMissingField.PACKAGE_NAME, SubmissionMissingField.SCREENSHOTS),
            missingSubmissionFields(
                android = true, tv = false,
                repoUrl = "https://github.com/a/b", downloadUrl = "",
                name = "App", description = "Desc", icon = "https://icon",
                packageName = "", shotsCount = 1, allowNoShots = false,
            ),
        )
        assertTrue(
            missingSubmissionFields(
                android = false, tv = true,
                repoUrl = "", downloadUrl = "https://example.com/tv.apk",
                name = "TV App", description = "Desc", icon = "https://icon",
                packageName = "", shotsCount = 0, allowNoShots = true,
            ).isEmpty()
        )
    }

    @Test fun gitHashShapedLikeACounterIsStillAHash() {
        // Issue #399: this entinyGram build's hash is one letter and then only digits, the shape of a
        // counter tag ("T115"), so it ranked below its own release and the update never went away.
        assertEquals(0, compareVersions("13.4.6", "13.4.6-c402281"))
        assertEquals(0, compareVersions("13.4.6-c402281", "13.4.6"))
        assertTrue(isSameVersion("13.4.6", "13.4.6-c402281"))
        assertTrue(isSameVersion("13.4.6", "13.4.6-ab12345"))
        // Real counters keep ordering builds.
        assertTrue(compareVersions("13.4.6-T115", "13.4.6-T112") > 0)
        assertTrue(compareVersions("13.4.6-T115", "13.4.6") < 0)
        assertTrue(compareVersions("13.4.6-c12", "13.4.6") < 0)
        assertTrue(compareVersions("13.4.6-r1234567", "13.4.6") < 0)

        val apk = AppVariant("arm64-v8a", "https://x/e.apk", 100L, "entinyGram-13.4.6.apk")
        val rel2 = VersionOption("Stable", "13.4.6", "2026-12-14T12:46:54Z", listOf(apk), tag = "v13.4.6-release.2")
        val rel3 = VersionOption("Stable", "13.4.6", "2026-12-24T20:30:43Z", listOf(apk.copy(size = 120L, name = "entinygram-arm64-13.4.6-2026122400.apk")), tag = "v13.4.6-release.3")
        val app = AppItem(
            id = "entinygram", name = "entinyGram", packageName = "ua.entaytion.entinygram", latestVersion = "13.4.6",
            availableVersions = listOf(rel2),
        )
        val record = InstalledBuild(versionName = "13.4.6-c402281", offered = "13.4.6", releaseDate = "2026-12-14T12:46:54Z")
        // Same release.2 installed -> never loops.
        assertFalse(hasAvailableUpdate(app, "13.4.6-c402281"))
        assertFalse(hasAvailableUpdate(app, "13.4.6-c402281", build = record))
        assertFalse(hasAvailableUpdate(app, "13.4.6-c402281", installedLastUpdateTime = parseReleaseEpochMs("2026-12-15T00:00:00Z")))

        // Newer release.3 on the same base version 13.4.6 with a newer commit/date -> shows update, then stops after install.
        val appWithRel3 = app.copy(availableVersions = listOf(rel3, rel2))
        assertTrue(hasAvailableUpdate(appWithRel3, "13.4.6-c402281", build = record))
        assertTrue(hasAvailableUpdate(appWithRel3, "13.4.6-c402281", installedLastUpdateTime = parseReleaseEpochMs("2026-12-15T00:00:00Z")))
        val updatedRecord = InstalledBuild(versionName = "13.4.6-a1b2c3d", offered = "13.4.6", releaseDate = "2026-12-24T20:30:43Z")
        assertFalse(hasAvailableUpdate(appWithRel3, "13.4.6-a1b2c3d", build = updatedRecord))
        assertFalse(hasAvailableUpdate(appWithRel3, "13.4.6-a1b2c3d", installedLastUpdateTime = parseReleaseEpochMs("2026-12-25T00:00:00Z")))

        // The Updates list (availableUpdates) must agree with DetailScreen without requiring patched-build rebuildVerdicts.
        val sRel2 = Settings(
            installedVersions = mapOf(app.id to "13.4.6-c402281"),
            installedBuilds = mapOf(app.id to record),
            enableRebuildDateCheck = true,
        )
        assertEquals(listOf(app.id), availableUpdates(listOf(appWithRel3), sRel2, 1L).map { it.id })
        val sRel3 = sRel2.copy(
            installedVersions = mapOf(app.id to "13.4.6-a1b2c3d"),
            installedBuilds = mapOf(app.id to updatedRecord),
        )
        assertEquals(emptyList<String>(), availableUpdates(listOf(appWithRel3), sRel3, 1L).map { it.id })

        // Two git hashes never sort alphabetically; newer date with a different hash still flags an update.
        assertEquals(0, compareVersions("13.4.6-a111111", "13.4.6-c402281"))
        val hashApp = app.copy(availableVersions = listOf(rel3.copy(version = "13.4.6-a111111")))
        assertTrue(hasAvailableUpdate(hashApp, "13.4.6-c402281", build = record))
        assertFalse(hasAvailableUpdate(hashApp, "13.4.6-a111111", build = record))

        val next = app.copy(availableVersions = listOf(VersionOption("Stable", "13.4.7", "2026-12-20T00:00:00Z", listOf(apk), tag = "v13.4.7-release.1")) + app.availableVersions)
        assertTrue(hasAvailableUpdate(next, "13.4.6-c402281"))
        assertTrue(hasAvailableUpdate(next, "13.4.6-c402281", build = record))
    }

    @Test fun handOffLeavesTheSameStateAsAnOrbitInstall() {
        // Issue #396: the catalog entry was parked under Not managed and still read as installed.
        val before = Settings(
            installedVersions = mapOf("cat1" to "8.1.1"),
            installedBuilds = mapOf("cat1" to InstalledBuild("8.1.1", "8.1.1", "2026-12-01", sourceAppId = "cat1", variantKey = "Universal · github")),
            installSources = mapOf("cat1" to "com.orion.store"),
            resolvedPackageNames = mapOf("cat1" to "com.demo.app"),
            packageOwners = mapOf("com.demo.app" to "cat1"),
            installProvenance = mapOf("com.demo.app" to "cat1"),
        )
        val after = transferCatalogOwnership(before, "cat1", "orbit:1", "com.demo.app")
        assertEquals(mapOf("orbit:1" to "8.1.1"), after.installedVersions)
        assertEquals("orbit:1", after.installedBuilds["orbit:1"]?.sourceAppId)
        assertFalse("cat1" in after.installedBuilds)
        assertEquals("orbit:1", after.installProvenance["com.demo.app"])
        assertEquals("orbit:1", after.packageOwners["com.demo.app"])
        assertTrue(after.appManage.isEmpty())
        assertEquals(before, restoreCatalogOwnership(after, "cat1", "orbit:1", "com.demo.app"))
    }

    @Test fun removingAnOlderHandOffClearsItsNotManagedMark() {
        val old = Settings(
            installedVersions = mapOf("cat1" to "1.0", "orbit:1" to "1.0"),
            appManage = mapOf("cat1" to false, "orbit:1" to true, "other" to false),
        )
        val after = restoreCatalogOwnership(old, "cat1", "orbit:1", "com.demo.app")
        assertEquals(mapOf("cat1" to "1.0"), after.installedVersions)
        assertEquals(mapOf("other" to false), after.appManage)
    }

    @Test fun flavorFilterKeepsOnlyThePickedFlavor() {
        fun files(vararg n: String) = n.map { AppVariant(CatalogProcessor.determineArch(it), "https://x/$it", 1L, it) }
        val shell = files("aShellYou-v8.1.1-fdroid-release.apk", "aShellYou-v8.1.1-github-release.apk")
        assertEquals("aShellYou.*github", flavorFilter("aShellYou", shell[1], shell))
        assertEquals("aShellYou.*fdroid", flavorFilter("aShellYou", shell[0], shell))
        assertEquals("github", flavorFilter("", shell[1], shell))
        val plain = files("demo-2.0.apk", "demo-2.0-foss.apk")
        val rx = Regex(flavorFilter("demo", plain[0], plain), RegexOption.IGNORE_CASE)
        assertTrue(rx.containsMatchIn("demo-3.0.apk"))
        assertFalse(rx.containsMatchIn("demo-3.0-foss.apk"))
        val abis = files("demo-arm64-v8a.apk", "demo-armeabi-v7a.apk")
        assertEquals("demo", flavorFilter("demo", abis[0], abis))
        val versions = files("demo-build12.apk", "demo-build13.apk")
        assertEquals("demo", flavorFilter("demo", versions[0], versions))
    }

    @Test fun flavorFilterWorksBesideArchitecturesAndBundles() {
        fun files(vararg n: String) = n.map { AppVariant(CatalogProcessor.determineArch(it), "https://x/$it", 1L, it) }
        fun hits(filter: String, all: List<AppVariant>) = Regex(filter, RegexOption.IGNORE_CASE).let { rx -> all.map { it.name }.filter(rx::containsMatchIn) }
        // #425: YTDLnis 1.9.2, where the flavor sits next to an architecture that has digits in it
        val yt = files("YTDLnis-1.9.2-arm64-v8a-release-github.apk", "YTDLnis-1.9.2-armeabi-v7a-release-github.apk", "YTDLnis-1.9.2-fdroid-arm64-v8a-release.apk",
            "YTDLnis-1.9.2-fdroid-armeabi-v7a-release.apk", "YTDLnis-1.9.2-fdroid-x86-release.apk", "YTDLnis-1.9.2-fdroid-x86_64-release.apk", "YTDLnis-1.9.2-izzy-arm64-v8a-release.apk",
            "YTDLnis-1.9.2-universal-release-github.apk", "YTDLnis-1.9.2-x86-release-github.apk", "YTDLnis-1.9.2-x86_64-release-github.apk")
        yt.forEach { v ->
            val flavor = listOf("github", "fdroid", "izzy").first { it in v.name }
            assertEquals(v.name, "YTDLnis.*$flavor", flavorFilter("YTDLnis", v, yt))
        }
        assertEquals(5, hits("YTDLnis.*github", yt).size)

        // #425: IronFox 162.0.1 ships a split bundle, and "apk" matches ".apks" too
        val fox = files("ironfox-162.0.1.apks", "ironfox-162.0.1-universal.apk", "ironfox-162.0.1-x86_64.apk", "ironfox-162.0.1-armeabi-v7a.apk", "ironfox-162.0.1-arm64-v8a.apk")
        fox.drop(1).forEach { v ->
            assertEquals(v.name, "\\.apk$", flavorFilter("apk", v, fox))
            assertEquals(v.name, "ironfox.*\\.apk$", flavorFilter("ironfox", v, fox))
        }
        assertEquals(fox.drop(1).map { it.name }, hits("\\.apk$", fox))
        // Someone who picked the bundle keeps it, and without a bundle the keyword stays as it is
        assertEquals("\\.apks$", flavorFilter("apk", fox[0], fox))
        assertEquals("apk", flavorFilter("apk", fox[4], fox.drop(1)))
        // Both at once
        val both = files("demo-foss-arm64-v8a.apk", "demo-full-arm64-v8a.apk", "demo-full.apks")
        assertEquals(listOf("demo-full-arm64-v8a.apk"), hits(flavorFilter("demo", both[1], both), both))
    }

    @Test fun handOffKeepsTheInstalledFlavor() {
        val fdroid = AppVariant("Universal", "https://x/f.apk", 23L, "aShellYou-v8.1.1-fdroid-release.apk")
        val github = AppVariant("Universal", "https://x/g.apk", 25L, "aShellYou-v8.1.1-github-release.apk")
        val app = AppItem(id = "ashell", name = "aShell You", githubRepo = "DP-Hridayan/aShellYou", releaseKeyword = "aShellYou", packageName = "in.hridayan.ashell",
            availableVersions = listOf(VersionOption("Stable", "8.1.1", "2026-12-01", listOf(github, fdroid), "v8.1.1")))
        val entry = Orbit.fromCatalogApp(app, 1L)!!
        fun keep(build: InstalledBuild?, size: Long) = Orbit.keepFlavor(entry, app, "Stable", build, size, Settings(), "arm64-v8a", listOf("arm64-v8a"))
        assertEquals("aShellYou.*github", keep(null, 0L).apkFilter)
        assertEquals(listOf(github), keep(null, 0L).versions.single().variants)
        assertEquals("aShellYou.*fdroid", keep(null, 23L).apkFilter)
        assertEquals("aShellYou.*fdroid", keep(InstalledBuild("8.1.1", variantKey = "Universal · fdroid"), 0L).apkFilter)
        val rel = CatalogProcessor.Release(tag = "v8.1.2", name = "v8.1.2", prerelease = false, date = "2026-12-20T00:00:00Z",
            assets = listOf(Triple("aShellYou-v8.1.2-fdroid-release.apk", "https://x/f2.apk", 23L), Triple("aShellYou-v8.1.2-github-release.apk", "https://x/g2.apk", 25L)))
        assertEquals(listOf("https://x/g2.apk"), Orbit.versionsOf(keep(null, 0L), listOf(rel)).single().variants.map { it.url })
    }

    @Test fun obtainiumAddLinksAndThirdPartyForkNamesWork() {
        // Issue #418: obtainium://add/<url> and directory redirect wrapper
        val raw = "obtainium://add/https://github.com/IacobIonut01/ReFra"
        assertEquals("https://github.com/IacobIonut01/ReFra", Orbit.parseImport(raw, 10L).single().url)
        val wrapped = "https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/IacobIonut01/ReFra"
        assertEquals("https://github.com/IacobIonut01/ReFra", Orbit.parseImport(wrapped, 10L).single().url)
        val encoded = "https://apps.obtainium.imranr.dev/redirect?r=" + java.net.URLEncoder.encode(raw, "UTF-8")
        assertEquals("https://github.com/IacobIonut01/ReFra", Orbit.parseImport(encoded, 10L).single().url)
        val encodedInner = "obtainium://add/" + java.net.URLEncoder.encode("https://github.com/IacobIonut01/ReFra", "UTF-8")
        assertEquals("https://github.com/IacobIonut01/ReFra", Orbit.parseImport(encodedInner, 10L).single().url)
        // Reverted #293: names starting with "revanced " are refused again.
        assertEquals("Orbit can't maintain ReVanced apps. Follow Morphe instead.", Orbit.refused("https://github.com/trmdi/revanced-magisk-module", "Revanced Magisk Module", "", "trmdi"))
        assertEquals("Orbit can't maintain ReVanced apps. Follow Morphe instead.", Orbit.refused("https://github.com/revanced/revanced-manager", "ReVanced Manager", "", "revanced"))
    }

    @Test fun detailCopyHelpersAndSourceRepoUrl() {
        // PR #387 & #390
        assertEquals("Demo v1.2.3", formatAppCopyVersion("Demo", "v1.2.3", "2.0.0"))
        assertEquals("Demo v2.0.0", formatAppCopyVersion("Demo", null, "v2.0.0"))
        assertEquals("Demo", formatAppCopyVersion("Demo", "", ""))
        assertEquals("https://github.com/owner/repo", sourceRepoWebUrl(AppItem(id = "a", name = "A", githubRepo = "owner/repo")))
        assertEquals("https://gitlab.example.com/group/app", sourceRepoWebUrl(AppItem(id = "b", name = "B", gitlabRepo = "group/app", gitlabDomain = "gitlab.example.com")))
        assertEquals("https://codeberg.org/user/tool", sourceRepoWebUrl(AppItem(id = "c", name = "C", codebergRepo = "user/tool")))
        assertNull(sourceRepoWebUrl(AppItem(id = "d", name = "D")))
    }

    @Test fun playProtectBlocksAndMangledObtainiumAddLinks() {
        // PR #421 / #398: Play Protect blocks are actionable failures, not silent cancels.
        assertTrue(isActionableInstallFailure("INSTALL_FAILED_VERIFICATION_FAILURE: Install not allowed for file"))
        assertTrue(isActionableInstallFailure("INSTALL_FAILED_VERIFICATION_TIMEOUT"))
        assertEquals("INSTALL_FAILED_VERIFICATION_TIMEOUT", verifierBlock(-21))
        assertEquals("INSTALL_FAILED_VERIFICATION_FAILURE", verifierBlock(-22))
        assertNull(verifierBlock(0))
        assertNull(verifierBlock(-115))

        // PR #420 / #418: single-slash mangled URLs and mixed multi-line pastes.
        val repo = "https://github.com/IacobIonut01/ReFra"
        assertEquals(listOf(repo), Orbit.parseImport("obtainium://add/https:/github.com/IacobIonut01/ReFra", 0).map { it.url })
        assertEquals(listOf(repo, "https://codeberg.org/a/b"), Orbit.parseImport("obtainium://add/$repo\nhttps://codeberg.org/a/b", 0).map { it.url })
        assertTrue(Orbit.parseImport("obtainium://add/file:///sdcard/x", 0).isEmpty())
    }
}
