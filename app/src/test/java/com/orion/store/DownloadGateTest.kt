package com.orion.store

import com.orion.store.data.Settings
import com.orion.store.platform.DownloadGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

/** The limit on downloads that run at once. */
class DownloadGateTest {
    private val started = mutableListOf<Int>()
    private val waited = mutableListOf<Int>()
    private val ends = List(10) { CompletableDeferred<Unit>() }

    private fun CoroutineScope.download(gate: DownloadGate, n: Int): Job =
        gate.join().let { turn -> launch { gate.withSlot(turn, onWait = { waited += n }) { started += n; ends[n].await() } } }

    private suspend fun settle() = repeat(20) { yield() }

    @Test fun threeRunByDefaultAndTheRestStartInOrder() = runBlocking<Unit> {
        val gate = DownloadGate(Settings().maxDownloads)
        repeat(6) { download(gate, it) }
        settle()
        assertEquals(listOf(0, 1, 2), started)
        assertEquals(listOf(3, 4, 5), waited)
        ends[1].complete(Unit); settle()
        assertEquals(listOf(0, 1, 2, 3), started)
        ends.forEach { it.complete(Unit) }; settle()
        assertEquals(listOf(0, 1, 2, 3, 4, 5), started)
    }

    @Test fun cancellingAWaitingDownloadGivesNoSlotAway() = runBlocking<Unit> {
        val gate = DownloadGate(1)
        download(gate, 0); val waiting = download(gate, 1); download(gate, 2)
        settle()
        waiting.cancel(); settle()
        assertEquals(listOf(0), started)
        ends[0].complete(Unit); settle()
        assertEquals(listOf(0, 2), started)
        ends[2].complete(Unit)
    }

    @Test fun cancelledAndFailedDownloadsFreeTheirSlot() = runBlocking<Unit> {
        val gate = DownloadGate(1)
        val running = download(gate, 0); download(gate, 1)
        settle()
        running.cancel(); settle()
        assertEquals(listOf(0, 1), started)
        ends[1].complete(Unit); settle()
        runCatching { gate.withSlot(gate.join()) { error("broken") } }
        download(gate, 2); settle()
        assertEquals(listOf(0, 1, 2), started)
        ends[2].complete(Unit)
    }

    @Test fun slowThreadsDoNotChangeTheOrder() = runBlocking<Unit> {
        val gate = DownloadGate(1); val turns = List(4) { gate.join() }
        turns.indices.reversed().forEach { n -> launch { gate.withSlot(turns[n]) { started += n } } }
        settle()
        assertEquals(listOf(0, 1, 2, 3), started)
    }

    @Test fun theLimitCanChangeWhileDownloadsRun() = runBlocking<Unit> {
        val gate = DownloadGate(1)
        repeat(6) { download(gate, it) }
        settle()
        gate.limit = 3; settle()
        assertEquals(listOf(0, 1, 2), started)
        // Lowering it stops nothing, but the next one starts only once fewer than the new limit are left.
        gate.limit = 2
        ends[0].complete(Unit); settle()
        assertEquals(listOf(0, 1, 2), started)
        ends[1].complete(Unit); settle()
        assertEquals(listOf(0, 1, 2, 3), started)
        gate.limit = 0
        assertEquals(1, gate.limit)
        ends.forEach { it.complete(Unit) }
    }

    @Test fun manyThreadsNeverGoOverTheLimit() = runBlocking<Unit> {
        val gate = DownloadGate(3); val now = java.util.concurrent.atomic.AtomicInteger(); val peak = java.util.concurrent.atomic.AtomicInteger()
        val done = java.util.concurrent.atomic.AtomicInteger()
        List(300) {
            launch(Dispatchers.Default) {
                gate.withSlot(gate.join()) { peak.accumulateAndGet(now.incrementAndGet(), ::maxOf); yield(); now.decrementAndGet(); done.incrementAndGet() }
            }
        }.forEach { it.join() }
        assertEquals(300, done.get())
        assertEquals(true, peak.get() in 1..3)
    }
}
