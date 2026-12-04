package com.thunder.glass

import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import com.thunder.glass.internal.field
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Open folder: premium page transition while the user scrolls the pages (setting `thunder_folder_page_style`):
 *   0 = plain slide (stock), 1 = cube (default: pages turn around the shared edge, soft shade), 2 = flip (old look).
 * Also tells the pill dots the exact page position, so the active pill slides with the finger.
 * At rest every distance is 0, so nothing is left behind.
 */
internal object FolderPageFx {

    private const val CUBE_ANGLE = 62f
    private const val FLIP_ANGLE = 62f
    private const val FLIP_MIN_SCALE = 0.90f
    private const val CUBE_MIN_ALPHA = 0.55f
    private const val FLIP_MIN_ALPHA = 0.25f
    private const val CUBE_DEPTH = 0.03f

    private class Fx(val folder: View, var style: Int)

    private val attached = WeakHashMap<ViewGroup, Fx>()
    private val configured = WeakHashMap<View, Boolean>()

    /** Call when a folder opens (Folder.animateOpen). Safe to call every time. */
    fun attach(folder: View) {
        val pager = folder.field("mContent") as? ViewGroup ?: return
        val style = try {
            Settings.System.getInt(folder.context.contentResolver, "thunder_folder_page_style", 1)
        } catch (_: Throwable) {
            1
        }
        val existing = attached[pager]
        if (existing != null) {
            existing.style = style
            FolderOpenDots.wake(folder)
            return
        }
        val fx = Fx(folder, style)
        attached[pager] = fx
        pager.setOnScrollChangeListener { v, scrollX, _, _, _ -> apply(v as ViewGroup, scrollX, fx) }
        apply(pager, pager.scrollX, fx)
        FolderOpenDots.wake(folder)
    }

    private fun apply(pager: ViewGroup, scrollX: Int, fx: Fx) {
        val w = pager.width
        if (w <= 0) return
        val n = pager.childCount

        // exact page position for the dots (pages sit side by side, so the first two give the pitch)
        if (n > 1) {
            val pitch = (pager.getChildAt(1).left - pager.getChildAt(0).left).toFloat()
            if (pitch > 0f) FolderOpenDots.onScroll(fx.folder, ((scrollX - pager.getChildAt(0).left) / pitch).coerceIn(0f, (n - 1).toFloat()))
        }

        val style = fx.style
        val centre = scrollX + w / 2f
        val density = pager.resources.displayMetrics.density
        for (i in 0 until n) {
            val c = pager.getChildAt(i)
            val o = ((c.left + c.width / 2f) - centre) / w
            val a = abs(o)
            if (style == 0 || a < 0.001f || a > 1.5f) {
                reset(c)
                continue
            }
            if (configured.put(c, true) == null) c.cameraDistance = density * 9000f
            val t = a.coerceAtMost(1f)
            val oc = o.coerceIn(-1f, 1f)
            if (style == 1) {
                // cube: the page turns around the edge it shares with the page in the middle
                c.pivotX = if (o < 0f) c.width.toFloat() else 0f
                c.pivotY = c.height / 2f
                c.rotationY = -oc * CUBE_ANGLE
                val sc = 1f - CUBE_DEPTH * t
                c.scaleX = sc
                c.scaleY = sc
                c.alpha = 1f - (1f - CUBE_MIN_ALPHA) * t * t
            } else {
                c.pivotX = c.width / 2f
                c.pivotY = c.height / 2f
                c.rotationY = -oc * FLIP_ANGLE
                val sc = 1f - (1f - FLIP_MIN_SCALE) * t
                c.scaleX = sc
                c.scaleY = sc
                c.alpha = 1f - (1f - FLIP_MIN_ALPHA) * t * t
            }
        }
    }

    private fun reset(c: View) {
        if (c.rotationY != 0f) c.rotationY = 0f
        if (c.scaleX != 1f) {
            c.scaleX = 1f
            c.scaleY = 1f
        }
        if (c.alpha != 1f) c.alpha = 1f
    }
}
