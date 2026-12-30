package com.orion.store

import android.app.Application
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.orion.store.data.*
import com.orion.store.platform.OrionSounds
import com.orion.store.platform.SoundEvent
import com.orion.store.ui.MainViewModel
import com.orion.store.ui.identityExport
import com.orion.store.ui.identityHasEncryptedTokens
import com.orion.store.ui.identityImport
import com.orion.store.ui.packOrbitIcons
import com.orion.store.ui.shouldShowDoubleDockGuide
import com.orion.store.ui.startupDestination
import com.orion.store.ui.unpackOrbitIcons
import com.orion.store.ui.webSettingsImport
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class Batch285Test {
    @Test fun identityBackupIncludesAndRestoresOrbitAndLocalIcons() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val srcDir = File(ctx.filesDir, "orbit_icons").apply { mkdirs() }
        val localIcon = File(srcDir, "demo.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val orbit = listOf(
            OrbitApp(
                id = "orbit:github.com/org/demo",
                url = "https://github.com/org/demo",
                name = "Demo",
                icon = localIcon.toURI().toString(),
                packageName = "com.example.demo",
                apkFilter = "foss",
                minAgeDays = 2,
                addedAt = 500L,
            ),
            OrbitApp(
                id = "orbit:github.com/org/missing",
                url = "https://github.com/org/missing",
                name = "MissingIcon",
                icon = "file:///nonexistent/old_phone/icon.png",
                addedAt = 600L,
            ),
        )
        val packed = packOrbitIcons(ctx, orbit)
        assertEquals(1, packed.size)
        assertTrue(packed.containsKey("orbit:github.com/org/demo"))

        val s = Settings(orbitMinAgeDays = 3, autoInstall = true, autoWifiOnly = true, autoSkip = setOf("skip-me"), seenOrbitHello = true, checkEveryMin = 720)
        val raw = identityExport(s, listOf("fav-1"), 123456L, orbit, packed)
        val res = identityImport(raw, Settings())

        assertEquals(3, res.settings.orbitMinAgeDays)
        assertTrue(res.settings.autoInstall)
        assertTrue(res.settings.autoWifiOnly)
        assertTrue("skip-me" in res.settings.autoSkip)
        assertTrue(res.settings.seenOrbitHello)
        assertEquals(720, res.settings.checkEveryMin)
        assertEquals(listOf("fav-1"), res.favorites)
        val orbitRestored = requireNotNull(res.orbit)
        assertEquals(2, orbitRestored.size)

        // Simulate restoring on a fresh device (source icon removed from old path)
        localIcon.delete()
        val unpacked = unpackOrbitIcons(ctx, orbitRestored, res.orbitIcons)
        val restoredFile = File(java.net.URI(unpacked[0].icon))
        assertTrue(restoredFile.exists())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), restoredFile.readBytes())
        assertEquals("", unpacked[1].icon)

        // Legacy 1.1 backup without "orbit" leaves orbit null so existing Orbit apps are not wiped
        val decoded = String(Base64.decode(raw, Base64.DEFAULT))
        val pkg = json.parseToJsonElement(decoded).jsonObject
        val data = JsonObject(pkg["data"]!!.jsonObject - "orbit" - "orbitIcons")
        val legacyPkg = buildJsonObject {
            put("data", data)
            put("sig", JsonPrimitive(sha256Hex((data.toString() + "ORION_PROTOCOL_OMEGA_8842_SECURE_HASH_V1").toByteArray())))
            put("ver", JsonPrimitive("1.1"))
        }
        val legacyRaw = Base64.encodeToString(legacyPkg.toString().toByteArray(), Base64.NO_WRAP)
        val legacy = identityImport(legacyRaw, Settings())
        assertNull(legacy.orbit)
    }

    @Test fun soundDefaultsPerEventGatingAndBackupRoundTrip() {
        val defaults = Settings()
        assertTrue(defaults.soundEnabled)
        assertEquals(0.7f, defaults.soundVolume, 0.001f)
        SoundEvent.entries.forEach { ev ->
            assertTrue("Expected $ev enabled by default", OrionSounds.isEnabled(defaults, ev))
        }

        val masterOff = defaults.copy(soundEnabled = false)
        SoundEvent.entries.forEach { ev ->
            assertFalse("Expected $ev disabled when master is off", OrionSounds.isEnabled(masterOff, ev))
        }

        val noClicks = defaults.copy(soundClick = false, soundApkDelete = false)
        assertFalse(OrionSounds.isEnabled(noClicks, SoundEvent.CLICK))
        assertFalse(OrionSounds.isEnabled(noClicks, SoundEvent.APK_DELETE))
        assertTrue(OrionSounds.isEnabled(noClicks, SoundEvent.DOWNLOAD_START))
        assertTrue(OrionSounds.isEnabled(noClicks, SoundEvent.DOWNLOAD_END))
        assertTrue(OrionSounds.isEnabled(noClicks, SoundEvent.APP_INSTALL))
        assertTrue(OrionSounds.isEnabled(noClicks, SoundEvent.ORBIT_ADD))
        assertTrue(OrionSounds.isEnabled(noClicks, SoundEvent.APP_SUBMIT))
        assertTrue(OrionSounds.isEnabled(noClicks, SoundEvent.LEADERBOARD_SUBMIT))
        assertTrue(OrionSounds.isEnabled(noClicks, SoundEvent.APP_UNINSTALL))

        val custom = Settings(
            soundEnabled = true,
            soundVolume = 0.45f,
            aiSounds = false,
            soundClick = false,
            soundDownloadStart = true,
            soundDownloadEnd = false,
            soundAppInstall = true,
            soundOrbitAdd = false,
            soundAppSubmit = false,
            soundLeaderboard = true,
            soundApkDelete = false,
            soundUninstall = false,
            orbitSort = OrbitSort.NAME,
            orbitIncludePre = true,
            orbitMinAgeDays = 2,
            maxDownloads = 5,
            hiddenTabs = listOf("orbit"),
        )
        val restored = identityImport(identityExport(custom, emptyList(), 555_000L), Settings()).settings
        assertTrue(restored.soundEnabled)
        assertEquals(0.45f, restored.soundVolume, 0.001f)
        assertFalse(restored.aiSounds)
        assertFalse(restored.soundClick)
        assertTrue(restored.soundDownloadStart)
        assertFalse(restored.soundDownloadEnd)
        assertTrue(restored.soundAppInstall)
        assertFalse(restored.soundOrbitAdd)
        assertFalse(restored.soundAppSubmit)
        assertTrue(restored.soundLeaderboard)
        assertFalse(restored.soundApkDelete)
        assertFalse(restored.soundUninstall)
        assertEquals(OrbitSort.NAME, restored.orbitSort)
        assertTrue(restored.orbitIncludePre)
        assertEquals(2, restored.orbitMinAgeDays)
        assertEquals(5, restored.maxDownloads)
        assertEquals(listOf("orbit"), restored.hiddenTabs)
    }

    @Test fun soundEngineMapsAllEventsAndNewSoundSettingsPersist() {
        val custom = Settings(
            soundDialTick = false,
            soundDockSwitch = false,
            soundPullRefresh = false,
            soundSearch = false,
            soundScreenshot = false,
            soundWishlist = false,
            soundUpdateAvailable = false,
            soundInstallBlocked = false,
            soundVolumeAdjust = false,
        )
        assertFalse(OrionSounds.isEnabled(custom, SoundEvent.DIAL_TICK))
        assertFalse(OrionSounds.isEnabled(custom, SoundEvent.DOCK_SWIPE_UP))
        assertFalse(OrionSounds.isEnabled(custom, SoundEvent.DOCK_SWIPE_LEFT))
        assertFalse(OrionSounds.isEnabled(custom, SoundEvent.PULL_REFRESH))
        assertFalse(OrionSounds.isEnabled(custom, SoundEvent.SEARCH_ACTIVATE))
        assertFalse(OrionSounds.isEnabled(custom, SoundEvent.SCREENSHOT_SCROLL))
        assertFalse(OrionSounds.isEnabled(custom, SoundEvent.WISHLIST_ADD))
        assertFalse(OrionSounds.isEnabled(custom, SoundEvent.UPDATE_AVAILABLE))
        assertFalse(OrionSounds.isEnabled(custom, SoundEvent.INSTALL_BLOCKED))
        assertFalse(OrionSounds.isEnabled(custom, SoundEvent.VOLUME_ADJUST))

        val restored = identityImport(identityExport(custom, emptyList(), 777_000L), Settings()).settings
        assertFalse(restored.soundDialTick)
        assertFalse(restored.soundDockSwitch)
        assertFalse(restored.soundPullRefresh)
        assertFalse(restored.soundSearch)
        assertFalse(restored.soundScreenshot)
        assertFalse(restored.soundWishlist)
        assertFalse(restored.soundUpdateAvailable)
        assertFalse(restored.soundInstallBlocked)
        assertFalse(restored.soundVolumeAdjust)
    }

    @Test fun dockLayoutChoiceRoundTripsBackup() {
        // The dock layout choice survives a backup round-trip; old backups without it load as stacked.
        val flat = identityImport(identityExport(Settings(dockStyle = "flat"), emptyList(), 888_000L), Settings()).settings
        assertEquals("flat", flat.dockStyle)
        assertEquals("stacked", identityImport(identityExport(Settings(), emptyList(), 888_000L), Settings()).settings.dockStyle)
    }
    @Test fun doubleDockKeepsDevLockedToDock1AndRoundTripsBackup() {
        val base = Settings()
        val (d1, d2) = base.resolvedDocks()
        assertEquals(listOf("android", "pc", "tv", "about"), d1)
        assertEquals(setOf("orbit", "myapps", "shizu", "magisk"), d2.toSet())

        // Dev tab ("about") is strictly locked to Dock 1 and cannot be hidden or moved
        assertEquals(base, base.moveTabToDock("about", 2))
        assertEquals(base, base.toggleHiddenTab("about"))

        // Moving categories between docks keeps "about" anchored at the end of Dock 1
        val moved = base.moveTabToDock("shizu", 1)
        val (m1, m2) = moved.resolvedDocks()
        assertEquals("about", m1.last())
        assertTrue("shizu" in m1)
        assertTrue("orbit" in m2)
        assertFalse("myapps" in m1)
        assertEquals(setOf("orbit", "myapps", "magisk"), m2.toSet())
        val hiddenDock2 = moved.copy(dock2Enabled = false, defaultDock = 2)
        val restored = identityImport(identityExport(hiddenDock2, emptyList(), 888_000L), Settings()).settings
        assertFalse(restored.dock2Enabled)
        assertEquals(2, restored.defaultDock)
        assertEquals(m1, restored.resolvedDocks().first)
        assertEquals(m2, restored.resolvedDocks().second)

        // Default startup dock opens Dock 2's first visible tab & dock index 1 when enabled
        val dock2Default = base.copy(dock2Enabled = true, defaultDock = 2)
        assertEquals(Tab.ORBIT to 1, startupDestination(dock2Default, isTv = false))
        assertEquals(Tab.ANDROID to 0, startupDestination(base, isTv = false))
    }

    @Test fun disablingSecondDockFoldsTabsIntoDock1AndKeepsSavedSplit() {
        val custom = Settings().moveTabToDock("shizu", 1)
        val (saved1, saved2) = custom.resolvedDocks()
        val disabled = custom.copy(dock2Enabled = false, defaultDock = 2)

        val (shown1, shown2) = disabled.activeDocks()
        assertEquals(listOf("android", "pc", "tv", "shizu", "orbit", "magisk", "myapps", "about"), shown1)
        assertEquals(emptyList<String>(), shown2)
        // Saved arrangement is untouched, so re-enabling brings back the custom split
        assertEquals(custom.dock1Tabs, disabled.dock1Tabs)
        assertEquals(custom.dock2Tabs, disabled.dock2Tabs)
        val reenabled = disabled.copy(dock2Enabled = true)
        assertEquals(saved1 to saved2, reenabled.activeDocks())
        // Startup falls back to Dock 1 and still finds the first visible tab there
        assertEquals(Tab.ANDROID to 0, startupDestination(disabled, isTv = false))
    }

    @Test fun cloudstreamPrereleaseAndChannelSuffixesDetectInstalled() {
        val app = AppItem(id = "cloudstream", name = "CloudStream", packageName = "com.lagradost.cloudstream3")
        val installed = setOf("com.lagradost.cloudstream3.prerelease", "org.example.debug.beta")
        val cands = packageCandidates(app, null, installed)
        assertTrue("Expected prerelease suffix match, got $cands", "com.lagradost.cloudstream3.prerelease" in cands)

        val multiApp = AppItem(id = "example", name = "Example", packageName = "org.example")
        val multiCands = packageCandidates(multiApp, null, installed)
        assertTrue("Expected multi-segment debug.beta match, got $multiCands", "org.example.debug.beta" in multiCands)
    }

    @Test fun shizuRepoConversionCleaningAndFiltering() {
        val summary = ShizuAppSummary(
            slug = "hail",
            name = "Hail",
            description = "Freeze Android apps via Shizuku or Dhizuku",
            license = "GPL-3.0",
            isRecommended = true,
            dhizukuDeclared = true,
            packageName = "com.aistra.hail",
            versionName = "1.8.0",
            iconHash = "abc123",
            categorySlug = "apps/app-managers",
            url = "https://github.com/aistra0528/Hail",
            sourceUrl = "https://github.com/aistra0528/Hail",
            authorName = "aistra0528",
            stars = 4200,
        )
        val detail = ShizuAppDetail(
            slug = "hail",
            name = "Hail",
            usageShort = "Freezes packages using IPackageManager",
            usageMarkdown = "## Shizuku Usage\nUses **UserService** to disable apps.",
            downloads = listOf(
                ShizuDownload(apkUrl = "https://example.com/Hail-v1.8.0-arm64-v8a-release.apk", abi = "arm64-v8a", primary = true),
                ShizuDownload(apkUrl = "https://example.com/Hail-v1.8.0.apk"),
            ),
        )
        val item = ShizuRepo.toAppItem(summary, detail)
        assertEquals("shizu:hail", item.id)
        assertEquals(2, item.variants.size)
        assertEquals("ARMv8a", item.variants[0].arch)
        assertEquals("Universal", item.variants[1].arch)
        assertEquals("https://github.com/aistra0528/Hail", item.repoUrl)
        assertEquals("aistra0528/Hail", item.githubRepo)
        assertTrue(item.shizukuUsage.orEmpty().contains("Uses UserService"))
        assertEquals("Shizuku Usage\nUses UserService to disable apps.", ShizuRepo.cleanMarkdown(detail.usageMarkdown!!))
        assertEquals(1, ShizuRepo.filterApps(listOf(summary), "freeze", "apps", ShizuSort.FEATURED, includeClosedSource = true).size)

        // Direct Magisk AppItem populates GitHub repo metadata & ZIP download URL
        val mod = MagiskModule(
            id = "demo_mod",
            name = "Demo Module",
            version = "v2.0",
            author = "dev",
            sourceUrl = "https://github.com/org/demo-mod.git",
            versions = listOf(MagiskVersion(timestamp = 1730000000.0, version = "v2.0", zipUrl = "https://github.com/org/demo-mod/releases/download/v2.0/demo.zip")),
        )
        val modItem = mod.toAppItem()
        assertEquals("org/demo-mod", modItem.githubRepo)
        assertEquals("https://github.com/org/demo-mod/releases/download/v2.0/demo.zip", modItem.downloadUrl)
    }

    @Test fun shizuDetailArrayTrackersDecodeDownloadsAndExcludeAppStores() {
        // Real ShizuStore /v1/apps/{slug} responses return `trackers` as List<String> & `trackerTags.tags` as String/Array
        val liveDetailJson = """{
          "slug":"essentials","name":"Essentials","description":"Tools","availability":"direct_apk",
          "packageName":"com.sameerasw.essentials","versionCode":75,"versionName":"21.3","minSdk":26,"targetSdk":37,
          "url":"https://github.com/sameerasw/essentials","sourceUrl":null,"size":20383711,
          "downloads":[{"apkUrl":"https://github.com/sameerasw/essentials/releases/download/v21.3/app-release.apk","packageName":"com.sameerasw.essentials","versionName":"21.3","versionCode":75,"size":20383711,"primary":true}],
          "authorName":"sameerasw","changelog":"### Fixed toggles","abis":["arm64-v8a","armeabi-v7a"],
          "trackers":["Sentry"],"trackerTags":[{"name":"Sentry","tags":"Crash reporting"}]
        }"""
        val decodedDetail = json.decodeFromString(ShizuAppDetail.serializer(), liveDetailJson)
        assertEquals(listOf("Sentry"), decodedDetail.trackerNames())
        assertEquals(1, decodedDetail.downloads.size)

        val summary = ShizuAppSummary(slug = "essentials", name = "Essentials", description = "Pixel tools", packageName = "com.sameerasw.essentials", versionName = "21.3", size = 20383711L)
        val resolved = ShizuRepo.toAppItem(summary, decodedDetail)
        assertEquals("https://github.com/sameerasw/essentials/releases/download/v21.3/app-release.apk", resolved.downloadUrl)
        assertEquals("sameerasw/essentials", resolved.githubRepo)
        assertEquals("https://github.com/sameerasw/essentials", ShizuRepo.trackUrl(summary, decodedDetail))
        assertTrue(resolved.size.isNotBlank())

        // App stores (ShizuStore, Komi Store, Orion Store, Obtainium, Droid-ify, Pulse Store) must never appear in Relay
        val catalog = listOf(
            summary,
            ShizuAppSummary(slug = "shizustore", name = "ShizuStore", description = "App store for Shizuku apps", categorySlug = "installer-app-stores", packageName = "me.timschneeberger.shizustore"),
            ShizuAppSummary(slug = "github-store", name = "Komi Store", description = "App store for GitHub releases", categorySlug = "installer-app-stores", packageName = "zed.rainxch.githubstore"),
            ShizuAppSummary(slug = "orion-store", name = "Orion Store", description = "FOSS Android Store", categorySlug = "installer-app-stores", packageName = "com.orion.store"),
            ShizuAppSummary(slug = "com-umutk-pulse-extrastore", name = "Pulse Store (Pulse)", description = "App manager & store", categorySlug = "task-manager"),
            ShizuAppSummary(slug = "installwithoptions", name = "Install with Options", description = "Simple APK package installer with options", categorySlug = "installer-app-stores", packageName = "dev.zwander.installwithoptions"),
        )
        val filtered = ShizuRepo.filterApps(catalog, "", "all", ShizuSort.FEATURED, includeClosedSource = true)
        assertEquals(listOf("essentials", "installwithoptions"), filtered.map { it.slug })
    }

    @Test fun magiskRepoMergeAndOrbitZipAssetSupport() {
        val v2 = """{"name":"Alt","last_update":1730000000,"modules":[{"id":"zygisk_lsposed","name":"LSPosed","version":"v1.9.3","versionCode":7024,"author":"LSPosed","description":"ART hook framework","minApi":27,"verified":true,"timestamp":1730000000,"stars":900,"track":{"source":"https://github.com/JingMatrix/LSPosed","type":"github"},"versions":[{"timestamp":1730000000,"version":"v1.9.3","versionCode":7024,"zipUrl":"https://github.com/JingMatrix/LSPosed/releases/download/v1.9.3/LSPosed-zygisk.zip"}]}]}"""
        val v1 = """{"last_update":1730000100,"modules":[{"id":"zygisk_lsposed","last_update":1730000100,"stars":950,"notes_url":"https://raw.githubusercontent.com/JingMatrix/LSPosed/master/README.md","zip_url":"https://github.com/JingMatrix/LSPosed/releases/download/v1.9.3/LSPosed-zygisk.zip"},{"id":"extra_v1","last_update":1729000000,"stars":42,"prop_url":"https://raw.githubusercontent.com/org/extra/main/module.prop","zip_url":"https://github.com/org/extra/releases/download/v1.0/extra.zip"}]}"""
        val merged = MagiskRepo.mergeRepos(v2, v1)
        assertEquals(2, merged.size)
        val lsp = merged.first { it.id == "zygisk_lsposed" }
        assertEquals(950, lsp.stars)
        assertNotNull(lsp.notesUrl)
        val extra = merged.first { it.id == "extra_v1" }
        assertEquals("https://github.com/org/extra", extra.orbitSourceUrl)

        val orbitEntry = requireNotNull(lsp.toOrbitApp(1000L))
        assertEquals("zip", orbitEntry.assetMode)
        val ghReleaseJson = json.parseToJsonElement("""[{"tag_name":"v1.9.4","name":"v1.9.4","prerelease":false,"published_at":"2026-01-01T00:00:00Z","assets":[{"name":"LSPosed-v1.9.4-zygisk.zip","browser_download_url":"https://github.com/JingMatrix/LSPosed/releases/download/v1.9.4/LSPosed-v1.9.4-zygisk.zip","size":2048000}]}]""")
        assertTrue(CatalogProcessor.releasesFrom(ghReleaseJson, allowZip = false).isEmpty())
        val parsed = CatalogProcessor.releasesFrom(ghReleaseJson, allowZip = true)
        assertEquals(1, parsed.size)
        val versions = Orbit.versionsOf(orbitEntry, parsed)
        assertEquals(1, versions.size)
        assertEquals("1.9.4", versions[0].version)
    }

    @Test fun openRelayAndMagiskWithoutVariantsDoesNotRecurse() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(ctx)
        val hail = ShizuAppSummary(
            slug = "hail",
            name = "Hail",
            description = "Freeze Android apps using Shizuku.",
            categorySlug = "apps",
            packageName = "com.aistra.hail",
            authorName = "aistra0528",
            isRecommended = true,
        )
        vm.shizuCache = ShizuCache(
            fetchedAt = System.currentTimeMillis(),
            apps = listOf(hail),
            categories = listOf(ShizuCategoryNode(slug = "apps", name = "Apps", appCount = 1)),
        )
        // Before detail fetch, `variants` is empty; openRelayApp must never recurse back through selectApp
        vm.openRelayApp(hail, "relay-list")
        assertEquals("shizu:hail", vm.selectedApp?.id)
        assertEquals("Hail", vm.selectedApp?.name)
        assertEquals("relay-list", vm.openFrom)
        assertEquals("shizu:hail", vm.resolvingExternalId)

        // Calling selectApp with an un-resolved summary item while resolving is in flight must also stay safe
        vm.selectApp(ShizuRepo.toAppItem(hail), "search")
        assertEquals("shizu:hail", vm.selectedApp?.id)

        // Magisk module without an initial zipUrl must likewise open safely without StackOverflowError
        val mod = MagiskModule(id = "empty_zip_mod", name = "No Zip Yet", version = "1.0", author = "dev")
        vm.magiskCache = MagiskCache(fetchedAt = System.currentTimeMillis(), modules = listOf(mod))
        vm.openMagiskModule(mod, "magisk-list")
        assertEquals("magisk:empty_zip_mod", vm.selectedApp?.id)
        assertEquals("magisk-list", vm.openFrom)
    }

    @Test fun doubleDockGuideTriggersByInstallType() {
        // Upgraded from < 3.0: shows immediately on first boot
        assertTrue(shouldShowDoubleDockGuide(Settings(dock2Enabled = true, doubleDockFreshInstall = false, doubleDockBootCount = 1, doubleDockGuideSeen = false)))
        // Fresh 3.0 install: waits until 5 boots
        for (boot in 0..4) {
            assertFalse(shouldShowDoubleDockGuide(Settings(dock2Enabled = true, doubleDockFreshInstall = true, doubleDockBootCount = boot, doubleDockGuideSeen = false)))
        }
        assertTrue(shouldShowDoubleDockGuide(Settings(dock2Enabled = true, doubleDockFreshInstall = true, doubleDockBootCount = 5, doubleDockGuideSeen = false)))
        // Dismissed or Dock 2 disabled -> suppressed
        assertFalse(shouldShowDoubleDockGuide(Settings(dock2Enabled = true, doubleDockFreshInstall = false, doubleDockBootCount = 2, doubleDockGuideSeen = true)))
        assertFalse(shouldShowDoubleDockGuide(Settings(dock2Enabled = false, doubleDockFreshInstall = false, doubleDockBootCount = 2, doubleDockGuideSeen = false)))
    }

    @Test fun scrollSoundEventsAndSettingsBackupRoundTrip() {
        val base = Settings(soundRecommendedScroll = false, soundCardRowScroll = true)
        assertFalse(OrionSounds.isEnabled(base, SoundEvent.RECOMMENDED_SCROLL))
        assertTrue(OrionSounds.isEnabled(base, SoundEvent.CARD_ROW_SCROLL))

        val toggled = Settings(soundRecommendedScroll = true, soundCardRowScroll = false)
        assertTrue(OrionSounds.isEnabled(toggled, SoundEvent.RECOMMENDED_SCROLL))
        assertFalse(OrionSounds.isEnabled(toggled, SoundEvent.CARD_ROW_SCROLL))

        val raw = identityExport(toggled, emptyList(), 0L, emptyList())
        val restored = identityImport(raw, Settings())
        assertTrue(restored.settings.soundRecommendedScroll)
        assertFalse(restored.settings.soundCardRowScroll)
    }

    @Test fun localizationAllTenLanguagesResolveNew30AndCrowdinStrings() {
        val baseCtx = ApplicationProvider.getApplicationContext<Application>()
        val sampleIds = listOf(
            R.string.root_double_dock_title,
            R.string.root_double_dock_body_bar,
            R.string.root_double_dock_body_pill,
            R.string.root_tab_relay_sub,
            R.string.root_tab_magisk_sub,
            R.string.sound_rec_scroll_title,
            R.string.sound_row_scroll_title,
            R.string.xtra_app_disabled,
            R.string.settings_sound_effects_summary,
            R.string.relay_featured_today,
            R.string.relay_browse_by_category,
            R.string.guide_orbit,
            R.string.guide_orbit_settings,
            R.string.settings_font_size,
            R.string.settings_font_size_desc,
        )
        val enValues = sampleIds.associateWith { id ->
            when (id) {
                R.string.settings_sound_effects_summary -> baseCtx.getString(id, 70)
                else -> baseCtx.getString(id, "DemoApp")
            }
        }
        val localeTags = listOf("ar", "es", "fr", "hi", "ja", "pl", "pt", "ru", "th", "tr", "tl", "fil", "zh-CN")
        for (tag in localeTags) {
            val locale = java.util.Locale.forLanguageTag(tag)
            val cfg = android.content.res.Configuration(baseCtx.resources.configuration).apply {
                setLocale(locale)
            }
            val locCtx = baseCtx.createConfigurationContext(cfg)
            for (id in sampleIds) {
                val resolved = when (id) {
                    R.string.settings_sound_effects_summary -> locCtx.getString(id, 70)
                    else -> locCtx.getString(id, "DemoApp")
                }
                assertTrue("Blank string for $tag / $id", resolved.isNotBlank())
                // "Orbit" stays "Orbit" as a proper feature name in Turkish Crowdin
                if (!(tag == "tr" && id == R.string.guide_orbit)) {
                    assertNotEquals("Expected localized translation for $tag / $id", enValues[id], resolved)
                }
            }
        }
    }

    @Test fun langNormalizesTagalogToFilipino() {
        assertEquals("fil", Lang.normalize("tl"))
        assertEquals("fil", Lang.normalize("tl-PH"))
        assertEquals("fil", Lang.normalize("fil"))
        assertEquals("fil", Lang.normalize("fil-PH"))
        assertEquals("es", Lang.normalize("es"))
    }

    @Test fun relayStorefrontBuildsStoreAlignedSectionsAndUpdates() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val cats = listOf(
            ShizuCategoryNode(slug = "automation", name = "Automation", appCount = 4),
            ShizuCategoryNode(slug = "privacy", name = "Privacy", appCount = 4),
            ShizuCategoryNode(slug = "installer-app-stores", name = "App Stores", appCount = 2),
        )
        val apps = (1..8).map { idx ->
            ShizuAppSummary(
                slug = "tool-$idx",
                name = "Tool $idx",
                description = "Shizuku helper $idx",
                categorySlug = if (idx <= 4) "automation" else "privacy",
                packageName = "com.example.tool$idx",
                versionName = "2.0.$idx",
                versionCode = 20L + idx,
                stars = idx * 100,
                installCount = idx * 50,
                isRecommended = idx <= 4,
            )
        } + ShizuAppSummary(
            slug = "shizustore",
            name = "ShizuStore",
            description = "An app store",
            categorySlug = "installer-app-stores",
            packageName = "me.timschneeberger.shizustore",
        )
        val cols = ShizuRepo.storefront(ctx, apps, cats, mapOf("tool-1" to 0, "tool-5" to 1), emptyMap())
        assertTrue(cols.any { it.type == CollectionType.HERO })
        assertTrue(cols.any { it.id == "recommended_daily" })
        assertTrue(cols.any { it.id == "new_updated" })
        assertTrue(cols.any { it.type == CollectionType.CATEGORY_CARDS && it.categoryCards.none { c -> c.id == "installer-app-stores" } })
        assertTrue(cols.any { it.type == CollectionType.BUNDLE })
        assertTrue(cols.any { it.type == CollectionType.RECOMMENDATION_BUNDLES })
        assertTrue(cols.any { it.type == CollectionType.RANKED })
        assertTrue(cols.any { it.type == CollectionType.SORTED_GRID && it.totalAppCount == 8 })
        val allIds = cols.flatMap { it.apps.map { a -> a.id } }
        assertFalse(allIds.contains("shizu:shizustore"))

        val upd = ShizuRepo.installedUpdates(
            apps,
            cats,
            mapOf("com.example.tool1" to com.orion.store.platform.PkgInfo(installed = true, version = "1.0.0", versionCode = 10L)),
            emptyMap(),
        )
        assertEquals(listOf("shizu:tool-1"), upd.map { it.id })
    }

    @Test fun fontScaleBackupRoundTripAndClamping() {
        assertEquals(1f, Settings().fontScale, 0.0001f)
        val raw = identityExport(Settings(fontScale = 1.25f), emptyList(), 0L, emptyList())
        val restored = identityImport(raw, Settings())
        assertEquals(1.25f, restored.settings.fontScale, 0.0001f)

        val tooBig = identityExport(Settings(fontScale = 5f), emptyList(), 0L, emptyList())
        assertEquals(1.35f, identityImport(tooBig, Settings()).settings.fontScale, 0.0001f)
        val tooSmall = identityExport(Settings(fontScale = 0.2f), emptyList(), 0L, emptyList())
        assertEquals(0.80f, identityImport(tooSmall, Settings()).settings.fontScale, 0.0001f)
    }

    @Test fun shizuPrepareRelayPrecomputesAndMatchesStorefront() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val cats = listOf(
            ShizuCategoryNode(slug = "automation", name = "Automation", appCount = 4),
            ShizuCategoryNode(slug = "privacy", name = "Privacy", appCount = 4),
        )
        val apps = (1..8).map { idx ->
            ShizuAppSummary(
                slug = "tool-$idx",
                name = "Tool $idx",
                description = "Shizuku **helper** $idx",
                categorySlug = if (idx <= 4) "automation" else "privacy",
                packageName = "com.example.tool$idx",
                versionName = "2.0.$idx",
                versionCode = 20L + idx,
                stars = idx * 100,
                installCount = idx * 50,
                isRecommended = idx <= 4,
            )
        } + ShizuAppSummary(
            slug = "shizustore",
            name = "ShizuStore",
            description = "An app store",
            categorySlug = "installer-app-stores",
            packageName = "me.timschneeberger.shizustore",
        )
        val cache = ShizuCache(
            fetchedAt = 1000L,
            apps = apps,
            categories = cats,
            trending = listOf(ShizuTrendingItem("tool-1", 10), ShizuTrendingItem("tool-5", 8)),
        )
        val pkgs = mapOf("com.example.tool1" to com.orion.store.platform.PkgInfo(installed = true, version = "1.0.0", versionCode = 10L))
        val prep = ShizuRepo.prepareRelay(ctx, cache, pkgs, emptyMap(), seed = 42)
        assertEquals(8, prep.apps.size)
        assertEquals(8, prep.itemsBySlug.size)
        assertEquals(1, prep.installedCount)
        assertEquals(listOf("shizu:tool-1"), prep.updateItems.map { it.id })
        assertTrue(prep.homeCols.any { it.id == "hero_daily" })
        assertTrue(prep.homeCols.any { it.id == "updates-available" })
        val direct = ShizuRepo.storefront(ctx, prep.apps, prep.catMeta, prep.trendingRank, emptyMap(), seed = 42, precomputedItems = prep.itemsBySlug)
        val uncached = ShizuRepo.storefront(ctx, prep.apps, prep.catMeta, prep.trendingRank, emptyMap(), seed = 42)
        assertEquals(uncached.map { it.id to it.apps.map { a -> a.id } }, direct.map { it.id to it.apps.map { a -> a.id } })
    }

    @Test fun fieldGuideIncludesFontSizeAndLanguages() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val fontSize = com.orion.store.ui.GUIDE.firstOrNull { (_, f) -> f.title == R.string.guide_font_size }?.second
        val languages = com.orion.store.ui.GUIDE.firstOrNull { (_, f) -> f.title == R.string.guide_languages }?.second
        assertNotNull(fontSize)
        assertNotNull(languages)
        assertNotNull(fontSize!!.go)
        assertNotNull(languages!!.go)
        assertTrue(ctx.getString(fontSize.body).isNotBlank())
        assertTrue(ctx.getString(languages.body).isNotBlank())
    }

    @Test fun storefrontAndCategoriesLocalizeAcrossLocaleSwitches() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val hiCtx = Lang.localizedContext(app, "hi")
        val esCtx = Lang.localizedContext(app, "es")
        val sample = (1..4).map { idx ->
            AppItem(
                id = "app-$idx",
                name = "App $idx",
                category = "Media",
                platform = Platform.ANDROID,
                stars = idx * 100,
            )
        }
        val hiStore = CatalogProcessor.storefront(sample, Platform.ANDROID, seed = 7, ctx = hiCtx)
        val esStore = CatalogProcessor.storefront(sample, Platform.ANDROID, seed = 7, ctx = esCtx)
        assertEquals(hiCtx.getString(R.string.relay_recommended_for_you), hiStore.first { it.id == "recommended_daily" }.title)
        assertEquals(esCtx.getString(R.string.relay_recommended_for_you), esStore.first { it.id == "recommended_daily" }.title)
        assertNotEquals(hiStore.first { it.id == "new_updated" }.title, esStore.first { it.id == "new_updated" }.title)
        assertEquals(hiCtx.getString(R.string.relay_top_in_category, localizedCategory(hiCtx, "Media")), hiStore.first { it.id == "cat_media" }.title)
        assertEquals("मीडिया", localizedCategory(hiCtx, "Media"))
        assertEquals("Multimedia", localizedCategory(esCtx, "Media"))
        assertEquals("पीसी", hiCtx.getString(R.string.root_tab_pc))
        assertEquals("टीवी", hiCtx.getString(R.string.root_tab_tv))
        assertEquals("रिले", hiCtx.getString(R.string.root_tab_relay))
        assertEquals("मैजिस्क", hiCtx.getString(R.string.root_tab_magisk))

        val thCtx = Lang.localizedContext(app, "th")
        val trCtx = Lang.localizedContext(app, "tr")
        assertEquals("มีเดีย", localizedCategory(thCtx, "Media"))
        assertEquals("พีซี", thCtx.getString(R.string.root_tab_pc))
        assertEquals("ทีวี", thCtx.getString(R.string.root_tab_tv))
        assertEquals("รีเลย์", thCtx.getString(R.string.root_tab_relay))
        assertEquals("แมจิสก์", thCtx.getString(R.string.root_tab_magisk))
        assertEquals("Medya", localizedCategory(trCtx, "Media"))
        assertEquals("Bugün Öne Çıkanlar", trCtx.getString(R.string.relay_featured_today))
        val ptCtx = Lang.localizedContext(app, "pt")
        assertEquals("Mídia", localizedCategory(ptCtx, "Media"))
        assertEquals("Destaques de Hoje", ptCtx.getString(R.string.relay_featured_today))
        assertEquals("Limpeza", ptCtx.getString(R.string.settings_sweep))
        assertEquals("Órbita (Orbit)", ptCtx.getString(R.string.guide_orbit))
    }

    @Test fun saveFileRoundTripsCosmeticUnlockDinoAndGameProgress() {
        // The save file used to carry adWatchCount but not the cosmetic unlock map, so any restore kept the ad count and
        // silently zeroed Icon Collector / Dock Master progress.
        val s = Settings(adWatchCount = 358, unlockProgress = mapOf("neon" to 50, "vibrant" to 12), unlockTarget = "vibrant", dinoHighScore = 981, gameXP = 123)
        val restored = identityImport(identityExport(s, emptyList(), 42L, emptyList()), Settings()).settings
        assertEquals(358, restored.adWatchCount)
        assertEquals(mapOf("neon" to 50, "vibrant" to 12), restored.unlockProgress)
        assertEquals("vibrant", restored.unlockTarget)
        assertEquals(981L, restored.dinoHighScore)
        assertEquals(123L, restored.gameXP)
    }

    @Test fun webCarryOverKeepsProgressEarnedAfterTheWebBuild() {
        // The web store never had these fields, so a late carry-over that finally lands must not reset them.
        val webRaw = """{"state":{"adWatchCount":212,"theme":"system"}}"""
        val current = Settings(unlockProgress = mapOf("gold" to 60), unlockTarget = "gold", dinoHighScore = 77, gameXP = 5)
        val merged = webSettingsImport(webRaw, current)
        assertEquals(212, merged.adWatchCount) // web-era values still transfer, as designed
        assertEquals(mapOf("gold" to 60), merged.unlockProgress)
        assertEquals("gold", merged.unlockTarget)
        assertEquals(77L, merged.dinoHighScore)
        assertEquals(5L, merged.gameXP)
    }

    @Test fun identityExportPreservesMonthlyWrappedHistory() {
        val nov = 1_794_750_000_000L // Nov 2026
        val s = Settings()
            .ensureWrappedBaseline()
            .incrementAdWatch(nov)
            .recordMonthlyDownload("app1", true, nov)
            .registerSubmission(nov)
            .registerChangeRequest(nov)
            .unlockBadge("Dino Rookie", nov)
            .markWrappedSeen(yearMonthKey(nov))
        val restored = identityImport(identityExport(s, emptyList(), nov + 5000L, emptyList()), Settings()).settings
        assertEquals(s.monthlyWrapped, restored.monthlyWrapped)
        assertEquals(s.wrappedSeenMonths, restored.wrappedSeenMonths)
        assertEquals(s.wrappedSnapshotInitialized, restored.wrappedSnapshotInitialized)
    }

    @Test fun wrappedStringsFormatCleanlyInDefaultLocale() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val summary = app.getString(R.string.community_wrapped_summary, "Nov 2026", 480, 4)
        assertTrue(summary.contains("Nov 2026"))
        assertTrue(summary.contains("480"))
        val share = app.getString(R.string.wrapped_share_text, "November 2026", 480, 5, 4, 1, 2, 3)
        assertTrue(share.contains("November 2026"))
        assertTrue(share.contains("480 XP"))
    }

    @Test fun saveWrappedShareCardPngScalesAndWritesUnderCache() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        listOf(
            Triple("2026-11", 360 to 640, 1080 to 1920),
            Triple("2026-12", 360 to 450, 1080 to 1350),
            Triple("2027-01", 360 to 360, 1080 to 1080),
        ).forEach { (month, srcSize, expected) ->
            val raw = android.graphics.Bitmap.createBitmap(srcSize.first, srcSize.second, android.graphics.Bitmap.Config.ARGB_8888)
            val out = com.orion.store.ui.saveWrappedShareCardPng(app, raw, month)
            assertTrue(out.exists())
            assertTrue(out.length() > 0)
            assertTrue(out.absolutePath.contains("wrapped_share"))
            val decoded = android.graphics.BitmapFactory.decodeFile(out.absolutePath)
            assertEquals(expected.first, decoded.width)
            assertEquals(expected.second, decoded.height)
        }
        // Each export is its own file so a share sheet still reading the previous one keeps working; only exports older than
        // an hour are cleaned up, so all three written just now must still be there.
        val shareDir = java.io.File(app.cacheDir, "wrapped_share")
        val names = shareDir.list()?.toList().orEmpty()
        assertEquals(3, names.size)
        assertTrue(names.all { it.startsWith("orion_wrapped_2026-11_") || it.startsWith("orion_wrapped_2026-12_") || it.startsWith("orion_wrapped_2027-01_") })
        assertTrue(names.all { it.endsWith(".png") })
    }

    @Test fun obtainiumAddLinksOpenInOrion() {
        // Issue #418: the manifest listed obtainium://app only, so an add link never reached Orion.
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        listOf("obtainium://add/https://github.com/a/b", "obtainium://add?url=https://github.com/a/b", "obtainium://app/%7B%7D", "obtainium://apps/%5B%5D",
            "obtainium://open?id=com.a.one", "obtainium://refresh", "obtainium://refresh?id=com.a.one").forEach { link ->
            val open = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(link)).addCategory(android.content.Intent.CATEGORY_BROWSABLE)
            val hits = ctx.packageManager.queryIntentActivities(open, 0).map { it.activityInfo.packageName }
            assertTrue(link, ctx.packageName in hits)
        }
    }

    @Test fun orbitAppTokensNeverReachTheReadablePartOfABackup() {
        val secret = "glpat-app-secret"
        val orbit = listOf(
            OrbitApp(id = "orbit:a", url = "https://gitlab.com/org/private", name = "Private", token = secret),
            OrbitApp(id = "orbit:b", url = "https://github.com/org/open", name = "Open"),
        )
        fun readable(raw: String) = String(android.util.Base64.decode(raw, android.util.Base64.DEFAULT))

        // Without a passphrase (also what the automatic cloud backup writes) the token is left out, the app is not
        val plain = identityExport(Settings(), emptyList(), 1_000L, orbit)
        assertFalse(secret in readable(plain))
        assertFalse(identityHasEncryptedTokens(plain))
        val restored = identityImport(plain, Settings()).orbit!!
        assertEquals(listOf("Private", "Open"), restored.map { it.name })
        assertEquals(listOf("", ""), restored.map { it.token })

        // With one it travels encrypted, also when it is the only token there is
        val locked = identityExport(Settings(), emptyList(), 1_000L, orbit, tokenPassphrase = "a long passphrase")
        assertFalse(secret in readable(locked))
        assertTrue(identityHasEncryptedTokens(locked))
        assertEquals(listOf(secret, ""), identityImport(locked, Settings(), "a long passphrase").orbit!!.map { it.token })
        assertEquals(listOf("", ""), identityImport(locked, Settings()).orbit!!.map { it.token })

        // Restoring on the phone that has the token keeps it, but never for another address
        assertEquals(listOf(secret, ""), TokenVault.keepTokens(restored, orbit).map { it.token })
        val moved = restored.map { it.copy(url = "https://example.com/org/private") }
        assertEquals(listOf("", ""), TokenVault.keepTokens(moved, orbit).map { it.token })
    }
}
