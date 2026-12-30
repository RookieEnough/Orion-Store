package com.orion.store.platform

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build

/** Android's developer-verification component (`com.google.android.verifier`), pushed to every device, which can slow or block
 *  sideloaded installs. Detection is read-only; turning it off runs reversible commands documented by Android through whatever
 *  privileged route the user set up (root, Shizuku, or built-in wireless ADB). Disabling and suspending for active users is
 *  the primary lever; uninstall-for-user keeps the APK when an OEM blocks disable-user. Global verification hooks disable Play
 *  Protect's verify/upload prompts without touching unrelated packages or Play Services sync. */
object Verifier {
    const val PKG = "com.google.android.verifier"
    const val OVERLAY = "com.google.android.verifier.overlay"
    const val SAMSUNG_AUTO_BLOCKER = "com.samsung.android.rampart"
    private const val PLAY_STORE = "com.android.vending"

    enum class State { ACTIVE, OFF, PLACEHOLDER, ABSENT }

    /** Where the verifier package lives. NONE means this phone does not have it. DATA is a Play-installed copy. SYSTEM is baked into the ROM, so it is frozen, not removed. */
    enum class Home { NONE, DATA, SYSTEM }

    data class GlobalCheck(val key: String, val value: String, val expected: String, val ok: Boolean)

    data class Report(
        val state: State,
        val home: Home,
        val overlayHome: Home,
        val overlayEnabled: Boolean,
        val users: List<Int>,
        val globals: List<GlobalCheck>,
        val samsungAutoBlocker: Boolean,
        val versionName: String = "",
    )

    fun home(dumpsys: String): Home {
        if (dumpsys.isBlank() || "Unable to find package" in dumpsys) return Home.NONE
        val path = Regex("""codePath=(\S+)""").find(dumpsys)?.groupValues?.get(1).orEmpty()
        if (path.isEmpty()) return if ("Package [" in dumpsys) Home.SYSTEM else Home.NONE
        return if (path.startsWith("/data/")) Home.DATA else Home.SYSTEM
    }

    /** True when dumpsys reports the package as enabled for user 0 (or default when no explicit `enabled=` flag appears). */
    fun parseEnabled(dumpsys: String): Boolean? {
        if (home(dumpsys) == Home.NONE) return null
        val user0 = Regex("""User 0:.*?installed=(true|false).*?enabled=(\d)""").find(dumpsys)
        if (user0 != null) {
            val installed = user0.groupValues[1] == "true"
            val enabled = user0.groupValues[2].toIntOrNull() ?: 0
            return installed && (enabled == 0 || enabled == 1)
        }
        val m = Regex("""enabled=(\d)""").find(dumpsys) ?: return true
        val code = m.groupValues[1].toIntOrNull() ?: 0
        return code == 0 || code == 1
    }

    fun parseVersionName(dumpsys: String): String =
        Regex("""versionName=([^\s]+)""").find(dumpsys)?.groupValues?.get(1).orEmpty()

    /** Parses `pm list users` output into numeric user IDs, always falling back to `[0]` when unavailable or empty. */
    fun parseUsers(out: String): List<Int> {
        val ids = Regex("""UserInfo\{(\d+):""").findAll(out).mapNotNull { it.groupValues[1].toIntOrNull() }.distinct().sorted().toList()
        return ids.ifEmpty { listOf(0) }
    }

