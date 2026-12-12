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
import android.graphics.RuntimeShader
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
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.thunder.glass.internal.GlassLog
import kotlin.math.hypot
import kotlin.math.max

/**
 * "Unlock style" sheet of the home edit bar: a glass sheet with two rows of live, looping previews.
 *  - Unlock style: the lock screen effect (same AGSL as the real one, see [UnlockStyleShader]) -> `thunder_glass_unlock_style`
 *  - Home after unlock: how the home screen settles in (same maths as [UnlockSettle]) -> `thunder_glass_unlock_settle`
 * Tap = pick it, the value is written and the tile replays its animation. Back / tap outside closes it.
 */
internal class UnlockStylePicker private constructor(private val activity: Activity) {

    private val res = activity.resources
    private val density = res.displayMetrics.density
    private val night = (res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private var root: FrameLayout? = null
    private var card: View? = null
    private var backCallback: OnBackInvokedCallback? = null
    private var closing = false
    private val tiles = ArrayList<Tile>()
    private var picked = UnlockStyle.WATER
    private var pickedSettle = UnlockSettle.DEFAULT

    private fun dp(v: Float) = v * density
    private fun dpi(v: Float) = (v * density + 0.5f).toInt()

    private interface Loop {
        fun start()
        fun stop()
        fun replay()
    }

    /** [group]: [GROUP_STYLE] (lock screen effect) or [GROUP_SETTLE] (how the home screen settles in). */
    private class Tile(val group: Int, val index: Int, val box: View, val label: TextView, val frame: GradientDrawable, val preview: Loop?)

    private fun build(): Boolean {
        val decor = activity.window?.decorView as? ViewGroup ?: return false
        if (decor.width <= 0) return false
        GlassEngine.init(activity)

        val primary = if (night) Color.WHITE else Color.rgb(27, 28, 32)
        val navBottom = decor.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())?.bottom ?: 0
        picked = ModulePrefs.int(PrefKeys.UNLOCK_STYLE, PrefKeys.DEFAULT_UNLOCK_STYLE).coerceIn(0, UnlockStyle.COUNT - 1)
        pickedSettle = ModulePrefs.int(PrefKeys.UNLOCK_SETTLE, UnlockSettle.DEFAULT).coerceIn(0, UnlockSettle.COUNT - 1)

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
                text = "Unlock style"
                setTextColor(primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        cardView.addView(
            TextView(activity).apply {
                text = "Plays when the screen unlocks"
                setTextColor(primary)
                alpha = 0.6f
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(2f) }
        )

        val styleStrip = addStrip(cardView, GROUP_STYLE, UnlockStyle.ORDER, primary, 16f)

        cardView.addView(
            TextView(activity).apply {
                text = "Home after unlock"
                setTextColor(primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(20f) }
        )
        cardView.addView(
            TextView(activity).apply {
                text = "How the icons settle in, with any style above"
                setTextColor(primary)
                alpha = 0.6f
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(2f) }
        )
        val settleStrip = addStrip(cardView, GROUP_SETTLE, UnlockSettle.ORDER, primary, 12f)

        addSlider(cardView, "Lock screen effect length", PrefKeys.UNLOCK_RIPPLE_DURATION, PrefKeys.DEFAULT_UNLOCK_RIPPLE_DURATION, 500f, 3000f, primary, 18f)
        addSlider(cardView, "Home settle length", PrefKeys.UNLOCK_SETTLE_DURATION, PrefKeys.DEFAULT_UNLOCK_SETTLE_DURATION, 300f, 2000f, primary, 6f)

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
        // the picked tiles are scrolled into the middle
        centerPicked(styleStrip, GROUP_STYLE)
        centerPicked(settleStrip, GROUP_SETTLE)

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

    private fun addStrip(cardView: LinearLayout, group: Int, ids: IntArray, primary: Int, top: Float): HorizontalScrollView {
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
        for (i in ids) {
            val tile = buildTile(group, i, primary)
            tiles += tile
            row.addView(
                tile.box,
                LinearLayout.LayoutParams(dpi(TILE_W), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dpi(12f) }
            )
        }
        strip.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        cardView.addView(
            strip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(top) }
        )
        return strip
    }

    /** A thin length slider (ms, steps of 50): the value is written when the finger lifts. */
    private fun addSlider(cardView: LinearLayout, title: String, key: String, def: Float, minMs: Float, maxMs: Float, primary: Int, top: Float) {
        val step = 50
        val lo = (minMs / step).toInt()
        val hi = (maxMs / step).toInt()
        val cur = (ModulePrefs.float(key, def) / step).toInt().coerceIn(lo, hi)
        val line = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(22f), 0, dpi(22f), 0)
        }
        val name = TextView(activity).apply {
            text = title
            setTextColor(primary)
            alpha = 0.8f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }
        val value = TextView(activity).apply {
            setTextColor(primary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.END
        }
        fun show(v: Int) { value.text = String.format(java.util.Locale.US, "%.2f s", v * step / 1000f) }
        show(cur)
        line.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        line.addView(value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        cardView.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(top) })
        val blue = android.content.res.ColorStateList.valueOf(Color.rgb(66, 133, 244))
        val bar = android.widget.SeekBar(activity).apply {
            max = hi - lo
            progress = cur - lo
            progressTintList = blue
            thumbTintList = blue
            setPadding(dpi(22f), dpi(4f), dpi(22f), dpi(4f))
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) = show(p + lo)
                override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar) {
                    if (!ModulePrefs.putInt(key, (sb.progress + lo) * step)) {
                        Toast.makeText(activity, "Couldn't save the length", Toast.LENGTH_SHORT).show()
                    }
                }
            })
        }
        cardView.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun pickedOf(group: Int) = if (group == GROUP_STYLE) picked else pickedSettle

    private fun centerPicked(strip: HorizontalScrollView, group: Int) {
        strip.post {
            val row = strip.getChildAt(0) ?: return@post
            val t = tiles.firstOrNull { it.group == group && it.index == pickedOf(group) }?.box ?: return@post
            strip.scrollTo((row.paddingLeft + t.left + t.width / 2 - strip.width / 2).coerceAtLeast(0), 0)
        }
    }

    private fun buildTile(group: Int, index: Int, primary: Int): Tile {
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
        val preview: View = if (group == GROUP_STYLE) Preview(index) else SettlePreview(index)
        val holder = FrameLayout(activity).apply {
            background = frame
            setPadding(dpi(5f), dpi(5f), dpi(5f), dpi(5f))
        }
        holder.addView(preview, FrameLayout.LayoutParams(dpi(TILE_W - 10f), dpi(PREVIEW_H)))
        box.addView(holder, LinearLayout.LayoutParams(dpi(TILE_W), ViewGroup.LayoutParams.WRAP_CONTENT))
        val label = TextView(activity).apply {
            text = if (group == GROUP_STYLE) UnlockStyle.NAMES[index] else UnlockSettle.NAMES[index]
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
        box.setOnClickListener { pick(group, index) }
        val loop = preview as Loop
        loop.start()
        return Tile(group, index, box, label, frame, loop)
    }

    private fun pick(group: Int, index: Int) {
        if (closing) return
        val key = if (group == GROUP_STYLE) PrefKeys.UNLOCK_STYLE else PrefKeys.UNLOCK_SETTLE
        if (!ModulePrefs.putInt(key, index)) {
            Toast.makeText(activity, "Couldn't save the unlock style", Toast.LENGTH_SHORT).show()
            return
        }
        if (group == GROUP_STYLE) picked = index else pickedSettle = index
        try {
            activity.window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        } catch (_: Throwable) {
        }
        refreshSelection(true)
        tiles.firstOrNull { it.group == group && it.index == index }?.preview?.replay()
    }

    private fun refreshSelection(animate: Boolean) {
        val blue = Color.rgb(66, 133, 244)
        for (t in tiles) {
            val on = t.index == pickedOf(t.group)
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
        tiles.forEach { it.preview?.stop() }
        tiles.clear()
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
     * Live preview: a little dark "lock screen" with the sensor dot near the bottom; the effect plays from it, rests,
     * and loops. Water has no backdrop to refract here, so it is drawn as soft rings. Random shows a different style
     * on every loop.
     */
    private inner class Preview(private val style: Int) : View(activity), Loop {
        private val agsl: RuntimeShader? = if (style == UnlockStyle.WATER || style == UnlockStyle.OFF) null else RuntimeShader(UnlockStyleShader.SOURCE)
        private val paint = Paint().also { p -> agsl?.let { p.shader = it } }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
        private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.FILL }
        private val sensor = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.STROKE
            color = Color.argb(150, 255, 255, 255)
        }
        private val visRect = android.graphics.Rect()
        private var anim: ValueAnimator? = null
        private var t = 0f
        private var lastFraction = 1f
        private var dyn = UnlockStyle.AURA

        init {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(12f))
            }
            clipToOutline = true
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(16, 20, 40), Color.rgb(52, 34, 84))
            )
            sensor.strokeWidth = dp(1.4f)
        }

        override fun start() {
            anim?.cancel()
            anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 3000L
                interpolator = LinearInterpolator()
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { frame(it.animatedFraction) }
                start()
            }
        }

        override fun replay() {
            anim?.currentPlayTime = 0L
        }

        override fun stop() {
            anim?.cancel()
            anim = null
        }

        private fun frame(f: Float) {
            // tiles that are scrolled out of the sheet don't animate (saves the main thread and the battery)
            if (!isShown || !getLocalVisibleRect(visRect)) return
            if (f < lastFraction && style == UnlockStyle.RANDOM) dyn = UnlockStyle.randomStyle(dyn)
            lastFraction = f
            // 0..0.72 the effect, then a short rest
            t = (f / 0.72f).coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val ox = w / 2f
            val oy = h * 0.80f
            val eff = if (style == UnlockStyle.RANDOM) dyn else style
            if (eff == UnlockStyle.OFF) {
                // "Off": a still lock screen, the sensor dot crossed out
                canvas.drawLine(ox - dp(8f), oy + dp(8f), ox + dp(8f), oy - dp(8f), sensor)
            } else if (t < 1f) {
                if (eff == UnlockStyle.WATER) {
                    drawWater(canvas, w, h, ox, oy)
                } else {
                    agsl?.let {
                        it.setFloatUniform(UnlockStyleShader.RESOLUTION, w, h)
                        it.setFloatUniform(UnlockStyleShader.ORIGIN, ox, oy)
                        it.setFloatUniform(UnlockStyleShader.PROGRESS, t)
                        it.setFloatUniform(UnlockStyleShader.STRENGTH, 1f)
                        it.setFloatUniform(UnlockStyleShader.STYLE, eff.toFloat())
                        // the preview is roughly a quarter of the screen: scale the line widths with it
                        it.setFloatUniform(UnlockStyleShader.DENSITY, density * PREVIEW_SCALE)
                        canvas.drawPaint(paint)
                    }
                }
            }
            canvas.drawCircle(ox, oy, dp(5f), sensor)
        }

        private fun drawWater(canvas: Canvas, w: Float, h: Float, ox: Float, oy: Float) {
            val maxR = hypot(max(ox, w - ox), max(oy, h - oy))
            val e = 1f - (1f - t) * (1f - t) * (1f - t)
            val fade = (1f - t).coerceIn(0f, 1f)
            val r = e * maxR
            disc.color = Color.argb((46f * fade).toInt(), 190, 225, 255)
            canvas.drawCircle(ox, oy, r, disc)
            ring.strokeWidth = dp(2.2f)
            ring.color = Color.argb((210f * fade).toInt(), 215, 240, 255)
            canvas.drawCircle(ox, oy, r, ring)
            ring.strokeWidth = dp(1.2f)
            ring.color = Color.argb((120f * fade).toInt(), 190, 225, 255)
            canvas.drawCircle(ox, oy, r * 0.82f, ring)
            canvas.drawCircle(ox, oy, r * 0.64f, ring)
        }
    }

    /**
     * Live preview of an unlock settle style: a little home screen (4 x 4 icons and a dock) under a dark "lock screen"
     * that lifts away; the icons then do exactly what [UnlockSettle] does to the real ones. Loops; Random changes style
     * on every loop.
     */
    private inner class SettlePreview(private val style: Int) : View(activity), Loop {
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val dockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(52, 255, 255, 255) }
        private val scrim = Paint().apply { color = Color.rgb(10, 12, 24) }
        private val sensor = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.STROKE
            color = Color.argb(150, 255, 255, 255)
        }
        private val rect = android.graphics.RectF()
        private val visRect = android.graphics.Rect()
        private val icon = UnlockSettle.Icon()
        private var anim: ValueAnimator? = null
        private var ms = UnlockSettle.TOTAL_MS.toFloat()
        private var lastFraction = 1f
        private var dyn = UnlockSettle.ZOOM

        init {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(12f))
            }
            clipToOutline = true
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(38, 92, 130), Color.rgb(64, 48, 120))
            )
            sensor.strokeWidth = dp(1.4f)
        }

        override fun start() {
            anim?.cancel()
            anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = SETTLE_LOOP_MS
                interpolator = LinearInterpolator()
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { frame(it.animatedFraction) }
                start()
            }
        }

        override fun replay() {
            anim?.currentPlayTime = 0L
        }

        override fun stop() {
            anim?.cancel()
            anim = null
        }

        private fun frame(f: Float) {
            if (!isShown || !getLocalVisibleRect(visRect)) return
            if (f < lastFraction && style == UnlockSettle.RANDOM) dyn = UnlockSettle.randomStyle(dyn)
            lastFraction = f
            // a short "locked" moment first, then the unlock
            ms = f * SETTLE_LOOP_MS - SETTLE_LOCKED_MS
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val eff = if (style == UnlockSettle.RANDOM) dyn else style
            val t = max(ms, 0f)
            val moving = eff != UnlockSettle.OFF

            val pad = w * 0.10f
            val cell = (w - 2f * pad) / 4f
            val size = cell * 0.62f
            val corner = size * 0.28f
            val top = h * 0.12f
            val dockY = h * 0.86f

            canvas.save()
            val ps = if (moving) UnlockSettle.pageScale(eff, t, 1f) else 1f
            canvas.scale(ps, ps, w / 2f, h / 2f)
            rect.set(pad * 0.6f, dockY - cell * 0.5f, w - pad * 0.6f, dockY + cell * 0.5f)
            canvas.drawRoundRect(rect, cell * 0.32f, cell * 0.32f, dockPaint)
            for (i in 0 until 20) {
                val r = i / 4
                val c = i % 4
                val cx = pad + cell * (c + 0.5f)
                val cy = if (r < 4) top + cell * 1.05f * (r + 0.5f) else dockY
                if (moving) {
                    UnlockSettle.icon(
                        eff, t, UnlockSettle.order(eff, cx, cy, w, h), 1f,
                        ((cx - w / 2f) / (w / 2f)).coerceIn(-1f, 1f), ((cy - h / 2f) / (h / 2f)).coerceIn(-1f, 1f), icon
                    )
                } else {
                    icon.scale = 1f; icon.alpha = 1f; icon.ty = 0f; icon.tx = 0f; icon.rot = 0f
                }
                val half = size * icon.scale / 2f
                val x = cx + icon.tx * density * SETTLE_PREVIEW_SCALE
                val y = cy + icon.ty * density * SETTLE_PREVIEW_SCALE
                val col = ICON_COLORS[(i * 7) % ICON_COLORS.size]
                iconPaint.color = Color.argb((255f * icon.alpha).toInt(), Color.red(col), Color.green(col), Color.blue(col))
                rect.set(x - half, y - half, x + half, y + half)
                canvas.save()
                canvas.rotate(icon.rot, x, y)
                canvas.drawRoundRect(rect, corner * icon.scale, corner * icon.scale, iconPaint)
                canvas.restore()
            }
            canvas.restore()

            // the lock screen lifting away
            val lock = if (ms < 0f) 1f else (1f - ms / SETTLE_SCRIM_MS).coerceIn(0f, 1f)
            if (lock > 0f) {
                scrim.alpha = (235f * lock).toInt()
                canvas.drawRect(0f, 0f, w, h, scrim)
                sensor.alpha = (150f * lock).toInt()
                canvas.drawCircle(w / 2f, h * 0.80f, dp(5f), sensor)
            }
        }
    }

    companion object {
        @Volatile
        var current: UnlockStylePicker? = null
            private set

        fun isShowing(): Boolean = current != null

        private const val TILE_W = 96f
        private const val PREVIEW_H = 128f
        private const val SLIDE_DP = 420f
        private const val PREVIEW_SCALE = 0.28f

        private const val GROUP_STYLE = 0
        private const val GROUP_SETTLE = 1
        private const val SETTLE_LOOP_MS = 2600L
        private const val SETTLE_LOCKED_MS = 450f
        private const val SETTLE_SCRIM_MS = 240f
        private const val SETTLE_PREVIEW_SCALE = 0.35f
        private val ICON_COLORS = intArrayOf(
            Color.rgb(255, 255, 255), Color.rgb(255, 196, 92), Color.rgb(120, 214, 140),
            Color.rgb(110, 170, 255), Color.rgb(255, 128, 128), Color.rgb(190, 150, 255)
        )

        fun show(activity: Activity): Boolean {
            current?.dismiss(false)
            val d = UnlockStylePicker(activity)
            val ok = try {
                d.build()
            } catch (t: Throwable) {
                GlassLog.e("unlock style picker failed", t)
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
