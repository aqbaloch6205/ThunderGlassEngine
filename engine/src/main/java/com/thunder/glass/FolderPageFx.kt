package com.thunder.glass

import android.view.View
import android.view.ViewGroup
import com.thunder.glass.internal.field
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Open folder: the pages flip in 3D while the user scrolls them (same family as the closed-folder page flip).
 * Hooks the folder's pager scroll, so every page is turned, faded and scaled by its distance from the centre.
 * At rest every distance is 0, so nothing is left behind.
 */
internal object FolderPageFx {

    private const val MAX_ANGLE = 62f
    private const val MIN_SCALE = 0.90f
    private const val MIN_ALPHA = 0.25f

    private val attached = WeakHashMap<ViewGroup, Boolean>()

    /** Call when a folder opens (Folder.animateOpen). Safe to call every time. */
    fun attach(folder: View) {
        val pager = folder.field("mContent") as? ViewGroup ?: return
        if (attached.put(pager, true) == true) return
        pager.setOnScrollChangeListener { v, scrollX, _, _, _ -> apply(v as ViewGroup, scrollX) }
        apply(pager, pager.scrollX)
    }

    private fun apply(pager: ViewGroup, scrollX: Int) {
        val w = pager.width
        if (w <= 0) return
        val centre = scrollX + w / 2f
        val density = pager.resources.displayMetrics.density
        for (i in 0 until pager.childCount) {
            val c = pager.getChildAt(i)
            val o = ((c.left + c.width / 2f) - centre) / w
            val a = abs(o)
            if (a < 0.001f || a > 1.5f) {
                if (c.rotationY != 0f) c.rotationY = 0f
                if (c.scaleX != 1f) {
                    c.scaleX = 1f
                    c.scaleY = 1f
                }
                if (c.alpha != 1f) c.alpha = 1f
                continue
            }
            val t = a.coerceAtMost(1f)
            c.cameraDistance = density * 9000f
            c.pivotX = c.width / 2f
            c.pivotY = c.height / 2f
            c.rotationY = -o.coerceIn(-1f, 1f) * MAX_ANGLE
            val sc = 1f - (1f - MIN_SCALE) * t
            c.scaleX = sc
            c.scaleY = sc
            c.alpha = 1f - (1f - MIN_ALPHA) * t * t
        }
    }
}
