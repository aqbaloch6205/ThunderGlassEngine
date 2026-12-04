package com.thunder.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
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

    /**
     * false = endless: the folder keeps every horizontal swipe (last page -> first page).
     * true  = OEM style: on the last page a swipe forward (or on page 1 a swipe back) goes to the home screen instead.
     */
    private const val HAND_OVER_AT_ENDS = true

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
        /** Glass shine sweep progress 0..1 (0 = not shown). */
        var shine = 0f
        var shineAnim: ValueAnimator? = null
        /** Page dots opacity 0..1. */
        var dots = 0f
        var dotsAnim: ValueAnimator? = null
    }

    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, 100f, 0f,
            intArrayOf(Color.TRANSPARENT, Color.argb(95, 255, 255, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val clip = Path()
    private val rect = RectF()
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
        showDots(icon, s)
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
                startShine(icon, s)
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
                // Only a folder with more than one page takes the swipe. A folder with a single page is left alone,
                // so the swipe flips the home screen page as usual (seamless, like the OEM launchers).
                s.tracking = !outside && !folderOpen(icon) && pageCount(icon) > 1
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
                    if (HAND_OVER_AT_ENDS && abs(dx) > slop && abs(dx) > abs(dy)) {
                        val count = pageCount(icon)
                        val from = if (s.pending >= 0) s.pending else getPage(manager(icon))
                        if ((dx < 0 && from >= count - 1) || (dx > 0 && from <= 0)) {
                            icon.parent?.requestDisallowInterceptTouchEvent(false)
                            s.tracking = false
                            return false
                        }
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

    private fun startShine(icon: View, s: State) {
        s.shineAnim?.cancel()
        val a = ValueAnimator.ofFloat(0.001f, 1f).apply {
            duration = 650L
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener {
                s.shine = it.animatedValue as Float
                icon.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    s.shine = 0f
                    icon.invalidate()
                }
            })
        }
        s.shineAnim = a
        a.start()
    }

    /** Page dots fade in fast, stay about a second, fade out. */
    private fun showDots(icon: View, s: State) {
        val wasVisible = s.dots > 0.5f
        s.dotsAnim?.cancel()
        val a = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1500L
            addUpdateListener {
                val t = it.animatedValue as Float
                s.dots = when {
                    t < 0.1f -> t / 0.1f
                    t < 0.72f -> 1f
                    else -> (1f - t) / 0.28f
                }
                icon.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (s.dotsAnim === animation) {
                        s.dots = 0f
                        icon.invalidate()
                    }
                }
            })
        }
        s.dotsAnim = a
        if (wasVisible) a.setCurrentFraction(0.1f)
        a.start()
    }

    /** x, y, width, height of the folder shape (preview square + extra cells), in the icon's coordinates. */
    private fun shape(icon: View): FloatArray {
        val bg = icon.field("mBackground")
        val size = bg.field("previewSize") as? Int ?: icon.width
        val offX = bg.field("basePreviewOffsetX") as? Int ?: 0
        val offY = bg.field("basePreviewOffsetY") as? Int ?: 0
        return floatArrayOf(
            offX.toFloat(), offY.toFloat(),
            (size + FolderSpan.extraX(icon)).toFloat(), (size + FolderSpan.extraY(icon)).toFloat()
        )
    }

    /** Call at the end of PreviewItemManager.draw (after the canvas is restored): glass shine sweep + page dots. */
    fun end(icon: View, canvas: Canvas) {
        val s = states[icon] ?: return
        if (s.shine <= 0f && s.dots <= 0f) return
        val g = shape(icon)
        val x = g[0]
        val y = g[1]
        val w = g[2]
        val h = g[3]
        val density = icon.resources.displayMetrics.density

        if (s.shine > 0f) {
            val band = w * 0.5f
            val travel = w + band
            val p = s.shine
            // sweeps the way the finger moved: next page = right to left
            val left = if (s.dir > 0f) x + w - p * travel else x - band + p * travel
            val fade = if (p < 0.8f) 1f else (1f - p) / 0.2f
            canvas.save()
            rect.set(x, y, x + w, y + h)
            clip.reset()
            val r = minOf(w, h) * 0.27f
            clip.addRoundRect(rect, r, r, Path.Direction.CW)
            canvas.clipPath(clip)
            canvas.rotate(18f, x + w / 2f, y + h / 2f)
            canvas.translate(left, y - h * 0.3f)
            canvas.scale(band / 100f, h * 1.6f / 100f)
            shinePaint.alpha = (255f * fade).toInt().coerceIn(0, 255)
            canvas.drawRect(0f, 0f, 100f, 100f, shinePaint)
            canvas.restore()
        }

        if (s.dots > 0f) {
            val count = pageCount(icon)
            if (count > 1) {
                val shown = minOf(count, 7)
                val page = getPage(manager(icon)).coerceIn(0, count - 1)
                val active = if (count <= 7) page else Math.round(page * (shown - 1).toFloat() / (count - 1))
                val d = 4.4f * density
                val activeW = 10f * density
                val gap = 4f * density
                val total = (shown - 1) * (d + gap) + activeW
                var cx = x + w / 2f - total / 2f
                val cy = y + h - 8f * density
                for (i in 0 until shown) {
                    val isActive = i == active
                    val iw = if (isActive) activeW else d
                    dotPaint.alpha = ((if (isActive) 235 else 100) * s.dots).toInt().coerceIn(0, 255)
                    rect.set(cx, cy - d / 2f, cx + iw, cy + d / 2f)
                    canvas.drawRoundRect(rect, d / 2f, d / 2f, dotPaint)
                    cx += iw + gap
                }
            }
        }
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
