package com.thunder.glass

import android.os.SystemClock
import android.view.SurfaceControl
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps the layer of a CLOSING app out of the glass backdrop.
 *
 * While an app closes (shrinks / slides back to its icon) its window is still part of the display tree, so the
 * backdrop capture used to include it and the glass (folder, dock, tiles ...) showed the half-closed app behind
 * itself, which looks broken. The app side reports the animation targets, we remember the closing leashes and
 * [BackdropCapture] adds them to the capture's exclude list.
 *
 * Switch: Settings.System `thunder_glass_exclude_app_close` (default 1).
 */
object AppAnimationExclusion {

    // RemoteAnimationTarget.MODE_CLOSING
    private const val MODE_CLOSING = 1

    // WindowManager.TRANSIT_CLOSE / TRANSIT_TO_BACK (TransitionInfo.Change.getMode)
    private const val TRANSIT_CLOSE = 2
    private const val TRANSIT_TO_BACK = 4

    // safety net if the "finished" hook is never called: no app animation lasts this long
    private const val MAX_AGE_MS = 2000L

    private val layers = ConcurrentHashMap<SurfaceControl, Long>()

    /** RemoteAnimationTarget[] of the apps (legacy remote animation). Only closing targets are kept. */
    fun onRemoteTargets(targets: Array<*>?) {
        if (targets == null) return
        for (target in targets) {
            if (target == null) continue
            val mode = target.field("mode") as? Int ?: continue
            if (mode != MODE_CLOSING) continue
            add(target.field("leash") as? SurfaceControl)
        }
    }

    /** TransitionInfo.getChanges() (shell transitions). Only close / to-back changes are kept. */
    fun onTransitionChanges(changes: Collection<*>?) {
        if (changes == null) return
        for (change in changes) {
            if (change == null) continue
            val mode = change.call("getMode") as? Int ?: continue
            if (mode != TRANSIT_CLOSE && mode != TRANSIT_TO_BACK) continue
            add(change.call("getLeash") as? SurfaceControl)
        }
    }

    fun add(leash: SurfaceControl?) {
        if (leash == null || !leash.isValid) return
        layers[leash] = SystemClock.uptimeMillis()
    }

    /** Animation finished (or cancelled): stop excluding. */
    fun clear() {
        layers.clear()
    }

    /** Called by [BackdropCapture] for every capture. */
    fun collect(out: MutableCollection<SurfaceControl>) {
        if (layers.isEmpty()) return
        if (!ModulePrefs.boolean("exclude_app_close", true)) return
        val now = SystemClock.uptimeMillis()
        val iterator = layers.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.key.isValid || now - entry.value > MAX_AGE_MS) {
                iterator.remove()
            } else {
                out.add(entry.key)
            }
        }
    }
}
