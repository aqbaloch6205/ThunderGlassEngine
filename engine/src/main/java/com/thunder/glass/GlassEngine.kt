package com.thunder.glass

import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.SurfaceControl
import android.view.View
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.Guard
import java.util.WeakHashMap
import java.util.function.IntFunction

/**
 * Public entry point. Everything here is static and uses only Java/Android types,
 * so smali hooks can call it directly, e.g.
 *
 *     invoke-static {p0, v0}, Lcom/thunder/glass/GlassEngine;->attach(Landroid/view/View;Ljava/lang/String;)V
 */
object GlassEngine {

    private const val TAG = "GlassEngine"

    private class Attached(val original: Drawable?, val glass: ViewGlassDrawable, val wrapper: Drawable)

    private val attached = WeakHashMap<View, Attached>()
    private var listening = false

    /** Safe to call many times. attach() calls it for you. */
    @JvmStatic
    fun init(view: View) {
        Guard.run(TAG, Unit) {
            GlassPrefs.init(view.context)
            if (!listening) {
                listening = true
                GlassPrefs.addListener { invalidateAll() }
            }
        }
    }

    /** Puts live glass behind [view]'s content, on top of its current background (used as the shape). */
    @JvmStatic
    fun attach(view: View, surface: String) {
        Guard.run(TAG, Unit) {
            init(view)
            if (attached.containsKey(view)) return@run
            val original = view.background
            val glass = ViewGlassDrawable(view, original) { paramsFor(view, surface) }
            val wrapper = LayerDrawable(arrayOf<Drawable>(glass, original ?: android.graphics.drawable.ColorDrawable(0)))
            attached[view] = Attached(original, glass, wrapper)
            view.background = wrapper
        }
    }

    @JvmStatic
    fun detach(view: View) {
        Guard.run(TAG, Unit) {
            val entry = attached.remove(view) ?: return@run
            if (view.background === entry.wrapper) view.background = entry.original
        }
    }

    @JvmStatic
    fun isEnabled(surface: String): Boolean = GlassPrefs.surface(surface).enabled

    /**
     * For hosts that draw themselves (a Compose draw modifier, a custom View.onDraw).
     * [left]/[top] are relative to [view]; [radii] has 8 values (x,y per corner).
     */
    @JvmStatic
    fun drawRegion(
        view: View,
        canvas: Canvas,
        surface: String,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radii: FloatArray
    ): Boolean = Guard.run(TAG, false) {
        init(view)
        val p = GlassPrefs.surface(surface)
        if (!p.enabled) return@run false
        ViewGlass.drawView(view, canvas, left, top, width, height, radii, p.blurDp * density(view), p.tint, p.style)
    }

    /** Optional: a later SystemUI hook can supply the display root layer for cleaner capture. */
    @JvmStatic
    fun setRootLayerProvider(provider: IntFunction<SurfaceControl?>?) {
        ScreenCaptureBridge.rootLayer = provider?.let { p -> { id: Int -> p.apply(id) } }
    }

    /** Main-thread callback after each new backdrop frame (lets Compose hosts invalidate). */
    @JvmStatic
    fun addFrameListener(listener: Runnable) = ViewGlass.addFrameListener(listener)

    @JvmStatic
    fun setDebug(enabled: Boolean) {
        GlassLog.debug = enabled
    }

    private fun paramsFor(view: View, surface: String): ViewGlassParams {
        val p = GlassPrefs.surface(surface)
        // disabled surfaces get a fully transparent param set via rimOnly=true + zero rim
        return if (p.enabled) {
            ViewGlassParams(p.blurDp * density(view), p.style, dim = p.tint)
        } else {
            ViewGlassParams(0f, LiquidGlassStyle(rim = 0f, reflection = 0f), rimOnly = true)
        }
    }

    private fun density(view: View) = view.resources.displayMetrics.density

    private fun invalidateAll() {
        val views = synchronized(attached) { attached.keys.toList() }
        views.forEach { it.invalidate() }
        ViewGlass.requestFrame()
    }
}
