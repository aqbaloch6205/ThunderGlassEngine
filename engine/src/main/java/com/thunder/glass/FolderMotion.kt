package com.thunder.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ValueAnimator
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.RectF
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import com.thunder.glass.internal.Guard
import java.util.WeakHashMap
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Thunder folder motion layer: replaces the stock FolderAnimationManager open/close animation.
 *
 *  - the folder grows out of the folder icon's real glass shape and closes back into it: one uniform scale plus an
 *    animated rounded clip (icon corner radius -> folder corner radius), so corners never stretch
 *  - the app icons fly from their small preview spots in the closed folder to their grid cells (and back on close)
 *  - icons are staggered as a ripple that starts next to the icon (close: far icons leave first)
 *  - everything is a real damped spring integrated per frame; interrupting an open with a close (or the reverse)
 *    carries position AND velocity over, so the motion never snaps
 *  - the workspace behind scales to 96% and dims a little while a folder is open
 *
 * Settings.System keys (all optional):
 *   thunder_folder_motion  0 = layer off, stock animation (default 1)
 *   thunder_folder_depth   0 = no background scale / dim (default 1)
 *   thunder_folder_stagger 0 = reading order, 1 = ripple from the icon (default 1)
 */
object FolderMotion {
    private const val TAG = "FolderMotion"
    private const val FRAME_TAG = "FolderMotionFrame"

    // long enough for the slower icon stagger below to finish before the animator ends (end = snap to rest)
    private const val OPEN_MS = 900L
    private const val CLOSE_MS = 680L

    // box spring: z = damping ratio, w = angular frequency
    private const val OPEN_Z = 0.66f
    private const val OPEN_W = 22f
    // close: softer + a touch slower than before, no bounce, so the folder settles back into its icon like a drop
    private const val CLOSE_Z = 0.92f
    private const val CLOSE_W = 14.5f

    // per icon spring
    private const val ITEM_OPEN_Z = 0.7f
    private const val ITEM_OPEN_W = 19f
    private const val ITEM_CLOSE_Z = 1f
    private const val ITEM_CLOSE_W = 21f

    // close: icons stay fully opaque all the way home (the folder glass itself cross-fades into the closed icon);
    // they only melt away in the last stretch. Fading them earlier made a dip where neither was visible.
    private const val CLOSE_FADE_END = 0.12f

    // icon flight polish: a gentle curved path (all icons swirl the same way), a little spin that settles to 0,
    // and a soft fade instead of a hard pop
    private const val ARC = 0.16f
    private const val SPIN_DEG = 7f
    private const val FADE_END = 0.45f

