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
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference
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
 * Only the clock is hidden. The date, weather / smartspace line, notification icons and battery text of the stock AOD stay
 * (a view whose class or id name has date / smartspace / weather / notification / icon / battery / charging ... is never hidden;
 * a container that holds one is entered and only its clock parts are hidden).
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
    private const val KEY_POSITION = "thunder_aod_clock_position"
    private const val KEY_DATE = "thunder_aod_show_date"
    private const val KEY_NOTIFS = "thunder_aod_show_notifications"
    private const val KEY_BATTERY = "thunder_aod_show_battery"
    private const val UNLOCK_MS = 380L
    const val POS_SYSTEM = 0
    const val POS_TOP = 1
    const val POS_CENTER = 2
    private const val SHOW_AT = 0.99f
    private val FACE_METHODS = listOf("getSmallClock", "getLargeClock")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val clockViews: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val clockHidden: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val extraHidden: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private var view: AodClockView? = null
    private var stockHidden = false
    private var stockAlpha = 0f // transitionAlpha of the hidden stock views: 0 on AOD, rises to 1 while unlocking

    /** Words (CamelCase / snake_case parts of a class or id name) that mark a view as "not the clock": it must stay visible. */
    private val KEEP_WORDS = setOf(
        "date", "smartspace", "weather", "notification", "notifications", "icon", "icons", "battery", "charging",
        "indication", "media", "fingerprint", "alarm", "ongoing", "statusbar"
    )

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
            if (amount >= SHOW_AT) {
                val style = styleNow(ctx)
                if (style == AodClock.STOCK) dismiss(false) else present(ctx, style)
            } else {
                // AOD is going away (unlock / wake): glide into the lock screen instead of cutting
                dismiss(true)
            }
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

    /** 0 = follow the system's spot, 1 = top (like the Styles preview), 2 = centre. */
    private fun positionNow(ctx: Context): Int = try {
        Settings.System.getInt(ctx.contentResolver, KEY_POSITION, POS_TOP).coerceIn(0, 2)
    } catch (_: Throwable) {
        POS_TOP
    }

    private fun flagNow(ctx: Context, key: String): Boolean = try {
        Settings.System.getInt(ctx.contentResolver, key, 1) == 1
    } catch (_: Throwable) {
        true
    }

    private fun present(ctx: Context, style: Int) {
        stockAlpha = 0f
        setStock(true) // first, so the spot below is measured from the clock views that were really hidden
        val region = region()
        val current = view
        watch()
        if (current != null) {
            current.cancelUnlock()
            current.configure(style, colorNow(ctx), positionNow(ctx), region)
            scheduleFit()
            return
        }
        val manager = ctx.getSystemService(WindowManager::class.java) ?: return
        val created = AodClockView(ctx)
        created.live = { region() }
        created.configure(style, colorNow(ctx), positionNow(ctx), region)
        manager.addView(created, layoutParams())
        view = created
        created.enter()
        scheduleFit()
        GlassLog.d("aod clock shown: style=$style position=${positionNow(ctx)}")
        GlassLog.d("aod stock clock hidden: " + clockHidden.joinToString { describe(it) }.ifEmpty { "(none found)" })
        if (extraHidden.isNotEmpty()) GlassLog.d("aod hidden by Styles switches: " + extraHidden.joinToString { describe(it) })
    }

    /**
     * [animated] false = remove at once (style switched to System, AOD turned off). true = the unlock glide: our clock moves to
     * where the stock lock screen clock is and fades out while the stock clock fades in.
     */
    private fun dismiss(animated: Boolean) {
        val current = view ?: run {
            if (stockHidden) setStock(false)
            return
        }
        if (!animated) {
            view = null
            unwatch()
            stockAlpha = 1f
            setStock(false)
            current.cancelUnlock()
            current.leave { removeView(current) }
            return
        }
        if (current.isLeaving()) return
        current.startUnlock(UNLOCK_MS, { t ->
            Guard.run("$TAG.unlock", Unit) {
                stockAlpha = t
                applyStockAlpha()
            }
        }) {
            Guard.run("$TAG.unlockEnd", Unit) {
                if (view === current) view = null
                unwatch()
                stockAlpha = 1f
                setStock(false)
            }
            removeView(current)
        }
    }

    // ---- keep clear of the notifications (dynamic) ----------------------------------------------------------------------

    private var watchRoot: WeakReference<View>? = null
    private var watchListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private val fitRunnable = Runnable { refit() }

    /** Re-measure whenever the keyguard layout changes (a notification from any app arrives, is removed, grows, the pulse opens ...). */
    private fun watch() {
        val root = clockViews.toList().firstOrNull { it.isAttachedToWindow }?.rootView ?: return
        if (watchRoot?.get() === root) return
        unwatch()
        val l = ViewTreeObserver.OnGlobalLayoutListener { scheduleFit() }
        if (root.viewTreeObserver.isAlive) root.viewTreeObserver.addOnGlobalLayoutListener(l)
        watchRoot = WeakReference(root)
        watchListener = l
    }

    private fun unwatch() {
        val root = watchRoot?.get()
        val l = watchListener
        if (root != null && l != null && root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnGlobalLayoutListener(l)
        watchRoot = null
        watchListener = null
        mainHandler.removeCallbacks(fitRunnable)
    }

    private fun scheduleFit() {
        mainHandler.removeCallbacks(fitRunnable)
        mainHandler.postDelayed(fitRunnable, 60L)
    }

    private fun refit() {
        Guard.run("$TAG.fit", Unit) {
            val v = view ?: return@run
            val root = watchRoot?.get() ?: return@run
            v.setLimit(obstacleTop(root, v.plannedTop()))
        }
    }

    /**
     * The y (screen) of the first thing below the clock that it must not run into: a notification row, the AOD notification icon row,
     * a heads-up, the date / smartspace line. null = nothing there. Looks at the live view tree, so any app's notification counts.
     */
    private fun obstacleTop(root: View, clockTop: Float): Float? {
        var best = Float.MAX_VALUE
        val loc = IntArray(2)
        val budget = intArrayOf(3000)
        val minY = clockTop + 4f * root.resources.displayMetrics.density
        fun consider(v: View) {
            if (v.visibility != View.VISIBLE || v.height <= 0 || v.width <= 0 || v.alpha < 0.05f) return
            if (v in clockHidden || v in extraHidden) return
            v.getLocationOnScreen(loc)
            val t = loc[1].toFloat()
            if (t > minY && t < best) best = t
        }
        fun walk(v: View) {
            if (budget[0]-- <= 0 || v.visibility != View.VISIBLE || v in clockHidden || v in extraHidden) return
            val w = words(v)
            when {
                "headsup" in w || ("heads" in w && "up" in w) -> consider(v)
                "notification" in w && ("icon" in w || "icons" in w) -> consider(v)
                "date" in w || "smartspace" in w || "weather" in w -> consider(v)
                "notification" in w && w.any { it.startsWith("stack") || it.startsWith("scroll") || it == "shelf" } ->
                    if (v is ViewGroup) for (i in 0 until v.childCount) consider(v.getChildAt(i))
                v is ViewGroup -> for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return if (best == Float.MAX_VALUE) null else best
    }

    private fun removeView(v: AodClockView) {
        Guard.run("$TAG.remove", Unit) {
            if (v.isAttachedToWindow) HostApplication.get()?.getSystemService(WindowManager::class.java)?.removeViewImmediate(v)
        }
    }

    /**
     * true = hide the stock clock, false = give it back.
     * Only the clock itself is hidden: a clock face can sit in a container that also holds the date, the weather / smartspace line,
     * the notification icons or the battery text, and those must stay. So we walk down from every remembered face and hide the
     * biggest subtrees that hold nothing from [KEEP_WORDS] (see [collect]).
     * Also hides the stock date / notification icons / battery text when the matching switch in Styles is off.
     */
    private fun setStock(hide: Boolean) {
        stockHidden = hide
        val clock = ArrayList<View>()
        val extra = ArrayList<View>()
        if (hide) {
            clockViews.toList().forEach { collect(it, clock) }
            val ctx = HostApplication.get()
            val root = clockViews.toList().firstOrNull { it.isAttachedToWindow }?.rootView
            if (ctx != null && root != null) {
                if (!flagNow(ctx, KEY_DATE)) findAll(root, extra) { w -> "date" in w }
                if (!flagNow(ctx, KEY_NOTIFS)) findAll(root, extra) { w -> "notification" in w && ("icon" in w || "icons" in w) }
                if (!flagNow(ctx, KEY_BATTERY)) findAll(root, extra) { w -> "battery" in w || "charging" in w }
            }
        }
        val all = HashSet<View>(clock).also { it.addAll(extra) }
        (clockHidden + extraHidden).filter { it !in all }.forEach { it.call("setTransitionAlpha", 1f) }
        clockHidden.clear()
        clockHidden.addAll(clock)
        extraHidden.clear()
        extraHidden.addAll(extra)
        applyStockAlpha()
    }

    /** The clock parts follow [stockAlpha] (0 on AOD, up to 1 while unlocking); views hidden by a Styles switch stay hidden until AOD ends. */
    private fun applyStockAlpha() {
        if (!stockHidden) return
        clockHidden.toList().forEach { it.call("setTransitionAlpha", stockAlpha) }
        extraHidden.toList().forEach { it.call("setTransitionAlpha", if (stockAlpha >= 1f) 1f else 0f) }
    }

    /** Depth first search below [v] for views whose name words match [match]; a match is not searched further. */
    private fun findAll(v: View, out: MutableList<View>, budget: IntArray = intArrayOf(3000), match: (List<String>) -> Boolean) {
        if (budget[0]-- <= 0) return
        if (match(words(v))) {
            out += v
            return
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) findAll(v.getChildAt(i), out, budget, match)
    }

    private fun words(v: View): List<String> {
        val names = ArrayList<String>(2)
        names += v.javaClass.simpleName
        if (v.id != View.NO_ID) {
            try { names += v.resources.getResourceEntryName(v.id) } catch (_: Throwable) { }
        }
        return names.flatMap { n ->
            n.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }.map { it.lowercase() }
        }
    }

    private fun isKeep(v: View): Boolean = words(v).any { it in KEEP_WORDS }

    private fun holdsKeep(v: View): Boolean {
        if (isKeep(v)) return true
        if (v is ViewGroup) for (i in 0 until v.childCount) if (holdsKeep(v.getChildAt(i))) return true
        return false
    }

    /** Adds to [out] the views to hide for [v]: [v] itself when nothing in it must stay, else the clock-only parts below it. */
    private fun collect(v: View, out: MutableList<View>) {
        if (isKeep(v)) return
        if (!holdsKeep(v)) {
            out += v
            return
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i), out)
    }

    private fun describe(v: View): String {
        var id = "-"
        if (v.id != View.NO_ID) {
            id = try { v.resources.getResourceEntryName(v.id) } catch (_: Throwable) { "?" }
        }
        return "${v.javaClass.simpleName}#$id"
    }

    /** Where the stock clock is on screen right now (our clock sits in the same spot, so the date / icons below still line up). */
    private fun region(): RectF? {
        val src: Collection<View> = if (clockHidden.isNotEmpty()) clockHidden.toList() else clockViews.toList()
        var out: RectF? = null
        val loc = IntArray(2)
        for (v in src) {
            if (!v.isAttachedToWindow || !v.isShown || v.width <= 0 || v.height <= 0) continue
            v.getLocationOnScreen(loc)
            val r = RectF(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + v.width).toFloat(), (loc[1] + v.height).toFloat())
            out = out?.apply { union(r) } ?: r
        }
        return out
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
    private var position = AodOverlay.POS_TOP
    /** Where the stock clock is right now (asked every frame while unlocking). */
    var live: (() -> RectF?)? = null
    private val screenH = context.resources.displayMetrics.heightPixels.toFloat()
    /** y (screen) of the first thing below the clock (notification, icons, date); screenH = nothing. Moves smoothly. */
    private var limit = screenH
    private var limitAnim: ValueAnimator? = null
    private var unlock = 0f
    private var unlockAnim: ValueAnimator? = null
    private var enter = 0f
    private var swap = 1f
    private var shownHour = -1
    private var shownMin = -1
    private var prevHour = 0
    private var prevMin = 0
    private var enterAnim: ValueAnimator? = null
    private var swapAnim: ValueAnimator? = null
    private val gate = FrameGate()

    /** Animation redraw at the engine frame rate (60 fps by default); the last frame of an animation always draws. */
    private fun redraw(last: Boolean) {
        if (last || gate.passNow()) invalidate()
    }

    private val tick = object : Runnable {
        override fun run() {
            minuteChanged()
            postDelayed(this, 60_000L - System.currentTimeMillis() % 60_000L + 50L)
        }
    }

    fun configure(style: Int, color: Int, position: Int, region: RectF?) {
        this.style = style
        this.color = color
        this.position = position
        this.region = region
        invalidate()
    }

    fun isLeaving(): Boolean = unlockAnim != null

    /** [y] = top of the first thing below the clock, or null. The clock moves up / shrinks smoothly to keep a gap above it. */
    fun setLimit(y: Float?) {
        val target = (y ?: screenH).coerceAtMost(screenH)
        if (Math.abs(target - limit) < 1f) return
        limitAnim?.cancel()
        limitAnim = ValueAnimator.ofFloat(limit, target).apply {
            duration = 320
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener { limit = it.animatedValue as Float; redraw(it.animatedFraction >= 1f) }
            start()
        }
    }

    /** Top of the clock for the chosen position, before the notification fit (used to look for things below it). */
    fun plannedTop(): Float {
        val h = height.toFloat().takeIf { it > 0f } ?: screenH
        val w = width.toFloat().takeIf { it > 0f } ?: context.resources.displayMetrics.widthPixels.toFloat()
        val ch = clockHeight(w, DateFormat.is24HourFormat(context))
        return plan(h, ch)[0]
    }

    /** [top, scale] of the clock for the position setting. */
    private fun plan(h: Float, ch: Float): FloatArray {
        val r = region
        var scale = 1f
        val top = when (position) {
            AodOverlay.POS_TOP -> h * 0.12f
            AodOverlay.POS_CENTER -> (h - ch) / 2f - h * 0.06f
            else -> when {
                // follow the system: centred in the stock clock's spot; a smaller stock clock (small clock while notifications
                // are shown) makes ours shrink to fit
                r == null -> h * 0.14f
                r.height() >= ch -> r.top + (r.height() - ch) / 2f
                else -> {
                    scale = (r.height() / ch).coerceIn(0.5f, 1f)
                    r.top
                }
            }
        }
        return floatArrayOf(top, scale)
    }

    /** Unlock glide: [onProgress] gets 0..1 every frame (the caller fades the stock clock in with it), [done] runs at the end. */
    fun startUnlock(ms: Long, onProgress: (Float) -> Unit, done: () -> Unit) {
        enterAnim?.cancel()
        unlockAnim?.cancel()
        unlockAnim = ValueAnimator.ofFloat(unlock, 1f).apply {
            duration = ms
            interpolator = DecelerateInterpolator(1.3f)
            addUpdateListener {
                unlock = it.animatedValue as Float
                onProgress(unlock)
                redraw(it.animatedFraction >= 1f)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(a: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(a: android.animation.Animator) { if (!cancelled) done() }
            })
            start()
        }
    }

    /** AOD came back before the glide ended: forget it. */
    fun cancelUnlock() {
        unlockAnim?.cancel()
        unlockAnim = null
        unlock = 0f
        invalidate()
    }

    fun enter() {
        enterAnim?.cancel()
        val animated = style >= AodClock.FIRST_ANIMATED
        enterAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (animated) 1100 else 650
            interpolator = DecelerateInterpolator(if (animated) 1.1f else 1.6f)
            addUpdateListener { enter = it.animatedValue as Float; redraw(it.animatedFraction >= 1f) }
            start()
        }
    }

    fun leave(done: () -> Unit) {
        enterAnim?.cancel()
        enterAnim = ValueAnimator.ofFloat(enter, 0f).apply {
            duration = 160
            addUpdateListener { enter = it.animatedValue as Float; redraw(it.animatedFraction >= 1f) }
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
        unlockAnim?.cancel()
        limitAnim?.cancel()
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
            duration = if (style >= AodClock.FIRST_ANIMATED) 700 else 320
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener { swap = it.animatedValue as Float; redraw(it.animatedFraction >= 1f) }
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
        val ch = clockHeight(w, is24)
        val pl = plan(h, ch)
        var top = pl[0]
        var scale = pl[1]

        // keep a gap above whatever sits below (notification of any app, icon row, date): move up first, shrink only if that is not enough
        val lim = limit - 18f * density
        if (top + ch * scale > lim) {
            val minTop = h * 0.05f
            val avail = lim - minTop
            if (avail >= ch * 0.45f) {
                if (ch * scale <= avail) {
                    top = lim - ch * scale
                } else {
                    scale = (avail / ch).coerceIn(0.45f, scale)
                    top = maxOf(minTop, lim - ch * scale)
                }
            }
        }

        // burn-in: a few pixels of drift, different every minute
        val m = if (shownMin < 0) 0 else shownMin
        val dx = ((m * 5) % 7 - 3) * density * 1.5f
        val dy = ((m * 3) % 5 - 2) * density * 1.5f
        top += dy

        // unlock glide: move to the stock lock screen clock's spot
        if (unlock > 0f) {
            val lr = live?.invoke()
            if (lr != null) {
                val lockTop = if (lr.height() > ch) lr.top + (lr.height() - ch) / 2f else lr.top
                top += (lockTop - top) * unlock
            }
        }
        val fadeOut = 1f - unlock
        if (enter * fadeOut <= 0f) return

        if (style >= AodClock.FIRST_ANIMATED) {
            // animated styles draw their own entry and minute motion
            c.save()
            c.translate(dx * fadeOut, 0f)
            c.scale(scale, scale, w / 2f, top)
            painter.drawAnimated(
                c, w, top, style, color, shownHour.coerceAtLeast(0), m, prevHour, prevMin,
                swap, enter, is24, fadeOut * minOf(1f, enter * 3f)
            )
            c.restore()
            return
        }

        val alpha = enter * fadeOut
        val s = (0.94f + 0.06f * enter) * scale
        c.save()
        c.translate(dx * fadeOut, (1f - enter) * 10f * density)
        c.scale(s, s, w / 2f, top)
        if (swap < 1f && prevHour >= 0) {
            c.save()
            c.translate(0f, -8f * density * swap)
            painter.draw(c, w, top, style, color, prevHour, prevMin, is24, alpha * (1f - swap))
            c.restore()
        }
        c.save()
        c.translate(0f, 8f * density * (1f - swap))
        painter.draw(c, w, top, style, color, shownHour.coerceAtLeast(0), m, is24, alpha * swap)
        c.restore()
        c.restore()
    }
}
