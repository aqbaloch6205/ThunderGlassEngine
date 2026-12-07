package com.thunder.glass

import android.content.Context
import android.provider.Settings
import android.view.animation.Interpolator
import com.thunder.glass.internal.GlassLog
import kotlin.math.exp

/**
 * App-open animation feel (QuickstepTransitionManager: the icon -> window zoom).
 *
 * The stock curves are cubic beziers. These are a critically damped spring: it leaves the icon fast (initial speed = [FAST_START] of
 * the spring's own stiffness) and then lands softly, like the iOS app open. No overshoot (the window never gets bigger than the
 * screen). The X axis uses a slightly softer spring so the window travels on a small arc instead of a straight line, like stock.
 *
 * Hook (smali, QuickstepTransitionManager constructor): both loaded interpolators are passed through [GlassEngine.appOpenInterpolator]
 * / [GlassEngine.appOpenXInterpolator]. Switch: Settings.System `thunder_glass_launch_spring` (default 1, 0 = stock curves).
 * Close: the window flies back into the icon on a RectFSpringAnim. [tuneClose] gives that spring the SAME feel as the open one
 * (critically damped, stiffness = OMEGA^2 / duration^2), so open and close are mirror images.
 */
internal object LaunchSpring {

    private const val SETTING = "thunder_glass_launch_spring"

    private const val OMEGA = 7.5f // stiffness: higher = shorter tail
    private const val FAST_START = 0.55f // 0..1: how much of OMEGA the animation starts with
    private const val OMEGA_X = 6.2f
    private const val FAST_START_X = 0.4f

    private fun enabled(context: Context): Boolean =
        Settings.System.getInt(context.contentResolver, SETTING, 1) != 0

    @Volatile
    private var on = true

    fun main(context: Context, stock: Interpolator): Interpolator {
        on = enabled(context)
        return if (on) Spring(OMEGA, FAST_START) else stock
    }

    fun x(context: Context, stock: Interpolator): Interpolator =
        if (enabled(context)) Spring(OMEGA_X, FAST_START_X) else stock

    // open: normalized omega 7.5 over ~0.5 s  =>  w = 15 rad/s  =>  stiffness = w^2 = 225, damping ratio 1 (critical)
    private const val CLOSE_STIFFNESS = 225f
    private const val CLOSE_DAMPING = 1f

    private var logged = false

    /**
     * Called with the RectFSpringAnim$SpringConfig right before the close animation is built. Sets every float / double field whose
     * name says stiffness or damping (a best effort: the class is not visible here). The first time, all its fields are logged
     * (`logcat -s ThunderGlass | grep spring`), so the exact names can be checked.
     */
    fun tuneClose(config: Any?) {
        if (config == null || !on) return
        var c: Class<*>? = config.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                val n = f.name.lowercase()
                try {
                    f.isAccessible = true
                    if (!logged) GlassLog.i("spring field ${c.name}.${f.name}: ${f.type.simpleName} = ${f.get(config)}")
                    val v = when {
                        n.contains("stiff") -> CLOSE_STIFFNESS
                        n.contains("damp") -> CLOSE_DAMPING
                        else -> continue
                    }
                    when (f.type) {
                        java.lang.Float.TYPE -> f.setFloat(config, v)
                        java.lang.Double.TYPE -> f.setDouble(config, v.toDouble())
                    }
                } catch (_: Throwable) {
                }
            }
            c = c.superclass
        }
        logged = true
    }

    /** x(t) = 1 - (1 + b t) e^(-w t), b = w (1 - fastStart); rescaled so that x(1) = 1 exactly. Monotonic for fastStart in 0..1. */
    private class Spring(private val w: Float, fastStart: Float) : Interpolator {
        private val b = w * (1f - fastStart.coerceIn(0f, 1f))
        private val end = 1f - (1f + b) * exp(-w)

        override fun getInterpolation(t: Float): Float {
            val x = t.coerceIn(0f, 1f)
            return (1f - (1f + b * x) * exp(-w * x)) / end
        }
    }
}
