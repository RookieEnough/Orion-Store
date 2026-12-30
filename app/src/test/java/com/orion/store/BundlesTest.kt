package com.orion.store

import android.app.Application
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.orion.store.data.installArgs
import com.orion.store.data.ownerArgs
import com.orion.store.data.withoutRejectedSwitch
import com.orion.store.platform.AppTracker
import com.orion.store.platform.Bundles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/** Split bundles (XAPK, APKM, APKS): unpacking them, reading their package and installing them like a single APK. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class BundlesTest {
    private val ctx = ApplicationProvider.getApplicationContext<Application>()
    private val dir = File(ctx.cacheDir, "bundles-${System.nanoTime()}").apply { mkdirs() }

    /** The language split comes first, as in many XAPK files. */
    private fun bundle(name: String) = File(dir, name).also { f ->
        ZipOutputStream(f.outputStream()).use { z ->
            listOf("config.en.apk", "com.demo.apk", "manifest.json").forEachIndexed { i, n -> z.putNextEntry(ZipEntry(n)); z.write(Random(i).nextBytes(50_000)); z.closeEntry() }
        }
    }
    private fun folders() = dir.listFiles { d -> d.isDirectory }!!.map { it.name }

    @Test fun aHalfUnpackedFolderIsNotReused() {
        val f = bundle("Demo_1.0.xapk")
        // What an interrupted run leaves: before this change under the plain name, since then under "-part"
        for (left in listOf("splits-Demo_1.0-${f.length()}", "splits-Demo_1.0-${f.length()}-part"))
            File(dir, left).apply { mkdirs() }.let { File(it, "config.en.apk").writeText("half") }
        val other = File(dir, "splits-Demo_1.0-beta-5-ready").apply { mkdirs() }

        val parts = Bundles.parts(ctx, f)
        assertEquals("all files, base first", listOf("com.demo.apk", "config.en.apk"), parts.map { it.name })
        assertTrue(parts.all { it.length() == 50_000L })
        assertEquals(setOf("splits-Demo_1.0-${f.length()}-ready", other.name), folders().toSet())

        val stamp = parts.map { it.lastModified() }
        assertEquals("a complete folder is used again", stamp, Bundles.parts(ctx, f).map { it.lastModified() })
        Bundles.delete(f)
        // Robolectric's PackageManager keeps a ZipFile handle open on Windows, preventing unlink of f itself until GC; Linux CI asserts f.exists() too.
        if (File.separatorChar == '/') assertFalse(f.exists())
        assertEquals("only this file's folder goes", listOf(other.name), folders())
    }

    @Test fun aBrokenBundleLeavesNothingBehind() {
        val f = bundle("Broken_1.0.xapk"); val bytes = f.readBytes()
        f.writeBytes(bytes.copyOf(bytes.size / 2))
        assertTrue(Bundles.parts(ctx, f).isEmpty())
        assertTrue(folders().isEmpty())
        assertNull(AppTracker(ctx).archivePackage(f))
    }

    /** Auto-update asks for the package before it installs. A bundle is no APK by itself, and was thrown away for that. */
    @Test fun aBundleTellsWhichAppItIs() {
        val f = bundle("Demo_2.0.xapk"); val tracker = AppTracker(ctx)
        shadowOf(ctx.packageManager).setPackageArchiveInfo(Bundles.parts(ctx, f).first().absolutePath, PackageInfo().apply { packageName = "com.demo" })
        assertFalse(tracker.isValidApk(f))
        assertEquals("com.demo", tracker.archivePackage(f))
    }

    @Test fun switchesThePhoneRejectsAreDroppedOneByOne() {
        assertEquals(" -i com.orion.store --update-ownership", ownerArgs("com.orion.store", lock = true, sdk = 34))
        assertEquals(" -i com.orion.store", ownerArgs("com.orion.store", lock = true, sdk = 33))
        assertEquals(" -i com.orion.store", ownerArgs("com.orion.store", lock = false, sdk = 35))

        val all = installArgs(listOf("currentuser"), 34, ownerArgs("com.orion.store", lock = true, sdk = 34))
        val first = withoutRejectedSwitch(all, "Error: Unknown option --update-ownership")!!
        assertFalse("--update-ownership" in first); assertTrue("--user current" in first)
        val second = withoutRejectedSwitch(first, "Error: Unknown option --user")!!
        assertFalse("--update-ownership" in second); assertFalse("--user" in second); assertTrue("-i com.orion.store" in second)
        assertNull("nothing left to drop", withoutRejectedSwitch(second, "Error: Unknown option --user"))
        assertNull(withoutRejectedSwitch(all, "Failure [INSTALL_FAILED_VERSION_DOWNGRADE]"))
    }
}
