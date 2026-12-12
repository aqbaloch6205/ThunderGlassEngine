package com.thunder.glass

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Picture
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.DateFormat
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.HostApplication
import com.thunder.glass.internal.call
import java.util.Calendar
import java.util.Collections
import java.util.WeakHashMap

/**
 * Thunder always-on display clock.
 *
 * The stock AOD keeps working (notifications, smartspace, burn-in, brightness). When a Thunder clock is picked in
 * Styles (`thunder_aod_clock_style` > 0) and the always-on display is really showing (doze amount 1), the stock clock
 * faces are made see-through (View.transitionAlpha, which no SystemUI animation touches) and our own clock is drawn in a
 * small overlay window on the same spot. Entry fade, minute change slide and a tiny burn-in shift are done here.
 * Style 0 ("System") never touches anything.
 *
 * Hooks: only the two that already exist: `onDozeAmount` (StatusBarStateControllerImpl.setDozeAmountInternal) and
 * `onClock` (KeyguardClockViewBinder.addClockViews / ClockEventController.setClock). No new smali.
 *
 * Settings: System `thunder_aod_clock_style`, `thunder_aod_clock_color`; Secure `doze_always_on`.
 */
internal object AodOverlay {

    private const val TAG = "AodOverlay"
    private const val WINDOW_TITLE = "ThunderAodClock"
    private const val TYPE_SECURE_SYSTEM_OVERLAY = 2015
    private const val KEY_STYLE = "thunder_aod_clock_style"
    private const val KEY_COLOR = "thunder_aod_clock_color"
    private const val KEY_MASTER = "doze_always_on"
    private const val SHOW_AT = 0.99f
    private val FACE_METHODS = listOf("getSmallClock", "getLargeClock")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val clockViews: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private var view: AodClockView? = null
    private var stockHidden = false

    /** KeyguardClockViewBinder.addClockViews(clock) / ClockEventController.setClock(clock): first arg. */
    fun onClock(clock: Any) {
        Guard.run("$TAG.onClock", Unit) {
            FACE_METHODS.forEach { method ->
                val face = clock.call(method) ?: return@forEach
                (face.call("getView") as? View)?.let { clockViews += it }
                (face.call("getLayout")?.call("getViews") as? Iterable<*>)?.filterIsInstance<View>()?.forEach { clockViews += it }
            }
            if (stockHidden) setStock(true) // a clock face added while AOD is showing must be hidden too
        }
    }

    /** StatusBarStateControllerImpl.setDozeAmountInternal(float) (after). */
    fun onDozeAmount(amount: Float) {
        if (Looper.myLooper() == Looper.getMainLooper()) update(amount) else mainHandler.post { update(amount) }
    }

    private fun update(amount: Float) {
        Guard.run("$TAG.update", Unit) {
            val ctx = HostApplication.get() ?: return@run
            val style = if (amount >= SHOW_AT) styleNow(ctx) else AodClock.STOCK
            if (style == AodClock.STOCK) dismiss() else present(ctx, style)
        }
    }

    private fun styleNow(ctx: Context): Int = try {
        val cr = ctx.contentResolver
        if (Settings.Secure.getInt(cr, KEY_MASTER, 0) != 1) AodClock.STOCK
        else Settings.System.getInt(cr, KEY_STYLE, AodClock.STOCK).coerceIn(0, AodClock.COUNT - 1)
    } catch (_: Throwable) {
        AodClock.STOCK
    }

    private fun colorNow(ctx: Context): Int = try {
        Settings.System.getInt(ctx.contentResolver, KEY_COLOR, AodColors.DEFAULT).coerceIn(0, AodColors.COUNT - 1)
    } catch (_: Throwable) {
        AodColors.DEFAULT
    }

    private fun present(ctx: Context, style: Int) {
        val region = region()
        val current = view
        if (current != null) {
            current.configure(style, colorNow(ctx), region)
            setStock(true)
            return
        }
        val manager = ctx.getSystemService(WindowManager::class.java) ?: return
        val created = AodClockView(ctx)
        created.configure(style, colorNow(ctx), region)
        manager.addView(created, layoutParams())
        view = created
        setStock(true)
        created.enter()
        GlassLog.d("aod clock shown: style=$style")
    }

    private fun dismiss() {
        val current = view ?: run {
            if (stockHidden) setStock(false)
            return
        }
        view = null
        setStock(false)
        current.leave {
            Guard.run("$TAG.remove", Unit) {
                if (current.isAttachedToWindow) HostApplication.get()?.getSystemService(WindowManager::class.java)?.removeViewImmediate(current)
            }
        }
    }