    /** App ops that stop the verifier waking, running in background, or starting at boot. Scoped strictly to this package. */
    val APPOPS = listOf("RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "BOOT_COMPLETED", "WAKE_LOCK", "START_FOREGROUND")
    val QUIET = APPOPS.map { "cmd appops set $PKG $it ignore" }
    val RESET_APPOPS = APPOPS.map { "cmd appops set $PKG $it default" }

    /** Core global verify/upload hooks and the value that switches each off. Their old values are saved first so Revert restores them. */
    val GLOBALS = listOf(
        "package_verifier_user_consent" to "-1",
        "package_verifier_enable" to "0",
        "verifier_verify_adb_installs" to "0",
        "upload_apk_enable" to "0",
    )

    /** Optional hook: allow installs when a verifier times out (PackageManager.VERIFICATION_ALLOW = 1). */
    val TIMEOUT_ALLOW = "verifier_default_response" to "1"

    /** Legacy positional order used before `verifierPrev` switched to key-value encoding. */
    private val LEGACY_KEYS = listOf("package_verifier_user_consent", "package_verifier_enable", "verifier_verify_adb_installs")

    fun activeGlobals(allowOnTimeout: Boolean): List<Pair<String, String>> =
        if (allowOnTimeout) GLOBALS + TIMEOUT_ALLOW else GLOBALS

    fun encodePrev(values: Map<String, String>): String =
        values.entries.sortedBy { it.key }.joinToString(";") { (k, v) -> "$k:$v" }

    /** Reads both the current `key:val;...` format and the legacy positional `v0|v1|v2` format safely. */
    fun decodePrev(raw: String?): Map<String, String> {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return emptyMap()
        if (':' in trimmed) {
            return trimmed.split(';').mapNotNull { part ->
                val idx = part.indexOf(':')
                if (idx <= 0) null else part.substring(0, idx).trim() to part.substring(idx + 1).trim()
            }.toMap()
        }
        val legacy = trimmed.split('|')
        return LEGACY_KEYS.mapIndexedNotNull { i, key ->
            legacy.getOrNull(i)?.let { key to it }
        }.toMap()
    }

    /** Commands for one pass, in order. Forces the running process down, restricts background app ops, disables and suspends
     *  the verifier across detected users (plus uninstall-for-user on DATA copies), disables the overlay, and applies global hooks. */
    fun secureSteps(
        pkgDump: String,
        overlayDump: String,
        users: List<Int> = listOf(0),
        allowOnTimeout: Boolean = false,
    ): List<String> {
        val targetUsers = users.ifEmpty { listOf(0) }.distinct()
        val steps = ArrayList<String>()
        when (home(pkgDump)) {
            Home.NONE -> {}
            Home.DATA -> {
                steps += "am force-stop $PKG"
                steps += QUIET
                targetUsers.forEach { uid ->
                    steps += "pm disable-user --user $uid $PKG"
                    steps += "pm suspend --user $uid $PKG"
                    steps += "pm uninstall -k --user $uid $PKG"
                }
            }
            Home.SYSTEM -> {
                steps += "am force-stop $PKG"
                steps += QUIET
                targetUsers.forEach { uid ->
                    steps += "pm disable-user --user $uid $PKG"
                    steps += "pm suspend --user $uid $PKG"
                }
            }
        }
        if (home(overlayDump) != Home.NONE) {
            targetUsers.forEach { uid -> steps += "pm disable-user --user $uid $OVERLAY" }
        }
        activeGlobals(allowOnTimeout).forEach { (k, v) -> steps += "settings put global $k $v" }
        return steps
    }

    /** Reverts package, overlay, app ops, and saved global hooks back to their prior values. */
    fun restoreSteps(users: List<Int> = listOf(0), prevValues: Map<String, String> = emptyMap()): List<String> {
        val targetUsers = users.ifEmpty { listOf(0) }.distinct()
        val steps = ArrayList<String>()
        targetUsers.forEach { uid ->
            steps += "cmd package install-existing --user $uid $PKG"
            steps += "pm unsuspend --user $uid $PKG"
            steps += "pm enable --user $uid $PKG"
            steps += "pm enable --user $uid $OVERLAY"
        }
        steps += RESET_APPOPS
        (GLOBALS + TIMEOUT_ALLOW).forEach { (k, _) ->
            val prev = prevValues[k]
            if (!prev.isNullOrBlank() && prev != "null") steps += "settings put global $k $prev"
            else if (k in prevValues || k != TIMEOUT_ALLOW.first) steps += "settings delete global $k"
        }
        return steps
    }

    const val DISABLE_CMD = "pm disable-user --user 0 $PKG"
    /** Fallback when an OEM blocks disable-user (component stays enabled afterwards). Keeps the APK, so Revert can bring it back. */
    const val UNINSTALL_CMD = "pm uninstall -k --user 0 $PKG"
    val RESTORE_CMDS = listOf("cmd package install-existing --user 0 $PKG", "pm unsuspend --user 0 $PKG", "pm enable --user 0 $PKG")

    /** Heuristic to recognize a user-installed empty placeholder occupying `com.google.android.verifier` without hardcoding signing keys. */
    internal fun isLikelyPlaceholder(isSystem: Boolean, installerPkg: String?, requestedPermissionsCount: Int, enabled: Boolean): Boolean =
        enabled && !isSystem && installerPkg != PLAY_STORE && requestedPermissionsCount == 0

    /** True when verification reverted back to ACTIVE after the user previously secured the device. */
    fun hasDrift(state: State, wasSecured: Boolean): Boolean = wasSecured && state == State.ACTIVE

    @Suppress("DEPRECATION")
    private fun installerOf(pm: PackageManager, pkg: String): String? = runCatching {
        if (Build.VERSION.SDK_INT >= 30) pm.getInstallSourceInfo(pkg).installingPackageName
        else pm.getInstallerPackageName(pkg)
    }.getOrNull()

    /** ACTIVE while Google's verifier is installed and enabled, PLACEHOLDER if a non-Google empty stub occupies the package name,
     *  OFF once disabled or removed for this user, ABSENT on phones that never got it. */
    fun state(ctx: Context): State = runCatching {
        val pm = ctx.packageManager
        val info = pm.getApplicationInfo(PKG, PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS)
        val installed = info.flags and ApplicationInfo.FLAG_INSTALLED != 0
        val enabled = pm.getApplicationEnabledSetting(PKG).let {
            it == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT || it == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        if (!installed || !enabled) return@runCatching State.OFF
        val isSystem = (info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        val permsCount = runCatching {
            pm.getPackageInfo(PKG, PackageManager.GET_PERMISSIONS).requestedPermissions?.size ?: 0
        }.getOrDefault(-1)
        if (permsCount >= 0 && isLikelyPlaceholder(isSystem, installerOf(pm, PKG), permsCount, enabled = true)) State.PLACEHOLDER
        else State.ACTIVE
    }.getOrDefault(State.ABSENT)

    fun active(ctx: Context) = state(ctx) == State.ACTIVE

    /** Read-only check for Samsung One UI Auto Blocker (`com.samsung.android.rampart`), which can block USB/ADB installs. */
    fun samsungAutoBlockerPresent(ctx: Context): Boolean = runCatching {
        val pm = ctx.packageManager
        val info = pm.getApplicationInfo(SAMSUNG_AUTO_BLOCKER, 0)
        info.enabled
    }.getOrDefault(false)

    /** pm and settings print their refusals instead of failing; this pulls out the line that says why, if there is one. */
    fun refusal(out: String): String? {
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // A stack trace's "SomeException: reason" line beats its "Exception occurred while executing" header
        val l = lines.firstOrNull { "Exception: " in it } ?: lines.firstOrNull { l -> listOf("Error", "Failure", "not allowed", "Cannot", "denied").any { it in l } } ?: return null
        return l.substringAfterLast("Exception: ").removePrefix("Error: ").trimEnd('.').ifBlank { null }
    }
}
