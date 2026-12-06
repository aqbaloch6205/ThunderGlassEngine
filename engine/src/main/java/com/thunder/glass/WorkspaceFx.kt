package com.thunder.glass

import android.content.Context
import android.view.View
import android.view.ViewGroup
import com.thunder.glass.internal.call
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Home screen page transition (the look of the pages while you swipe between them).
 *
 * The style is picked in the home edit bar ("Transition" button) and kept in the launcher's own preferences
 * (`thunder_glass_transition`, key `style`). Styles:
 *   0 Slide (stock)  1 Cube  2 Flip  3 Fan  4 Swing  5 Portal  6 Door  7 Cascade  8 Dynamic (random on every page change)
 *   9 Jelly  10 Vortex  11 Elevator
 *   12 Glide (iOS-like)  13 Genie  14 Flap  15 Topple  16 Seesaw  17 Carousel   (default: Genie; ids are saved in prefs, so new styles only get new numbers)
 *
 * Rule for every style: the icons of two pages are NEVER drawn on top of each other. Pages either keep their own place
 * (and only tilt / shrink away from each other) or take turns on the same spot (one is fully gone before the next shows).
 * The maths in [compute] was checked numerically for that (separating-axis test on the page outlines).
 *
 * Hook (smali): `Workspace.onScrollChanged` (end) -> `GlassEngine.onWorkspaceScrolled(this)`.
 * All the maths is in [compute] / [kid] and is shared with the live previews in [TransitionPicker], so what the preview
 * shows is exactly what the pages do. At rest every distance is 0 / 1 page, so a touched page is always put back (see [reset]).
 */
internal object WorkspaceFx {

    const val SLIDE = 0
    const val CUBE = 1
    const val FLIP = 2
    const val FAN = 3
    const val SWING = 4
    const val PORTAL = 5
    const val DOOR = 6
    const val CASCADE = 7
    const val DYNAMIC = 8
    const val JELLY = 9
    const val VORTEX = 10
    const val ELEVATOR = 11
    const val GLIDE = 12
    const val GENIE = 13
    const val FLAP = 14
    const val TOPPLE = 15
    const val SEESAW = 16
    const val CAROUSEL = 17
    const val COUNT = 18

    /** Style used until the user picks one. */
    const val DEFAULT = GENIE

    val NAMES = arrayOf("Slide", "Cube", "Flip", "Fan", "Swing", "Portal", "Door", "Cascade", "Dynamic", "Jelly", "Vortex", "Elevator", "Glide", "Genie", "Flap", "Topple", "Seesaw", "Carousel")

    /** Order of the tiles in the picker (the favourites first). Style ids stay as they are. */
    val ORDER = intArrayOf(SLIDE, GENIE, DYNAMIC, PORTAL, GLIDE, JELLY, TOPPLE, SEESAW, CAROUSEL, FLAP, VORTEX, ELEVATOR, CUBE, FLIP, FAN, SWING, DOOR, CASCADE)

    /** The real styles Dynamic draws from (Slide and Dynamic itself are not in it). */
    private val POOL = intArrayOf(CUBE, FLIP, FAN, SWING, PORTAL, DOOR, CASCADE, JELLY, VORTEX, ELEVATOR, GLIDE, GENIE, FLAP, TOPPLE, SEESAW, CAROUSEL)

    /** A random style from [POOL], never the same one twice in a row. */
    fun randomStyle(except: Int): Int {
        var s = POOL[Random.nextInt(POOL.size)]
        if (s == except) s = POOL[(POOL.indexOf(s) + 1 + Random.nextInt(POOL.size - 1)) % POOL.size]
        return s
    }

    /** Set by the edit bar while it moves pages around itself (page removal), so the two never fight over a page. */
    @Volatile
    var paused = false

    private const val FILE = "thunder_glass_transition"
    private const val KEY = "style"

    @Volatile
    private var cached = -1

    // Dynamic: the style picked for the swipe that is running right now (a new one is picked when the pages leave rest)
    private var dynActive = false
    private var dynStyle = CUBE

