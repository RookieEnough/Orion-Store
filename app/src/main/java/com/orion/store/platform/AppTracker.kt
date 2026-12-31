package com.orion.store.platform

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import com.orion.store.R
import com.orion.store.data.Clash
import com.orion.store.data.Net
import com.orion.store.data.extractedApkName
import com.orion.store.data.installArgs
import com.orion.store.data.isVersionCodeDowngrade
import com.orion.store.data.microGNeeded
import com.orion.store.data.missingMicroG
import com.orion.store.data.shQuote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import rikka.shizuku.Shizuku
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class NativeError(code: String) : Exception(code)
/** Whether an install that exited non-zero still landed: some ROMs finish installing and then print a dexopt external-profile
 *  warning with exit code 1. Only the package manager's before/after state is trusted, so a real failure stays a failure. */
internal fun installLanded(before: PkgInfo?, after: PkgInfo?): Boolean {
    if (before == null || after == null || !after.installed) return false
    if (!before.installed) return true
    return after.versionCode != before.versionCode || after.version != before.version ||
        after.lastUpdateTime != before.lastUpdateTime || after.baseApkSize != before.baseApkSize
}

data class PkgInfo(
    val installed: Boolean,
    val version: String = "",
    val versionCode: Long = 0,
    val lastUpdateTime: Long = 0L,
    val baseApkSize: Long = 0L,
    val isSplit: Boolean = false,
)
data class Installer(val packageName: String, val label: String, val isSystem: Boolean)
data class RiskyApp(val name: String, val packageName: String, val isSystem: Boolean, val permissions: List<String>)
data class SysApp(val packageName: String, val name: String, val isInstalled: Boolean, val isSystem: Boolean)
data class PermStatus(val storage: Boolean, val media: Boolean, val location: Boolean, val isLegacy: Boolean)
data class NetSecurity(
    val adbEnabled: Boolean, val adbWifiEnabled: Boolean, val hasProxy: Boolean, val isVpnActive: Boolean = false,
    val isCaptivePortal: Boolean = false, val isHiddenSsid: Boolean = false, val encryptionType: String = "UNKNOWN", val dnsServers: List<String> = emptyList(),
)

/** Bridges activity-result launches (installer, document picker) from non-UI code. Set by OrionActivity. */
object ResultHost {
    var launch: ((Intent, (Int, Intent?) -> Unit) -> Unit)? = null
    suspend fun run(i: Intent): Pair<Int, Intent?> = suspendCancellableCoroutine { c ->
        val l = launch ?: return@suspendCancellableCoroutine c.resume(Activity.RESULT_CANCELED to null)
        try { l(i) { code, data -> if (c.isActive) c.resume(code to data) } } catch (t: Throwable) {
            if (c.isActive) c.resume(Activity.RESULT_CANCELED to Intent().putExtra("host_err", t.javaClass.simpleName))
        }
    }
}

private const val APK_MIME = "application/vnd.android.package-archive"
private const val SHIZUKU_CODE = 7302
/** Intent.EXTRA_INSTALL_RESULT, which the SDK hides: the PackageManager code of a finished install. */
private const val EXTRA_INSTALL_RESULT = "android.intent.extra.INSTALL_RESULT"
private val DANGEROUS = setOf(
    "android.permission.CAMERA", "android.permission.RECORD_AUDIO", "android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.READ_CONTACTS", "android.permission.WRITE_CONTACTS", "android.permission.READ_SMS", "android.permission.SEND_SMS", "android.permission.RECEIVE_SMS",
    "android.permission.READ_CALL_LOG", "android.permission.WRITE_CALL_LOG", "android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE",
    "android.permission.MANAGE_EXTERNAL_STORAGE",
)

/** Native port of AppTrackerPlugin.java. Download engine lives in [Downloads]. */
class AppTracker(val ctx: Context) {
    private val pm = ctx.packageManager
    private val GRANTED = PackageManager.PERMISSION_GRANTED

    private fun PackageInfo.toPkgInfo(includeSize: Boolean): PkgInfo {
        val ai = applicationInfo
        // Deliberately NOT gated on ApplicationInfo.FLAG_INSTALLED: that would make detection stricter, and the bug being
        // fixed is detection coming up short. A package kept only for another profile (work profile, clone) can therefore
        // still read as installed; that is the rarer, opposite failure, and the candidate matcher keeps it scoped.
        val split = !ai?.splitSourceDirs.isNullOrEmpty()
        val size = if (includeSize && !split && !ai?.sourceDir.isNullOrEmpty()) runCatching { File(ai.sourceDir).length() }.getOrDefault(0L) else 0L
        return PkgInfo(true, versionName.orEmpty(), PackageInfoCompat.getLongVersionCode(this), lastUpdateTime, size, split)
    }

    fun appInfo(pkg: String): PkgInfo = try {
        pm.getPackageInfo(pkg, 0).toPkgInfo(includeSize = true)
    } catch (_: PackageManager.NameNotFoundException) { PkgInfo(false) }

