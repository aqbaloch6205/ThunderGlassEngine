package com.thunder.glass

import android.content.Context
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import kotlin.math.exp

/**
 * The app open / close "feel" presets (edit bar -> App animation). A preset is a pair of curves (the window's size / vertical
 * travel and its horizontal travel) plus the stiffness the close spring gets, so open and close always match.
 * The window itself still travels icon <-> screen like stock: a preset changes how it moves, not where it goes.
 *
 * The launcher builds its interpolators once at start, so [LaunchSpring] hands out one delegating interpolator that asks
 * [current] on every frame: picking a preset works at once, no restart.
 */
internal object AppAnimStyle {

    const val STOCK = 8
    const val DEFAULT = 0
    const val COUNT = 9

    val NAMES = arrayOf("iOS", "Snappy", "Gentle", "Silk", "Pop", "Cinematic", "Glide", "Float", "Stock")

    private const val FILE = "thunder_glass_transition"
    private const val KEY = "app_anim_style"

    @Volatile
    var current = DEFAULT
        private set

    @Volatile
    private var loaded = false

    // size / vertical curve
    private val curvesY: Array<Interpolator?> = arrayOf(
        Spring(7.5f, 0.55f),
        Spring(10f, 0.70f),
        Spring(5.5f, 0.35f),
        PathInterpolator(0.40f, 0f, 0.20f, 1f),
        Spring(12f, 0.85f),
        PathInterpolator(0.70f, 0f, 0.15f, 1f),
        PathInterpolator(0.22f, 1f, 0.36f, 1f),
        Spring(4.5f, 0.20f),
        null
    )

    // horizontal curve: a little softer, so the window travels on a small arc
    private val curvesX: Array<Interpolator?> = arrayOf(
        Spring(6.2f, 0.40f),
        Spring(8.5f, 0.60f),
        Spring(4.8f, 0.25f),
        PathInterpolator(0.45f, 0f, 0.25f, 1f),
        Spring(10f, 0.75f),
        PathInterpolator(0.75f, 0f, 0.20f, 1f),
        PathInterpolator(0.16f, 1f, 0.30f, 1f),
        Spring(4f, 0.10f),
        null
    )

    // normalized omega of each preset; the close spring stiffness is (2 * omega)^2 for the ~0.5 s the open takes
    private val omega = floatArrayOf(7.5f, 10f, 5.5f, 6.5f, 12f, 5.5f, 9f, 4.5f, 0f)

    fun load(context: Context?) {
        if (loaded) return
        loaded = true
        current = try {
            context?.getSharedPreferences(FILE, Context.MODE_PRIVATE)?.getInt(KEY, DEFAULT) ?: DEFAULT
        } catch (_: Throwable) {
            DEFAULT
        }.coerceIn(0, COUNT - 1)
    }

    fun set(context: Context, index: Int) {
        val i = index.coerceIn(0, COUNT - 1)
        loaded = true
        current = i
        try {
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY, i).apply()
        } catch (_: Throwable) {
        }
    }

    fun curveY(i: Int): Interpolator? = curvesY[i.coerceIn(0, COUNT - 1)]

    fun curveX(i: Int): Interpolator? = curvesX[i.coerceIn(0, COUNT - 1)]

    /** 0 = stock close (leave the config alone). */
    fun closeStiffness(): Float {
        val w = omega[current.coerceIn(0, COUNT - 1)]
        return if (w <= 0f) 0f else 4f * w * w
    }

    /**
     * x(t) = 1 - (1 + b t) e^(-w t), b = w (1 - fastStart); rescaled so that x(1) = 1 exactly. Monotonic for fastStart in 0..1.
     * No overshoot: the window never gets bigger than the screen.
     */
    private class Spring(private val w: Float, fastStart: Float) : Interpolator {
        private val b = w * (1f - fastStart.coerceIn(0f, 1f))
        private val end = 1f - (1f + b) * exp(-w)

        override fun getInterpolation(t: Float): Float {
            val x = t.coerceIn(0f, 1f)
            return (1f - (1f + b * x) * exp(-w * x)) / end
        }
    }
}