    fun current(context: Context?): Int {
        val c = cached
        if (c >= 0) return c
        val v = try {
            context?.getSharedPreferences(FILE, Context.MODE_PRIVATE)?.getInt(KEY, DEFAULT) ?: DEFAULT
        } catch (_: Throwable) {
            DEFAULT
        }.coerceIn(0, COUNT - 1)
        cached = v
        return v
    }

    fun setStyle(context: Context, style: Int) {
        val s = style.coerceIn(0, COUNT - 1)
        cached = s
        dynActive = false
        if (touched.isNotEmpty() || touchedKids.isNotEmpty()) resetAll()
        try {
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY, s).apply()
        } catch (_: Throwable) {
        }
    }

    /** Result of [compute]: how one page (or one preview page) is drawn at distance `o`. */
    class P {
        @JvmField var rotX = 0f
        @JvmField var rotY = 0f
        @JvmField var rotZ = 0f // degrees, clockwise
        @JvmField var sx = 1f
        @JvmField var sy = 1f
        @JvmField var a = 1f
        @JvmField var tx = 0f // pixels
        @JvmField var ty = 0f // pixels
        @JvmField var tz = 0f // dp (z order only)
        @JvmField var pivotX = 0.5f // fraction of the width: 0 = left edge, 1 = right edge
        @JvmField var pivotY = 0.5f // fraction of the height (can be outside 0..1: Fan / Swing turn around a far point)
        @JvmField var kids = 0 // 0 = icons stay, 1 = Cascade, 2 = Glide: the icons move on their own, see [kid]
    }

    private const val CUBE_ANGLE = 68f
    private const val DOOR_ANGLE = 44f
    private const val ARC_ANGLE = 24f // Fan / Swing: tilt of the page one pitch away
    private const val ARC_RADIUS = 1.5f // Fan / Swing: distance of the turning point from the page middle, in page heights
    private const val ARC_KEEP = 0.66f // Fan / Swing: how much of the sideways swing is taken back (keeps the pages from touching)

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * @param o distance from the middle in page pitches (negative = page on the left, 1 = one page away)
     * @param w page width in pixels
     * @param h page height in pixels
     */
    fun compute(style: Int, o: Float, w: Float, h: Float, p: P) {
        p.rotX = 0f; p.rotY = 0f; p.rotZ = 0f; p.sx = 1f; p.sy = 1f; p.a = 1f; p.tx = 0f; p.ty = 0f; p.tz = 0f
        p.pivotX = 0.5f; p.pivotY = 0.5f; p.kids = 0
        val t = abs(o).coerceAtMost(1f)
        val oc = o.coerceIn(-1f, 1f)
        when (style) {
            CUBE -> {
                // pages turn around the edge they share with the page in the middle, soft shade on the far one
                p.pivotX = if (o < 0f) 1f else 0f
                p.rotY = -oc * CUBE_ANGLE
                val sc = 1f - 0.03f * t
                p.sx = sc; p.sy = sc
                p.a = 1f - 0.45f * t * t
            }
            FLIP -> {
                // pages lie on top of each other and turn like the two sides of a card; edge-on at half way,
                // and one side is completely gone before the other one shows
                p.tx = -o * w
                p.rotY = -oc * 180f
                p.a = 1f - smooth(0.40f, 0.52f, t)
            }
            FAN, SWING -> {
                // pages ride on a big wheel. Fan: the wheel is below (like a hand of cards), Swing: it is above (the pages
                // hang from it and swing like pendulums). Each page leans away from the middle one.
                val sign = if (style == FAN) 1f else -1f
                val d = sign * ARC_RADIUS * h // distance of the turning point below (+) / above (-) the page middle
                val deg = sign * oc * ARC_ANGLE
                p.pivotY = 0.5f + d / h
                p.rotZ = deg
                p.tx = -ARC_KEEP * d * sin(Math.toRadians(deg.toDouble())).toFloat()
                val sc = 1f - 0.04f * t
                p.sx = sc; p.sy = sc
                p.a = 1f - 0.25f * t
            }
            PORTAL -> {
                // you fly forward through the screen: the page you leave comes towards you and dissolves, the next one
                // rises out of the depth. They take turns on the same spot, never both visible at once.
                val s = min(t, 0.5f) / 0.5f
                p.tx = -o * w
                val sc = if (o < 0f) 1f + 0.22f * s else 1f - 0.22f * s
                p.sx = sc; p.sy = sc
                p.a = 1f - smooth(0.40f, 0.52f, t)
            }
            DOOR -> {
                // every page is hinged on its OUTER edge: it opens like a door as it leaves and closes as it arrives,
                // so it only ever pulls away from the page in the middle
                p.pivotX = if (o > 0f) 1f else 0f
                p.rotY = oc * DOOR_ANGLE
                p.a = 1f - 0.3f * t * t
            }
            JELLY -> {
                // pages keep their place; their icons wobble like jelly: a wave runs through them (up / down), lower rows
                // trail behind and everything squashes a little while the page is moving
                val sc = 1f - 0.04f * t
                p.sx = sc; p.sy = sc
                p.kids = 3
            }
            VORTEX -> {
                // the page you leave spirals into the middle (turning and shrinking); the next one spirals out of it
                val s = min(t, 0.5f) / 0.5f
                p.tx = -o * w
                p.rotZ = -oc * 140f
                val sc = 1f - 0.55f * s
                p.sx = sc; p.sy = sc
                p.a = 1f - smooth(0.40f, 0.52f, t)
            }
            ELEVATOR -> {
                // pages ride a lift: the one you leave drops away, the next one comes down from above (swipe back = reverse)
                val s = min(t, 0.5f) / 0.5f
                p.tx = -o * w
                p.ty = -o * h * 0.9f
                val sc = 1f - 0.12f * s
                p.sx = sc; p.sy = sc
                p.a = 1f - smooth(0.40f, 0.52f, t)
            }
            CASCADE -> {
                // the page itself slides as usual, its icons follow in a wave (see [kid])
                p.kids = 1
            }
            GLIDE -> {
                // the iOS home screen feel: pages keep their place and just settle back (a little smaller, a little dimmer)
                // while their icons gather in and trail softly. Nothing leaves the page's own area, so nothing overlaps.
                val sc = 1f - 0.08f * t
                p.sx = sc; p.sy = sc
                p.a = 1f - 0.5f * t * t
                p.kids = 2
            }
            GENIE -> {
                // the page you leave is sucked down into the dock (shrinks towards the bottom middle), the next one grows
                // out of it. They take turns on the same spot.
                val s = min(t, 0.5f) / 0.5f
                p.tx = -o * w
                p.pivotY = 1f
                p.rotZ = -oc * 8f
                val sc = 1f - 0.65f * s
                p.sx = sc; p.sy = sc
                p.a = 1f - smooth(0.40f, 0.52f, t)
            }
            TOPPLE -> {
                // every page is hinged on its bottom OUTER corner and leans away from the middle one like a domino;
                // it stands up as it arrives. It only ever leans outwards, so it never touches its neighbour.
                p.pivotX = if (o > 0f) 1f else 0f
                p.pivotY = 1f
                p.rotZ = oc * 70f
                p.a = 1f - 0.4f * t * t
            }
            SEESAW -> {
                // pages sit on a see-saw: the one on the right sinks while the one on the left rises, with a small tilt
                p.rotZ = oc * 4f
                p.ty = oc * 0.10f * h
                val sc = 1f - 0.12f * t
                p.sx = sc; p.sy = sc
                p.a = 1f - 0.3f * t
            }
            CAROUSEL -> {
                // the neighbours turn away like the cards of a carousel, smaller and dimmer than the page in the middle
                p.rotY = -oc * 35f
                val sc = 1f - 0.28f * t
                p.sx = sc; p.sy = sc
                p.a = 1f - 0.35f * t
            }
            FLAP -> {
                // airport board: the page flaps over on a horizontal axis. One side is completely gone before the other shows.
                p.tx = -o * w
                p.rotX = oc * 180f
                p.a = 1f - smooth(0.40f, 0.52f, t)
            }
        }
    }

    /**
     * Cascade (mode 1) / Glide (mode 2) / Jelly (mode 3), for one icon. `row` / `col` = the icon's place on its page (0..1). The rows lower on the page (and the
     * columns further from the middle) lag behind on the way in and run ahead on the way out, and shrink a little.
     * out[0] = extra translationX in pixels, out[1] = scale, out[2] = extra translationY in pixels (Jelly only).
     */
    fun kid(mode: Int, o: Float, w: Float, h: Float, row: Float, col: Float, out: FloatArray) {
        val oc = o.coerceIn(-1f, 1f)
        val t = abs(oc)
        out[2] = 0f
        if (mode == 3) {
            // Jelly: a wave runs through the icons (up / down), rows trail a bit, icons squash a little
            val bump = sin(Math.PI * t).toFloat() // 0 at rest, biggest half way
            out[0] = oc * w * 0.22f * row
            out[1] = 1f - 0.22f * t * (0.4f + 0.6f * row)
            out[2] = 0.035f * h * bump * sin((2.0 * Math.PI * (0.9 * col + 0.6 * row) + 6.0 * oc)).toFloat()
            return
        }
        if (mode == 2) {
            // Glide: icons gather towards the middle of their page, lower rows trail a little on the outer side
            out[0] = -t * 0.25f * (col - 0.5f) * w + oc * w * 0.15f * row
            out[1] = 1f - 0.2f * t
            return
        }
        val inner = if (o > 0f) col else 1f - col // 0 = the side that faces the middle
        val d = 0.75f * row + 0.25f * inner
        out[0] = oc * w * 0.6f * d
        out[1] = 1f - 0.4f * d * t
    }

    // page -> its own translationY before we touched it
    private val touched = WeakHashMap<View, Float>()
    private val touchedKids = WeakHashMap<View, Boolean>()
    // pages we put on a hardware layer ourselves (only while they are moving; the launcher's own layers are left alone)
    private val layered = WeakHashMap<View, Boolean>()
    private val tmp = P()
    private val kidOut = FloatArray(3)

    /** Called on every scroll frame of the workspace. */
    fun onScroll(ws: View) {
        if (paused) return
        val g = ws as? ViewGroup ?: return
        if (g.windowVisibility != View.VISIBLE) {
            // launcher is in the background: no work at all, and nothing left half-transformed
            if (touched.isNotEmpty() || touchedKids.isNotEmpty()) resetAll()
            return
        }
        val w = g.width
        val n = g.childCount
        if (w <= 0 || n == 0) return
        var style = current(g.context)
        if (style == SLIDE) {
            if (touched.isNotEmpty() || touchedKids.isNotEmpty()) resetAll()
            return
        }
        val pitch = if (n > 1) (g.getChildAt(1).left - g.getChildAt(0).left).toFloat().coerceAtLeast(w.toFloat()) else w.toFloat()
        val centre = g.scrollX + w / 2f
        if (style == DYNAMIC) {
            // a new random style every time the pages leave rest (= every page change); kept until they rest again
            var nearest = 9f
            for (i in 0 until n) {
                val c = g.getChildAt(i)
                nearest = min(nearest, abs(((c.left + c.width / 2f) - centre) / pitch))
            }
            if (nearest < 0.002f) {
                dynActive = false
                if (touched.isNotEmpty() || touchedKids.isNotEmpty()) resetAll()
                return
            }
            if (!dynActive) {
                dynActive = true
                dynStyle = randomStyle(dynStyle)
            }
            style = dynStyle
        }
        val density = g.resources.displayMetrics.density
        for (i in 0 until n) {
            val c = g.getChildAt(i)
            val o = ((c.left + c.width / 2f) - centre) / pitch
            val a = abs(o)
            if (a < 0.002f || a > 0.995f || c.width <= 0 || c.height <= 0) {
                reset(c)
                continue
            }
            compute(style, o, c.width.toFloat(), c.height.toFloat(), tmp)
            if (!touched.containsKey(c)) {
                touched[c] = c.translationY
                c.cameraDistance = density * 9000f
            }
            c.pivotX = c.width * tmp.pivotX
            c.pivotY = c.height * tmp.pivotY
            c.rotationX = tmp.rotX
            c.rotationY = tmp.rotY
            c.rotation = tmp.rotZ
            c.scaleX = tmp.sx
            c.scaleY = tmp.sy
            c.alpha = tmp.a
            c.translationX = tmp.tx
            c.translationY = (touched[c] ?: 0f) + tmp.ty
            c.translationZ = tmp.tz * density
            // GPU: a page that only moves / turns / fades is drawn into a texture once and then just composited by the
            // RenderThread (no re-draw, no extra save-layer for alpha). Pages whose icons move themselves can't use it.
            if (tmp.kids == 0) {
                if (c.layerType == View.LAYER_TYPE_NONE) {
                    c.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                    layered[c] = true
                }
            } else {
                dropLayer(c)
            }
            if (tmp.kids != 0) cascade(c, o, c.width.toFloat(), c.height.toFloat(), tmp.kids) else if (touchedKids.isNotEmpty()) resetKids(c)
        }
    }

    private fun cascade(page: View, o: Float, w: Float, h: Float, mode: Int) {
        val box = page.call("getShortcutsAndWidgets") as? ViewGroup ?: return
        val bw = box.width.toFloat().coerceAtLeast(1f)
        val bh = box.height.toFloat().coerceAtLeast(1f)
        for (k in 0 until box.childCount) {
            val v = box.getChildAt(k)
            val row = ((v.top + v.height / 2f) / bh).coerceIn(0f, 1f)
            val col = ((v.left + v.width / 2f) / bw).coerceIn(0f, 1f)
            kid(mode, o, w, h, row, col, kidOut)
            v.translationX = kidOut[0]
            v.translationY = kidOut[2]
            v.scaleX = kidOut[1]
            v.scaleY = kidOut[1]
            touchedKids[v] = true
        }
    }

    private fun resetKid(v: View) {
        v.translationX = 0f
        v.translationY = 0f
        v.scaleX = 1f
        v.scaleY = 1f
    }

    private fun resetKids(page: View) {
        val box = page.call("getShortcutsAndWidgets") as? ViewGroup ?: return
        for (k in 0 until box.childCount) {
            val v = box.getChildAt(k)
            if (touchedKids.remove(v) != null) resetKid(v)
        }
    }

    private fun dropLayer(c: View) {
        if (layered.remove(c) != null && c.layerType == View.LAYER_TYPE_HARDWARE) c.setLayerType(View.LAYER_TYPE_NONE, null)
    }

    /** Puts a page back exactly as the launcher has it. Only touches pages this class changed. */
    private fun reset(c: View) {
        dropLayer(c)
        val ty = touched.remove(c)
        if (ty != null) {
            c.rotationX = 0f
            c.rotationY = 0f
            c.rotation = 0f
            c.scaleX = 1f
            c.scaleY = 1f
            c.alpha = 1f
            c.translationX = 0f
            c.translationY = ty
            c.translationZ = 0f
            c.pivotX = c.width / 2f
            c.pivotY = c.height / 2f
        }
        if (touchedKids.isNotEmpty()) resetKids(c)
    }

    private fun resetAll() {
        for (v in touched.keys.toList()) reset(v)
        for (v in touchedKids.keys.toList()) resetKid(v)
        touchedKids.clear()
        touched.clear()
    }

    /** Drops everything this class changed (edit bar closing, style switched off). */
    fun release() {
        dynActive = false
        resetAll()
    }
}
