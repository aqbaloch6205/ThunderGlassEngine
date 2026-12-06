package com.thunder.glass

import android.content.Context
import android.view.View
import android.view.ViewGroup
import com.thunder.glass.internal.call
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Home screen page transition (the look of the pages while you swipe between them).
 *
 * The style is picked in the home edit bar ("Transition" button) and kept in the launcher's own preferences
 * (`thunder_glass_transition`, key `style`). Styles:
 *   0 Slide (stock)   1 Cube   2 Flip   3 Stack   4 Zoom   5 Coverflow   6 Accordion   7 Stagger
 *
 * Hook (smali): `Workspace.onScrollChanged` (end) -> `GlassEngine.onWorkspaceScrolled(this)`.
 * All the maths is in [compute] and is shared with the live previews in [TransitionPicker], so what the preview shows is
 * exactly what the pages do. At rest every distance is 0 / 1 page, so a touched page is always put back (see [reset]).
 */
internal object WorkspaceFx {

    const val SLIDE = 0
    const val CUBE = 1
    const val FLIP = 2
    const val STACK = 3
    const val ZOOM = 4
    const val COVERFLOW = 5
    const val ACCORDION = 6
    const val STAGGER = 7
    const val COUNT = 8

    val NAMES = arrayOf("Slide", "Cube", "Flip", "Stack", "Zoom", "Coverflow", "Accordion", "Stagger")

    /** Set by the edit bar while it moves pages around itself (page removal), so the two never fight over a page. */
    @Volatile
    var paused = false

    private const val FILE = "thunder_glass_transition"
    private const val KEY = "style"

    @Volatile
    private var cached = -1

    fun current(context: Context?): Int {
        val c = cached
        if (c >= 0) return c
        val v = try {
            context?.getSharedPreferences(FILE, Context.MODE_PRIVATE)?.getInt(KEY, SLIDE) ?: SLIDE
        } catch (_: Throwable) {
            SLIDE
        }.coerceIn(0, COUNT - 1)
        cached = v
        return v
    }

