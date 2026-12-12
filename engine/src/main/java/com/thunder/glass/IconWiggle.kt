package com.thunder.glass

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import com.thunder.glass.internal.call
import java.util.WeakHashMap
import kotlin.math.PI
import kotlin.math.sin

/**
 * iOS-style wiggle of the home screen icons while the edit bar is open (edit mode).
 *
 * Only the icons (BubbleTextView, FolderIcon) of the page in the middle and its two neighbours wiggle; widgets stay still.
 * Every icon has its own phase and every second one turns the other way, so the page looks alive rather than marching.
 * It only uses `View.rotation` (a RenderNode property: no re-draw, GPU only) and it runs ONLY while the edit bar is open:
 * [start] from the edit bar opening, [stop] from its closing puts every icon back at 0 degrees.
 */
internal object IconWiggle {

    private const val AMPLITUDE = 1.7f // degrees
    private const val PERIOD_MS = 240f // one back-and-forth
    private const val RAMP_MS = 380f // the wiggle fades in so the icons don't jump
    private const val RECOLLECT_MS = 250L // pages / icons can change (page swipe, drop), look again this often

    private var ws: ViewGroup? = null
    private val gate = FrameGate()
    private var anim: ValueAnimator? = null
    private var startedAt = 0L
    private var collectedAt = 0L
    private var icons = ArrayList<View>()
    private val seen = WeakHashMap<View, Boolean>()

    private val isIcon = object : ClassValue<Boolean>() {
        override fun computeValue(type: Class<*>): Boolean {
            var c: Class<*>? = type
            while (c != null) {
                if (c.name == "com.android.launcher3.BubbleTextView" || c.name == "com.android.launcher3.folder.FolderIcon") return true
                c = c.superclass
            }
            return false
        }
    }

    fun start(workspace: View?) {
        stop()
        val g = workspace as? ViewGroup ?: return
        ws = g
        startedAt = SystemClock.uptimeMillis()
        collectedAt = 0L
        gate.reset()
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000L
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { tick() }
            start()
        }
    }

    fun stop() {
        anim?.cancel()
        anim = null
        for (v in seen.keys.toList()) v.rotation = 0f
        seen.clear()
        icons = ArrayList()
        ws = null
    }

    private fun collect(g: ViewGroup) {
        val next = ArrayList<View>()
        val cur = (g.call("getCurrentPage") as? Int) ?: 0
        for (i in (cur - 1)..(cur + 1)) {
            if (i < 0 || i >= g.childCount) continue
            val box = g.getChildAt(i).call("getShortcutsAndWidgets") as? ViewGroup ?: continue
            for (k in 0 until box.childCount) {
                val v = box.getChildAt(k)
                if (isIcon.get(v.javaClass)) next += v
            }
        }
        // icons that left the three pages stand still again
        for (v in icons) if (v !in next) {
            v.rotation = 0f
            seen.remove(v)
        }
        icons = next
    }

    private fun tick() {
        val g = ws ?: return
        // the wiggle is the only thing that runs forever in edit mode: engine frame rate (30 fps), every icon is touched once per frame
        if (!gate.passNow()) return
        val now = SystemClock.uptimeMillis()
        if (now - collectedAt > RECOLLECT_MS) {
            collectedAt = now
            collect(g)
        }
        val ramp = ((now - startedAt) / RAMP_MS).coerceIn(0f, 1f)
        val t = now / PERIOD_MS
        for (v in icons) {
            val id = System.identityHashCode(v)
            val phase = (id and 1023) / 1024f
            val dir = if ((id shr 10) and 1 == 0) 1f else -1f
            v.rotation = dir * ramp * AMPLITUDE * sin(2.0 * PI * (t + phase)).toFloat()
            seen[v] = true
        }
    }
}
