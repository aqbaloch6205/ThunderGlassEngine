package com.thunder.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.LinearInterpolator
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.call
import java.lang.ref.WeakReference
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max

/**
 * "Unlock settle": after an unlock the home screen settles into place (iOS / ColorOS feel).
 * Setting: `thunder_glass_unlock_settle` (0..11), length: `thunder_glass_unlock_settle_duration` (ms). It runs with any unlock style.
 *
 *   0 Off  1 Zoom (home comes from slightly bigger, iOS-like)  2 Rise (home grows out of the depth with a soft spring)
 *   3 Spring (icons pop in row by row)  4 Ripple (icons pop in as a wave from the fingerprint sensor)
 *   5 Float (icons float up from the dock to the top)  6 Random
 *   7 Soft  8 Drop  9 Sweep  10 Burst  11 Twist (see [ORDER] for the order the picker shows them)
 *
 * How the launcher hears about the unlock (no new smali): SystemUI already gets onKeyguardGoingAway / the GONE
 * transition ([UnlockRipple]); it writes a changing number to `thunder_glass_unlock_tick`. The launcher's settings
 * observer ([ModulePrefs]) sees it and plays the animation on the current page + dock.
 *
 * The maths ([pageScale], [icon], [order]) is shared with the live previews in [UnlockStylePicker].
 * Whole-home scaling uses View.animationMatrix (like [SmartPage]), so it never fights the launcher's own scaleX/alpha.
 */
internal object UnlockSettle {

    const val OFF = 0
    const val ZOOM = 1
    const val RISE = 2
    const val SPRING = 3
    const val RIPPLE = 4
    const val FLOAT = 5
    const val RANDOM = 6
    const val SOFT = 7     // premium: a very soft fade with a tiny settle
    const val DROP = 8     // unique: icons drop in from above, row by row, with a bounce
    const val SWEEP = 9    // unique: icons slide in from the left as a wave
    const val BURST = 10   // unique: icons fly out from the middle of the screen
    const val TWIST = 11   // unique: icons spin into place, diagonal wave
    const val COUNT = 12

    /** Used until the user picks one. */
    const val DEFAULT = ZOOM

    /** Indexed by id. */
    val NAMES = arrayOf("Off", "Zoom", "Rise", "Spring", "Ripple", "Float", "Random", "Soft", "Drop", "Sweep", "Burst", "Twist")

    /** The ids in the order the picker shows them. */
    val ORDER = intArrayOf(OFF, ZOOM, RISE, SOFT, SPRING, RIPPLE, FLOAT, DROP, SWEEP, BURST, TWIST, RANDOM)
    private val POOL = intArrayOf(ZOOM, RISE, SOFT, SPRING, RIPPLE, FLOAT, DROP, SWEEP, BURST, TWIST)

    fun randomStyle(except: Int): Int = POOL.filter { it != except }.random()

    fun resolve(value: Int): Int = when {
        value == RANDOM -> POOL.random()
        value in 0 until COUNT -> value
        else -> DEFAULT
    }

    /** Styles that scale the whole home screen (page + dock + dots). */
    fun usesPage(style: Int): Boolean = style == ZOOM || style == RISE || style == SOFT

    // ------------------------------------------------------------------ maths (shared with the previews)

    const val TOTAL_MS = 840L
    private const val PAGE_MS = 700f
    private const val ICON_MS = 540f
    private const val SPREAD_MS = 290f
    private const val FLOAT_DP = 46f
    private const val DROP_DP = 44f
    private const val SWEEP_DP = 30f
    private const val BURST_X_DP = 90f
    private const val BURST_Y_DP = 120f
    private const val TWIST_DEG = 24f

    /** Strength used when the home screen was already on screen when the signal came (no alpha, smaller moves). */
    const val LATE_AMP = 0.35f

    class Icon {
        @JvmField var scale = 1f
        @JvmField var alpha = 1f
        @JvmField var ty = 0f // dp
        @JvmField var tx = 0f // dp
        @JvmField var rot = 0f // degrees
    }

