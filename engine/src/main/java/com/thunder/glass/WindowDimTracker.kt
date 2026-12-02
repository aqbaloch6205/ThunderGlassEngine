package com.thunder.glass

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import com.thunder.glass.internal.Guard

/** Hook ViewRootImpl.setView (before) and call GlassEngine.onWindowAdded(view, params). */
object WindowDimTracker {

    private const val ATTACH_TIMEOUT_MS = 1000L
    private const val DIM_FADE_MS = 350L

    private val mainHandler = Handler(Looper.getMainLooper())

    fun onWindowAdded(root: View, params: WindowManager.LayoutParams) {
        Guard.run("WindowDimTracker.window", Unit) { track(root, params) }
    }

    private fun track(root: View, params: WindowManager.LayoutParams) {
        if (!GlassConfig.isActive || Looper.myLooper() != Looper.getMainLooper()) return
        if (params.type < WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW) return
        if (params.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND == 0 || params.dimAmount <= 0f) return
        ViewGlass.hold(root)
        root.addOnAttachStateChangeListener(DimWindowRelease { window -> releaseLater(window) })
        mainHandler.postDelayed({ if (!root.isAttachedToWindow) ViewGlass.release(root) }, ATTACH_TIMEOUT_MS)
    }

    private fun releaseLater(window: View) {
        mainHandler.postDelayed({ Guard.run("WindowDimTracker.release", Unit) { ViewGlass.release(window) } }, DIM_FADE_MS)
    }
}
