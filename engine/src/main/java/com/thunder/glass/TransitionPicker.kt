package com.thunder.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.call
import kotlin.math.abs

/**
 * "Page transition" sheet of the home edit bar: a glass sheet with one live, looping preview per style (the previews run
 * the very same maths as the real pages, see [WorkspaceFx.compute]). Tap = pick it, the home screen then turns one page
 * and back so the new style can be felt right away. Back / tap outside closes it.
 */
internal class TransitionPicker private constructor(private val activity: Activity) {

    private val res = activity.resources
    private val density = res.displayMetrics.density
    private val night = (res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val handler = Handler(Looper.getMainLooper())

    private var root: FrameLayout? = null
    private var card: View? = null
    private var backCallback: OnBackInvokedCallback? = null
    private var closing = false
    private val tiles = ArrayList<Tile>()
    private val loops = ArrayList<ValueAnimator>()
    private var picked = WorkspaceFx.SLIDE

    private fun dp(v: Float) = v * density
    private fun dpi(v: Float) = (v * density + 0.5f).toInt()

    private class Tile(val index: Int, val box: View, val label: TextView, val frame: GradientDrawable)

    private fun build(): Boolean {
        val decor = activity.window?.decorView as? ViewGroup ?: return false
        if (decor.width <= 0) return false
        GlassEngine.init(activity)

        val primary = if (night) Color.WHITE else Color.rgb(27, 28, 32)
        val navBottom = decor.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())?.bottom ?: 0
        picked = WorkspaceFx.current(activity)

        val rootView = FrameLayout(activity).apply {
            isClickable = true
            setBackgroundColor(Color.argb(0, 0, 0, 0))
            setOnClickListener { dismiss(true) }
        }
        val cardView = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(0, dpi(20f), 0, dpi(18f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(34f)
                setColor(if (night) Color.argb(168, 28, 30, 36) else Color.argb(190, 250, 250, 253))
            }
        }
        GlassEngine.attach(cardView, PrefKeys.POPUP, 1.3f)

        cardView.addView(
            TextView(activity).apply {
                text = "Page transition"
                setTextColor(primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val strip = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            clipChildren = false
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            setPadding(dpi(18f), 0, dpi(18f), 0)
        }
        for (i in WorkspaceFx.ORDER) {
            val tile = buildTile(i, primary)
            tiles += tile
            row.addView(
                tile.box,
                LinearLayout.LayoutParams(dpi(TILE_W), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dpi(12f) }
            )
        }
        strip.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        cardView.addView(
            strip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(16f) }
        )

        rootView.addView(
            cardView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
                .apply { marginStart = dpi(10f); marginEnd = dpi(10f); bottomMargin = navBottom + dpi(12f) }
        )
        decor.addView(rootView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        root = rootView
        card = cardView

        try {
            val cb = OnBackInvokedCallback { dismiss(true) }
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
            backCallback = cb
        } catch (_: Throwable) {
        }

        refreshSelection(false)
        // the picked tile is scrolled into the middle
        strip.post {
            val t = tiles.firstOrNull { it.index == picked }?.box ?: return@post
            strip.scrollTo((row.paddingLeft + t.left + t.width / 2 - strip.width / 2).coerceAtLeast(0), 0)
        }

        cardView.alpha = 0f
        cardView.translationY = dp(SLIDE_DP)
        cardView.animate().alpha(1f).translationY(0f).setDuration(460).setInterpolator(OvershootInterpolator(0.8f)).start()
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280
            interpolator = DecelerateInterpolator()
            addUpdateListener { rootView.setBackgroundColor(Color.argb((it.animatedFraction * 70f).toInt(), 0, 0, 0)) }
            start()
        }
        return true
    }

    private fun buildTile(index: Int, primary: Int): Tile {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            clipChildren = false
        }
        val frame = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16f)
            setColor(if (night) Color.argb(40, 255, 255, 255) else Color.argb(36, 30, 40, 60))
        }
        val preview = Preview(index)
        val holder = FrameLayout(activity).apply {
            background = frame
            setPadding(dpi(5f), dpi(5f), dpi(5f), dpi(5f))
        }
        holder.addView(preview, FrameLayout.LayoutParams(dpi(TILE_W - 10f), dpi(PREVIEW_H)))
        box.addView(holder, LinearLayout.LayoutParams(dpi(TILE_W), ViewGroup.LayoutParams.WRAP_CONTENT))
        val label = TextView(activity).apply {
            text = WorkspaceFx.NAMES[index]
            setTextColor(primary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
        }
        box.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(8f) })

        box.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(2.2f)).start()
            }
            false
        }
        box.setOnClickListener { pick(index) }
        loops += preview.start()
        return Tile(index, box, label, frame)
    }

    private fun pick(index: Int) {
        if (closing) return
        picked = index
        WorkspaceFx.setStyle(activity, index)
        try {
            activity.window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        } catch (_: Throwable) {
        }
        refreshSelection(true)
        demo()
    }

    private fun refreshSelection(animate: Boolean) {
        val blue = Color.rgb(66, 133, 244)
        for (t in tiles) {
            val on = t.index == picked
            t.frame.setStroke(if (on) dpi(2.4f) else 0, blue)
            t.label.setTextColor(if (on) Color.rgb(138, 180, 255) else if (night) Color.WHITE else Color.rgb(27, 28, 32))
            if (animate && on) {
                t.box.animate().cancel()
                t.box.scaleX = 0.92f
                t.box.scaleY = 0.92f
                t.box.animate().scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(OvershootInterpolator(2.4f)).start()
            }
        }
    }

    private var demoReturn: Runnable? = null

    /** Turns the home screen one page and back so the picked style is felt at once. */
    private fun demo() {
        val ws = activity.call("getWorkspace") as? ViewGroup ?: return
        demoReturn?.let { handler.removeCallbacks(it) }
        val count = ws.childCount
        if (count < 2) {
            Toast.makeText(activity, "Add another page to see it on the home screen", Toast.LENGTH_SHORT).show()
            return
        }
        val cur = (ws.call("getCurrentPage") as? Int) ?: return
        val other = if (cur + 1 < count) cur + 1 else cur - 1
        ws.call("snapToPage", other)
        val back = Runnable { Guard2.run { ws.call("snapToPage", cur) } }
        demoReturn = back
        handler.postDelayed(back, 950L)
    }

    private object Guard2 {
        inline fun run(block: () -> Unit) {
            try {
                block()
            } catch (_: Throwable) {
            }
        }
    }

    fun dismiss(animated: Boolean) {
        if (closing) return
        closing = true
        if (current === this) current = null
        demoReturn?.let { handler.removeCallbacks(it) }
        loops.forEach { it.cancel() }
        loops.clear()
        backCallback?.let {
            try {
                activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            } catch (_: Throwable) {
            }
        }
        backCallback = null
        val r = root ?: return
        val c = card
        fun remove() {
            (r.parent as? ViewGroup)?.removeView(r)
            root = null
            card = null
        }
        if (!animated || c == null) {
            remove()
            return
        }
        r.isClickable = false
        c.animate().alpha(0f).translationY(dp(SLIDE_DP)).setDuration(260).setInterpolator(AccelerateInterpolator(1.3f)).start()
        val from = Color.alpha((r.background as? android.graphics.drawable.ColorDrawable)?.color ?: 0)
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240
            addUpdateListener { r.setBackgroundColor(Color.argb((from * (1f - it.animatedFraction)).toInt(), 0, 0, 0)) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) = remove()
                override fun onAnimationCancel(a: Animator) = remove()
            })
            start()
        }
    }

    /**
     * Live preview: three little pages in a rounded window; the middle of the loop turns one page forward and back, using
     * [WorkspaceFx.compute] for every page (Cascade moves the little icons itself through [WorkspaceFx.kid]). Dynamic picks
     * a different style for every turn, like the real home screen does.
     */
    private inner class Preview(private val style: Int) : FrameLayout(activity) {
        private val pages = Array(3) { MiniPage(it) }
        private val p = WorkspaceFx.P()
        private var phase = -1
        private val visRect = android.graphics.Rect()
        private var dynStyle = WorkspaceFx.CUBE

        init {
            clipChildren = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(12f))
            }
            clipToOutline = true
            setBackgroundColor(if (night) Color.argb(60, 0, 0, 0) else Color.argb(30, 0, 0, 0))
            for (pg in pages) addView(pg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        fun start(): ValueAnimator {
            val a = ValueAnimator.ofFloat(0f, 1f)
            a.duration = 3200L
            a.interpolator = LinearInterpolator()
            a.repeatCount = ValueAnimator.INFINITE
            a.addUpdateListener { frame(it.animatedFraction) }
            a.start()
            return a
        }

        private fun ease(x: Float): Float {
            val t = x.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun frame(f: Float) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            // tiles that are scrolled out of the sheet don't animate (saves the main thread and the battery)
            if (!isShown || !getLocalVisibleRect(visRect)) return
            // 0..0.15 rest, 0.15..0.45 forward, 0.45..0.6 rest, 0.6..0.9 back, 0.9..1 rest
            val pos: Float
            val forward: Boolean
            when {
                f < 0.15f -> { pos = 0f; forward = true }
                f < 0.45f -> { pos = ease((f - 0.15f) / 0.30f); forward = true }
                f < 0.60f -> { pos = 1f; forward = false }
                f < 0.90f -> { pos = 1f - ease((f - 0.60f) / 0.30f); forward = false }
                else -> { pos = 0f; forward = true }
            }
            // Dynamic: a new random style at every turn (the pages are at rest when the phase changes)
            val ph = if (f in 0.15f..0.60f) 1 else 2
            if (ph != phase) {
                phase = ph
                if (style == WorkspaceFx.DYNAMIC) dynStyle = WorkspaceFx.randomStyle(dynStyle)
            }
            val eff = if (style == WorkspaceFx.DYNAMIC) dynStyle else style
            for (i in 0 until 3) {
                val pg = pages[i]
                val o = i - pos
                val a = abs(o)
                pg.kidMode = 0
                if (eff == WorkspaceFx.SLIDE || a < 0.002f || a > 0.995f) {
                    pg.pivotX = w / 2f
                    pg.pivotY = h / 2f
                    pg.rotationX = 0f
                    pg.rotationY = 0f
                    pg.rotation = 0f
                    pg.scaleX = 1f
                    pg.scaleY = 1f
                    pg.alpha = 1f
                    pg.translationX = o * w
                    pg.translationY = 0f
                    pg.translationZ = 0f
                } else {
                    WorkspaceFx.compute(eff, o, w, h, p)
                    pg.cameraDistance = density * 9000f
                    pg.pivotX = w * p.pivotX
                    pg.pivotY = h * p.pivotY
                    pg.rotationX = p.rotX
                    pg.rotationY = p.rotY
                    pg.rotation = p.rotZ
                    pg.scaleX = p.sx
                    pg.scaleY = p.sy
                    pg.alpha = p.a
                    pg.translationX = o * w + p.tx
                    pg.translationY = p.ty
                    pg.translationZ = p.tz * density
                    pg.kidMode = p.kids
                    pg.kidO = o
                }
                pg.invalidate()
            }
        }
    }

    private inner class MiniPage(private val idx: Int) : View(activity) {
        var kidMode = 0
        var kidO = 0f
        private val k = FloatArray(3)
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 255, 255, 255) }
        private val r = RectF()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            fill.color = PAGE_COLORS[idx % PAGE_COLORS.size]
            val inset = dp(3f)
            r.set(inset, inset, w - inset, h - inset)
            canvas.drawRoundRect(r, dp(10f), dp(10f), fill)
            // 3 x 4 little "icons"; Cascade moves / shrinks them one by one
            val cols = 3
            val rows = 4
            val padX = dp(12f)
            val padY = dp(14f)
            val cw = (w - 2 * padX) / cols
            val ch = (h - 2 * padY) / rows
            val s0 = minOf(cw, ch) * 0.62f
            for (y in 0 until rows) {
                for (x in 0 until cols) {
                    var cx = padX + cw * (x + 0.5f)
                    var cy = padY + ch * (y + 0.5f)
                    var s = s0
                    if (kidMode != 0) {
                        WorkspaceFx.kid(kidMode, kidO, w, h, (y + 0.5f) / rows, (x + 0.5f) / cols, k)
                        cx += k[0]
                        cy += k[2]
                        s *= k[1]
                    }
                    canvas.drawRoundRect(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2, s * 0.3f, s * 0.3f, dot)
                }
            }
        }
    }

    companion object {
        @Volatile
        var current: TransitionPicker? = null
            private set

        fun isShowing(): Boolean = current != null

        private const val TILE_W = 96f
        private const val PREVIEW_H = 128f
        private const val SLIDE_DP = 420f
        private val PAGE_COLORS = intArrayOf(
            Color.rgb(74, 118, 214), Color.rgb(142, 92, 214), Color.rgb(32, 160, 150)
        )

        fun show(activity: Activity): Boolean {
            current?.dismiss(false)
            val d = TransitionPicker(activity)
            val ok = try {
                d.build()
            } catch (t: Throwable) {
                GlassLog.e("transition picker failed", t)
                false
            }
            if (ok) current = d
            return ok
        }

        fun dismissCurrent(animated: Boolean) {
            current?.dismiss(animated)
        }
    }
}
