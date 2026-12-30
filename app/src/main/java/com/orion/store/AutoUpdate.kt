package com.orion.store

import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.orion.store.data.*
import com.orion.store.platform.AppTracker
import com.orion.store.platform.DlStatus
import com.orion.store.platform.Bundles
import com.orion.store.platform.Downloads
import com.orion.store.platform.WirelessAdb
import com.orion.store.platform.DhizukuBridge
import com.orion.store.ui.Store
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Background updates that run with Orion closed, and across reboots (persisted job).
 * Each pass: refresh the catalog, read installed versions from Android itself, download what is newer, check the APK is the
 * same package, then install it over the existing app. Root and Shizuku install anything; without them Android 12+ installs
 * updates silently for apps Orion installed. Whatever can't finish here is logged, kept ready to install, and reported on the next start.
 */
object AutoUpdate {
    private const val JOB_ID = 7340
    private const val CHANNEL = "orion_updates"
    /** Set by OrionActivity: while the store is on screen it handles updates itself, so the job steps aside. */
    @Volatile var uiVisible = false

    @Suppress("DEPRECATION")
    fun schedule(ctx: Context, s: Settings) {
        val js = ctx.getSystemService(JobScheduler::class.java) ?: return
        val mins = s.checkEveryMin
        if (mins <= 0) { js.cancel(JOB_ID); return }
        val net = if (s.wifiOnly || s.autoWifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
        val period = mins.coerceAtLeast(15) * 60_000L
        val flex = (period / 6).coerceAtLeast(5 * 60_000L).coerceAtMost(period / 2)
        val pending = js.getPendingJob(JOB_ID)
        // Rescheduling an identical job restarts its clock, so only touch it when the rule changed
        if (pending?.networkType == net && pending.intervalMillis == period) return
        js.schedule(JobInfo.Builder(JOB_ID, ComponentName(ctx, AutoUpdateJob::class.java))
            .setPeriodic(period, flex).setRequiredNetworkType(net)
            .apply { if (Build.VERSION.SDK_INT >= 26) setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true) }
            .build())
    }

    suspend fun run(ctx: Context) {
        Store.init(ctx); val s0 = Store.settings.value
        if (uiVisible || s0.checkEveryMin <= 0) return
        com.orion.store.platform.AssetAuth.arm(s0, Store.data.value.orbit)
        refreshOrbit(s0)
        if (!s0.autoUpdateEnabled) { Store.data.save(); return }
        Downloads.init(ctx, s0.forcedStoreUpdate?.downloadFileName)
        val tracker = AppTracker(ctx).apply { root = s0.rootMode }
        val apps = catalog(ctx, s0); if (apps.isEmpty()) return
        val sNow = Store.settings.value
        val now = System.currentTimeMillis()
        // Trust Android, not the last sync: the user may have updated or removed apps since Orion last ran
        val installedMap = tracker.installedInfos()
        val installedKeys = installedMap?.keys.orEmpty()
        val declaredPkgs = apps.mapNotNull { normalizePackageName(it.packageName).takeIf { p -> p.isNotEmpty() } }.toSet()
        val live = mutableMapOf<String, String>()
        val detailedPkgs = mutableMapOf<String, com.orion.store.platform.PkgInfo>()
        val liveSources = sNow.installSources.toMutableMap()
        val liveResolved = sNow.resolvedPackageNames.toMutableMap()
        sNow.installedVersions.forEach { (id, _) ->
            val app = apps.firstOrNull { it.id == id }
            val cands = if (app != null) packageCandidates(app, sNow.resolvedPackageNames[id], installedKeys, declaredPkgs - normalizePackageName(app.packageName))
                else listOfNotNull(sNow.resolvedPackageNames[id])
            val hitPkg = if (installedMap != null) cands.firstOrNull { installedMap[it]?.installed == true }
                else cands.firstOrNull { tracker.appInfo(it).installed }
            if (hitPkg != null) {
                val freshPkg = tracker.freshPkgInfo(hitPkg)
                if (freshPkg.installed) {
                    val normPkg = normalizePackageName(hitPkg)
                    live[id] = freshPkg.version
                    detailedPkgs[normPkg] = freshPkg
                    liveResolved[id] = hitPkg
                    liveSources[id] = tracker.installerOf(hitPkg)
                }
            }
        }
        val (rawArch, abis) = tracker.deviceArch()
        val evalSettings = sNow.copy(installedVersions = live, installSources = liveSources, resolvedPackageNames = liveResolved)
        val todo = filterAutoUpdateApps(availableUpdates(apps, evalSettings, now, detailedPkgs, rawArch, abis), sNow.autoUpdateScope)
            .filter { it.installsHere() && it.id !in sNow.autoSkip && it.id !in Store.data.value.activeDownloads && (liveResolved[it.id] ?: it.packageName) != ctx.packageName }
        val log = mutableListOf<AutoResult>()
        for (app in todo) {
            if (uiVisible) break
            val targetVer = downloadVersionMeta(app, null, evalSettings.streamFor(app)).first
            val readyFile = Store.data.value.readyToInstall[app.id]?.let(Downloads::file)
            // Already downloaded & awaiting user confirmation for this exact version: don't re-notify or duplicate autoLog
            if (sNow.autoLog.any { it.appId == app.id && !it.ok && it.version == targetVer } && readyFile?.exists() == true) continue
            val r = update(ctx, tracker, app, evalSettings)
            if (r != null) log += r
        }
        if (log.isNotEmpty()) Store.settings.update { it.copy(autoLog = mergeAutoLog(it.autoLog, log)) }
        Store.settings.save(); Store.data.save()
        notifySummary(ctx, log)
    }

