package com.thunder.glass

/**
 * One frame rate for the whole engine: glass capture, unlock effects, glass redraws and AOD animations all read it.
 *
 * Default is [DEFAULT] (30 fps). Change it with `settings put system thunder_glass_engine_fps <n>`;
 * 0 = no engine cap (follow the display). Battery saver / thermal / performance mode can only lower it further.
 */
internal object EngineFps {

    const val DEFAULT = 30
    private const val MIN = 10
    private const val MAX = 240

    /** Frame length in nanoseconds for the rate in force now; 0 = no cap. */
    @Volatile
    var intervalNanos = 1_000_000_000L / DEFAULT
        private set

    /** The rate in force now (after power / thermal limits and the load step); 0 = no cap. */
    @Volatile
    var effective = DEFAULT
        private set

    /** Load step set by [EngineGovernor]: 0 = full rate, 1 and 2 = a bit lower because the engine cannot keep up. */
    @Volatile
    var pressure = 0
        private set

    @Volatile
    private var base = DEFAULT
    private val STEP_SCALE = floatArrayOf(1f, 0.8f, 0.67f)
    private const val FLOOR = 15

    /** What the user asked for (before power / thermal limits). */
    fun configured(): Int {
        val value = ModulePrefs.int(PrefKeys.ENGINE_FPS, DEFAULT)
        return if (value <= 0) 0 else value.coerceIn(MIN, MAX)
    }

    /** Called by [CapturePacing] with the final rate. */
    fun limit(fps: Int) {
        base = fps
        recompute()
    }

    /** @return true when the step changed. An uncapped engine (0) is never stepped down. */
    fun setPressure(level: Int): Boolean {
        val next = level.coerceIn(0, STEP_SCALE.size - 1)
        if (next == pressure) return false
        pressure = next
        recompute()
        return true
    }

    private fun recompute() {
        val b = base
        val fps = if (b <= 0) 0 else maxOf(Math.round(b * STEP_SCALE[pressure]), minOf(b, FLOOR))
        effective = fps
        intervalNanos = if (fps <= 0) 0L else 1_000_000_000L / fps
    }

    /** The lower of two rates where 0 means "no cap". */
    fun lower(a: Int, b: Int): Int = when {
        a <= 0 -> b
        b <= 0 -> a
        else -> minOf(a, b)
    }
}

/**
 * Update listener for animations that touch many views or redraw something heavy: it runs at the engine frame rate
 * (30 fps by default). The first and the last frame always run, so the end state is exact. Only for listeners that
 * set absolute values from the animated fraction / value (not ones that add up deltas).
 */
internal fun android.animation.ValueAnimator.addEngineUpdateListener(block: (android.animation.ValueAnimator) -> Unit) {
    val gate = FrameGate()
    addUpdateListener { animator -> if (gate.passNow() || animator.animatedFraction >= 1f) block(animator) }
}

/**
 * Lets one frame in [EngineFps] through and skips the vsyncs between. Each frame loop owns one,
 * so two loops never starve each other. Not thread safe: use it from the thread that owns the loop.
 */
internal class FrameGate {

    private var last = Long.MIN_VALUE

    fun pass(nowNanos: Long): Boolean {
        val interval = EngineFps.intervalNanos
        if (interval <= 0L) {
            last = nowNanos
            return true
        }
        val first = last == Long.MIN_VALUE
        val gap = if (first) 0L else nowNanos - last
        if (!first && gap < interval - TOLERANCE) return false
        last = nowNanos
        // a gap of more than 1.6 frames inside a running animation = the main thread missed a vsync
        EngineGovernor.frame(gap > interval * 8 / 5 && gap < IDLE_NANOS)
        return true
    }

    fun passNow(): Boolean = pass(System.nanoTime())

    fun reset() {
        last = Long.MIN_VALUE
    }

    private companion object {
        /** A 30 fps loop on a 60 Hz panel must pass every second vsync even when the clock jitters by a millisecond or two. */
        const val TOLERANCE = 3_000_000L
        const val IDLE_NANOS = 250_000_000L
    }
}