    /** Damped spring 0 -> 1 with a little overshoot; [k] damping, [w] frequency. */
    private fun spring(x: Float, k: Float, w: Float): Float {
        if (x >= 1f) return 1f
        if (x <= 0f) return 0f
        return 1f - exp(-k * x) * cos(w * x)
    }

    private fun easeOut(x: Float): Float {
        val c = x.coerceIn(0f, 1f)
        return 1f - (1f - c) * (1f - c) * (1f - c)
    }

    /** Scale of the whole home screen at [ms] after the start (1 = at rest). */
    fun pageScale(style: Int, ms: Float, amp: Float): Float {
        val x = (ms / PAGE_MS).coerceIn(0f, 1f)
        val s = when (style) {
            ZOOM -> 1.10f - 0.10f * spring(x, 7f, 6f)
            RISE -> 0.86f + 0.14f * spring(x, 6f, 8.5f)
            SOFT -> 1.045f - 0.045f * easeOut(x)
            else -> 1f
        }
        return 1f - (1f - s) * amp
    }

    /**
     * One icon at [ms]; [order] 0..1 is its place in the stagger (see [order]); [nx], [ny] are its place on the screen
     * from the middle (-1..1 each, used by Burst).
     */
    fun icon(style: Int, ms: Float, order: Float, amp: Float, nx: Float, ny: Float, out: Icon) {
        out.scale = 1f
        out.alpha = 1f
        out.ty = 0f
        out.tx = 0f
        out.rot = 0f
        when (style) {
            ZOOM, RISE -> out.alpha = easeOut(ms / (PAGE_MS * 0.45f))
            SOFT -> out.alpha = easeOut(ms / (PAGE_MS * 0.75f))
            SPRING, RIPPLE, FLOAT, DROP, SWEEP, BURST, TWIST -> {
                val x = ((ms - order * SPREAD_MS) / ICON_MS).coerceIn(0f, 1f)
                out.alpha = easeOut(x / 0.4f)
                when (style) {
                    SPRING -> out.scale = 0.55f + 0.45f * spring(x, 6.5f, 9f)
                    RIPPLE -> out.scale = 0.72f + 0.28f * spring(x, 6f, 10f)
                    FLOAT -> {
                        out.ty = FLOAT_DP * (1f - spring(x, 7f, 7f))
                        out.scale = 0.94f + 0.06f * easeOut(x)
                    }
                    DROP -> {
                        out.ty = -DROP_DP * (1f - spring(x, 5.5f, 10.5f))
                        out.scale = 0.9f + 0.1f * easeOut(x)
                    }
                    SWEEP -> {
                        out.tx = -SWEEP_DP * (1f - spring(x, 7f, 7f))
                        out.scale = 0.86f + 0.14f * easeOut(x)
                    }
                    BURST -> {
                        val s = spring(x, 6f, 9f)
                        out.tx = -nx * BURST_X_DP * (1f - s)
                        out.ty = -ny * BURST_Y_DP * (1f - s)
                        out.scale = 0.35f + 0.65f * s
                    }
                    else -> { // TWIST
                        val s = spring(x, 6f, 9.5f)
                        out.rot = -TWIST_DEG * (1f - s)
                        out.scale = 0.62f + 0.38f * s
                    }
                }
            }
        }
        if (amp < 1f) {
            out.alpha = 1f
            out.scale = 1f - (1f - out.scale) * amp
            out.ty *= amp
            out.tx *= amp
            out.rot *= amp
        }
    }

    /** Stagger place of an icon whose middle is at [cx], [cy] on a [w] x [h] screen. */
    fun order(style: Int, cx: Float, cy: Float, w: Float, h: Float): Float = when (style) {
        SPRING, DROP -> (cy / h).coerceIn(0f, 1f) // top row first, the dock last
        FLOAT -> (1f - cy / h).coerceIn(0f, 1f) // the dock first, the top row last
        SWEEP -> (cx / w).coerceIn(0f, 1f) // left to right
        TWIST -> ((cx / w + cy / h) / 2f).coerceIn(0f, 1f) // top-left to bottom-right
        BURST -> (hypot(cx - w / 2f, cy - h / 2f) / hypot(w / 2f, h / 2f)).coerceIn(0f, 1f) // from the middle outwards
        RIPPLE -> {
            // from the fingerprint sensor / bottom middle outwards, like the lock screen ripple
            val ox = w / 2f
            val oy = h * 0.88f
            val maxD = hypot(max(ox, w - ox), oy)
            (hypot(cx - ox, cy - oy) / maxD).coerceIn(0f, 1f)
        }
        else -> 0f
    }