    /** Catalog for this pass: fresh when the network allows, otherwise the last one the store cached. */
    private suspend fun catalog(ctx: Context, s: Settings): List<AppItem> = withContext(Dispatchers.IO) {
        val repo = Repository(ctx)
        val fresh = runCatching {
            val r = repo.loadCatalog(s, false); val m = r.mirror.orEmpty()
            r.config?.let { cfg -> Store.settings.update { st -> if (st.enableRebuildDateCheck == cfg.enableRebuildDateCheck) st else st.copy(enableRebuildDateCheck = cfg.enableRebuildDateCheck) } }
            if (r.failed || m.isEmpty()) null else CatalogProcessor.process(r.rawApps, m) + Store.data.value.importedApps.map { CatalogProcessor.processItem(it, m) }
        }.getOrNull()
        val base = fresh?.takeIf { it.isNotEmpty() } ?: (repo.cached()?.apps.orEmpty() + Store.data.value.importedApps)
        base + Store.data.value.orbit.filter { !it.paused && !it.trackOnly }.map {
            val allowPre = it.includePre || s.orbitIncludePre
            it.toItem(s.daysFor(it), s.orbitStreamOf(it), allowPre = allowPre)
        }
    }

    /** Orbit sources are read on every pass, whether or not the downloads themselves are turned on. */
    private suspend fun refreshOrbit(s: Settings) {
        val now = System.currentTimeMillis()
        val orbit = runCatching { Orbit.refreshAll(Store.data.value.orbit, s.orbitTokens(), now, s.orbitIncludePre) }.getOrNull()?.associateBy { it.id } ?: return
        Store.data.update { st -> st.copy(orbit = st.orbit.map { cur -> orbit[cur.id]?.let { f -> cur.copy(versions = f.versions, checkedAt = f.checkedAt, error = f.error) } ?: cur }) }
    }

