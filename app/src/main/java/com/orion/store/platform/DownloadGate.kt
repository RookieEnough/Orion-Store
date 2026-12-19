package com.orion.store.platform

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/** Lets [limit] downloads run at once and keeps the rest waiting in the order they were started.
 *  A waiting download holds no thread and no connection. The limit can change while downloads run: raising it starts the
 *  next ones right away, lowering it never stops a running one. */
internal class DownloadGate(limit: Int) {
    private val lock = Any()
    private val waiting = ArrayDeque<CompletableDeferred<Unit>>()
    private var running = 0

    var limit = limit.coerceAtLeast(1)
        get() = synchronized(lock) { field }
        set(value) { synchronized(lock) { field = value.coerceAtLeast(1) }; startNext() }

    /** A place in the queue. It is taken right away, so the order is the order of these calls and not of the threads that
     *  carry on from there. Every place has to be handed to [withSlot], which gives it back. */
    fun join(): Deferred<Unit> {
        val turn = CompletableDeferred<Unit>()
        synchronized(lock) { waiting += turn }
        startNext()
        return turn
    }

    /** Runs [block] once it is the turn of [turn]. [onWait] is called first when it has to wait. */
    suspend fun <T> withSlot(turn: Deferred<Unit>, onWait: () -> Unit = {}, block: suspend () -> T): T {
        try {
            if (!turn.isCompleted) onWait()
            turn.await()
            return block()
        } finally {
            // Cancelled while waiting: it never had a slot, so there is none to give back.
            synchronized(lock) { if (!waiting.remove(turn)) running-- }
            startNext()
        }
    }

    private fun startNext() {
        val ready = synchronized(lock) {
            buildList { while (running < limit && waiting.isNotEmpty()) { running++; add(waiting.removeFirst()) } }
        }
        ready.forEach { it.complete(Unit) }
    }
}
