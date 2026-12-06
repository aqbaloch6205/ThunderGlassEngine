package com.thunder.glass

import android.app.Activity
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.View
import android.view.Window
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.callStatic
import com.thunder.glass.internal.classOrNull

/**
 * Debug-only frame-time monitor for the home screen: tells you where the lag is (layout / draw / GPU) instead of guessing.
 *
 * Off by default, costs nothing when off (one property read per launcher process). Turn on with
 *   adb shell setprop debug.thunder.jank 1      (then close and reopen the launcher / swipe once)
 * and read it with
 *   adb logcat -s ThunderGlass | grep jank
 * Every 120 frames it prints: janky frames / total, the worst frame, and the average split of the janky frames.
 * Frames are counted only while the home screen is being used (swiped, dragged), idle frames don't exist.
 */
internal object JankMonitor {

    private const val WINDOW = 120

    @Volatile
    private var checked = false
    private var thread: HandlerThread? = null
    private var attachedTo: Window? = null

    private var frames = 0
    private var janky = 0
    private var worstMs = 0f
    private var layoutMs = 0f
    private var drawMs = 0f
    private var syncMs = 0f
    private var gpuMs = 0f

    /** Called from the workspace scroll hook: attaches once (and only if the property is set). */
    fun maybeAttach(view: View) {
        if (checked) return
        checked = true
        try {
            val on = classOrNull("android.os.SystemProperties").callStatic("get", "debug.thunder.jank", "0") == "1"
            if (!on) return
            val window = (view.context as? Activity)?.window ?: return
            val t = HandlerThread("ThunderJank").also { it.start() }
            thread = t
            attachedTo = window
            window.addOnFrameMetricsAvailableListener({ _, metrics, _ -> onFrame(metrics) }, Handler(t.looper))
            GlassLog.i("jank monitor on (window ${window.javaClass.simpleName})")
        } catch (t: Throwable) {
            GlassLog.e("jank monitor failed", t)
        }
    }

    private fun ms(m: FrameMetrics, id: Int) = m.getMetric(id) / 1_000_000f

    // runs on the monitor thread only
    private fun onFrame(m: FrameMetrics) {
        val total = ms(m, FrameMetrics.TOTAL_DURATION)
        val budget = ms(m, FrameMetrics.DEADLINE)
        frames++
        if (budget > 0f && total > budget) {
            janky++
            layoutMs += ms(m, FrameMetrics.LAYOUT_MEASURE_DURATION)
            drawMs += ms(m, FrameMetrics.DRAW_DURATION)
            syncMs += ms(m, FrameMetrics.SYNC_DURATION)
            gpuMs += ms(m, FrameMetrics.COMMAND_ISSUE_DURATION) + ms(m, FrameMetrics.SWAP_BUFFERS_DURATION)
        }
        if (total > worstMs) worstMs = total
        if (frames >= WINDOW) {
            val n = janky.coerceAtLeast(1)
            GlassLog.i(
                "jank $janky/$frames (${janky * 100 / frames}%) worst ${"%.1f".format(worstMs)} ms; " +
                    "avg of janky frames: layout ${"%.1f".format(layoutMs / n)} draw ${"%.1f".format(drawMs / n)} " +
                    "sync ${"%.1f".format(syncMs / n)} gpu ${"%.1f".format(gpuMs / n)} ms"
            )
            frames = 0; janky = 0; worstMs = 0f; layoutMs = 0f; drawMs = 0f; syncMs = 0f; gpuMs = 0f
        }
    }
}