    /** smoothstep 0..1 */
    private fun ss(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** smootherstep 0..1 (zero velocity AND acceleration at both ends): softest possible cross fade */
    private fun sss(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * t * (t * (6f * t - 15f) + 10f)
    }

    // stagger: slow enough that the user can watch the apps being staged one after another
    private const val ORDER_STAGGER_S = 0.05f
    private const val RIPPLE_BASE_S = 0.04f
    private const val RIPPLE_SPAN_S = 0.26f
    private const val CLOSE_RIPPLE_SPAN_S = 0.10f

    // background (deck) scale / dim: its own soft critically damped spring. It used to ride the stiff box spring,
    // which hit full speed on the very first frame and stopped within ~6 frames = visible jerk at the top.
    private const val DEPTH_Z = 1f
    private const val DEPTH_OPEN_W = 11f
    private const val DEPTH_CLOSE_W = 12f

    private const val OPEN_RADIUS_DP = 26f
    private const val CLOSED_RADIUS_RATIO = 0.33f
    private const val DEPTH_SCALE = 0.04f
    private const val INTERRUPT_WINDOW_NS = 300_000_000L

    private class Sp(var x: Float, var v: Float) {
        fun step(goal: Float, z: Float, w: Float, dt: Float) {
            val k = w * w
            val c = 2f * z * w
            var rem = dt
            while (rem > 0f) {
                val h = min(rem, 0.004f)
                v += (-k * (x - goal) - c * v) * h
                x += v * h
                rem -= h
            }
        }
    }

    private class Dep(val view: View, val layer: Int, val sx: Float, val sy: Float)

    private class Clip(var h: Float, var r: Float)

    private class State {
        val box = Sp(0f, 0f)
        val depth = Sp(0f, 0f)
        val items = ArrayList<Sp>()
        var endNs = 0L
        var gen = 0
        var haveOrig = false
        var origProvider: ViewOutlineProvider? = null
        var origClip = false
        var deps: List<Dep>? = null
        var listener = false
    }

    private val states = WeakHashMap<View, State>()

    private fun fld(o: Any?, name: String): Any? {
        var c: Class<*>? = o?.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(o)
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    /** Preview spots of the closed folder's icons (icon coordinates), index-aligned with [items]. */
    private fun previewRects(icon: View, items: List<View>): Array<RectF?> {
        val out = arrayOfNulls<RectF>(items.size)
        try {
            val mgr = fld(icon, "mPreviewItemManager") ?: return out
            val list = fld(mgr, "mFirstPageParams") as? List<*> ?: return out
            val m = mgr.javaClass.methods.firstOrNull { it.name == "getBoundsForParams" && it.parameterTypes.size == 2 }
                ?: return out
            for (pm in list) {
                if (pm == null) continue
                val item = fld(pm, "item") ?: continue
                val idx = items.indexOfFirst { it.tag === item }
                if (idx < 0) continue
                val r = Rect()
                val ok = try {
                    m.invoke(mgr, pm, r) as? Boolean
                } catch (_: Throwable) {
                    null
                }
                if (ok == true && !r.isEmpty) out[idx] = RectF(r)
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /** Layout-space centre of [v] inside [root] (ignores transforms, follows pager scroll). */
    private fun localCenter(v: View, root: View): FloatArray {
        var x = v.width / 2f
        var y = v.height / 2f
        var cur: View = v
        while (cur !== root) {
            val p = cur.parent as? View ?: break
            x += cur.left - p.scrollX
            y += cur.top - p.scrollY
            cur = p
        }
        return floatArrayOf(x, y)
    }

    private fun restoreDeps(st: State) {
        val d = st.deps ?: return
        for (e in d) {
            try {
                e.view.scaleX = e.sx
                e.view.scaleY = e.sy
            } catch (_: Throwable) {
            }
        }
        st.deps = null
    }

    private fun collectDeps(folder: View, st: State) {
        val parent = folder.parent as? ViewGroup ?: return
        val list = ArrayList<Dep>()
        for (i in 0 until parent.childCount) {
            val c = parent.getChildAt(i)
            if (c === folder || c.visibility != View.VISIBLE) continue
            val n = c.javaClass.name
            if (n.contains("Floating") || n.contains("Folder") || n.contains("Drag") || n.contains("Scrim") ||
                n.contains("Popup") || n.contains("Arrow")
            ) continue
            list.add(Dep(c, c.layerType, c.scaleX, c.scaleY))
        }
        st.deps = list
    }

    private fun applyDepth(st: State, pc: Float) {
        val d = st.deps ?: return
        // scale only: no dim, no hardware layer (the layer + colour filter was the source of the flicker)
        val f = 1f - DEPTH_SCALE * pc
        for (e in d) {
            e.view.scaleX = e.sx * f
            e.view.scaleY = e.sy * f
        }
    }

    /**
     * @return the animator set, or null when the layer is switched off (caller falls back to the stock animation)
     */
    @JvmStatic
    fun createAnimatorSet(
        folder: View, icon: View?, bounds: Rect?, items: List<View>?,
        content: View?, footer: View?, open: Boolean
    ): AnimatorSet? = Guard.run(TAG, null as AnimatorSet?) {
        val cr = folder.context.contentResolver
        if (Settings.System.getInt(cr, "thunder_folder_motion", 1) == 0) return@run null
        val depthOn = Settings.System.getInt(cr, "thunder_folder_depth", 1) != 0
        val ripple = Settings.System.getInt(cr, "thunder_folder_stagger", 1) != 0
        val density = folder.resources.displayMetrics.density
        val list = items ?: emptyList()
        val n = list.size
        val total = if (open) OPEN_MS else CLOSE_MS

        val st = states.getOrPut(folder) { State() }
        val now0 = System.nanoTime()
        val interrupted = st.endNs != 0L && now0 - st.endNs < INTERRUPT_WINDOW_NS
        st.gen++
        val myGen = st.gen
        if (!interrupted) {
            st.box.x = if (open) 0f else 1f
            st.box.v = 0f
            st.depth.x = if (open) 0f else 1f
            st.depth.v = 0f
            st.items.clear()
            if (open) restoreDeps(st)
        }
        if (st.items.size != n) {
            st.items.clear()
            for (i in 0 until n) st.items.add(Sp(if (open) 0f else 1f, 0f))
        }
        st.endNs = 0L
        if (!st.haveOrig) {
            st.origProvider = folder.outlineProvider
            st.origClip = folder.clipToOutline
            st.haveOrig = true
        }
        if (!st.listener) {
            st.listener = true
            folder.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {}
                override fun onViewDetachedFromWindow(v: View) {
                    restoreDeps(st)
                }
            })
        }

        val clip = Clip(0f, 0f)
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = total
            interpolator = LinearInterpolator()
        }

        var ready = false
        var s0 = 1f; var tx0 = 0f; var ty0 = 0f
        var iconW = 0f; var iconH = 0f
        var closedR = 0f
        val openR = OPEN_RADIUS_DP * density
        // per icon: start offset (folder-local px), start scale, delays
        val dx = FloatArray(n); val dy = FloatArray(n); val sc = FloatArray(n)
        val delay = FloatArray(n)
        // icons that sit on another page of the folder (or outside its visible area): never animated, otherwise they
        // fly across the screen towards their off-page cell
        val skip = BooleanArray(n)

        fun restoreView() {
            folder.scaleX = 1f; folder.scaleY = 1f
            folder.translationX = 0f; folder.translationY = 0f
            folder.alpha = 1f
            folder.resetPivot()
            if (st.haveOrig) {
                folder.outlineProvider = st.origProvider
                folder.clipToOutline = st.origClip
                st.haveOrig = false
            }
            content?.alpha = 1f
            footer?.alpha = 1f
            for (v in list) {
                v.scaleX = 1f; v.scaleY = 1f; v.alpha = 1f; v.translationX = 0f; v.translationY = 0f; v.rotation = 0f
            }
        }

        fun prepare(): Boolean {
            val w = folder.width
            val h = folder.height
            if (w <= 0 || h <= 0 || !folder.isLaidOut) return false
            val parent = folder.parent as? View
            val pl = IntArray(2)
            parent?.getLocationOnScreen(pl)
            val il = IntArray(2)
            val ix: Float; val iy: Float; val iw: Float; val ih: Float
            if (icon != null && bounds != null && !bounds.isEmpty) {
                icon.getLocationOnScreen(il)
                // getPreviewBounds is the single-cell square; Row / Column / Big / Tile shapes are wider / taller
                // (same rule as GlassEngine.drawFolderIcon): they grow to both sides and downwards
                val ex = GlassEngine.folderExtraX(icon).coerceAtLeast(0)
                val ey = GlassEngine.folderExtraY(icon).coerceAtLeast(0)
                ix = il[0] - pl[0] + (bounds.left - ex / 2f) * icon.scaleX
                iy = il[1] - pl[1] + bounds.top * icon.scaleY
                iw = (bounds.width() + ex) * icon.scaleX
                ih = (bounds.height() + ey) * icon.scaleY
                closedR = min(bounds.width() * icon.scaleX * CLOSED_RADIUS_RATIO, min(iw, ih) / 2f)
            } else {
                iw = w * 0.3f; ih = h * 0.3f
                ix = folder.left + (w - iw) / 2f
                iy = folder.top + (h - ih) / 2f
                closedR = min(iw, ih) * 0.3f
            }
            iconW = iw; iconH = ih
            folder.pivotX = 0f
            folder.pivotY = 0f
            s0 = (iw / w).coerceIn(0.05f, 1f)
            tx0 = ix - folder.left
            ty0 = iy - folder.top

            // icons: fly from their preview spots
            val rects = if (icon != null) previewRects(icon, list) else arrayOfNulls<RectF>(n)
            val isc = if (icon != null) icon.scaleX else 1f
            val cxIcon = ix + iw / 2f
            val cyIcon = iy + ih / 2f
            var maxD = 1f
            val dist = FloatArray(n)
            for (i in 0 until n) {
                val v = list[i]
                val c = localCenter(v, folder)
                skip[i] = c[0] < 0f || c[0] > w.toFloat() || c[1] < 0f || c[1] > h.toFloat()
                if (skip[i]) continue
                val fx = folder.left + c[0]
                val fy = folder.top + c[1]
                dist[i] = hypot(fx - cxIcon, fy - cyIcon)
                if (dist[i] > maxD) maxD = dist[i]
                val glyph = ((fld(v, "mIconSize") as? Int)?.toFloat() ?: (v.width * 0.7f)).coerceAtLeast(1f)
                val r = rects[i]
                if (r != null) {
                    val px = il[0] - pl[0] + (r.centerX()) * isc
                    val py = il[1] - pl[1] + (r.centerY()) * isc
                    dx[i] = (px - ix) / s0 - c[0]
                    dy[i] = (py - iy) / s0 - c[1]
                    sc[i] = (r.width() * isc / (s0 * glyph)).coerceIn(0.15f, 1.3f)
                } else {
                    dx[i] = (iw / 2f) / s0 - c[0]
                    dy[i] = (ih / 2f) / s0 - c[1]
                    sc[i] = 0.3f
                }
            }
            for (i in 0 until n) {
                val dn = dist[i] / maxD
                delay[i] = if (!ripple) {
                    if (open) i * ORDER_STAGGER_S else (n - 1 - i) * ORDER_STAGGER_S * 0.5f
                } else if (open) {
                    RIPPLE_BASE_S + (0.55f * dn + 0.45f * ss(dn)) * RIPPLE_SPAN_S
                } else {
                    (0.55f * (1f - dn) + 0.45f * ss(1f - dn)) * CLOSE_RIPPLE_SPAN_S
                }
            }

            folder.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, max(1f, clip.h).toInt(), max(0f, clip.r))
                }
            }
            folder.clipToOutline = true
            if (depthOn && st.deps == null && open) collectDeps(folder, st)
            return true
        }

