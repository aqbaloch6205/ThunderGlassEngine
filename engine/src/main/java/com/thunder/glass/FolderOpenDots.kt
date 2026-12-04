package com.thunder.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.floor

/**
 * Page dots in the premium pill style, shared by the closed folder (FolderPreviewPager) and the open folder.
 *
 * Open folder: the stock arrows and page-indicator dots are hidden and the pills are drawn in the footer's ViewOverlay
 * (so they follow the footer alpha during the open / close motion). The active pill slides with the finger (the other
 * dots make room for it), the dots fade out after a moment (switch `thunder_folder_dots_autohide`, default 1) and wake
 * up again on swipe / open, and a tap on a dot jumps to that page.
 */
internal object FolderOpenDots {

    private const val D = 4.4f
    private const val ACTIVE_W = 10f
    private const val GAP = 4f
    private const val MAX_SHOWN = 7
    private const val HIDE_DELAY = 1200L
    private const val HIDE_MS = 350L

    private class State {
        var pos = Float.NaN
        var alpha = 1f
        var anim: ValueAnimator? = null
        var parent: ViewGroup? = null
        var drawable: Drawable? = null
        var downHit = false
        var listening = false
        var autohide = true
    }

    private val states = WeakHashMap<View, State>()
    private val rect = RectF()

    /** Shared by the closed and the open folder. [pos] = fractional page position, [mul] = overall opacity 0..1. */
    fun drawPills(canvas: Canvas, paint: Paint, cx: Float, cy: Float, count: Int, pos: Float, density: Float, mul: Float) {
        if (count <= 1 || mul <= 0f) return
        val shown = minOf(count, MAX_SHOWN)
        val raw = pos.coerceIn(0f, (count - 1).toFloat())
        val p = if (count <= MAX_SHOWN) raw else raw * (shown - 1) / (count - 1)
        val i0 = floor(p).toInt().coerceIn(0, shown - 1)
        val i1 = minOf(i0 + 1, shown - 1)
        val t = if (i1 == i0) 0f else (p - i0).coerceIn(0f, 1f)
        val d = D * density
        val aw = ACTIVE_W * density
        val gap = GAP * density
        val pitch = d + gap
        val total = (shown - 1) * pitch + aw
        val x0 = cx - total / 2f
        fun xAt(k: Int, a: Int): Float = if (k <= a) k * pitch else a * pitch + aw + gap + (k - a - 1) * pitch
        for (k in 0 until shown) {
            val xl = xAt(k, i0) + (xAt(k, i1) - xAt(k, i0)) * t
            val w0 = if (k == i0) aw else d
            val w1 = if (k == i1) aw else d
            val w = w0 + (w1 - w0) * t
            val act = (if (k == i0) 1f - t else 0f) + (if (k == i1 && i1 != i0) t else 0f)
            paint.alpha = ((100f + 135f * act) * mul).toInt().coerceIn(0, 255)
            rect.set(x0 + xl, cy - d / 2f, x0 + xl + w, cy + d / 2f)
            canvas.drawRoundRect(rect, d / 2f, d / 2f, paint)
        }
    }

    fun apply(left: View?, right: View?, dots: View?) {
        if (dots == null) return
        val parent = dots.parent as? ViewGroup ?: return
        // page count / position come from the folder's own pager (not from the stock dots' private fields);
        // if that cannot be read, keep the stock look instead of showing nothing
        val pg = pager(dots) ?: return
        if (pageCount(pg) == null) return

        hide(left)
        hide(right)
        dots.scaleX = 0f
        dots.scaleY = 0f
        dots.isClickable = false

        val s = states.getOrPut(dots) { State() }
        if (s.parent !== parent) {
            s.drawable?.let { s.parent?.overlay?.remove(it) }
            val d = PillDots(dots, s)
            parent.overlay.add(d)
            s.drawable = d
            s.parent = parent
            parent.setOnTouchListener { _, ev -> onTouch(dots, s, ev) }
        }
        s.drawable?.setBounds(0, 0, parent.width, parent.height)
        if (!s.listening) {
            s.listening = true
            // any scroll of the pager (swipe, tap on a dot, programmatic) updates the pills
            pg.viewTreeObserver.addOnScrollChangedListener { sync(dots, s) }
        }
        sync(dots, s)
        parent.invalidate()
    }

