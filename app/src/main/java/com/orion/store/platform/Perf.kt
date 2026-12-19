package com.orion.store.platform

import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window

/**
 * Frame-time watchdog. It logs a single line every few seconds instead of profiling blind: how many frames were slow and how
 * slow. Android reports each frame after drawing it, on a background thread, so an idle screen costs nothing and it can stay
 * on in release builds.
 *
 * Read it with: `adb logcat -s OrionPerf`
 */
object Perf {
    private const val TAG = "OrionPerf"
    private const val REPORT_EVERY_MS = 5_000L
    private const val SLOW_FRAME_MS = 32L

    private val handler by lazy { Handler(HandlerThread("orion-perf", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }.looper) }

    // Only touched on the handler thread
    private var windowStart = 0L
    private var frames = 0
    private var slow = 0
    private var worstMs = 0L

    private val listener = Window.OnFrameMetricsAvailableListener { _, m, _ ->
        // A window's first frame includes inflating and laying out the whole screen: not a sign of jank
        if (m.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1L) return@OnFrameMetricsAvailableListener
        // The first frame of a window schedules its report, so nothing is left running once drawing stops
        if (frames == 0) { windowStart = SystemClock.uptimeMillis(); handler.postDelayed(::report, REPORT_EVERY_MS) }
        val ms = m.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000L
        frames++
        if (ms > SLOW_FRAME_MS) slow++
        if (ms > worstMs) worstMs = ms
    }

    /** Call from onStart, with [stop] in onStop. */
    fun start(window: Window) { runCatching { window.addOnFrameMetricsAvailableListener(listener, handler) } }

    fun stop(window: Window) { runCatching { window.removeOnFrameMetricsAvailableListener(listener) } }

    private fun report() {
        // Quiet on a healthy device: only report a window that actually had slow frames.
        if (slow > 0) Log.i(TAG, "frames=$frames slow=$slow worst=${worstMs}ms over=${SystemClock.uptimeMillis() - windowStart}ms")
        frames = 0; slow = 0; worstMs = 0
    }
}
