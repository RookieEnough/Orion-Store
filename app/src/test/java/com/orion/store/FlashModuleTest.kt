package com.orion.store

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.orion.store.data.AppItem
import com.orion.store.data.MagiskRepo
import com.orion.store.platform.Downloads
import com.orion.store.ui.MainViewModel
import com.orion.store.ui.Store
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A ZIP is flashed only when it is a root module and the user said yes. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class FlashModuleTest {
    private val models = ViewModelStore()

    @After fun stop() { models.clear(); shadowOf(Looper.getMainLooper()).idle() }

    private fun waitFor(what: String, check: () -> Boolean) {
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            if (check()) return
            Thread.sleep(50)
        }
        throw AssertionError("Timed out: $what")
    }

    private fun zip(f: File, vararg entries: Pair<String, String>): File {
        f.parentFile?.mkdirs()
        ZipOutputStream(f.outputStream()).use { z -> entries.forEach { (name, text) -> z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() } }
        return f
    }

    @Test fun onlyAZipWithItsOwnModulePropIsAModule() {
        val dir = ApplicationProvider.getApplicationContext<Application>().cacheDir
        fun read(vararg entries: Pair<String, String>) = MagiskRepo.moduleInZip(zip(File(dir, "probe.zip"), *entries))

        assertEquals(MagiskRepo.ZipModule("demo", "Demo = module", "v1.2"),
            read("module.prop" to "id=demo\r\nname=Demo = module\r\nversion=v1.2\r\n", "customize.sh" to ""))
        assertEquals("the id stands in for a missing name", "demo", read("module.prop" to "id=demo\n")?.name)
        assertEquals("text for the dialog stays short", 80, read("module.prop" to "id=demo\nname=${"x".repeat(500)}\n")?.name?.length)
        assertNull("no module.prop", read("readme.txt" to "id=demo"))
        assertNull("module.prop in a subfolder", read("repo-main/module.prop" to "id=demo"))
        assertNull("no id", read("module.prop" to "name=Demo"))
        assertNull("not a zip", MagiskRepo.moduleInZip(File(dir, "plain.zip").apply { writeText("id=demo") }))
    }

    @Test fun updateAllAsksBeforeFlashingEachModule() {
        val vm = MainViewModel(ApplicationProvider.getApplicationContext<Application>()).also { models.put("vm", it) }
        val apps = listOf("one", "plain", "two").map { AppItem(id = "flash-$it", name = it, latestVersion = "2.0") }
        val files = apps.associate { it.id to "${it.id}.zip" }
        zip(Downloads.file("flash-one.zip")!!, "module.prop" to "id=one\nname=One\nversion=2.0")
        zip(Downloads.file("flash-plain.zip")!!, "readme.txt" to "not a module")
        zip(Downloads.file("flash-two.zip")!!, "module.prop" to "id=two\nname=Two\nversion=2.0")
        Store.data.update { it.copy(readyToInstall = files) }
        vm.set { it.copy(rootMode = true, soundEnabled = false) }
        waitFor("settings") { vm.s.rootMode && vm.d.readyToInstall.size == 3 }

        vm.updateAllNow(apps)
        waitFor("first question") { vm.flashAsk.isNotEmpty() }
        assertEquals(listOf("one"), vm.flashAsk.map { it.module.id })
        assertNull("nothing is flashed before the answer", vm.flashingId)

        vm.dismissFlash(vm.flashAsk.first())
        waitFor("second question") { vm.flashAsk.isNotEmpty() }
        assertEquals(listOf("two"), vm.flashAsk.map { it.module.id })
        assertNotNull("the plain ZIP is refused with an explanation", vm.installIssue)
        assertEquals("flash-plain", vm.installIssue?.app?.id)

        vm.dismissFlash(vm.flashAsk.first())
        assertNull(vm.flashingId)
        assertTrue("declined modules stay downloaded", vm.d.readyToInstall.keys.containsAll(apps.map { it.id }))
    }
}