    /** Orion tracks package names lower-cased, but Android compares them case-sensitively (`com.gitlab.mudlej.MjPdfReader`).
     *  Resolves the name the package manager actually knows for [pkg]; the sweep only runs when the exact name misses. */
    private fun installedNameOf(pkg: String): String {
        if (pkg.isEmpty()) return pkg
        if (runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess) return pkg
        val canonical = runCatching { pm.getInstalledPackages(0).firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }?.packageName }
            .getOrNull()
        return canonical?.takeIf { it.isNotEmpty() } ?: pkg
    }

    fun freshPkgInfo(pkg: String): PkgInfo = appInfo(installedNameOf(pkg))

    fun singleApkSize(f: File): Long {
        val lower = f.name.lowercase()
        val bundle = lower.endsWith(".apks") || lower.endsWith(".xapk") || lower.endsWith(".apkm") || lower.endsWith(".zip")
        return if (!bundle && f.exists()) f.length() else 0L
    }

    @Suppress("DEPRECATION")
    fun installerOf(pkg: String): String = runCatching {
        val name = installedNameOf(pkg)
        if (Build.VERSION.SDK_INT >= 30) pm.getInstallSourceInfo(name).installingPackageName else pm.getInstallerPackageName(name)
    }.getOrNull().orEmpty()

    fun labelOf(pkg: String): String = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)

    /** Big lookups read one package list instead of a getPackageInfo binder call (plus a NameNotFound exception) per candidate:
     *  a catalog sync probes about 12 package-name variants per app, which used to be ~12k IPCs on every boot. */
    fun appInfos(pkgs: Collection<String>): Map<String, PkgInfo> {
        if (pkgs.size <= 24) return pkgs.associateWith(::appInfo)
        val all = installedInfos() ?: return pkgs.associateWith(::appInfo)
        return pkgs.associateWith { all[it] ?: PkgInfo(false) }
    }

    /** Every installed package in one call. Some OEM builds throw on the full list (oversized binder reply): null, so callers fall back to per-package lookups.
     *  Keyed by the package manager's own name *and* by its lower-cased form: Orion compares names normalized, while Android
     *  keeps the original case (`com.gitlab.mudlej.MjPdfReader`), and a normalized lookup used to miss those packages. */
    fun installedInfos(): Map<String, PkgInfo>? = runCatching {
        val source = pm.getInstalledPackages(0)
        val map = HashMap<String, PkgInfo>(source.size * 2)
        source.forEach { pkg ->
            val info = pkg.toPkgInfo(includeSize = false)
            map[pkg.packageName] = info
            val normalized = com.orion.store.data.normalizePackageName(pkg.packageName)
            if (normalized.isNotEmpty() && normalized != pkg.packageName) map[normalized] = info
        }
        map
    }.getOrNull()

    fun installedPackages(): List<Pair<String, String>> =
        pm.getInstalledPackages(PackageManager.GET_META_DATA).map { (it.applicationInfo?.loadLabel(pm)?.toString() ?: it.packageName) to it.packageName }

    fun canRequestInstalls() = Build.VERSION.SDK_INT < 26 || pm.canRequestPackageInstalls()
    fun installSettingsIntent(): Intent =
        if (Build.VERSION.SDK_INT >= 26) Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${ctx.packageName}".toUri()) else Intent(Settings.ACTION_SECURITY_SETTINGS)

    fun permissionStatus(): PermStatus {
        fun has(p: String) = ctx.checkSelfPermission(p) == GRANTED
        val loc = has(Manifest.permission.ACCESS_FINE_LOCATION)
        return when {
            Build.VERSION.SDK_INT >= 33 -> PermStatus(Environment.isExternalStorageManager(), has(Manifest.permission.READ_MEDIA_IMAGES), loc, false)
            Build.VERSION.SDK_INT >= 30 -> PermStatus(Environment.isExternalStorageManager(), has(Manifest.permission.READ_EXTERNAL_STORAGE), loc, false)
            else -> has(Manifest.permission.WRITE_EXTERNAL_STORAGE).let { PermStatus(it, it, loc, true) }
        }
    }

    fun universalStorageIntent(): Intent? = if (Build.VERSION.SDK_INT >= 30)
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:${ctx.packageName}".toUri()).takeIf { it.resolveActivity(pm) != null }
            ?: Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION) else null

    fun resolve(fileName: String): File {
        val f = Downloads.file(fileName) ?: throw NativeError("INVALID_FILE_NAME")
        if (!f.exists()) throw NativeError("FILE_MISSING"); return f
    }

    fun isValidApk(f: File): Boolean = runCatching {
        if (f.length() < 100) return false
        val h = ByteArray(4); f.inputStream().use { if (it.read(h) != 4) return false }
        h[0] == 0x50.toByte() && h[1] == 0x4B.toByte() && h[2] == 3.toByte() && h[3] == 4.toByte() &&
            !pm.getPackageArchiveInfo(f.absolutePath, 0)?.packageName.isNullOrEmpty()
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun signers(pi: PackageInfo): Set<String> = if (Build.VERSION.SDK_INT >= 28)
        pi.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }.orEmpty().map { it.toCharsString() }.toSet()
    else pi.signatures.orEmpty().map { it.toCharsString() }.toSet()

    /** The APK's package and why Android will refuse it, or null when nothing on the phone (any profile, kept data, system image) has a different signer.
     *  Signer histories overlapping means a key rotation, which Android accepts. */
    @Suppress("DEPRECATION")
    fun clash(f: File): Pair<String, Clash>? = runCatching {
        val flag = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val apkFile = if (isValidApk(f)) f else Bundles.parts(ctx, f).firstOrNull() ?: return null
        val apk = pm.getPackageArchiveInfo(apkFile.absolutePath, flag) ?: return null
        val cur = runCatching { pm.getPackageInfo(apk.packageName, flag or PackageManager.MATCH_UNINSTALLED_PACKAGES) }.getOrNull() ?: return null
        val a = signers(apk); val b = signers(cur)
        if (a.isEmpty() || b.isEmpty() || a.any { it in b }) return null
        val ai = cur.applicationInfo
        apk.packageName to when { ai != null && isSys(ai) -> Clash.SYSTEM; ai != null && ai.flags and ApplicationInfo.FLAG_INSTALLED == 0 -> Clash.HIDDEN; else -> Clash.INSTALLED }
    }.getOrNull()

    fun archivePackage(f: File): String? = (if (isValidApk(f)) f else Bundles.parts(ctx, f).firstOrNull())?.let { runCatching { pm.getPackageArchiveInfo(it.absolutePath, 0)?.packageName }.getOrNull() }

    /** The MicroG package [f] needs and the phone lacks, or null. See [missingMicroG]. */
    fun missingMicroG(f: File): String? = runCatching {
        val apkFile = if (isValidApk(f)) f else Bundles.parts(ctx, f).firstOrNull() ?: return null
        val apk = pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_PERMISSIONS) ?: return null
        val cur = runCatching { pm.getPackageInfo(apk.packageName, PackageManager.GET_PERMISSIONS) }.getOrNull()
        fun needs(pi: PackageInfo?) = microGNeeded(pi?.requestedPermissions.orEmpty().filterNotNull())
        missingMicroG(apk.packageName, needs(apk), needs(cur)) { appInfo(it).installed }
    }.getOrNull()

    /** Returns `(packageName, archiveVersionCode to installedVersionCode)` when [f] has a lower versionCode than the installed package. */
    fun downgradeOf(f: File): Pair<String, Pair<Long, Long>>? = runCatching {
        val apkFile = if (isValidApk(f)) f else Bundles.parts(ctx, f).firstOrNull() ?: return null
        val apk = pm.getPackageArchiveInfo(apkFile.absolutePath, 0) ?: return null
        val cur = runCatching { pm.getPackageInfo(apk.packageName, 0) }.getOrNull() ?: return null
        val ac = PackageInfoCompat.getLongVersionCode(apk); val ic = PackageInfoCompat.getLongVersionCode(cur)
        if (isVersionCodeDowngrade(ac, ic)) apk.packageName to (ac to ic) else null
    }.getOrNull()

    private fun isSys(ai: ApplicationInfo) = ai.flags and ApplicationInfo.FLAG_SYSTEM != 0

    suspend fun install(fileName: String, pref: String, pkg: String) {
        if (pkg.contains("shizuku", true) && (root || shizukuRunning())) { installShizuku(fileName, false); return }
        val f = Downloads.file(fileName) ?: throw NativeError("INVALID_FILE_NAME")
        repeat(5) { if (!f.exists() || f.length() == 0L) delay(200) }
        if (!f.exists()) throw NativeError("FILE_MISSING")
        val parts = withContext(Dispatchers.IO) { Bundles.parts(ctx, f) }
        if (parts.isEmpty()) { f.delete(); throw NativeError("CORRUPT_APK") }
        if (parts.size > 1 || parts[0] != f) {
            val (status, msg) = SessionInstall.commit(ctx, parts, archivePackage(parts[0]), ask = true)
            if (status != android.content.pm.PackageInstaller.STATUS_SUCCESS) throw NativeError(msg ?: "INSTALL_FAILED")
            return
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        val base = Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_MIME).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putExtra(Intent.EXTRA_RETURN_RESULT, true)
        val handlers = pm.queryIntentActivities(base, PackageManager.MATCH_DEFAULT_ONLY).map { it.activityInfo }.filter { it.packageName != ctx.packageName }
        if (handlers.isEmpty()) throw NativeError("NO_INSTALLER")
        val pick = when (pref) {
            "chooser" -> null
            "package" -> handlers.firstOrNull { it.packageName == pkg }
            else -> handlers.firstOrNull { isSys(it.applicationInfo) && "packageinstaller" in it.packageName }
                ?: handlers.firstOrNull { "packageinstaller" in it.packageName } ?: handlers.firstOrNull { isSys(it.applicationInfo) }
        }
        // Orion is an installer too now: never offer itself for the store's own installs
        val intent = pick?.let { Intent(base).setPackage(it.packageName) } ?: Intent.createChooser(base, ctx.getString(R.string.apptracker_install_app))
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(android.content.ComponentName(ctx, com.orion.store.ui.ApkInstallActivity::class.java)))
        val t0 = android.os.SystemClock.elapsedRealtime()
        val (code, data) = ResultHost.run(intent)
        val elapsed = android.os.SystemClock.elapsedRealtime() - t0
        val launched = data?.hasExtra("host_err") != true
        if (code == Activity.RESULT_OK) return
        // Blocked by Play Protect: the session below would only show the same prompt again and be blocked again (#398)
        com.orion.store.data.verifierBlock(data?.getIntExtra(EXTRA_INSTALL_RESULT, 0) ?: 0)?.let { throw NativeError(it) }
        // Android 8 / OEM installers (e.g. EMUI) sometimes reject ACTION_VIEW for FileProvider APKs; fall back to a PackageInstaller session
        if (!launched || code != Activity.RESULT_CANCELED || elapsed < 350L) {
            val (status, msg) = SessionInstall.commit(ctx, parts, archivePackage(parts[0]), ask = true)
            if (status == android.content.pm.PackageInstaller.STATUS_SUCCESS || status == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) return
            throw NativeError(msg ?: "INSTALL_FAILED")
        }
        throw NativeError("INSTALL_CANCELED")
    }

    @Suppress("DEPRECATION")
    fun installers(): List<Installer> = listOf(Intent.ACTION_VIEW, Intent.ACTION_INSTALL_PACKAGE)
        .flatMap { a -> listOf("content://orion/a.apk", "file:///a.apk").map { Intent(a).setDataAndType(it.toUri(), APK_MIME) } }
        .flatMap { pm.queryIntentActivities(it, 0) }.map { it.activityInfo }.distinctBy { it.packageName }.filter { it.packageName != ctx.packageName }
        .map { Installer(it.packageName, it.loadLabel(pm).toString(), isSys(it.applicationInfo)) }
        .let { found ->
            val extra = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList()).mapNotNull { ai ->
                val label = ai.loadLabel(pm).toString()
                if (ai.packageName == ctx.packageName || found.any { it.packageName == ai.packageName }) null
                else if (ai.packageName.contains("shizuku", true) || label.contains("shizuku", true)) Installer(ai.packageName, label, isSys(ai)) else null
            }
            found + extra
        }
        .sortedWith(compareBy({ !it.isSystem }, { it.label.lowercase() }, { it.packageName }))

    fun icon(pkg: String): Bitmap? = runCatching { pm.getApplicationIcon(pkg).toBitmap(144, 144) }.getOrNull()

    // Elevated shell: root when Root mode is on, otherwise Shizuku. Every privileged tool goes through [sh], so both work everywhere.
    @Volatile var root = false
    fun shizukuRunning() = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    fun elevatedReady() = root || runCatching { Shizuku.pingBinder() && Shizuku.checkSelfPermission() == GRANTED }.getOrDefault(false)

    /** Asks the root manager for `su` (Magisk, KernelSU and APatch show their grant prompt here). */
    suspend fun requestRoot(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0 && "uid=0" in p.inputStream.bufferedReader().readText()
        }.getOrDefault(false)
    }

    fun shizukuInstalled(): Boolean =
        appInfo("moe.shizuku.privileged.api").installed ||
            appInfo("moe.shizuku.privileged.api.sui").installed ||
            runCatching {
                pm.getInstalledApplications(0).any { it.packageName != ctx.packageName && "shizuku" in it.packageName.lowercase() }
            }.getOrDefault(false)

    suspend fun requestElevated() {
        if (root) return
        try {
            if (!Shizuku.pingBinder()) {
                if (!shizukuInstalled()) throw NativeError(ctx.getString(R.string.apptracker_shizuku_not_installed))
                throw NativeError(ctx.getString(R.string.apptracker_shizuku_is_not_running_start_shizuku))
            }
            if (Shizuku.checkSelfPermission() == GRANTED) return
            val ok = suspendCancellableCoroutine { c ->
                val l = object : Shizuku.OnRequestPermissionResultListener {
                    override fun onRequestPermissionResult(code: Int, result: Int) {
                        if (code != SHIZUKU_CODE) return
                        Shizuku.removeRequestPermissionResultListener(this); if (c.isActive) c.resume(result == GRANTED)
                    }
                }
                Shizuku.addRequestPermissionResultListener(l); Shizuku.requestPermission(SHIZUKU_CODE)
                c.invokeOnCancellation { Shizuku.removeRequestPermissionResultListener(l) }
            }
            if (!ok) throw NativeError(ctx.getString(R.string.apptracker_user_denied_shizuku_permission))
        } catch (e: NativeError) { throw e } catch (e: Throwable) { throw NativeError(ctx.getString(R.string.apptracker_shizuku_error_check_manifest_provider, e.message)) }
    }

    private fun sh(cmd: String): Process = if (root) Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)) else Shizuku::class.java
        .getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        .apply { isAccessible = true }.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process

    private fun Process.err() = errorStream.bufferedReader().readText()

    /** Runs one shell command through the elevated shell (root or Shizuku) and returns its output; throws on a non-zero exit. */
    suspend fun runPrivileged(cmd: String): String = withContext(Dispatchers.IO) {
        requireShizuku()
        val p = sh(cmd); val out = p.inputStream.bufferedReader().readText(); val code = p.waitFor()
        if (code != 0) throw NativeError("${out.trim()} ${p.err()}".trim().ifEmpty { ctx.getString(R.string.apptracker_command_failed_code, code) })
        out
    }

    private fun requireShizuku() {
        if (root) return
        if (!shizukuRunning()) throw NativeError(ctx.getString(R.string.apptracker_shizuku_not_running))
        if (Shizuku.checkSelfPermission() != GRANTED) throw NativeError(ctx.getString(R.string.apptracker_shizuku_permission_missing))
    }

    private fun streamDropped(msg: String?) = msg != null && (msg.contains("stream closed", true) || msg.contains("broken pipe", true))

    /** Streams the APK into `pm install`. Root also records Orion as the installer, so Android's "App details in store" and update ownership point here. */
    suspend fun installShizuku(fileName: String, lock: Boolean = false, opts: Collection<String> = emptyList()) = withContext(Dispatchers.IO) {
        val raw = resolve(fileName)
        val parts = Bundles.parts(ctx, raw)
        if (parts.isEmpty()) throw NativeError("CORRUPT_APK")
        // Snapshot before installing: a non-zero exit that follows a real install (a ROM's post-install dexopt profile warning)
        // is only trusted when the package on the phone actually changed.
        val probePkg = runCatching { archivePackage(raw) }.getOrNull()?.takeIf { it.isNotBlank() }
        val before = probePkg?.let { runCatching { freshPkgInfo(it) }.getOrNull() }
        suspend fun landed(): Boolean {
            if (probePkg == null) return false
            repeat(3) {
                val after = runCatching { freshPkgInfo(probePkg) }.getOrNull()
                if (installLanded(before, after)) return true
                delay(200)
            }
            return false
        }
        // A process the background updater started gets Shizuku's binder a moment after launch
        if (!root) for (i in 0 until 30) { if (shizukuRunning()) break; delay(100) }
        requireShizuku()
        val owner = if (root) com.orion.store.data.ownerArgs(ctx.packageName, lock, Build.VERSION.SDK_INT) else ""
        var args = installArgs(opts, Build.VERSION.SDK_INT, owner)
        if (parts.size > 1) {
            try { installMany(parts, args) } catch (e: Exception) {
                if (!streamDropped(e.message)) { if (landed()) return@withContext; throw e }
                val (status, msg) = SessionInstall.commit(ctx, parts, null, true)
                if (status != android.content.pm.PackageInstaller.STATUS_SUCCESS && status != android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION && !landed())
                    throw NativeError(msg ?: e.message ?: "Stream closed")
            }
            return@withContext
        }
        val f = parts[0]
        fun attempt(flags: String): Pair<Int, String> {
            val p = sh("pm install -r$flags -S ${f.length()}")
            try {
                p.outputStream.use { o -> f.inputStream().use { it.copyTo(o) } }
            } catch (e: java.io.IOException) {
                runCatching { p.destroy() }
                return -1 to (e.message ?: "Stream closed")
            }
            // pm prints "Failure [INSTALL_FAILED_...]" on stdout, the part that says why
            val out = p.inputStream.bufferedReader().readText(); val code = p.waitFor()
            return (if (code == 0 && "Failure" in out) 1 else code) to "${out.trim()} ${p.err()}".trim()
        }
        var (code, err) = attempt(args)
        // Some ROMs ship a pm without --update-ownership or --user current: strip unsupported flags cleanly rather than failing
        while (code != 0) {
            args = com.orion.store.data.withoutRejectedSwitch(args, err) ?: break
            attempt(args).let { code = it.first; err = it.second }
        }
        // Shizuku's stdin pipe closes on large APKs. One retry, then the system session, which does not use that pipe.
        if (code != 0 && streamDropped(err)) attempt(args).let { code = it.first; err = it.second }
        if (code != 0 && streamDropped(err)) {
            val (status, msg) = SessionInstall.commit(ctx, listOf(f), null, true)
            if (status == android.content.pm.PackageInstaller.STATUS_SUCCESS || status == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) return@withContext
            if (landed()) return@withContext
            throw NativeError(msg ?: ctx.getString(R.string.apptracker_install_failed_code, code, err))
        }
        if (code != 0) {
            // Some ROMs install the APK, print a dexopt external-profile warning and exit 1 anyway: success is what the
            // package manager reports, not the exit code alone.
            if (landed()) return@withContext
            throw NativeError(ctx.getString(R.string.apptracker_install_failed_code, code, err))
        }
    }

    /** Split bundles: pm install-create, then one stdin write per APK, then commit. */
    private fun installMany(files: List<File>, args: String) {
        val created = sh("pm install-create -r$args -S ${files.sumOf { it.length() }}")
        val cout = created.inputStream.bufferedReader().readText(); val ccode = created.waitFor()
        val id = Regex("\\[(\\d+)]").find(cout)?.groupValues?.get(1)
        if (ccode != 0 || id == null) {
            val err = "${cout.trim()} ${created.err()}".trim()
            com.orion.store.data.withoutRejectedSwitch(args, err)?.let { return installMany(files, it) }
            throw NativeError(err.ifEmpty { "INSTALL_FAILED" })
        }
        try {
            files.forEachIndexed { i, f ->
                val p = sh("pm install-write -S ${f.length()} $id ${if (i == 0) "base.apk" else "split$i.apk"} -")
                p.outputStream.use { o -> f.inputStream().use { it.copyTo(o) } }
                val out = p.inputStream.bufferedReader().readText(); val code = p.waitFor()
                if (code != 0 || "Failure" in out) throw NativeError(out.trim().ifEmpty { "INSTALL_FAILED" })
            }
            val p = sh("pm install-commit $id")
            val out = p.inputStream.bufferedReader().readText(); val code = p.waitFor()
            if (code != 0 || "Failure" in out) throw NativeError(out.trim().ifEmpty { "INSTALL_FAILED" })
        } catch (e: Exception) {
            runCatching { sh("pm install-abandon $id").waitFor() }
            throw e
        }
    }

    /** Root: reinstalls an app's own APKs with Orion as installer. Same signature and version, so data stays; Orion then owns its updates. */
    suspend fun adopt(pkg: String) = withContext(Dispatchers.IO) {
        val dir = File(pm.getApplicationInfo(pkg, 0).sourceDir).parent ?: throw NativeError(ctx.getString(R.string.apptracker_no_apk_path))
        val p = sh("pm install -r -i ${ctx.packageName} ${shQuote(dir)}/*.apk")
        val code = p.waitFor(); if (code != 0) throw NativeError(ctx.getString(R.string.apptracker_adopt_failed_code, code, p.err()))
    }

    /** Root or Shizuku: user apps Orion did not install, as package to installer label. */
    @Suppress("DEPRECATION")
    fun foreignInstalls(pkgs: Collection<String>): Map<String, String> = pkgs.mapNotNull { p ->
        runCatching {
            if (isSys(pm.getApplicationInfo(p, 0))) return@runCatching null
            val by = if (Build.VERSION.SDK_INT >= 30) pm.getInstallSourceInfo(p).installingPackageName else pm.getInstallerPackageName(p)
            if (by == ctx.packageName) null else p to (by?.let { runCatching { pm.getApplicationLabel(pm.getApplicationInfo(it, 0)).toString() }.getOrDefault(it) } ?: ctx.getString(R.string.apptracker_sideloaded))
        }.getOrNull()
    }.toMap()

    /**
     * Clears one app's caches through the elevated shell. Cache and code-cache only: an app's data
     * directory is never touched, so nothing the user saved can be lost. Returns roughly what was freed.
     */
    suspend fun clearAppCache(pkg: String): Long = withContext(Dispatchers.IO) {
        if (!pkg.matches(Regex("[A-Za-z0-9_.]+"))) throw NativeError(ctx.getString(R.string.apptracker_invalid_package_name))
        requireShizuku()
        val before = runCatching { runPrivileged("du -sk /data/data/$pkg/cache 2>/dev/null | cut -f1").trim().toLongOrNull() }.getOrNull() ?: 0L
        runPrivileged("rm -rf /data/data/$pkg/cache/* /data/data/$pkg/code_cache/* 2>/dev/null || true")
        before * 1024L
    }

    /** Frees cache across every app at once: Android trims until the requested space is free. */
    suspend fun trimCaches() = withContext(Dispatchers.IO) {
        requireShizuku(); val p = sh("pm trim-caches 1024G"); if (p.waitFor() != 0) throw NativeError(ctx.getString(R.string.apptracker_trim_failed, p.err()))
    }

    /** Every installed package with its info. One list call can fail on OEM builds with many apps (oversized binder reply),
     *  so that falls back to the light app list plus one lookup per package. */
    @Suppress("DEPRECATION")
    private fun packages(flags: Int): List<PackageInfo> = runCatching { pm.getInstalledPackages(flags) }.getOrNull()?.takeIf { it.isNotEmpty() }
        ?: pm.getInstalledApplications(flags and PackageManager.MATCH_UNINSTALLED_PACKAGES).mapNotNull { runCatching { pm.getPackageInfo(it.packageName, flags) }.getOrNull() }

    /** Every installed app with its granted dangerous permissions (empty when none): Perms shows the flagged ones, Surgeon all of them. */
    suspend fun riskyApps(): List<RiskyApp> = withContext(Dispatchers.IO) {
        packages(PackageManager.GET_PERMISSIONS).mapNotNull { pi ->
            val ai = pi.applicationInfo ?: return@mapNotNull null
            val req = pi.requestedPermissions.orEmpty(); val fl = pi.requestedPermissionsFlags ?: IntArray(0)
            val perms = req.indices.filter { it < fl.size && fl[it] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0 && req[it] in DANGEROUS }.map { req[it] }
            RiskyApp(runCatching { ai.loadLabel(pm).toString() }.getOrDefault(pi.packageName), pi.packageName, isSys(ai), perms)
        }
    }

    /** Every app on the phone, removed-for-this-user or disabled ones included, for Debloat. */
    @Suppress("DEPRECATION")
    suspend fun systemApps(): List<SysApp> = withContext(Dispatchers.IO) {
        pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
            .filter { !it.packageName.isNullOrBlank() && it.packageName != ctx.packageName }
            .map { ai ->
                val active = (ai.flags and ApplicationInfo.FLAG_INSTALLED != 0) && ai.enabled
                SysApp(ai.packageName, runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(ai.packageName),
                    active, ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
            }
    }

    /** Removes or restores a system/user package. Falls back to `pm disable-user --user 0` when non-root Shizuku is blocked from user uninstalls. Returns true if uninstalled/restored, false if disabled instead. */
    suspend fun toggleSystemApp(pkg: String, enable: Boolean): Boolean = withContext(Dispatchers.IO) {
        val cleanPkg = validateDebloatPackage(pkg)
            ?: throw NativeError(ctx.getString(R.string.apptracker_missing_package_name))
        requireShizuku()
        fun runCmd(cmd: String): Pair<Int, String> {
            val p = sh(cmd)
            val out = p.inputStream.bufferedReader().readText()
            val err = p.err()
            val exit = p.waitFor()
            return exit to "${out.trim()} $err".trim()
        }
        fun failed(exit: Int, msg: String) = exit != 0 || "Failure" in msg || "Exception" in msg
        if (!enable) {
            val (exit, msg) = runCmd("pm uninstall -k --user 0 $cleanPkg")
            if (!failed(exit, msg)) return@withContext true
            val low = msg.lowercase()
            if (!root && ("only root" in low || "delete_failed" in low || "securityexception" in low || "not allowed" in low || exit != 0)) {
                val (dExit, dMsg) = runCmd("pm disable-user --user 0 $cleanPkg")
                if (!failed(dExit, dMsg)) return@withContext false
            }
            throw NativeError(ctx.getString(R.string.apptracker_operation_failed_code, exit, msg.trim()))
        } else {
            val existing = runCatching { pm.getApplicationInfo(cleanPkg, PackageManager.MATCH_UNINSTALLED_PACKAGES) }.getOrNull()
            val isPresent = existing != null && (existing.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            if (!isPresent) {
                var (exit, msg) = runCmd("cmd package install-existing --user 0 $cleanPkg")
                if (failed(exit, msg)) runCmd("cmd package install-existing $cleanPkg").let { exit = it.first; msg = it.second }
                if (failed(exit, msg)) throw NativeError(formatRestoreError(ctx, cleanPkg, root, exit, msg))
            }
            val enabledNow = runCatching { pm.getApplicationInfo(cleanPkg, 0).enabled }.getOrDefault(false)
            if (!enabledNow) {
                var last = 0 to ""
                for (cmd in debloatEnableCommands(cleanPkg)) {
                    val res = runCmd(cmd)
                    last = res
                    if (!failed(res.first, res.second)) return@withContext true
                    val nowEnabled = runCatching { pm.getApplicationInfo(cleanPkg, 0).enabled }.getOrDefault(false)
                    if (nowEnabled) return@withContext true
                }
                throw NativeError(formatRestoreError(ctx, cleanPkg, root, last.first, last.second))
            }
            true
        }
    }

    companion object {
        internal fun validateDebloatPackage(pkg: String?): String? {
            val clean = pkg?.trim().orEmpty()
            if (clean.isEmpty() || clean.equals("null", ignoreCase = true) || '.' !in clean || !clean.matches(Regex("[A-Za-z0-9_.]+"))) {
                return null
            }
            return clean
        }

        internal fun debloatEnableCommands(pkg: String): List<String> = listOf(
            "pm enable --user 0 $pkg",
            "pm default-state --user 0 $pkg",
            "pm enable $pkg",
            "cmd package install-existing --user 0 $pkg",
        )

        internal fun formatRestoreError(ctx: Context, pkg: String, root: Boolean, exit: Int, msg: String): String {
            val low = msg.lowercase()
            if (!root && ("securityexception" in low || "cannot change component state" in low)) {
                return ctx.getString(R.string.apptracker_restore_blocked_shizuku, pkg)
            }
            return ctx.getString(R.string.apptracker_operation_failed_code, exit, msg.trim())
        }
    }

    suspend fun revokePermission(pkg: String, perm: String) = withContext(Dispatchers.IO) {
        requireShizuku(); if (sh("pm revoke ${shQuote(pkg)} ${shQuote(perm)}").waitFor() != 0) throw NativeError(ctx.getString(R.string.apptracker_revoke_failed_app_might_crash_or))
    }

    @Suppress("DEPRECATION")
    suspend fun extractApk(pkg: String): String = withContext(Dispatchers.IO) {
        try {
            val pi = pm.getPackageInfo(pkg, 0); val ai = pi.applicationInfo!!
            val name = extractedApkName(pm.getApplicationLabel(ai).toString(), pi.versionName)
            val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val dest = File(pub, name)
            if (elevatedReady() && runCatching { sh("cp ${shQuote(ai.sourceDir)} ${shQuote(dest.absolutePath)}").waitFor() == 0 }.getOrDefault(false)) return@withContext dest.absolutePath
            // Note: falls back to app-private Downloads when public storage is not writable (scoped storage), path stays readable for hashing
            val out = runCatching { File(ai.sourceDir).copyTo(dest, true) }.getOrElse { File(ai.sourceDir).copyTo(File(Downloads.dir(), name), true) }
            out.absolutePath
        } catch (e: Exception) { throw NativeError(ctx.getString(R.string.apptracker_extraction_failed, e.message)) }
    }

    fun hash(path: String): String {
        val f = File(path); if (!f.exists()) throw NativeError(ctx.getString(R.string.apptracker_file_not_found))
        return hashOrNull(f) ?: throw NativeError(ctx.getString(R.string.apptracker_hash_failed))
    }

    private fun hashOrNull(f: File): String? = runCatching {
        val d = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(8192)
        f.inputStream().use { s -> while (true) { val n = s.read(buf); if (n < 0) break; d.update(buf, 0, n) } }
        d.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /** Returns (httpStatus, body), mirrors uploadVirusTotalFile including the 32 MB upload_url hop. */
    suspend fun vtUpload(path: String, apiKey: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        if (path.isEmpty() || apiKey.isEmpty()) throw NativeError(ctx.getString(R.string.apptracker_missing_args))
        val f = File(path).canonicalFile; if (!f.exists() || !f.canRead()) throw NativeError("FILE_MISSING")
        var uploadUrl = "https://www.virustotal.com/api/v3/files"
        if (f.length() >= 32L * 1024 * 1024) {
            val c = Net.client.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
            try {
                c.newCall(Request.Builder().url("https://www.virustotal.com/api/v3/files/upload_url").header("x-apikey", apiKey).header("Accept", "application/json").build()).execute().use { r ->
                    val b = r.body.string()
                    if (!r.isSuccessful) return@withContext r.code to b.ifEmpty { ctx.getString(R.string.apptracker_failed_to_retrieve_upload_url) }
                    uploadUrl = com.orion.store.data.json.parseToJsonElement(b).jsonObject["data"]!!.jsonPrimitive.content
                }
            } catch (e: Exception) { throw NativeError(ctx.getString(R.string.apptracker_failed_to_obtain_virustotal_upload_url, e.message)) }
        }
        val c = Net.client.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(0, TimeUnit.MILLISECONDS).build()
        val body = MultipartBody.Builder("----orionvt" + System.currentTimeMillis()).setType(MultipartBody.FORM)
            .addFormDataPart("file", f.name, f.asRequestBody(APK_MIME.toMediaType())).build()
        try {
            c.newCall(Request.Builder().url(uploadUrl).post(body).header("x-apikey", apiKey).header("Accept", "application/json").build()).execute().use { it.code to it.body.string() }
        } catch (e: Exception) { throw NativeError(e.message ?: ctx.getString(R.string.apptracker_upload_failed)) }
    }

    /** Walks shared storage hashing files over 1 KB, emitting batches of 50 (scanResultBatch / scanComplete). */
    @Suppress("DEPRECATION")
    suspend fun scanDirectory(onBatch: suspend (List<Pair<String, String>>) -> Unit) = withContext(Dispatchers.IO) {
        val batch = ArrayList<Pair<String, String>>()
        suspend fun walk(dir: File, depth: Int) {
            if (depth > 15) return
            for (f in dir.listFiles() ?: return) {
                if (f.isDirectory) { if (!f.name.startsWith(".") && f.name != "Android" && f.name != "data") walk(f, depth + 1) }
                else if (f.isFile && f.length() > 1000) hashOrNull(f)?.let { batch += f.absolutePath to it; if (batch.size >= 50) { onBatch(batch.toList()); batch.clear() } }
            }
        }
        walk(Environment.getExternalStorageDirectory(), 0); if (batch.isNotEmpty()) onBatch(batch.toList())
    }

    @Suppress("DEPRECATION")
    fun networkSecurity(): NetSecurity {
        val cr = ctx.contentResolver
        val adb = Settings.Global.getInt(cr, Settings.Global.ADB_ENABLED, 0) == 1
        val adbWifi = Settings.Global.getInt(cr, "adb_wifi_enabled", 0) == 1
        val proxy = !System.getProperty("http.proxyHost").isNullOrEmpty() && !System.getProperty("http.proxyPort").isNullOrEmpty()
        val base = NetSecurity(adb, adbWifi, proxy)
        val cm = ctx.getSystemService(ConnectivityManager::class.java); val n = cm.activeNetwork ?: return base
        val caps = cm.getNetworkCapabilities(n) ?: return base
        var r = base.copy(isVpnActive = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN), isCaptivePortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL))
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            val wm = ctx.applicationContext.getSystemService(WifiManager::class.java)
            val wi = (if (Build.VERSION.SDK_INT >= 29) caps.transportInfo as? WifiInfo else null) ?: wm?.connectionInfo
            if (wi != null) r = r.copy(isHiddenSsid = wi.hiddenSSID, encryptionType = encryption(wm, wi))
        }
        cm.getLinkProperties(n)?.let { lp -> r = r.copy(dnsServers = lp.dnsServers.mapNotNull { it.hostAddress }) }
        return r
    }

    @Suppress("DEPRECATION")
    private fun encryption(wm: WifiManager?, wi: WifiInfo): String = runCatching {
        if (Build.VERSION.SDK_INT >= 31) when (wi.currentSecurityType) {
            WifiInfo.SECURITY_TYPE_SAE -> "WPA3"; WifiInfo.SECURITY_TYPE_OWE -> "OWE"
            WifiInfo.SECURITY_TYPE_EAP, WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE -> "WPA2-EAP"
            WifiInfo.SECURITY_TYPE_PSK -> "WPA2"; WifiInfo.SECURITY_TYPE_WEP -> "WEP"; WifiInfo.SECURITY_TYPE_OPEN -> "OPEN"; else -> "UNKNOWN"
        } else wm?.scanResults?.firstOrNull { it.BSSID == wi.bssid }?.capabilities?.let {
            when { "WPA3" in it -> "WPA3"; "WPA2" in it -> "WPA2"; "WPA" in it -> "WPA"; "WEP" in it -> "WEP"; else -> "OPEN" }
        } ?: "UNKNOWN"
    }.getOrDefault("UNKNOWN")

    fun deleteFile(name: String) { val f = Downloads.file(name) ?: throw NativeError("INVALID_FILE_NAME"); Downloads.io { Bundles.delete(f) } }

    /** Puts a downloaded file into the public Downloads folder. With [keep] Orion's own copy stays, for a file still waiting to be installed. */
    @Suppress("DEPRECATION")
    suspend fun exportFile(name: String, keep: Boolean = false): String = withContext(Dispatchers.IO) {
        val src = Downloads.file(name) ?: throw NativeError("INVALID_FILE_NAME")
        if (!src.exists()) throw NativeError(ctx.getString(R.string.apptracker_file_not_found))
        try {
            val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
            val dot = name.lastIndexOf('.'); val stem = if (dot > 0) name.take(dot) else name; val ext = if (dot > 0) name.substring(dot) else ""
            var dest = File(pub, name); var i = 1
            while (dest.exists()) dest = File(pub, "${stem}_${i++}$ext")
            src.copyTo(dest)
            if (dest.length() != src.length()) throw NativeError(ctx.getString(R.string.apptracker_verification_failed))
            if (!keep) src.delete()
            dest.absolutePath
        } catch (e: NativeError) { throw e } catch (e: Exception) { throw NativeError(ctx.getString(R.string.apptracker_export_failed, e.message)) }
    }

    suspend fun saveFile(content: String, fileName: String) {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, fileName)
        val (code, data) = ResultHost.run(i)
        val uri: Uri = data?.data?.takeIf { code == Activity.RESULT_OK } ?: throw NativeError(ctx.getString(R.string.apptracker_cancelled))
        withContext(Dispatchers.IO) { (ctx.contentResolver.openOutputStream(uri) ?: throw NativeError(ctx.getString(R.string.apptracker_stream_error))).use { it.write(content.toByteArray()) } }
    }

    fun setHighRefreshRate(a: Activity, enable: Boolean) {
        val w = a.window; val p = w.attributes
        @Suppress("DEPRECATION") val d = (if (Build.VERSION.SDK_INT >= 30) a.display else null) ?: a.windowManager.defaultDisplay
        // A mode id is a hard request (OEM skins often ignore the rate hint); stay on the current resolution, take its fastest rate.
        val cur = d?.mode
        val best = if (enable && d != null && cur != null) d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }.maxByOrNull { it.refreshRate } else null
        p.preferredDisplayModeId = best?.modeId ?: 0
        p.preferredRefreshRate = best?.refreshRate ?: 0f
        w.attributes = p
    }

    fun share(title: String, text: String, url: String) = ctx.startActivity(
        Intent.createChooser(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "$text $url").setType("text/plain"), title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    fun launch(pkg: String) = ctx.startActivity((pm.getLaunchIntentForPackage(pkg) ?: pm.getLeanbackLaunchIntentForPackage(pkg) ?: throw NativeError(ctx.getString(R.string.apptracker_app_not_found))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    fun uninstall(pkg: String) = ctx.startActivity(Intent(Intent.ACTION_DELETE, "package:$pkg".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    /** Android's own uninstall prompt, returning once the user answered it. */
    suspend fun uninstallPrompt(pkg: String) {
        val i = Intent(Intent.ACTION_DELETE, "package:$pkg".toUri()).putExtra(Intent.EXTRA_RETURN_RESULT, true)
        if (ResultHost.launch == null) uninstall(pkg) else ResultHost.run(i)
    }

    /** Root or Shizuku: removes the app without a system prompt (Orion asks first). */
    suspend fun uninstallSilent(pkg: String) = withContext(Dispatchers.IO) {
        if (!pkg.matches(Regex("[A-Za-z0-9_.]+"))) throw NativeError(ctx.getString(R.string.apptracker_invalid_package_name))
        requireShizuku()
        val p = sh("pm uninstall $pkg"); val out = p.inputStream.bufferedReader().readText(); val code = p.waitFor()
        if (code != 0 || "Success" !in out) throw NativeError(ctx.getString(R.string.apptracker_uninstall_failed, "${out.trim()} ${p.err()}".trim()))
    }
    /** Turns on the launcher alias for icon [id] (see APP_ICONS) before turning the others off, so the app never drops off the launcher. */
    fun setLauncherIcon(id: String) {
        fun alias(v: String) = ComponentName(ctx.packageName, "com.orion.store." + if (v == "default") "MainActivity" else "Icon" + v.replaceFirstChar { it.uppercase() })
        val ids = com.orion.store.data.APP_ICONS.map { it.id }
        (listOf(id) + (ids - id)).forEach { v ->
            pm.setComponentEnabledSetting(alias(v), if (v == id) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        }
    }

    fun open(url: String) = runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess

    @Suppress("DEPRECATION")
    fun deviceArch(): Pair<String, List<String>> = Build.SUPPORTED_ABIS.takeIf { it.isNotEmpty() }?.let { it[0] to it.toList() }
        ?: (Build.CPU_ABI ?: "unknown").let { it to listOf(it) }
}
