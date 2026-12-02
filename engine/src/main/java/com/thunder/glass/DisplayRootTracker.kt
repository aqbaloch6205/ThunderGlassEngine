package com.thunder.glass

import android.util.SparseArray
import android.view.SurfaceControl
import com.thunder.glass.internal.field
import java.lang.ref.WeakReference

/**
 * Gives ScreenCaptureBridge the display root layer (cleaner capture than whole-display capture).
 * Hook RootDisplayAreaOrganizer.onDisplayAreaAppeared (after) and call GlassEngine.onDisplayAreaAppeared(this).
 */
object DisplayRootTracker {

    private const val LEASHES = "mLeashes"

    @Volatile
    private var organizer: WeakReference<Any>? = null

    fun onAppeared(target: Any) {
        organizer = WeakReference(target)
        ScreenCaptureBridge.rootLayer = ::leash
    }

    private fun leash(displayId: Int): SurfaceControl? = try {
        (organizer?.get()?.field(LEASHES) as? SparseArray<*>)?.get(displayId) as? SurfaceControl
    } catch (_: Throwable) {
        null
    }
}