    /** true = hide the stock clock faces, false = give them back. */
    private fun setStock(hide: Boolean) {
        stockHidden = hide
        val a = if (hide) 0f else 1f
        clockViews.toList().forEach { it.call("setTransitionAlpha", a) }
    }

    /** Where the stock clock is on screen right now (our clock sits in the same spot, so the icons below still line up). */
    private fun region(): RectF? {
        var best: View? = null
        var area = 0
        for (v in clockViews) {
            if (!v.isAttachedToWindow || !v.isShown || v.width <= 0 || v.height <= 0) continue
            val a = v.width * v.height
            if (a > area) { area = a; best = v }
        }
        val b = best ?: return null
        val loc = IntArray(2)
        b.getLocationOnScreen(loc)
        return RectF(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + b.width).toFloat(), (loc[1] + b.height).toFloat())
    }

    private fun layoutParams(): WindowManager.LayoutParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        TYPE_SECURE_SYSTEM_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT
    ).apply {
        title = WINDOW_TITLE
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
    }
}

/** The overlay itself: draws the picked clock, fades / slides it in, changes minute with a small slide, shifts a few px for burn-in. */
internal class AodClockView(context: Context) : View(context) {

    private val painter = AodClockPainter()
    private val density = context.resources.displayMetrics.density
    private var style = AodClock.STOCK
    private var color = AodColors.DEFAULT
    private var region: RectF? = null
    private var enter = 0f
    private var swap = 1f
    private var shownHour = -1
    private var shownMin = -1
    private var prevHour = 0
    private var prevMin = 0
    private var enterAnim: ValueAnimator? = null
    private var swapAnim: ValueAnimator? = null

    private val tick = object : Runnable {
        override fun run() {
            minuteChanged()
            postDelayed(this, 60_000L - System.currentTimeMillis() % 60_000L + 50L)
        }
    }

    fun configure(style: Int, color: Int, region: RectF?) {
        this.style = style
        this.color = color
        this.region = region
        invalidate()
    }

    fun enter() {
        enterAnim?.cancel()
        enterAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 650
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { enter = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    fun leave(done: () -> Unit) {
        enterAnim?.cancel()
        enterAnim = ValueAnimator.ofFloat(enter, 0f).apply {
            duration = 160
            addUpdateListener { enter = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { done() }
            })
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val cal = Calendar.getInstance()
        shownHour = cal.get(Calendar.HOUR_OF_DAY)
        shownMin = cal.get(Calendar.MINUTE)
        postDelayed(tick, 60_000L - System.currentTimeMillis() % 60_000L + 50L)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        enterAnim?.cancel()
        swapAnim?.cancel()
        super.onDetachedFromWindow()
    }

    private fun minuteChanged() {
        val cal = Calendar.getInstance()
        val h = cal.get(Calendar.HOUR_OF_DAY)
        val m = cal.get(Calendar.MINUTE)
        if (h == shownHour && m == shownMin) return
        prevHour = shownHour
        prevMin = shownMin
        shownHour = h
        shownMin = m
        swapAnim?.cancel()
        swapAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener { swap = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    /** Height of the clock in this style (dry run into a Picture), to centre it in the stock clock's spot. */
    private fun clockHeight(w: Float, is24: Boolean): Float {
        val pic = Picture()
        val c: Canvas = pic.beginRecording(w.toInt().coerceAtLeast(1), 10)
        val bottom = painter.draw(c, w, 0f, style, color, shownHour.coerceAtLeast(0), shownMin.coerceAtLeast(0), is24, 1f)
        pic.endRecording()
        return bottom
    }

    override fun onDraw(c: Canvas) {
        if (style == AodClock.STOCK || enter <= 0f) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f) return
        val is24 = DateFormat.is24HourFormat(context)
        val r = region
        val ch = clockHeight(w, is24)
        var top = if (r != null && r.height() > ch) r.top + (r.height() - ch) / 2f else h * 0.14f
        // burn-in: a few pixels of drift, different every minute
        val m = if (shownMin < 0) 0 else shownMin
        val dx = ((m * 5) % 7 - 3) * density * 1.5f
        val dy = ((m * 3) % 5 - 2) * density * 1.5f
        top += dy

        val s = 0.94f + 0.06f * enter
        c.save()
        c.translate(dx, (1f - enter) * 10f * density)
        c.scale(s, s, w / 2f, top)
        if (swap < 1f && prevHour >= 0) {
            c.save()
            c.translate(0f, -8f * density * swap)
            painter.draw(c, w, top, style, color, prevHour, prevMin, is24, enter * (1f - swap))
            c.restore()
        }
        c.save()
        c.translate(0f, 8f * density * (1f - swap))
        painter.draw(c, w, top, style, color, shownHour.coerceAtLeast(0), m, is24, enter * swap)
        c.restore()
        c.restore()
    }
}
