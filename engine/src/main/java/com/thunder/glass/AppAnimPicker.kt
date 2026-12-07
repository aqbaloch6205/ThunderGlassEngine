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
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.thunder.glass.internal.GlassLog

/**
 * "App animation" sheet of the home edit bar: one live, looping preview per preset (a little window that grows out of an
 * icon and flies back, on the very same curves the real app open uses, see [AppAnimStyle]). Tap = pick it; it is used for the
 * next app you open. Back / tap outside closes it.
 */
internal class AppAnimPicker private constructor(private val activity: Activity) {

    private val res = activity.resources
    private val density = res.displayMetrics.density
    private val night = (res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private var root: FrameLayout? = null
    private var card: View? = null
    private var backCallback: OnBackInvokedCallback? = null
    private var closing = false
    private val tiles = ArrayList<Tile>()
    private val loops = ArrayList<ValueAnimator>()
    private var picked = AppAnimStyle.DEFAULT

    private fun dp(v: Float) = v * density
    private fun dpi(v: Float) = (v * density + 0.5f).toInt()

    private class Tile(val index: Int, val box: View, val label: TextView, val frame: GradientDrawable)

    private fun build(): Boolean {
        val decor = activity.window?.decorView as? ViewGroup ?: return false
        if (decor.width <= 0) return false
        GlassEngine.init(activity)
        AppAnimStyle.load(activity)

        val primary = if (night) Color.WHITE else Color.rgb(27, 28, 32)
        val navBottom = decor.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())?.bottom ?: 0
        picked = AppAnimStyle.current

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
                text = "App animation"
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
        for (i in 0 until AppAnimStyle.COUNT) {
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
            text = AppAnimStyle.NAMES[index]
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
        AppAnimStyle.set(activity, index)
        try {
            activity.window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        } catch (_: Throwable) {
        }
        refreshSelection(true)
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

    fun dismiss(animated: Boolean) {
        if (closing) return
        closing = true
        if (current === this) current = null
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
     * Live preview: a little window grows out of an icon to fill the screen and flies back, using the preset's own curves
     * (the window size follows the vertical curve, its horizontal travel the x curve, like the real thing). Stock plays a
     * plain ease. Tiles scrolled out of the sheet don't animate.
     */
    private inner class Preview(private val style: Int) : View(activity) {
        private var f = 0f
        private val visRect = android.graphics.Rect()
        private val screen = Paint(Paint.ANTI_ALIAS_FLAG)
        private val window = Paint(Paint.ANTI_ALIAS_FLAG)
        private val icon = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        private val stock = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)

        init {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(12f))
            }
            clipToOutline = true
            screen.color = if (night) Color.argb(70, 0, 0, 0) else Color.argb(36, 0, 0, 0)
            window.color = Color.rgb(74, 118, 214)
            icon.color = Color.rgb(255, 255, 255)
        }

        fun start(): ValueAnimator {
            val a = ValueAnimator.ofFloat(0f, 1f)
            a.duration = 2600L
            a.interpolator = LinearInterpolator()
            a.repeatCount = ValueAnimator.INFINITE
            a.addUpdateListener {
                f = it.animatedFraction
                // tiles that are scrolled out of the sheet don't animate (saves the main thread and the battery)
                if (isShown && getLocalVisibleRect(visRect)) invalidate()
            }
            a.start()
            return a
        }

        private fun curve(x: Boolean, t: Float): Float {
            val c = if (x) AppAnimStyle.curveX(style) else AppAnimStyle.curveY(style)
            return (c ?: stock).getInterpolation(t.coerceIn(0f, 1f))
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            canvas.drawRect(0f, 0f, w, h, screen)
            // 0..0.12 rest, 0.12..0.5 open, 0.5..0.66 hold, 0.66..0.94 close, rest
            val open: Float
            val back: Boolean
            when {
                f < 0.12f -> { open = 0f; back = false }
                f < 0.50f -> { open = (f - 0.12f) / 0.38f; back = false }
                f < 0.66f -> { open = 1f; back = false }
                f < 0.94f -> { open = 1f - (f - 0.66f) / 0.28f; back = true }
                else -> { open = 0f; back = false }
            }
            // the little icon (bottom left) and the window it becomes
            val s = dp(18f)
            val ix = dp(14f)
            val iy = h - dp(34f)
            val py = curve(false, open)
            val px = curve(true, open)
            val left = ix * (1f - px)
            val top = iy * (1f - py)
            val right = (ix + s) + (w - (ix + s)) * px
            val bottom = (iy + s) + (h - (iy + s)) * py
            r.set(left, top, right, bottom)
            val radius = dp(5f) + (dp(12f) - dp(5f)) * py
            canvas.drawRoundRect(r, radius, radius, window)
            if (py < 0.6f) {
                icon.alpha = ((1f - py / 0.6f) * 255f).toInt()
                r.set(ix, iy, ix + s, iy + s)
                canvas.drawRoundRect(r, s * 0.3f, s * 0.3f, icon)
            }
        }
    }

    companion object {
        @Volatile
        var current: AppAnimPicker? = null
            private set

        fun isShowing(): Boolean = current != null

        private const val TILE_W = 96f
        private const val PREVIEW_H = 128f
        private const val SLIDE_DP = 420f

        fun show(activity: Activity): Boolean {
            current?.dismiss(false)
            val d = AppAnimPicker(activity)
            val ok = try {
                d.build()
            } catch (t: Throwable) {
                GlassLog.e("app animation picker failed", t)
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
