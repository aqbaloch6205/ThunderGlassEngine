package com.thunder.glass

import android.animation.ValueAnimator
import android.app.Activity
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.call
import com.thunder.glass.internal.callStatic
import com.thunder.glass.internal.classOrNull
import java.util.WeakHashMap

/**
 * Our own "Search" pill on the home screen (the stock QSB can stay off). It sits just above the dock, follows the dock (fades with
 * it in all apps / recents, slides with it when the -1 page opens) and a tap opens the smart page's search: the pill grows into the
 * search field (see SmartPage.openSearchFromHome and PageContent.openSearchOverHome in the smart page app).
 *
 * Needs only the launcher activity (getDragLayer / getHotseat), so it works in any launcher that loads this engine.
 * Settings (Settings.System): `thunder_glass_home_search` 1 = on (default), 0 = off; `thunder_glass_home_search_gap` = dp above the dock / page dots (default auto, -1).
 * The pill only shows while the smart page app is connected, so it is never a dead button.
 */
internal object HomeSearchPill {

    private const val TAG = "HomeSearchPill"
    private const val SETTING = "thunder_glass_home_search"
    private const val GAP_SETTING = "thunder_glass_home_search_gap"

    private val pills = WeakHashMap<Activity, PillView>()

    /** Once per launcher activity (safe to call many times). */
    fun install(activity: Activity) {
        if (pills.containsKey(activity)) return
        val drag = activity.call("getDragLayer") as? ViewGroup ?: return
        val hotseat = activity.call("getHotseat") as? View ?: return
        val pill = PillView(activity, hotseat)
        pill.visibility = View.INVISIBLE
        drag.addView(pill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, pill.pillHeight, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        pills[activity] = pill
        GlassLog.d("home search pill added")
    }

    class PillView(private val activity: Activity, private val hotseat: View) : View(activity) {
        private val d = resources.displayMetrics.density
        private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
        // Size follows the screen: 34dp on a ~392dp-wide phone, scaled 0.85x..1.25x on narrower / wider screens (tablets, foldables).
        private val k = (resources.configuration.screenWidthDp / 392f).coerceIn(0.85f, 1.25f)
        val pillHeight = (34f * k * d).toInt()
        private val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(if (night) 110 else 96, 24, 22, 38) }
        private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = d; color = android.graphics.Color.argb(58, 255, 255, 255) }
        private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = pillHeight * 0.045f
            strokeCap = Paint.Cap.ROUND
            color = android.graphics.Color.argb(235, 255, 255, 255)
        }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(235, 255, 255, 255)
            textSize = pillHeight * 0.38f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val label = "Search"
        private val iconD = pillHeight * 0.46f
        private val padL = pillHeight * 0.42f
        private val padR = pillHeight * 0.52f
        private val gapIcon = pillHeight * 0.22f
        private val rr = RectF()
        private val slop = ViewConfiguration.get(activity).scaledTouchSlop

        private var hide = 0f            // 0..1: the search field is open over us
        private var hideAnim: ValueAnimator? = null
        private var downX = 0f
        private var downY = 0f
        private var cancelled = false
        private var slowAt = 0L
        private var gapSet = -1f        // px; < 0 = auto
        private var allowed = true
        private val locA = IntArray(2)
        private val locB = IntArray(2)
        private val locC = IntArray(2)

        private val pre = ViewTreeObserver.OnPreDrawListener {
            Guard.run(TAG, Unit) { tick() }
            true
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            viewTreeObserver.addOnPreDrawListener(pre)
        }

        override fun onDetachedFromWindow() {
            if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(pre)
            hideAnim?.cancel()
            super.onDetachedFromWindow()
        }

        override fun onMeasure(w: Int, h: Int) {
            val width = (padL + iconD + gapIcon + text.measureText(label) + padR).toInt()
            setMeasuredDimension(width, pillHeight)
        }

        // ---- follows the dock

        private fun tick() {
            val now = SystemClock.uptimeMillis()
            if (now - slowAt > 150L) {
                slowAt = now
                slowChecks()
            }
            val parentView = parent as? View ?: return
            if (hotseat.width <= 0 || width <= 0) return
            hotseat.getLocationOnScreen(locA)
            parentView.getLocationOnScreen(locB)
            // Position the pill ourselves, relative to wherever the DragLayer actually laid it out (left/top), so launcher
            // insets / lost gravity in its LayoutParams can never push it off-centre or down onto the dock.
            // X: centre of the dock.  Y: just above the dock's top edge (dock top = hotseat top, or its topmost visible child if higher).
            var dockTop = locA[1]
            val hs = hotseat as? ViewGroup
            if (hs != null) for (i in 0 until hs.childCount) {
                val c = hs.getChildAt(i)
                if (c.visibility == VISIBLE && c.height > 0) {
                    c.getLocationOnScreen(locC)
                    if (locC[1] < dockTop) dockTop = locC[1]
                }
            }
            // the page-indicator dots sit between the pages and the dock: hug them from above. The indicator VIEW has padding above
            // the dots, so anchor on the dots themselves (view centre - half a dot) and not on the view's top edge.
            var autoGap = pillHeight * 0.30f
            val ind = (activity.call("getWorkspace") as? View)?.call("getPageIndicator") as? View
            if (ind != null && ind.isShown && ind.height > 0 && ind.alpha > 0.05f) {
                ind.getLocationOnScreen(locC)
                val dotsTop = locC[1] + ind.height / 2f - 3.5f * d
                if (dotsTop < dockTop && dotsTop > dockTop - 6 * pillHeight) {
                    dockTop = dotsTop.toInt()
                    autoGap = pillHeight * 0.22f
                }
            }
            val gap = if (gapSet >= 0f) gapSet else autoGap
            val cx = locA[0] + hotseat.width / 2f
            val tx = cx - width / 2f - locB[0] - left
            val ty = dockTop - gap - pillHeight - locB[1] - top
            if (translationX != tx) translationX = tx
            if (translationY != ty) translationY = ty
            val m = hotseat.animationMatrix // the -1 page slides the dock: the pill goes with it
            if (animationMatrix != m) animationMatrix = m
            applyAlpha()
        }

        private fun slowChecks() {
            val cr = activity.contentResolver
            allowed = Settings.System.getInt(cr, SETTING, 1) != 0 &&
                activity.resources.configuration.layoutDirection == LAYOUT_DIRECTION_LTR &&
                !HomeEditBar.isShown() &&
                classOrNull("com.android.launcher3.folder.Folder").callStatic("getOpen", activity) == null
            val g = Settings.System.getInt(cr, GAP_SETTING, -1) // -1 = auto (scales with the pill)
            gapSet = if (g < 0) -1f else g.coerceIn(0, 120) * d
        }

        private fun applyAlpha() {
            val ready = allowed && SmartPage.isReady() && hotseat.isShown
            val a = if (ready) (hotseat.alpha * (1f - hide)).coerceIn(0f, 1f) else 0f
            if (alpha != a) alpha = a
            val vis = if (a < 0.01f) INVISIBLE else VISIBLE
            if (visibility != vis) visibility = vis
        }

        /** The smart search is opening over the pill (it melts away under the growing field) or closing back into it. */
        fun hideForSearch(on: Boolean, delay: Long = 0L, duration: Long = 140L) {
            hideAnim?.cancel()
            hideAnim = ValueAnimator.ofFloat(hide, if (on) 1f else 0f).apply {
                startDelay = delay
                this.duration = duration
                addUpdateListener { hide = it.animatedValue as Float; applyAlpha() }
                start()
            }
        }

        fun showNow() {
            hideAnim?.cancel()
            hide = 0f
            applyAlpha()
        }

        // ---- look: dark translucent pill, hairline rim, a little sheen, magnifier + "Search"

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            rr.set(0f, 0f, w, h)
            val r = h / 2f
            c.drawRoundRect(rr, r, r, fill)
            sheen.shader = LinearGradient(0f, 0f, 0f, h, android.graphics.Color.argb(44, 255, 255, 255), android.graphics.Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
            c.drawRoundRect(rr, r, r, sheen)
            rr.inset(d * 0.5f, d * 0.5f)
            c.drawRoundRect(rr, r - d * 0.5f, r - d * 0.5f, rim)
            // magnifier
            val cx = padL + iconD / 2f
            val cy = h / 2f
            c.drawCircle(cx - iconD * 0.07f, cy - iconD * 0.07f, iconD * 0.30f, ink)
            c.drawLine(cx + iconD * 0.17f, cy + iconD * 0.17f, cx + iconD * 0.40f, cy + iconD * 0.40f, ink)
            val fm = text.fontMetrics
            c.drawText(label, padL + iconD + gapIcon, cy - (fm.ascent + fm.descent) / 2f, text)
        }

        // ---- touch: squishes under the finger, wobbles back, opens on a clean tap

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (alpha < 0.5f) return false
                    downX = e.x
                    downY = e.y
                    cancelled = false
                    animate().cancel()
                    animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
                    return true
                }
                MotionEvent.ACTION_MOVE -> if (!cancelled && (Math.abs(e.x - downX) > slop * 2 || Math.abs(e.y - downY) > slop * 2)) {
                    cancelled = true
                    springBack()
                }
                MotionEvent.ACTION_UP -> {
                    springBack()
                    if (!cancelled) {
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        performClick()
                    }
                }
                MotionEvent.ACTION_CANCEL -> springBack()
            }
            return true
        }

        private fun springBack() {
            animate().cancel()
            animate().scaleX(1f).scaleY(1f).setDuration(420).setInterpolator(OvershootInterpolator(2.6f)).start()
        }

        override fun performClick(): Boolean {
            super.performClick()
            Guard.run(TAG, Unit) { SmartPage.openSearchFromHome(activity, this) }
            return true
        }
    }
}