    fun setStyle(context: Context, style: Int) {
        val s = style.coerceIn(0, COUNT - 1)
        cached = s
        if (touched.isNotEmpty() || touchedKids.isNotEmpty()) resetAll()
        try {
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY, s).apply()
        } catch (_: Throwable) {
        }
    }

    /** Result of [compute]: how one page (or one preview page) is drawn at distance `o`. */
    class P {
        @JvmField var rotY = 0f
        @JvmField var sx = 1f
        @JvmField var sy = 1f
        @JvmField var a = 1f
        @JvmField var tx = 0f // pixels
        @JvmField var tz = 0f // dp (z order only)
        @JvmField var pivot = 0.5f // 0 = left edge, 0.5 = centre, 1 = right edge
        @JvmField var rowLag = 0f // Stagger: pixels the LOWEST row trails behind the page (the top row trails 0)
    }

    private const val CUBE_ANGLE = 68f
    private const val COVER_ANGLE = 52f

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * @param o distance from the middle in page pitches (negative = page on the left, 1 = one page away)
     * @param w page width in pixels
     * @param leaving true for the page the swipe started on (Stack uses it to decide which page stays behind)
     * @param dir +1 when the pages travel to the left (swipe towards the next page), -1 when they travel to the right
     */
    fun compute(style: Int, o: Float, w: Float, leaving: Boolean, dir: Float, p: P) {
        p.rotY = 0f; p.sx = 1f; p.sy = 1f; p.a = 1f; p.tx = 0f; p.tz = 0f; p.pivot = 0.5f; p.rowLag = 0f
        val t = abs(o).coerceAtMost(1f)
        val oc = o.coerceIn(-1f, 1f)
        when (style) {
            CUBE -> {
                // pages turn around the edge they share with the page in the middle, soft shade on the far one
                p.pivot = if (o < 0f) 1f else 0f
                p.rotY = -oc * CUBE_ANGLE
                val sc = 1f - 0.03f * t
                p.sx = sc; p.sy = sc
                p.a = 1f - 0.45f * t * t
            }
            FLIP -> {
                // pages lie on top of each other and turn like the two sides of a card; edge-on at half way
                p.tx = -o * w
                p.rotY = -oc * 180f
                p.a = 1f - smooth(0.40f, 0.52f, t)
            }
            STACK -> {
                // the page you leave stays behind (slower, smaller, darker); the new one slides over it
                if (leaving) {
                    p.tx = -o * w * 0.7f
                    val sc = 1f - 0.10f * t
                    p.sx = sc; p.sy = sc
                    p.a = 1f - 0.55f * t
                } else {
                    p.tz = 2f
                }
            }
            ZOOM -> {
                // pages sink into the screen and cross-fade
                p.tx = -o * w * 0.5f
                val sc = 1f - 0.30f * t
                p.sx = sc; p.sy = sc
                p.a = 1f - t
            }
            COVERFLOW -> {
                p.tx = -o * w * 0.22f
                p.rotY = -oc * COVER_ANGLE
                val sc = 1f - 0.18f * t
                p.sx = sc; p.sy = sc
                p.a = 1f - 0.30f * t
                p.tz = (1f - t)
            }
            ACCORDION -> {
                // the page squeezes towards the edge it shares with the middle one
                p.pivot = if (o < 0f) 1f else 0f
                p.sx = 1f - 0.55f * t
                p.sy = 1f - 0.05f * t
                p.a = 1f - 0.40f * t
            }
            STAGGER -> {
                // every row of icons follows a little later than the one above it: the page bends like a wave
                p.rowLag = t * w * 0.45f * dir
            }
        }
    }

    private val touched = WeakHashMap<View, Boolean>()
    private val touchedKids = WeakHashMap<View, Boolean>()
    private val tmp = P()

    /** Called on every scroll frame of the workspace. */
    fun onScroll(ws: View) {
        if (paused) return
        val g = ws as? ViewGroup ?: return
        val w = g.width
        val n = g.childCount
        if (w <= 0 || n == 0) return
        val style = current(g.context)
        if (style == SLIDE) {
            if (touched.isNotEmpty() || touchedKids.isNotEmpty()) resetAll()
            return
        }
        val pitch = if (n > 1) (g.getChildAt(1).left - g.getChildAt(0).left).toFloat().coerceAtLeast(w.toFloat()) else w.toFloat()
        val centre = g.scrollX + w / 2f
        val cur = (g.call("getCurrentPage") as? Int) ?: -1
        var dir = 1f
        if (cur in 0 until n) {
            val cc = g.getChildAt(cur)
            if (((cc.left + cc.width / 2f) - centre) > 0f) dir = -1f
        }
        val density = g.resources.displayMetrics.density
        for (i in 0 until n) {
            val c = g.getChildAt(i)
            val o = ((c.left + c.width / 2f) - centre) / pitch
            val a = abs(o)
            if (a < 0.002f || a > 0.995f || c.width <= 0) {
                reset(c)
                continue
            }
            compute(style, o, c.width.toFloat(), i == cur, dir, tmp)
            if (touched.put(c, true) == null) c.cameraDistance = density * 9000f
            c.pivotX = c.width * tmp.pivot
            c.pivotY = c.height / 2f
            c.rotationY = tmp.rotY
            c.scaleX = tmp.sx
            c.scaleY = tmp.sy
            c.alpha = tmp.a
            c.translationX = tmp.tx
            c.translationZ = tmp.tz * density
            if (style == STAGGER) staggerRows(c, tmp) else if (touchedKids.isNotEmpty()) resetKids(c)
        }
    }

    private fun staggerRows(page: View, p: P) {
        val box = page.call("getShortcutsAndWidgets") as? ViewGroup ?: return
        val h = box.height.toFloat().coerceAtLeast(1f)
        for (k in 0 until box.childCount) {
            val v = box.getChildAt(k)
            val row = ((v.top + v.height / 2f) / h).coerceIn(0f, 1f)
            // the top row travels with the page (0), the bottom row trails the most
            v.translationX = p.rowLag * row
            touchedKids[v] = true
        }
    }

    private fun resetKids(page: View) {
        val box = page.call("getShortcutsAndWidgets") as? ViewGroup ?: return
        for (k in 0 until box.childCount) {
            val v = box.getChildAt(k)
            if (touchedKids.remove(v) != null) v.translationX = 0f
        }
    }

    /** Puts a page back exactly as the launcher has it. Only touches pages this class changed. */
    private fun reset(c: View) {
        if (touched.remove(c) != null) {
            c.rotationY = 0f
            c.scaleX = 1f
            c.scaleY = 1f
            c.alpha = 1f
            c.translationX = 0f
            c.translationZ = 0f
            c.pivotX = c.width / 2f
        }
        if (touchedKids.isNotEmpty()) resetKids(c)
    }

    private fun resetAll() {
        for (v in touched.keys.toList()) reset(v)
        for (v in touchedKids.keys.toList()) {
            v.translationX = 0f
        }
        touchedKids.clear()
        touched.clear()
    }

    /** Drops everything this class changed (edit bar closing, style switched off). */
    fun release() = resetAll()
}