    /** One app: download (or reuse a finished download), verify, install. Null = nothing worth reporting (download-only mode). */
    private suspend fun update(ctx: Context, tracker: AppTracker, app: AppItem, s: Settings): AutoResult? {
        val pkg = s.resolvedPackageNames[app.id] ?: app.packageName.orEmpty()
        val stream = s.streamFor(app)
        val (rawArch, abis) = tracker.deviceArch()
        val target = resolveTargetVariant(app, stream, s.installedBuilds[app.id]?.variantKey, s, rawArch, abis)
        val version = target.option?.displayVersion() ?: downloadVersionMeta(app, null, stream).first
        fun result(ok: Boolean, error: String? = null) = AutoResult(app.id, app.name, version, ok, error, System.currentTimeMillis())
        val raw = target.variant?.url ?: app.downloadUrl
        val appToken = Store.data.value.orbit.firstOrNull { it.id == app.id }?.token.orEmpty()
        val url = sanitizeDownloadUrl(try { Orbit.privateDownloadUrl(raw, s.orbitTokens(), appToken) } catch (_: Exception) { raw })
        if (url == "#" || !url.startsWith("http")) return result(false, ctx.getString(R.string.autoupdate_no_direct_apk_download_for_this))
        val name = apkFileName(app, version, raw)
        val f = Downloads.file(name) ?: return result(false, ctx.getString(R.string.autoupdate_invalid_file_name))
        val needsDownload = !f.exists() || f.length() == 0L
        // A file that is already here keeps the time it was really downloaded
        val downloadedAt = if (needsDownload) System.currentTimeMillis()
            else Store.data.value.downloadTargets[app.id]?.takeIf { it.expectedVersionName == version && it.variantKey == target.variantKey }?.downloadedAtMs ?: 0L
        val dlMeta = DownloadTargetMeta(app.id, version, target.releaseDate, target.variantKey, target.assetSize, downloadedAt)
        if (needsDownload) {
            Store.data.update { it.copy(downloadTargets = it.downloadTargets + (app.id to dlMeta)) }
            runCatching { Downloads.start(url, name) }.onFailure { return result(false, ctx.getString(R.string.autoupdate_download_could_not_start)) }
            Downloads.state.first { it[name]?.queued != true }
            val st = withTimeoutOrNull(20 * 60_000L) { Downloads.state.first { it[name]?.status != DlStatus.RUNNING } }?.get(name)?.status
            Downloads.forget(name)
            if (st != DlStatus.SUCCESSFUL || Downloads.status(name).status != DlStatus.SUCCESSFUL) return result(false, ctx.getString(R.string.autoupdate_download_failed_orion_retries_on_its))
        }
        // Never install something other than what is installed: a wrong or tampered file stops here
        val actual = withContext(Dispatchers.IO) { tracker.archivePackage(f) }
        if (actual == null) { Bundles.delete(f); return result(false, ctx.getString(R.string.autoupdate_the_downloaded_file_is_not_a)) }
        if (pkg.isNotEmpty() && actual != pkg) { Bundles.delete(f); return result(false, ctx.getString(R.string.autoupdate_the_download_is_a_different_app, actual)) }
        val now = System.currentTimeMillis()
        var recordedDownload = false
        var newInLibrary = false
        Store.data.update { cur ->
            val prev = cur.readyToInstall[app.id]
            val base = if (prev == name) {
                recordedDownload = false
                cur
            } else {
                recordedDownload = true
                newInLibrary = app.id !in cur.appLibrary
                prev?.let { Downloads.file(it)?.let(Bundles::delete) }
                cur.completeDownload(app.id, name, now)
            }
            base.copy(downloadTargets = base.downloadTargets + (app.id to dlMeta))
        }
        if (recordedDownload) {
            Store.settings.update { it.recordMonthlyDownload(app.id, newInLibrary, now) }
        }
        if (!s.autoInstall) { notifyReady(ctx, app, name); return null }

        val normPkg = normalizePackageName(actual)
        val preInfo = withContext(Dispatchers.IO) { tracker.freshPkgInfo(actual) }
        val dlSize = withContext(Dispatchers.IO) { tracker.singleApkSize(f) }
        val pending = PendingBuildInstall(
            packageName = normPkg,
            appId = app.id,
            expectedVersionName = version,
            targetReleaseDate = target.releaseDate,
            variantKey = target.variantKey,
            downloadedApkSize = dlSize,
            previousLastUpdateTime = if (preInfo.installed) preInfo.lastUpdateTime else 0L,
            startedAtMs = now,
            isSilent = true,
            downloadedAtMs = downloadedAt,
        )
        Store.data.update { it.withPendingBuildInstall(pending) }
        Store.data.save()

        val error = install(ctx, tracker, s, f, actual, app.name)
        if (error != null) {
            Store.data.update { it.copy(pendingBuildInstalls = it.pendingBuildInstalls - app.id) }
            notifyReady(ctx, app, name, error); return result(false, error)
        }
        val freshPkg = withContext(Dispatchers.IO) { tracker.freshPkgInfo(actual) }
        val instSrc = withContext(Dispatchers.IO) { tracker.installerOf(actual) }
        val committedAt = System.currentTimeMillis()
        val rec = reconcileInstalledBuild(
            appId = app.id,
            freshVersion = freshPkg.version,
            freshLastUpdateTime = freshPkg.lastUpdateTime,
            freshApkSize = freshPkg.baseApkSize,
            freshIsSplit = freshPkg.isSplit,
            installerPkg = instSrc,
            existing = s.installedBuilds[app.id],
            pendingForPackage = listOf(pending),
            now = committedAt,
            preferredAppId = app.id,
            fallbackOffered = version,
        )
        val ver = rec.build.versionName
        Store.settings.update {
            it.copy(
                installedVersions = it.installedVersions + (app.id to ver),
                lastRemoteVersions = it.lastRemoteVersions + (app.id to ver),
                installedBuilds = it.installedBuilds + (app.id to rec.build),
                packageOwners = it.packageOwners + (normPkg to app.id),
                installSources = it.installSources + (app.id to instSrc),
                resolvedPackageNames = it.resolvedPackageNames + (app.id to actual),
            )
        }
        Store.data.update {
            it.recordInstalled(app.id, ver, null, committedAt)
                .clearPendingForPackage(actual)
                .let { st -> st.copy(readyToInstall = st.readyToInstall - app.id) }
        }
        Bundles.delete(f)
        return result(true)
    }

