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
        // if the stock dots cannot be read, keep the stock look instead of showing nothing
        if (readPages(dots) == null) return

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
        parent.invalidate()
    }

    /** Folder.animateOpen: dots show again for a moment. */
    fun wake(folder: View) {
        val dots = folder.field("mPageIndicator") as? View ?: return
        val s = states[dots] ?: return
        wake(dots, s)
    }

    /** Open folder pager scrolled: [pos] = page position (1.0 = second page, fractional while swiping). */
    fun onScroll(folder: View, pos: Float) {
        val dots = folder.field("mPageIndicator") as? View ?: return
        val s = states[dots] ?: return
        if (s.pos.isNaN() || abs(s.pos - pos) > 0.002f) {
            s.pos = pos
            wake(dots, s)
        }
    }

    private fun wake(dots: View, s: State) {
        s.anim?.cancel()
        s.alpha = 1f
        val autohide = try {
            Settings.System.getInt(dots.context.contentResolver, "thunder_folder_dots_autohide", 1) != 0
        } catch (_: Throwable) {
            true
        }
        if (autohide) {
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

    /** (page count, active page) of the stock dots, or null when the fields are not there. */
    private fun readPages(dots: View): IntArray? {
        val n = dots.field("mNumPages") as? Int ?: return null
        val a = dots.field("mActivePage") as? Int ?: return null
        return intArrayOf(n, a)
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
                s.downHit = dots.visibility == View.VISIBLE && (readPages(dots)?.get(0) ?: 0) > 1 &&
                    ev.x >= dots.left - pad && ev.x <= dots.right + pad && ev.y >= dots.top - pad && ev.y <= dots.bottom + pad
                return s.downHit
            }
            MotionEvent.ACTION_UP -> {
                if (!s.downHit) return false
                s.downHit = false
                val count = readPages(dots)?.get(0) ?: return true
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
            val p = readPages(dots) ?: return
            val pos = if (s.pos.isNaN()) p[1].toFloat() else s.pos
            drawPills(
                canvas, paint,
                dots.left + dots.width / 2f, dots.top + dots.height / 2f,
                p[0], pos, dots.resources.displayMetrics.density, s.alpha
            )
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