    /** Reads the pager's position (fractional while swiping) and wakes the dots when it changed. */
    private fun sync(dots: View, s: State) {
        val pg = pager(dots) as? ViewGroup ?: return
        val n = pageCount(pg) ?: return
        val cur = (pg.call("getCurrentPage") as? Int) ?: 0
        var pos = cur.toFloat()
        if (pg.childCount > 1 && pg.width > 0) {
            val pitch = (pg.getChildAt(1).left - pg.getChildAt(0).left).toFloat()
            // relative to the current page's own rest scroll, so padding / centring offsets cancel out
            val rest = (pg.call("getScrollForPage", cur) as? Int) ?: pg.getChildAt(cur.coerceIn(0, pg.childCount - 1)).left
            if (pitch > 0f) pos = (cur + (pg.scrollX - rest) / pitch).coerceIn(0f, (n - 1).coerceAtLeast(0).toFloat())
        }
        if (s.pos.isNaN() || abs(s.pos - pos) > 0.002f) {
            s.pos = pos
            wake(dots, s)
        }
    }

    private fun pageCount(pager: View): Int? = pager.call("getPageCount") as? Int

    /** Folder.animateOpen: dots show again for a moment. */
    fun wake(folder: View) {
        val dots = folder.field("mPageIndicator") as? View ?: return
        val s = states[dots] ?: return
        s.autohide = try {
            Settings.System.getInt(dots.context.contentResolver, "thunder_folder_dots_autohide", 1) != 0
        } catch (_: Throwable) {
            true
        }
        wake(dots, s)
    }

    /** Open folder pager scrolled. */
    fun onScroll(folder: View, @Suppress("UNUSED_PARAMETER") pos: Float) {
        val dots = folder.field("mPageIndicator") as? View ?: return
        val s = states[dots] ?: return
        sync(dots, s)
    }

    private fun wake(dots: View, s: State) {
        s.anim?.cancel()
        s.alpha = 1f
        if (s.autohide) {
            val a = ValueAnimator.ofFloat(1f, 0f).apply {
                startDelay = HIDE_DELAY
                duration = HIDE_MS
                addUpdateListener {
                    s.alpha = it.animatedValue as Float
                    s.parent?.invalidate()
                }
            }
            s.anim = a
            a.start()
        }
        s.parent?.invalidate()
    }

    private fun hide(v: View?) {
        if (v == null) return
        v.scaleX = 0f
        v.scaleY = 0f
        v.isClickable = false
        v.isEnabled = false
        v.isFocusable = false
    }

    private fun pager(dots: View): View? {
        var v: Any? = dots.parent
        while (v is View) {
            (v.field("mContent") as? View)?.let { return it }
            v = v.parent
        }
        return null
    }

    /** Tap on a dot of the open folder: go to that page. Everything else in the footer is left alone. */
    private fun onTouch(dots: View, s: State, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pad = 10f * dots.resources.displayMetrics.density
                s.downHit = dots.visibility == View.VISIBLE && (pager(dots)?.let { pageCount(it) } ?: 0) > 1 &&
                    ev.x >= dots.left - pad && ev.x <= dots.right + pad && ev.y >= dots.top - pad && ev.y <= dots.bottom + pad
                return s.downHit
            }
            MotionEvent.ACTION_UP -> {
                if (!s.downHit) return false
                s.downHit = false
                val count = pager(dots)?.let { pageCount(it) } ?: return true
                val shown = minOf(count, MAX_SHOWN)
                val density = dots.resources.displayMetrics.density
                val pitch = (D + GAP) * density
                val total = (shown - 1) * pitch + ACTIVE_W * density
                val x0 = dots.left + dots.width / 2f - total / 2f
                val idx = ((ev.x - x0) / (total / shown)).toInt().coerceIn(0, shown - 1)
                val page = if (count <= MAX_SHOWN) idx else Math.round(idx * (count - 1).toFloat() / (shown - 1))
                pager(dots)?.call("snapToPage", page)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                val hit = s.downHit
                s.downHit = false
                return hit
            }
        }
        return s.downHit
    }

    private class PillDots(private val dots: View, private val s: State) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

        override fun draw(canvas: Canvas) {
            if (dots.visibility != View.VISIBLE || s.alpha <= 0f) return
            val pg = pager(dots) ?: return
            val count = pageCount(pg) ?: return
            val pos = if (s.pos.isNaN()) ((pg.call("getCurrentPage") as? Int) ?: 0).toFloat() else s.pos
            drawPills(
                canvas, paint,
                dots.left + dots.width / 2f, dots.top + dots.height / 2f,
                count, pos, dots.resources.displayMetrics.density, s.alpha
            )
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
