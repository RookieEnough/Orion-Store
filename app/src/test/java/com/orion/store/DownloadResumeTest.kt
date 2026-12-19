package com.orion.store

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.orion.store.platform.DlStatus
import com.orion.store.platform.Downloads
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/** Big files come down in parts: a part that breaks must not cost the parts that are already there. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class DownloadResumeTest {
    private val size = 5_000_003
    private val content = Random(1).nextBytes(size)
    private val servers = mutableListOf<Server>()

    /** [onPart] decides how many bytes of a requested part are sent before the connection closes. Null answers with 503. */
    private inner class Server(@Volatile var body: ByteArray, @Volatile var tag: String = "\"one\"", val onPart: (IntRange) -> Int?) {
        private val socket = ServerSocket(0, 50)
        private val pool = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        val sent = AtomicLong(); val whole = AtomicInteger(); @Volatile var down = false
        val url = "http://127.0.0.1:${socket.localPort}/app.apk"
        init { servers += this; pool.execute { while (true) { val c = runCatching { socket.accept() }.getOrNull() ?: break; pool.execute { runCatching { c.use(::answer) } } } } }
        fun close() = socket.close()

        private fun answer(c: Socket) {
            val lines = c.getInputStream().bufferedReader().let { r -> generateSequence { r.readLine()?.takeIf { it.isNotEmpty() } }.toList() }
            if (down || lines.isEmpty()) return
            val range = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter("bytes=")?.trim()
            val from = range?.substringBefore('-')?.toInt() ?: 0
            val to = range?.substringAfter('-')?.toIntOrNull() ?: (body.size - 1)
            val probe = from == 0 && to == 0
            val n = when { range == null -> { whole.incrementAndGet(); body.size }; probe -> 1; else -> onPart(from..to) }
            val out = c.getOutputStream()
            if (n == null) { out.write("HTTP/1.1 503 Busy\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return }
            val head = if (range == null) "200 OK" else "206 Partial Content\r\nContent-Range: bytes $from-$to/${body.size}"
            out.write("HTTP/1.1 $head\r\nETag: $tag\r\nContent-Type: application/octet-stream\r\nContent-Length: ${to - from + 1}\r\nConnection: close\r\n\r\n".toByteArray())
            val count = minOf(n, to - from + 1)
            out.write(body, from, count); out.flush()
            if (!probe) sent.addAndGet(count.toLong())
        }
    }

    @Before fun setUp() = Downloads.init(ApplicationProvider.getApplicationContext<Application>(), null)
    @After fun tearDown() = servers.forEach { it.close() }

    private fun finish(name: String): DlStatus {
        val end = System.currentTimeMillis() + 90_000
        while (name in Downloads.active() && System.currentTimeMillis() < end) Thread.sleep(50)
        assertFalse("$name is still running", name in Downloads.active())
        return Downloads.status(name).status
    }
    private fun get(s: Server, name: String): DlStatus { Downloads.start(s.url, name); return finish(name) }
    private fun parts(name: String) = File(Downloads.dir(), "$name.parts")

    @Test fun aRefusedPartDoesNotCostTheOthers() {
        val refusals = AtomicInteger(1)
        val s = Server(content) { r -> if (r.last == size - 1 && refusals.getAndDecrement() > 0) null else Int.MAX_VALUE }
        assertEquals(DlStatus.SUCCESSFUL, get(s, "refused.apk"))
        assertArrayEquals(content, Downloads.file("refused.apk")!!.readBytes())
        assertEquals("no byte is fetched twice", size.toLong(), s.sent.get()); assertEquals(0, s.whole.get())
        assertFalse(parts("refused.apk").exists())
    }

    @Test fun aServerThatAllowsOneConnectionStillFinishes() {
        val open = AtomicInteger()
        val s = Server(content) { if (open.incrementAndGet() > 1) { Thread.sleep(300); open.decrementAndGet(); null } else { Thread.sleep(600); open.decrementAndGet(); Int.MAX_VALUE } }
        assertEquals(DlStatus.SUCCESSFUL, get(s, "single.apk"))
        assertArrayEquals(content, Downloads.file("single.apk")!!.readBytes())
    }

    @Test fun aServerThatNeverSendsPartsGetsOnePlainDownload() {
        val s = Server(content) { null }
        assertEquals(DlStatus.SUCCESSFUL, get(s, "plain.apk"))
        assertArrayEquals(content, Downloads.file("plain.apk")!!.readBytes())
        assertEquals(1, s.whole.get()); assertFalse(parts("plain.apk").exists())
    }

    /** Two downloads lose their server for good and fail. Tapping Download again continues one; the other's file changed meanwhile. */
    @Test fun tryingAgainAfterAFailureContinuesUnlessTheFileChanged() {
        fun flaky(): Server { lateinit var s: Server; s = Server(content) { s.down = true; 300_000 }; return s }
        val same = flaky(); val changed = flaky(); val fresh = Random(2).nextBytes(size)
        Downloads.start(same.url, "same.apk"); Downloads.start(changed.url, "changed.apk")
        assertEquals(DlStatus.FAILED, finish("same.apk")); assertEquals(DlStatus.FAILED, finish("changed.apk"))
        val kept = same.sent.get()
        assertTrue(kept > 0); assertTrue(parts("same.apk").exists())

        // The same file behind another address, which is what a signed download link looks like the second time
        val again = Server(content) { Int.MAX_VALUE }; val other = Server(fresh, "\"two\"") { Int.MAX_VALUE }
        assertEquals(DlStatus.SUCCESSFUL, get(again, "same.apk")); assertEquals(DlStatus.SUCCESSFUL, get(other, "changed.apk"))
        assertArrayEquals(content, Downloads.file("same.apk")!!.readBytes())
        assertArrayEquals(fresh, Downloads.file("changed.apk")!!.readBytes())
        assertEquals("only the rest is fetched", size - kept, again.sent.get())
        assertEquals("a changed file starts over", size.toLong(), other.sent.get())
    }

    @Test fun cancellingAndRestartingLeaveNothingBehind() {
        val s = Server(content) { Thread.sleep(1000); 100_000 }
        Downloads.start(s.url, "cancelled.apk")
        val end = System.currentTimeMillis() + 20_000
        while (!parts("cancelled.apk").exists() && System.currentTimeMillis() < end) Thread.sleep(20)
        Downloads.cancel("cancelled.apk"); finish("cancelled.apk")
        assertFalse(parts("cancelled.apk").exists())
        // Left by an earlier run of Orion, which is the only one that knew how far it got
        parts("orphan.apk").writeText("x")
        Downloads.init(ApplicationProvider.getApplicationContext<Application>(), null)
        assertFalse(parts("orphan.apk").exists())
    }
}
