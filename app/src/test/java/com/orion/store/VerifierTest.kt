package com.orion.store

import com.orion.store.platform.Verifier
import org.junit.Assert.*
import org.junit.Test

class VerifierTest {
    @Test fun homeAndVersionParsing() {
        assertEquals(Verifier.Home.NONE, Verifier.home(""))
        assertEquals(Verifier.Home.NONE, Verifier.home("Unable to find package: com.google.android.verifier"))
        assertEquals(Verifier.Home.DATA, Verifier.home("Package [com.google.android.verifier]\n  codePath=/data/app/~~abc==/com.google.android.verifier-xyz\n  versionName=1.2.3"))
        assertEquals(Verifier.Home.SYSTEM, Verifier.home("Package [com.google.android.verifier]\n  codePath=/product/priv-app/Verifier\n  versionName=2.0.0"))
        assertEquals("1.2.3", Verifier.parseVersionName("  versionName=1.2.3\n"))
    }

    @Test fun parseUsersSupportsMultipleProfiles() {
        val out = """
            Users:
                UserInfo{0:Owner:4c13} running
                UserInfo{10:Work profile:1030} running
                UserInfo{999:DualApp:40000000} running
        """.trimIndent()
        assertEquals(listOf(0, 10, 999), Verifier.parseUsers(out))
        assertEquals(listOf(0), Verifier.parseUsers("Error: inaccessible"))
    }

    @Test fun parseEnabledReadsUser0Flag() {
        val active = "Package [com.google.android.verifier]\n  codePath=/product/app/V\n  User 0: ceDataInode=1 installed=true hidden=false enabled=0"
        val disabled = "Package [com.google.android.verifier]\n  codePath=/product/app/V\n  User 0: ceDataInode=1 installed=true hidden=false enabled=3"
        assertEquals(true, Verifier.parseEnabled(active))
        assertEquals(false, Verifier.parseEnabled(disabled))
        assertNull(Verifier.parseEnabled("Unable to find package: com.google.android.verifier"))
    }

    @Test fun encodeDecodePrevSupportsLegacyAndKeyValue() {
        val legacy = Verifier.decodePrev("-1|0|null")
        assertEquals("-1", legacy["package_verifier_user_consent"])
        assertEquals("0", legacy["package_verifier_enable"])
        assertEquals("null", legacy["verifier_verify_adb_installs"])

        val map = mapOf(
            "package_verifier_user_consent" to "1",
            "package_verifier_enable" to "1",
            "verifier_verify_adb_installs" to "1",
            "upload_apk_enable" to "1",
            "verifier_default_response" to "-1",
        )
        assertEquals(map, Verifier.decodePrev(Verifier.encodePrev(map)))
    }

    @Test fun secureAndRestoreStepsCoverUsersAppOpsSuspendAndGlobals() {
        val dataDump = "Package [com.google.android.verifier]\n  codePath=/data/app/x"
        val sysDump = "Package [com.google.android.verifier]\n  codePath=/product/priv-app/x"
        val overlayDump = "Package [com.google.android.verifier.overlay]\n  codePath=/product/overlay/x"

        val steps = Verifier.secureSteps(dataDump, overlayDump, users = listOf(0, 10), allowOnTimeout = true)
        assertTrue(steps.first() == "am force-stop ${Verifier.PKG}")
        assertTrue("cmd appops set ${Verifier.PKG} WAKE_LOCK ignore" in steps)
        assertTrue("cmd appops set ${Verifier.PKG} START_FOREGROUND ignore" in steps)
        assertTrue("pm disable-user --user 10 ${Verifier.PKG}" in steps)
        assertTrue("pm suspend --user 10 ${Verifier.PKG}" in steps)
        assertTrue("pm uninstall -k --user 10 ${Verifier.PKG}" in steps)
        assertTrue("pm disable-user --user 10 ${Verifier.OVERLAY}" in steps)
        assertTrue("settings put global upload_apk_enable 0" in steps)
        assertTrue("settings put global verifier_default_response 1" in steps)

        val sysSteps = Verifier.secureSteps(sysDump, "", users = listOf(0), allowOnTimeout = false)
        assertTrue("pm suspend --user 0 ${Verifier.PKG}" in sysSteps)
        assertFalse(sysSteps.any { it.startsWith("pm uninstall") })
        assertFalse(sysSteps.any { "verifier_default_response" in it })

        val restore = Verifier.restoreSteps(
            users = listOf(0, 10),
            prevValues = mapOf("package_verifier_enable" to "1", "upload_apk_enable" to "null", "verifier_default_response" to "-1"),
        )
        assertTrue("pm unsuspend --user 10 ${Verifier.PKG}" in restore)
        assertTrue("pm enable --user 10 ${Verifier.OVERLAY}" in restore)
        assertTrue("cmd appops set ${Verifier.PKG} WAKE_LOCK default" in restore)
        assertTrue("settings put global package_verifier_enable 1" in restore)
        assertTrue("settings delete global upload_apk_enable" in restore)
        assertTrue("settings put global verifier_default_response -1" in restore)
    }

    @Test fun placeholderHeuristicAndDriftDetection() {
        assertTrue(Verifier.isLikelyPlaceholder(isSystem = false, installerPkg = null, requestedPermissionsCount = 0, enabled = true))
        assertTrue(Verifier.isLikelyPlaceholder(isSystem = false, installerPkg = "com.android.shell", requestedPermissionsCount = 0, enabled = true))
        assertFalse(Verifier.isLikelyPlaceholder(isSystem = true, installerPkg = null, requestedPermissionsCount = 0, enabled = true))
        assertFalse(Verifier.isLikelyPlaceholder(isSystem = false, installerPkg = "com.android.vending", requestedPermissionsCount = 0, enabled = true))
        assertFalse(Verifier.isLikelyPlaceholder(isSystem = false, installerPkg = "com.android.shell", requestedPermissionsCount = 4, enabled = true))
        assertFalse(Verifier.isLikelyPlaceholder(isSystem = false, installerPkg = null, requestedPermissionsCount = 0, enabled = false))

        assertTrue(Verifier.hasDrift(Verifier.State.ACTIVE, wasSecured = true))
        assertFalse(Verifier.hasDrift(Verifier.State.OFF, wasSecured = true))
        assertFalse(Verifier.hasDrift(Verifier.State.PLACEHOLDER, wasSecured = true))
        assertFalse(Verifier.hasDrift(Verifier.State.ACTIVE, wasSecured = false))
    }
}
