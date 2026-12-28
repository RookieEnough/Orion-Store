package com.orion.store

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.orion.store.data.installFailureText
import com.orion.store.data.isActionableInstallFailure
import com.orion.store.platform.AppTracker
import com.orion.store.platform.Downloads
import com.orion.store.platform.ResultHost
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Issue #398: Android's installer screen says Play Protect blocked the app, and Orion has to pass that on instead of asking again. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PlayProtectBlockTest {
    @After fun reset() { ResultHost.launch = null }

    @Test fun blockedInstallIsReportedAndNotAskedTwice() = runBlocking<Unit> {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        Downloads.init(ctx, null)
        val apk = Downloads.file("demo-398.apk")!!
        apk.parentFile?.mkdirs()
        apk.writeBytes(byteArrayOf(1))
        shadowOf(ctx.packageManager).setPackageArchiveInfo(apk.absolutePath, PackageInfo().apply { packageName = "com.example.demo398" })
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk), "application/vnd.android.package-archive")
        @Suppress("DEPRECATION")
        shadowOf(ctx.packageManager).addResolveInfoForIntent(view, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.google.android.packageinstaller"; name = "Install"
                applicationInfo = ApplicationInfo().apply { packageName = "com.google.android.packageinstaller"; flags = ApplicationInfo.FLAG_SYSTEM }
            }
        })
        var asked = 0
        ResultHost.launch = { _, done -> asked++; done(Activity.RESULT_FIRST_USER, Intent().putExtra("android.intent.extra.INSTALL_RESULT", -22)) }

        val msg = runCatching { AppTracker(ctx).install("demo-398.apk", "system", "") }.exceptionOrNull()?.message.orEmpty()

        assertEquals("INSTALL_FAILED_VERIFICATION_FAILURE", msg)
        assertTrue(isActionableInstallFailure(msg))
        assertEquals("Android's security check stopped it", installFailureText(ctx, msg, "Demo").first)
        assertEquals(1, asked)
        assertTrue("no second install was started", ctx.packageManager.packageInstaller.mySessions.isEmpty())
        apk.delete()
    }
}