    // ------------------------------------------------------------------ launcher runtime

    private const val TAG = "UnlockSettle"
    private const val START_FALLBACK_MS = 600L

    private class IconTarget(val view: View, val alpha: Float, val sx: Float, val sy: Float, val ty: Float, val tx: Float, val rot: Float, val order: Float, val nx: Float, val ny: Float)
    private class PageTarget(val view: View, val px: Float, val py: Float)

    private val main = Handler(Looper.getMainLooper())
    private var wsRef: WeakReference<View>? = null
    private var lastTick = Int.MIN_VALUE
    private var running: ValueAnimator? = null
    private var restore: (() -> Unit)? = null

    /** Launcher only (GlassEngine.onWorkspaceBound / onWorkspaceScrolled): remembers the workspace. */
    fun install(workspace: View) {
        if (wsRef?.get() === workspace) return
        GlassEngine.init(workspace) // settings must be readable before the first tick is remembered
        wsRef = WeakReference(workspace)
        if (lastTick == Int.MIN_VALUE) lastTick = ModulePrefs.int(PrefKeys.UNLOCK_TICK, 0)
    }

    /** Every settings change (key null = several at once). Does something only in the launcher, on a new unlock tick. */
    fun onPrefsChanged(key: String?) {
        if (key != null && key != PrefKeys.UNLOCK_TICK) return
        val ws = wsRef?.get() ?: return
        val tick = ModulePrefs.int(PrefKeys.UNLOCK_TICK, 0)
        if (tick == lastTick) return
        lastTick = tick
        Guard.run(TAG, Unit) { play(ws) }
    }

    private fun Context.activity(): Activity? {
        var c: Context? = this
        while (c != null) {
            if (c is Activity) return c
            c = (c as? ContextWrapper)?.baseContext
        }
        return null
    }

