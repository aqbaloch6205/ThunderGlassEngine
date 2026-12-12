package com.thunder.glass

import android.os.SystemClock
import com.thunder.glass.internal.GlassLog

/**
 * Keeps the engine lag free. Looks at two things every half second (only while the engine is working, no timer):
 *  - the busiest render worker (EnginePool), and
 *  - how many of the engine's frames on the main thread arrived late (a missed vsync).
 *
 * Splitting a job over more threads ([EnginePool.split]) is the first answer to a busy thread. When a thread is still
 * above [HIGH_PEAK] (a job that cannot be split) or the main thread is dropping frames, the engine frame rate goes down one
 * step (60 -> 48 -> 40); after about two calm seconds it goes up a step again. Idle for 3 s = back to the full rate.
 * Off by default (a fixed rate feels smoother); switch on with `thunder_glass_engine_adaptive 1`.
 */
internal object EngineGovernor {

    /** A thread should carry at most this share of a frame; heavier jobs are split over free workers. */
    const val SPLIT_LOAD = 0.45f

    private const val EVAL_MS = 500L
    private const val HIGH_PEAK = 0.80f
    private const val LATE_HIGH = 0.25f
    private const val LATE_LOW = 0.08f
    private const val CALM_EVALS = 4
    private const val IDLE_RESET_MS = 3_000L
    private const val LATE_RESET_MS = 1_000L

    @Volatile
    var enabled = true

    @Volatile
    private var lastEval = 0L

    @Volatile
    private var lastFrame = 0L

    @Volatile
    private var lateRatio = 0f
    private var calm = 0

    /** Main-thread engine frame went through; [late] = it came after a missed vsync. */
    fun frame(late: Boolean) {
        val now = SystemClock.uptimeMillis()
        val idle = now - lastFrame
        lastFrame = now
        if (idle > LATE_RESET_MS) lateRatio = 0f
        if (idle > IDLE_RESET_MS && EngineFps.pressure > 0) step(0, 0f)
        lateRatio += ((if (late) 1f else 0f) - lateRatio) * 0.05f
        maybeEval()
    }

    fun maybeEval() {
        val now = SystemClock.uptimeMillis()
        if (now - lastEval < EVAL_MS) return
        synchronized(this) {
            if (now - lastEval < EVAL_MS) return
            lastEval = now
            evaluate()
        }
    }

    private fun evaluate() {
        val peak = EnginePool.peakRenderLoad()
        if (!enabled) {
            step(0, peak)
            return
        }
        // A busy worker alone is not lag: the blur thread also counts the time it waits for the GPU. Step down only
        // when frames on screen are really late.
        val hot = lateRatio > LATE_HIGH || (peak > HIGH_PEAK && lateRatio >= LATE_LOW)
        val cool = lateRatio < LATE_LOW
        when {
            hot -> {
                calm = 0
                step(EngineFps.pressure + 1, peak)
            }
            cool -> if (++calm >= CALM_EVALS) {
                calm = 0
                step(EngineFps.pressure - 1, peak)
            }
            else -> calm = 0
        }
    }

    private fun step(level: Int, peak: Float) {
        if (!EngineFps.setPressure(level)) return
        BackdropCapture.maxFps = EngineFps.effective
        GlassLog.i(
            "engine load: busiest thread ${(peak * 100).toInt()}%, late frames ${(lateRatio * 100).toInt()}% -> " +
                if (EngineFps.effective <= 0) "display rate" else "${EngineFps.effective} fps (step ${EngineFps.pressure})"
        )
    }
}
