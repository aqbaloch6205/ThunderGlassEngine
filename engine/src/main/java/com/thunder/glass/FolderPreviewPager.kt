package com.thunder.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Matrix
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import com.thunder.glass.internal.findField
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Closed home-screen folder: swipe left / right on the folder to flip through its pages without opening it.
 * Page change look = 3D flip (old page turns away, new page turns in, haptic tick). No slide.
 *
 * State lives in two fields added to PreviewItemManager by the smali patch: `mPage` (Int) and `mPageDim` (Float,
 * 0 = normal, 1 = fully turned away). Everything else is reflection on the launcher's own classes.
 */
internal object FolderPreviewPager {

    private const val OUT_MS = 150L
    private const val IN_MS = 300L
    /** Flip angle (degrees) when the preview is fully turned away. */
    private const val MAX_ANGLE = 78f
    /** Preview scale while fully turned away. */
    private const val MIN_SCALE = 0.90f

    private val OUT_EASE = PathInterpolator(0.45f, 0f, 0.9f, 0.6f)
    private val IN_EASE = PathInterpolator(0.12f, 0.8f, 0.2f, 1f)

    private class State {
        var downX = 0f
        var downY = 0f
        var tracking = false
        var active = false
        var pending = -1
        var dir = 1f
        var inPhase = false
        var anim: ValueAnimator? = null
    }

    private val camera = Camera()
    private val matrix = Matrix()

    private val states = WeakHashMap<View, State>()

    private fun state(icon: View) = states.getOrPut(icon) { State() }

    private fun manager(icon: View): Any? = icon.field("mPreviewItemManager")

    /** Apps per page of the OPEN folder (grid size), not of the closed preview. */
    private fun openPerPage(icon: View): Int = icon.field("mPreviewVerifier").call("getMaxItemsPerPage") as? Int ?: 0

    private fun itemCount(icon: View): Int = (icon.field("mInfo").call("getContents") as? List<*>)?.size ?: 0

    private fun mode(icon: View): Int {
        val id = icon.field("mInfo").field("id") as? Int ?: return FolderPrefs.MODE_TILE
        return FolderPrefs.homeMode(id.toLong())
    }

    /**
     * First app index of every preview page. Page 1 is the normal look (slots - 1 icons + 4 small ones when there are more
     * apps than slots). The next page starts at the first SMALL icon of the page before, so the small icons come up as full,
     * tappable icons (and the 4 after them are small again), until the last page shows everything that is left.
     */
    private fun starts(icon: View): IntArray {
        val size = itemCount(icon)
        val mode = mode(icon)
        val out = ArrayList<Int>()
        var start = 0
        while (true) {
            out += start
            val rem = size - start
            val slots = GlassEngine.previewSlots(mode, rem)
            if (rem <= slots) break
            start += slots - 1
        }
        return out.toIntArray()
    }

    fun pageCount(icon: View): Int = starts(icon).size

    /** Start index of preview page [page]; a page that does not exist gives an empty list. */
    fun startOf(icon: View, page: Int): Int {
        val st = starts(icon)
        return if (page in st.indices) st[page] else itemCount(icon)
    }

    /** Open-folder page that contains the first app of the shown preview page. */
    fun openPage(icon: View): Int {
        val per = openPerPage(icon)
        return if (per <= 0) 0 else pageStart(icon) / per
    }

    private fun getPage(mgr: Any?): Int = mgr?.javaClass?.findField("mPage")?.getInt(mgr) ?: 0

    private fun setPage(mgr: Any?, page: Int) {
        mgr?.javaClass?.findField("mPage")?.setInt(mgr, page)
    }

    private fun getDim(mgr: Any?): Float = mgr?.javaClass?.findField("mPageDim")?.getFloat(mgr) ?: 0f

    private fun setDim(mgr: Any?, dim: Float) {
        mgr?.javaClass?.findField("mPageDim")?.setFloat(mgr, dim)
    }

    fun clampPage(icon: View, page: Int): Int = page.coerceIn(0, pageCount(icon) - 1)

    /** Index of the first app of the page the closed folder is showing. */
    fun pageStart(icon: View): Int = startOf(icon, getPage(manager(icon)))

    private fun folderOpen(icon: View): Boolean = icon.field("mFolder").call("isOpen") == true

    /** Folder closed on open-folder page [closedOnPage]: keep the shown preview page if it already covers it, else jump. */
    fun onFolderClosed(icon: View, closedOnPage: Int) {
        val per = openPerPage(icon)
        if (per <= 0) return
        if (closedOnPage == openPage(icon)) return
        val idx = closedOnPage * per
        val st = starts(icon)
        goTo(icon, st.indexOfLast { it <= idx }.coerceAtLeast(0), true, 1f)
    }