    private fun play(ws: View) {
        val style = resolve(ModulePrefs.int(PrefKeys.UNLOCK_SETTLE, DEFAULT).coerceIn(0, COUNT - 1))
        if (style == OFF) return
        val activity = ws.context.activity() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        if (HomeEditBar.isShown() || SmartPage.isShowing() || UnlockStylePicker.isShowing()) return
        val decor = activity.window?.decorView ?: return
        cancel()

        // Behind the lock screen the launcher window is hidden: get everything ready now and start on its first frame.
        // If it is already up and focused (slow signal), play a lighter version so nothing jumps.
        val late = decor.windowVisibility == View.VISIBLE && activity.hasWindowFocus()
        val amp = if (late) LATE_AMP else 1f

        val dm = activity.resources.displayMetrics
        val sw = dm.widthPixels.toFloat()
        val sh = dm.heightPixels.toFloat()
        val density = dm.density
        val hotseat = activity.call("getHotseat") as? View

        val icons = ArrayList<IconTarget>()
        val containers = ArrayList<ViewGroup>()
        val pageIndex = ws.call("getCurrentPage") as? Int ?: 0
        ((ws as? ViewGroup)?.getChildAt(pageIndex)?.call("getShortcutsAndWidgets") as? ViewGroup)?.let { containers += it }
        (hotseat?.call("getShortcutsAndWidgets") as? ViewGroup)?.let { containers += it }
        val loc = IntArray(2)
        for (c in containers) {
            for (i in 0 until c.childCount) {
                val v = c.getChildAt(i) ?: continue
                if (v.visibility != View.VISIBLE || v.width == 0) continue
                v.getLocationOnScreen(loc)
                val cx = loc[0] + v.width / 2f
                val cy = loc[1] + v.height / 2f
                val o = order(style, cx, cy, sw, sh)
                icons += IconTarget(v, v.alpha, v.scaleX, v.scaleY, v.translationY, v.translationX, v.rotation, o,
                    ((cx - sw / 2f) / (sw / 2f)).coerceIn(-1f, 1f), ((cy - sh / 2f) / (sh / 2f)).coerceIn(-1f, 1f))
            }
        }

        val pages = ArrayList<PageTarget>()
        if (usesPage(style)) {
            listOfNotNull(ws, hotseat, ws.call("getPageIndicator") as? View).forEach { v ->
                if (v.animationMatrix != null) return@forEach // someone else (smart page) is using it
                v.getLocationOnScreen(loc)
                pages += PageTarget(v, sw / 2f - loc[0], sh / 2f - loc[1])
            }
        }
        if (icons.isEmpty() && pages.isEmpty()) return

        val ic = Icon()
        val matrix = Matrix()
        fun frame(ms: Float) {
            for (t in icons) {
                icon(style, ms, t.order, amp, t.nx, t.ny, ic)
                t.view.alpha = t.alpha * ic.alpha
                t.view.scaleX = t.sx * ic.scale
                t.view.scaleY = t.sy * ic.scale
                t.view.translationY = t.ty + ic.ty * density
                t.view.translationX = t.tx + ic.tx * density
                t.view.rotation = t.rot + ic.rot
            }
            val s = pageScale(style, ms, amp)
            for (p in pages) {
                matrix.setScale(s, s, p.px, p.py)
                p.view.animationMatrix = Matrix(matrix)
            }
        }
        val undo = {
            for (t in icons) {
                t.view.alpha = t.alpha
                t.view.scaleX = t.sx
                t.view.scaleY = t.sy
                t.view.translationY = t.ty
                t.view.translationX = t.tx
                t.view.rotation = t.rot
            }
            for (p in pages) p.view.animationMatrix = null
        }
        restore = undo
        frame(0f)

        val anim = ValueAnimator.ofFloat(0f, 1f)
        // the whole animation is stretched / squeezed to the length picked in the Styles app (the maths stays in TOTAL_MS)
        anim.duration = ModulePrefs.float(PrefKeys.UNLOCK_SETTLE_DURATION, PrefKeys.DEFAULT_UNLOCK_SETTLE_DURATION).toLong().coerceIn(300L, 3000L)
        anim.interpolator = LinearInterpolator()
        anim.addUpdateListener { Guard.run(TAG, Unit) { frame(it.animatedFraction * TOTAL_MS) } }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: Animator) = finish(anim)
            override fun onAnimationCancel(a: Animator) = finish(anim)
        })
        running = anim

        // start on the first frame the launcher really draws (or after a moment, e.g. when an app opens instead)
        val vto = decor.viewTreeObserver
        var started = false
        lateinit var listener: ViewTreeObserver.OnPreDrawListener
        val begin = begin@{
            Guard.run(TAG, Unit) { if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnPreDrawListener(listener) }
            main.removeCallbacksAndMessages(TOKEN)
            if (started || running !== anim) return@begin
            started = true
            anim.start()
        }
        listener = ViewTreeObserver.OnPreDrawListener {
            begin()
            true
        }
        if (late) {
            begin()
        } else {
            vto.addOnPreDrawListener(listener)
            main.postAtTime({ begin() }, TOKEN, android.os.SystemClock.uptimeMillis() + START_FALLBACK_MS)
            decor.invalidate()
        }
        GlassLog.d("unlock settle: style $style, ${icons.size} icons, late=$late")
    }

    private val TOKEN = Any()

    private fun finish(anim: ValueAnimator) {
        if (running !== anim) return
        running = null
        restore?.invoke()
        restore = null
    }

    /** Puts every icon back right away (new unlock, edit bar opens ...). */
    fun cancel() {
        main.removeCallbacksAndMessages(TOKEN)
        val r = running
        running = null
        r?.cancel()
        restore?.invoke()
        restore = null
    }
}
