package com.orion.store.platform

import android.os.SystemClock
import android.util.Log
import android.view.Choreographer

/**
 * Frame-time watchdog. It logs a single line every few seconds instead of profiling blind: which frames were slow and how
 * slow. Only logcat output, no work on the frame path beyond one callback, so it can stay on in release builds.
 *
 * Read it with: `adb logcat -s OrionPerf`
 */
object Perf {
    private const val TAG = "OrionPerf"
    private const val REPORT_EVERY_MS = 5_000L
    private const val SLOW_FRAME_MS = 32L

    private var started = false
    private var lastFrameNs = 0L
    private var windowStart = 0L
    private var frames = 0
    private var slow = 0
    private var worstMs = 0L

    fun start() {
        if (started) return
        started = true
        Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val nowMs = SystemClock.uptimeMillis()
                if (lastFrameNs != 0L) {
                    val deltaMs = (frameTimeNanos - lastFrameNs) / 1_000_000L
                    // Only gaps between frames that were actually delivered: a paused window is not a slow frame.
                    if (deltaMs in 1..400) {
                        frames++
                        if (deltaMs > SLOW_FRAME_MS) slow++
                        if (deltaMs > worstMs) worstMs = deltaMs
                    }
                }
                lastFrameNs = frameTimeNanos
                if (windowStart == 0L) windowStart = nowMs
                if (nowMs - windowStart >= REPORT_EVERY_MS) {
                    // Quiet on a healthy device: only report a window that actually had slow frames.
                    if (slow > 0) {
                        Log.i(TAG, "frames=$frames slow=$slow worst=${worstMs}ms over=${nowMs - windowStart}ms")
                    }
                    windowStart = nowMs; frames = 0; slow = 0; worstMs = 0
                }
                Choreographer.getInstance().postFrameCallback(this)
            }
        })
    }
}
