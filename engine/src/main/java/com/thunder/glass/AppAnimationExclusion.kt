package com.thunder.glass

import android.os.SystemClock
import android.view.SurfaceControl
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps the layers of apps that are animating (opening AND closing, any mode) out of the glass backdrop.
 *
 * While an app opens / closes (scales, slides, swipe-up gesture, back gesture) its window is still part of the
 * display tree, so the backdrop capture used to include it and the glass (folder, dock, tiles ...) showed the
 * half-animated app behind itself, which looks broken. The app side reports the animation targets, we remember
 * their leashes and [BackdropCapture] adds them to the capture's exclude list.
 *
 * Switch: Settings.System `thunder_glass_exclude_app_close` (default 1, name kept for compatibility).
 */
object AppAnimationExclusion {

    // safety net if the "finished" hook is never called (a finger-driven gesture can last a few seconds)
    private const val MAX_AGE_MS = 4000L

    // a finish / cancel of the PREVIOUS animation can arrive right after the NEXT one started; it must not wipe the
    // leashes that were just added (that was a "sometimes it still shows" leak)
    private const val KEEP_FRESH_MS = 150L

    private val layers = ConcurrentHashMap<SurfaceControl, Long>()

    /** Bumped whenever a new leash is excluded: a capture that started before it still contains that app. */
    @Volatile
    var generation = 0
        private set

    /** RemoteAnimationTarget[] of the apps (legacy remote animation, recents / swipe-up, back). Every mode is kept. */
    fun onRemoteTargets(targets: Array<*>?) {
        if (targets == null) return
        for (target in targets) onRemoteTarget(target)
    }

    /** One RemoteAnimationTarget. */
    fun onRemoteTarget(target: Any?) {
        if (target == null) return
        add(target.field("leash") as? SurfaceControl)
    }

    /** TransitionInfo.getChanges() (shell transitions). Every change is kept. */
    fun onTransitionChanges(changes: Collection<*>?) {
        if (changes == null) return
        for (change in changes) {
            if (change == null) continue
            add(change.call("getLeash") as? SurfaceControl)
        }
    }

    fun add(leash: SurfaceControl?) {
        if (leash == null || !leash.isValid) return
        val isNew = layers.put(leash, SystemClock.uptimeMillis()) == null
        if (isNew) {
            generation++
            // take a fresh capture right now instead of waiting for the next pacing tick
            BackdropCapture.captureNow()
        }
    }

    /** True while an app is opening / closing (its leash is excluded). [BackdropCapture] slows down then. */
    fun isAnimating(): Boolean = layers.isNotEmpty()

    /** Animation finished (or cancelled): stop excluding. */
    fun clear() {
        val limit = SystemClock.uptimeMillis() - KEEP_FRESH_MS
        val iterator = layers.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value < limit) iterator.remove()
        }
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