    /** Null on success, else why it failed, worded for the user. Also used by the store for auto-updates it downloads itself. */
    suspend fun install(ctx: Context, tracker: AppTracker, s: Settings, f: File, pkg: String, name: String): String? {
        tracker.clash(f)?.let { return clashText(ctx, it.second, name).second }
        if (s.rootMode || s.useShizuku) return runCatching { tracker.installShizuku(f.name, s.updateLock, if (s.installOptions) s.installFlags else emptyList()) }.exceptionOrNull()?.let { installFailureText(ctx, it.message, name).second }
        if (s.useDhizuku) return runCatching { DhizukuBridge.install(ctx, f) }.exceptionOrNull()?.let { installFailureText(ctx, it.message, name).second }
        // Skip the 24-hour wait: the same shell-user install as the button, falling back to a session when adbd is unreachable
        if (s.directInstall && WirelessAdb.supported && runCatching { WirelessAdb.install(ctx, f) }.isSuccess) return null
        if (Build.VERSION.SDK_INT < 31) return ctx.getString(R.string.autoupdate_android_needs_you_to_confirm_installs, Build.VERSION.RELEASE)
        if (!tracker.canRequestInstalls()) return ctx.getString(R.string.autoupdate_allow_orion_to_install_apps_then)
        val (status, msg) = sessionInstall(ctx, f, pkg)
        return when (status) {
            PackageInstaller.STATUS_SUCCESS -> null
            PackageInstaller.STATUS_PENDING_USER_ACTION -> ctx.getString(R.string.autoupdate_android_asked_to_confirm_this_one)
            else -> installFailureText(ctx, msg, name).second
        }
    }

    private val sessions = ConcurrentHashMap<Int, CompletableDeferred<Pair<Int, String?>>>()

