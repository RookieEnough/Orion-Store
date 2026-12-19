package com.orion.store

import android.app.Activity
import android.os.HandlerThread
import android.os.Looper
import android.view.FrameMetrics
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.orion.store.platform.Perf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.FrameMetricsBuilder
import org.robolectric.shadows.ShadowLog
import java.time.Duration

/** The frame watchdog reports slow frames, stays quiet otherwise, and leaves nothing running on an idle screen. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PerfTest {
    private val window = Robolectric.buildActivity(Activity::class.java).setup().get().window
    private val looper by lazy { (Thread.getAllStackTraces().keys.first { it.name == "orion-perf" } as HandlerThread).looper }

    // TOTAL_DURATION is the sum of the parts and can't be set directly
    private fun frame(ms: Long, first: Boolean = false) = shadowOf(window).reportOnFrameMetricsAvailable(
        FrameMetricsBuilder().setMetric(FrameMetrics.LAYOUT_MEASURE_DURATION, ms * 1_000_000).setMetric(FrameMetrics.FIRST_DRAW_FRAME, if (first) 1 else 0).build(), 0)
    private fun wait5s() = shadowOf(looper).idleFor(Duration.ofSeconds(5))
    private fun lines() = ShadowLog.getLogsForTag("OrionPerf").orEmpty().map { it.msg }

    @Test fun reportsOnlySlowFramesAndNothingWhileIdle() {
        Perf.start(window)
        frame(900, first = true); frame(8); frame(16); wait5s()
        assertTrue("healthy frames and the first draw stay quiet", lines().isEmpty())

        frame(8); frame(50); frame(120); wait5s()
        assertEquals(listOf("frames=3 slow=2 worst=120ms over=5000ms"), lines())

        // Nothing drawn since: no callback may be waiting on either thread
        assertEquals(Duration.ZERO, shadowOf(looper).nextScheduledTaskTime)
        assertEquals(Duration.ZERO, shadowOf(Looper.getMainLooper()).nextScheduledTaskTime)

        Perf.stop(window)
        frame(200); wait5s()
        assertEquals("stopped: no more lines", 1, lines().size)
    }
}
