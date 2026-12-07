package com.thunder.glass

import android.content.Context
import android.provider.Settings
import android.view.animation.Interpolator
import com.thunder.glass.internal.GlassLog

/**
 * App-open / close animation feel (QuickstepTransitionManager: the icon -> window zoom).
 *
 * The stock curves are cubic beziers. [AppAnimStyle] holds the presets (iOS spring, Snappy, Gentle, Silk, ...). The two
 * interpolators handed to the launcher are delegating ones: they look up the picked preset on every frame, so the choice in the
 * edit bar works at once. Every curve is eased in over its first 5 % ([soft]): the first frame of a launch is often late (the
 * launcher is busy starting the app) and a curve that starts at full speed turns that late frame into a visible jump.
 *
 * Hook (smali, QuickstepTransitionManager constructor): both loaded interpolators are passed through [GlassEngine.appOpenInterpolator]
 * / [GlassEngine.appOpenXInterpolator]. Switch: Settings.System `thunder_glass_launch_spring` (default 1, 0 = stock curves).
 * Close: the window flies back into the icon on a RectFSpringAnim (home gesture: SwipeUpAnimationLogic, back / 3-button:
 * QuickstepTransitionManager.getClosingWindowAnimators). [tuneClose] gives that spring the preset's feel (critically damped,
 * stiffness = (2 * omega)^2), so open and close are mirror images.
 */
internal object LaunchSpring {

    private const val SETTING = "thunder_glass_launch_spring"

    private fun enabled(context: Context): Boolean =
        Settings.System.getInt(context.contentResolver, SETTING, 1) != 0

    @Volatile
    private var on = true

    fun main(context: Context, stock: Interpolator): Interpolator {
        on = enabled(context)
        AppAnimStyle.load(context)
        return Dyn(false, stock)
    }

    fun x(context: Context, stock: Interpolator): Interpolator {
        AppAnimStyle.load(context)
        return Dyn(true, stock)
    }

    private const val CLOSE_DAMPING = 1f

    private var logged = false

    /**
     * Called with the RectFSpringAnim$SpringConfig right before the close animation is built. Sets every float / double field whose
     * name says stiffness or damping (stiffnessX/Y, rectStiffness, dampingX/Y: the class is package-private, so reflection).
     * The first time, all its fields are logged (`logcat -s ThunderGlass | grep spring`).
     */
    fun tuneClose(config: Any?) {
        if (config == null || !on) return
        val stiffness = AppAnimStyle.closeStiffness()
        if (stiffness <= 0f) return // Stock preset
        var c: Class<*>? = config.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                val n = f.name.lowercase()
                try {
                    f.isAccessible = true
                    if (!logged) GlassLog.i("spring field ${c.name}.${f.name}: ${f.type.simpleName} = ${f.get(config)}")
                    val v = when {
                        n.contains("stiff") -> stiffness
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

    /** 0 at t = 0, 1 from t = 0.05 on, smooth in between. */
    private fun soft(t: Float): Float {
        if (t >= 0.05f) return 1f
        if (t <= 0f) return 0f
        val u = t / 0.05f
        return u * u * (3f - 2f * u)
    }

    private class Dyn(private val xAxis: Boolean, private val stock: Interpolator) : Interpolator {
        override fun getInterpolation(t: Float): Float {
            if (!on) return stock.getInterpolation(t)
            val i = AppAnimStyle.current
            val curve = (if (xAxis) AppAnimStyle.curveX(i) else AppAnimStyle.curveY(i)) ?: return stock.getInterpolation(t)
            return curve.getInterpolation(t) * soft(t)
        }
    }
}