        fun apply(timeS: Float, dt: Float) {
            val boxZ = if (open) OPEN_Z else CLOSE_Z
            val boxW = if (open) OPEN_W else CLOSE_W
            st.box.step(if (open) 1f else 0f, boxZ, boxW, dt)
            val p = st.box.x
            val pc = p.coerceIn(0f, 1f)
            val w = folder.width.toFloat()
            val h = folder.height.toFloat()

            // uniform scale + moving corner clip: corners never stretch
            val s = s0 + (1f - s0) * p
            folder.scaleX = s; folder.scaleY = s
            folder.translationX = tx0 * (1f - p)
            folder.translationY = ty0 * (1f - p)
            val apparentH = iconH + (h - iconH) * p
            clip.h = (apparentH / s).coerceIn(1f, h)
            val appR = closedR + (openR - closedR) * pc
            clip.r = min(appR / s, min(w, clip.h) / 2f)
            folder.invalidateOutline()

            // glass <-> icon cross fade, all driven by the box position (interrupt-safe)
            if (open) {
                folder.alpha = (p / 0.2f).coerceIn(0f, 1f)
                icon?.alpha = 1f - ((p - 0.05f) / 0.3f).coerceIn(0f, 1f)
                val c = ss((p - 0.3f) / 0.4f)
                content?.alpha = c
                footer?.alpha = c
            } else {
                val x = ((0.34f - pc) / 0.30f).coerceIn(0f, 1f)
                val sm = sss(x)
                folder.alpha = 1f - sm
                icon?.alpha = sm
                val c = ss((p - 0.55f) / 0.3f)
                content?.alpha = c
                footer?.alpha = c
            }

            val iz = if (open) ITEM_OPEN_Z else ITEM_CLOSE_Z
            val iw2 = if (open) ITEM_OPEN_W else ITEM_CLOSE_W
            for (i in 0 until n) {
                if (skip[i]) continue
                val sp = st.items[i]
                if (timeS >= delay[i]) sp.step(if (open) 1f else 0f, iz, iw2, dt)
                val q = sp.x
                val v = list[i]
                val sv = sc[i] + (1f - sc[i]) * q
                v.scaleX = sv; v.scaleY = sv
                val arc = ARC * 4f * q * (1f - q)
                v.translationX = dx[i] * (1f - q) - dy[i] * arc
                v.translationY = dy[i] * (1f - q) + dx[i] * arc
                v.rotation = SPIN_DEG * (1f - q).coerceIn(-0.3f, 1f)
                v.alpha = if (open) ss(q / FADE_END) else ss(q / CLOSE_FADE_END)
            }
            st.depth.step(if (open) 1f else 0f, DEPTH_Z, if (open) DEPTH_OPEN_W else DEPTH_CLOSE_W, dt)
            applyDepth(st, st.depth.x.coerceIn(0f, 1f))
        }