    /** PackageInstaller session that asks for no user action. Android allows it for apps Orion installed (Android 12+). */
    private suspend fun sessionInstall(ctx: Context, f: File, pkg: String): Pair<Int, String?> = withContext(Dispatchers.IO) {
        val parts = Bundles.parts(ctx, f).ifEmpty { listOf(f) }
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg); setSize(parts.sumOf { it.length() }); setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params); val done = CompletableDeferred<Pair<Int, String?>>(); sessions[id] = done
        try {
            pi.openSession(id).use { session ->
                parts.forEachIndexed { i, part ->
                    session.openWrite(if (i == 0) "base.apk" else "split$i.apk", 0, part.length()).use { out -> part.inputStream().use { it.copyTo(out) }; session.fsync(out) }
                }
                val i = Intent(ctx, InstallReceiver::class.java).setPackage(ctx.packageName)
                session.commit(PendingIntent.getBroadcast(ctx, id, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender)
            }
            withTimeoutOrNull(3 * 60_000L) { done.await() } ?: (PackageInstaller.STATUS_FAILURE to ctx.getString(R.string.autoupdate_android_did_not_answer_in_time))
        } catch (e: Exception) {
            runCatching { pi.abandonSession(id) }; PackageInstaller.STATUS_FAILURE to e.message
        } finally { sessions -= id }
    }

    /** Session results. A pending confirmation is abandoned: the file stays ready, and the user installs it with one tap from the notification. */
    fun onInstallResult(ctx: Context, i: Intent) {
        if (com.orion.store.platform.SessionInstall.onResult(ctx, i)) return
        val id = i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) runCatching { ctx.packageManager.packageInstaller.abandonSession(id) }
        sessions[id]?.complete(status to i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
    }

    private fun channel(ctx: Context) = NotificationManagerCompat.from(ctx).createNotificationChannel(
        NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName(ctx.getString(R.string.autoupdate_orion_updates)).build())

    /** Opens the app's page with the file ready, the same extras the store's own "ready" notification uses. */
    private fun notifyReady(ctx: Context, app: AppItem, file: String, error: String? = null) = runCatching {
        channel(ctx)
        val i = Intent(ctx, OrionActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra("appId", app.id).putExtra("fileName", file)
        NotificationManagerCompat.from(ctx).notify(app.id.hashCode(), NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(if (error == null) ctx.getString(R.string.autoupdate_update_ready, app.name) else ctx.getString(R.string.autoupdate_needs_you, app.name)).setContentText(error ?: ctx.getString(R.string.autoupdate_tap_to_install))
            .setStyle(NotificationCompat.BigTextStyle().bigText(error ?: ctx.getString(R.string.autoupdate_tap_to_install))).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(ctx, app.id.hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build())
    }

    private fun notifySummary(ctx: Context, log: List<AutoResult>) = runCatching {
        val ok = log.filter { it.ok }; if (ok.isEmpty()) return@runCatching
        channel(ctx)
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
        NotificationManagerCompat.from(ctx).notify(JOB_ID, NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(com.orion.store.R.drawable.ic_launcher_monochrome)
            .setContentTitle(if (ok.size == 1) ctx.getString(R.string.autoupdate_updated, ok[0].name) else ctx.getString(R.string.autoupdate_apps_updated, ok.size)).setContentText(ok.joinToString { it.name }).setAutoCancel(true)
            .apply { launch?.let { setContentIntent(PendingIntent.getActivity(ctx, JOB_ID, it, PendingIntent.FLAG_IMMUTABLE)) } }.build())
    }
}

class AutoUpdateJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    override fun onStartJob(p: JobParameters): Boolean {
        job = scope.launch { runCatching { AutoUpdate.run(applicationContext) }; jobFinished(p, false) }
        return true
    }
    // Stopped mid-pass (constraints lost, time limit): half-done downloads resume next pass, so ask to be retried
    override fun onStopJob(p: JobParameters): Boolean { job?.cancel(); runCatching { Store.settings.save(); Store.data.save() }; return true }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) = AutoUpdate.onInstallResult(ctx, i)
}