    /** Shows [page] in the closed folder. Used by the swipe and when the folder closes on another page. */
    fun goTo(icon: View, page: Int, animate: Boolean, dir: Float = 1f) {
        val mgr = manager(icon) ?: return
        val s = state(icon)
        val target = clampPage(icon, page)
        val current = if (s.pending >= 0) s.pending else getPage(mgr)
        if (target == current && getDim(mgr) == 0f) return
        s.anim?.cancel()
        s.pending = target
        s.dir = if (dir < 0f) -1f else 1f
        s.inPhase = false
        if (!animate || !icon.isAttachedToWindow) {
            setPage(mgr, target)
            setDim(mgr, 0f)
            s.pending = -1
            icon.call("updatePreviewItems", false)
            icon.invalidate()
            return
        }
        val out = ValueAnimator.ofFloat(getDim(mgr), 1f).apply {
            duration = OUT_MS
            interpolator = OUT_EASE
            addUpdateListener {
                setDim(mgr, it.animatedValue as Float)
                icon.invalidate()
            }
        }
        out.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (cancelled) return
                setPage(mgr, target)
                s.pending = -1
                s.inPhase = true
                icon.call("updatePreviewItems", false)
                icon.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                val inAnim = ValueAnimator.ofFloat(1f, 0f).apply {
                    duration = IN_MS
                    interpolator = IN_EASE
                    addUpdateListener {
                        setDim(mgr, it.animatedValue as Float)
                        icon.invalidate()
                    }
                }
                s.anim = inAnim
                inAnim.start()
            }
        })
        s.anim = out
        out.start()
    }

    /** Call from FolderIcon.onTouchEvent. Returns true when the swipe consumed the event. */
    fun onTouch(icon: View, ev: MotionEvent): Boolean {
        val s = state(icon)
        val slop = ViewConfiguration.get(icon.context).scaledTouchSlop
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                s.downX = ev.x
                s.downY = ev.y
                s.active = false
                val outside = icon.call("shouldIgnoreTouchDown", ev.x, ev.y) == true
                s.tracking = !outside && !folderOpen(icon)
                // touching the folder never flips the home screen page; a vertical drag hands the touch back (below)
                if (s.tracking) icon.parent?.requestDisallowInterceptTouchEvent(true)
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!s.tracking) return false
                if (!s.active) {
                    val dx = ev.x - s.downX
                    val dy = ev.y - s.downY
                    if (abs(dy) > slop && abs(dy) > abs(dx)) {
                        // vertical swipe (app drawer, notifications...): give it back to the launcher
                        icon.parent?.requestDisallowInterceptTouchEvent(false)
                        s.tracking = false
                        return false
                    }
                    // half the slop, so we win against the workspace pager
                    if (abs(dx) <= slop * 0.5f || abs(dx) <= abs(dy)) return false
                    s.active = true
                    icon.cancelLongPress()
                    icon.isPressed = false
                    val cancel = MotionEvent.obtain(ev)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    icon.call("onDelegateTouchEvent", cancel)
                    cancel.recycle()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val wasActive = s.active
                s.active = false
                s.tracking = false
                if (!wasActive) return false
                val dx = ev.x - s.downX
                val count = pageCount(icon)
                if (count > 1 && abs(dx) > slop) {
                    val from = if (s.pending >= 0) s.pending else getPage(manager(icon))
                    // endless: after the last page comes the first, before the first comes the last
                    val next = ((from + if (dx < 0) 1 else -1) % count + count) % count
                    goTo(icon, next, true, if (dx < 0) 1f else -1f)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                val wasActive = s.active
                s.active = false
                s.tracking = false
                return wasActive
            }
        }
        return s.active
    }

    /**
     * Call at the start of PreviewItemManager.draw: 3D flip while the page changes. The old page turns away around the
     * vertical axis (towards the swipe direction), the new page turns in from the other side and settles softly.
     */
    @Suppress("DEPRECATION")
    fun begin(icon: View, canvas: Canvas, dim: Float) {
        if (dim <= 0f) return
        val st = states[icon]
        val dir = st?.dir ?: 1f
        val inPhase = st?.inPhase ?: false
        val bg = icon.field("mBackground")
        val size = bg.field("previewSize") as? Int ?: icon.width
        val offX = bg.field("basePreviewOffsetX") as? Int ?: 0
        val offY = bg.field("basePreviewOffsetY") as? Int ?: 0
        val cx = offX + (size + FolderSpan.extraX(icon)) / 2f
        val cy = offY + (size + FolderSpan.extraY(icon)) / 2f
        val d = dim.coerceIn(0f, 1f)
        // out: turns away towards the swipe; in: comes from the opposite side
        val angle = (if (inPhase) dir else -dir) * MAX_ANGLE * d
        canvas.saveLayerAlpha(0f, 0f, icon.width.toFloat(), icon.height.toFloat(), ((1f - d * d) * 255f).toInt())
        camera.save()
        camera.setLocation(0f, 0f, -6f * icon.resources.displayMetrics.density)
        camera.rotateY(angle)
        camera.getMatrix(matrix)
        camera.restore()
        matrix.preTranslate(-cx, -cy)
        val sc = 1f - (1f - MIN_SCALE) * d
        matrix.postScale(sc, sc)
        matrix.postTranslate(cx, cy)
        canvas.concat(matrix)
    }
}