        if (!interrupted) {
            if (!open) {
                ready = prepare()
            } else {
                folder.alpha = 0f
                content?.alpha = 0f
                footer?.alpha = 0f
                for (v in list) { v.alpha = 0f; v.scaleX = 0.3f; v.scaleY = 0.3f }
            }
        } else {
            ready = prepare()
        }

        var lastNs = 0L
        var startNs = 0L
        var cancelled = false
        anim.addUpdateListener {
            Guard.run(FRAME_TAG, Unit) {
                if (!ready) {
                    ready = prepare()
                    if (!ready) return@run
                }
                val now = System.nanoTime()
                if (startNs == 0L) { startNs = now; lastNs = now - 16_000_000L }
                val dt = ((now - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                lastNs = now
                apply((now - startNs) / 1_000_000_000f, dt)
            }
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (cancelled || st.gen != myGen) return
                st.endNs = 0L
                if (ready) {
                    // snap the springs to rest
                    st.box.x = if (open) 1f else 0f; st.box.v = 0f
                    st.depth.x = if (open) 1f else 0f; st.depth.v = 0f
                    for (sp in st.items) { sp.x = if (open) 1f else 0f; sp.v = 0f }
                }
                restoreView()
                if (open) {
                    // folder now covers its icon; Folder.closeComplete brings the icon back
                    icon?.alpha = 0f
                    if (ready) applyDepth(st, 1f)
                } else {
                    icon?.alpha = 1f
                    restoreDeps(st)
                }
            }

            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
                st.endNs = System.nanoTime()
                // a new animation (the opposite direction) normally starts right away and takes over;
                // if none does, put everything back
                folder.postDelayed({
                    if (st.gen == myGen) {
                        restoreView()
                        if (!open) icon?.alpha = 1f
                        st.endNs = 0L
                    }
                }, 120L)
            }
        })

        AnimatorSet().apply { play(anim) }
    }
}
