package com.thunder.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.call
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * "Smart page": a left-most page that is not a workspace page. Swipe right on the FIRST home page and a glass panel slides in
 * from the left, following the finger (the home screen slides away a little to the right). Content: clock + date, the apps you
 * opened last from the home screen, battery, storage and memory. Close with a swipe to the left, Back, Home or the x.
 *
 * No smali: the gesture is seen through a wrapper around the launcher window's callback (installed once from
 * [GlassEngine.onWorkspaceBound]); recent apps come from [onIconClick] (BubbleTextView.performClick hook).
 * Switch: Settings.System `thunder_glass_smart_page` (default 1, 0 = off). Costs nothing while closed: no timers, no views.
 */
internal object SmartPage {

    private const val TAG = "SmartPage"
    private const val SETTING = "thunder_glass_smart_page"
    private const val FILE = "thunder_glass_smart"
    private const val KEY_RECENT = "recent"
    private const val MAX_RECENT = 8
    private const val SHOWN_RECENT = 5
    private const val OPEN_MS = 330L
    private const val CLOSE_MS = 260L
    private const val PARALLAX = 0.25f // how far the home screen slides to the right while the panel opens (fraction of width)

    private val installed = WeakHashMap<Activity, Boolean>()

    @Volatile
    private var current: Panel? = null

    fun isShowing(): Boolean = current != null

    fun dismissCurrent(animated: Boolean) {
        current?.close(animated)
    }

    // ------------------------------------------------------------------ install

    /** Once per launcher activity (safe to call many times). */
    fun install(workspace: View) {
        var ctx: Context? = workspace.context
        while (ctx is android.content.ContextWrapper && ctx !is Activity) ctx = ctx.baseContext
        val activity = ctx as? Activity ?: return
        if (installed.put(activity, true) != null) return
        val window = activity.window ?: return
        window.callback = Gesture(activity, window.callback)
        activity.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, s: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) { if (a === activity) current?.close(false) }
            override fun onActivityStopped(a: Activity) { if (a === activity) current?.close(false) }
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
            override fun onActivityDestroyed(a: Activity) { if (a === activity) current?.close(false) }
        })
    }

    // ------------------------------------------------------------------ recent apps (opened from the home screen)

    /** BubbleTextView.performClick: remember the app (most recent first). */
    fun onIconClick(view: View) {
        val pkg = view.tag.call("getTargetPackage") as? String ?: return
        val prefs = view.context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val list = (prefs.getString(KEY_RECENT, "") ?: "").split(',').filter { it.isNotEmpty() && it != pkg }.toMutableList()
        list.add(0, pkg)
        while (list.size > MAX_RECENT) list.removeAt(list.size - 1)
        prefs.edit().putString(KEY_RECENT, list.joinToString(",")).apply()
    }

    private fun recent(context: Context): List<String> =
        (context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_RECENT, "") ?: "")
            .split(',').filter { it.isNotEmpty() }

    // ------------------------------------------------------------------ the gesture

    private val isFloating = object : ClassValue<Boolean>() {
        override fun computeValue(type: Class<*>): Boolean {
            var c: Class<*>? = type
            while (c != null) {
                if (c.name == "com.android.launcher3.AbstractFloatingView") return true
                c = c.superclass
            }
            return false
        }
    }

    private class Gesture(private val activity: Activity, private val base: Window.Callback) : Window.Callback by base {
        private val slop = ViewConfiguration.get(activity).scaledTouchSlop
        private var candidate = false
        private var owning = false
        private var startX = 0f
        private var startY = 0f
        private var panel: Panel? = null
        private var vt: VelocityTracker? = null

        override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
            if (event == null) return base.dispatchTouchEvent(event)
            return if (Guard.run(TAG, false) { handle(event) }) true else base.dispatchTouchEvent(event)
        }

        private fun handle(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    owning = false
                    candidate = eligible(e)
                    vt?.recycle()
                    vt = null
                    if (candidate) {
                        startX = e.rawX
                        startY = e.rawY
                        vt = VelocityTracker.obtain().also { it.addMovement(e) }
                    }
                    return false
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (!owning) candidate = false
                    return owning
                }
                MotionEvent.ACTION_MOVE -> {
                    if (owning) {
                        vt?.addMovement(e)
                        panel?.drag(e.rawX - startX)
                        return true
                    }
                    if (!candidate) return false
                    vt?.addMovement(e)
                    val dx = e.rawX - startX
                    val dy = e.rawY - startY
                    if (abs(dy) > slop * 2 && abs(dy) > abs(dx)) {
                        candidate = false
                        return false
                    }
                    if (dx > slop * 2.5f && dx > 1.8f * abs(dy)) {
                        // the home screen has not seen this swipe as a scroll yet: cancel it so it lets go, then the panel follows
                        val cancel = MotionEvent.obtain(e)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        base.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        panel = Panel.open(activity)
                        startX = e.rawX
                        owning = panel != null
                        candidate = false
                        return owning
                    }
                    return false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val was = owning
                    if (was) {
                        vt?.addMovement(e)
                        vt?.computeCurrentVelocity(1000)
                        panel?.release(vt?.xVelocity ?: 0f, e.actionMasked == MotionEvent.ACTION_CANCEL)
                    }
                    owning = false
                    candidate = false
                    panel = null
                    vt?.recycle()
                    vt = null
                    return was
                }
            }
            return owning
        }

        /** Only on the first, resting home page, with nothing else open, swiping from inside the workspace. */
        private fun eligible(e: MotionEvent): Boolean {
            if (current != null) return false
            if (activity.resources.configuration.layoutDirection != View.LAYOUT_DIRECTION_LTR) return false
            if (HomeEditBar.isShown() || TransitionPicker.isShowing() || AppAnimPicker.isShowing()) return false
            val ws = activity.call("getWorkspace") as? ViewGroup ?: return false
            if (ws.childCount == 0 || ws.scrollX > 1 || ws.visibility != View.VISIBLE) return false
            if ((ws.call("getCurrentPage") as? Int) != 0) return false
            if (ws.call("isFinishedSwitchingState") == false) return false
            if (ws.scaleX != 1f || ws.alpha < 0.99f) return false
            val r = android.graphics.Rect()
            if (!ws.getGlobalVisibleRect(r) || !r.contains(e.rawX.toInt(), e.rawY.toInt())) return false
            // a folder / popup / widget sheet is open: they own the touches
            val drag = activity.call("getDragLayer") as? ViewGroup
            if (drag != null) {
                for (i in 0 until drag.childCount) {
                    val v = drag.getChildAt(i)
                    if (v.visibility == View.VISIBLE && isFloating.get(v.javaClass)) return false
                }
            }
            return Settings.System.getInt(activity.contentResolver, SETTING, 1) != 0
        }
    }

    // ------------------------------------------------------------------ the panel

    private class Panel(private val activity: Activity) : FrameLayout(activity) {

        private val res = activity.resources
        private val density = res.displayMetrics.density
        private val night = (res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        private val primary = if (night) Color.WHITE else Color.rgb(27, 28, 32)
        private val secondary = if (night) Color.argb(170, 255, 255, 255) else Color.argb(150, 27, 28, 32)
        private val slop = ViewConfiguration.get(activity).scaledTouchSlop

        private val scrim = View(activity)
        private val sheet = FrameLayout(activity)
        private val ws = activity.call("getWorkspace") as? View
        private var progress = 0f
        private var opened = false
        private var closing = false
        private var anim: ValueAnimator? = null
        private var backCallback: OnBackInvokedCallback? = null

        // closing swipe (finger moving left over the opened panel)
        private var closeDrag = false
        private var closeStartX = 0f
        private var closeStartY = 0f
        private var closeBaseX = 0f
        private var vt: VelocityTracker? = null

        private fun dp(v: Float) = v * density
        private fun dpi(v: Float) = (v * density + 0.5f).toInt()

        init {
            isClickable = true
            scrim.setBackgroundColor(Color.BLACK)
            scrim.alpha = 0f
            addView(scrim, FrameLayout.LayoutParams(-1, -1))
            sheet.setBackgroundColor(if (night) Color.argb(244, 16, 18, 24) else Color.argb(244, 243, 244, 250))
            addView(sheet, FrameLayout.LayoutParams(-1, -1))
            sheet.addView(buildContent(), FrameLayout.LayoutParams(-1, -1))
            sheet.addView(
                TextView(activity).apply {
                    text = "✕"
                    setTextColor(primary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (night) Color.argb(40, 255, 255, 255) else Color.argb(36, 30, 40, 60))
                    }
                    setOnClickListener { close(true) }
                },
                FrameLayout.LayoutParams(dpi(36f), dpi(36f), Gravity.TOP or Gravity.END).apply {
                    topMargin = dpi(44f)
                    marginEnd = dpi(20f)
                }
            )
        }

        // ---- content

        private fun card(): LinearLayout {
            val c = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpi(18f), dpi(16f), dpi(18f), dpi(16f))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(26f)
                    setColor(if (night) Color.argb(60, 255, 255, 255) else Color.argb(150, 255, 255, 255))
                }
            }
            Guard.run(TAG, Unit) { GlassEngine.attach(c, PrefKeys.POPUP, 1.2f) }
            return c
        }

        private fun label(text: String, sp: Float, color: Int, bold: Boolean = false) = TextView(activity).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

        private fun buildContent(): View {
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpi(18f), dpi(96f), dpi(18f), dpi(40f))
            }
            // clock + date
            col.addView(TextClock(activity).apply {
                format12Hour = "h:mm"
                format24Hour = "HH:mm"
                setTextColor(primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 64f)
                typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            })
            col.addView(TextClock(activity).apply {
                format12Hour = "EEEE, d MMMM"
                format24Hour = "EEEE, d MMMM"
                setTextColor(secondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            }, lp().apply { bottomMargin = dpi(22f) })

            col.addView(recentCard(), lp())
            col.addView(batteryCard(), lp())
            col.addView(storageCard(), lp())
            col.addView(memoryCard(), lp())
            return ScrollView(activity).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        private fun lp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dpi(14f) }

        private fun recentCard(): View {
            val c = card()
            c.addView(label("Recent from home", 14f, secondary, true))
            val pm = activity.packageManager
            val pkgs = recent(activity).filter { pm.getLaunchIntentForPackage(it) != null }.take(SHOWN_RECENT)
            if (pkgs.isEmpty()) {
                c.addView(label("Apps you open from the home screen show up here.", 14f, primary), lp().apply { topMargin = dpi(10f) })
                return c
            }
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            for (p in pkgs) {
                val cell = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setOnClickListener {
                        try {
                            pm.getLaunchIntentForPackage(p)?.let { i ->
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                activity.startActivity(i)
                            }
                        } catch (_: Throwable) {
                        }
                        close(true)
                    }
                }
                val icon = ImageView(activity).apply {
                    try { setImageDrawable(pm.getApplicationIcon(p)) } catch (_: Throwable) { }
                }
                cell.addView(icon, LinearLayout.LayoutParams(dpi(50f), dpi(50f)))
                val name = try { pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString() } catch (_: Throwable) { p }
                cell.addView(
                    label(name, 11f, secondary).apply { maxLines = 1; gravity = Gravity.CENTER; ellipsize = android.text.TextUtils.TruncateAt.END },
                    LinearLayout.LayoutParams(dpi(62f), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(6f) }
                )
                row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            c.addView(row, lp().apply { topMargin = dpi(12f); bottomMargin = 0 })
            return c
        }

        private fun batteryCard(): View {
            val c = card()
            val i = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
            c.addView(label("Battery", 14f, secondary, true))
            c.addView(label(if (pct >= 0) "$pct%" else "-", 30f, primary), lp().apply { topMargin = dpi(4f); bottomMargin = dpi(8f) })
            c.addView(Bar(activity, if (pct >= 0) pct / 100f else 0f, if (pct in 0..15 && !charging) Color.rgb(234, 67, 53) else Color.rgb(52, 199, 89)),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpi(8f)))
            c.addView(label((if (charging) "Charging" else "On battery") + "  ·  " + "%.1f".format(temp) + " °C", 13f, secondary),
                lp().apply { topMargin = dpi(10f); bottomMargin = 0 })
            return c
        }

        private fun storageCard(): View {
            val c = card()
            val st = StatFs(Environment.getDataDirectory().path)
            val total = st.blockCountLong * st.blockSizeLong
            val free = st.availableBlocksLong * st.blockSizeLong
            val used = (total - free).coerceAtLeast(0L)
            c.addView(label("Storage", 14f, secondary, true))
            c.addView(label("${gb(used)} used of ${gb(total)}", 18f, primary), lp().apply { topMargin = dpi(4f); bottomMargin = dpi(8f) })
            c.addView(Bar(activity, if (total > 0) used.toFloat() / total else 0f, Color.rgb(66, 133, 244)),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpi(8f)))
            return c
        }

        private fun memoryCard(): View {
            val c = card()
            val mi = ActivityManager.MemoryInfo()
            (activity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(mi)
            val used = (mi.totalMem - mi.availMem).coerceAtLeast(0L)
            c.addView(label("Memory", 14f, secondary, true))
            c.addView(label("${gb(used)} used of ${gb(mi.totalMem)}", 18f, primary), lp().apply { topMargin = dpi(4f); bottomMargin = dpi(8f) })
            c.addView(Bar(activity, if (mi.totalMem > 0) used.toFloat() / mi.totalMem else 0f, Color.rgb(175, 82, 222)),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpi(8f)))
            return c
        }

        private fun gb(bytes: Long) = "%.1f GB".format(bytes / 1_000_000_000.0)

        private class Bar(context: Context, private val fraction: Float, private val color: Int) : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            private val r = RectF()
            override fun onDraw(canvas: Canvas) {
                val h = height.toFloat()
                paint.color = Color.argb(46, 128, 128, 140)
                r.set(0f, 0f, width.toFloat(), h)
                canvas.drawRoundRect(r, h / 2, h / 2, paint)
                paint.color = color
                r.set(0f, 0f, (width * fraction.coerceIn(0f, 1f)).coerceAtLeast(h), h)
                canvas.drawRoundRect(r, h / 2, h / 2, paint)
            }
        }

        // ---- motion

        private fun setProgress(p: Float) {
            progress = p.coerceIn(0f, 1f)
            val w = width.toFloat().coerceAtLeast(1f)
            sheet.translationX = -(1f - progress) * w
            scrim.alpha = progress * 0.25f
            ws?.translationX = progress * w * PARALLAX
        }

        fun drag(dx: Float) {
            setProgress(dx / width.toFloat().coerceAtLeast(1f))
        }

        /** Finger lifted after the opening swipe. */
        fun release(vx: Float, cancelled: Boolean) {
            settle(!cancelled && (progress > 0.4f || vx > 900f))
        }

        private fun settle(open: Boolean) {
            anim?.cancel()
            val from = progress
            val to = if (open) 1f else 0f
            anim = ValueAnimator.ofFloat(from, to).apply {
                duration = if (open) OPEN_MS else CLOSE_MS
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener { setProgress(it.animatedValue as Float) }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(a: Animator) { cancelled = true }
                    override fun onAnimationEnd(a: Animator) {
                        if (cancelled) return
                        if (open) onOpened() else remove()
                    }
                })
                start()
            }
        }

        private fun onOpened() {
            opened = true
            try {
                val cb = OnBackInvokedCallback { close(true) }
                activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
                backCallback = cb
            } catch (_: Throwable) {
            }
        }

        fun close(animated: Boolean) {
            if (closing) return
            closing = true
            backCallback?.let {
                try { activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) } catch (_: Throwable) { }
            }
            backCallback = null
            if (!animated) {
                anim?.cancel()
                remove()
                return
            }
            settle(false)
        }

        private fun remove() {
            anim?.cancel()
            anim = null
            ws?.translationX = 0f
            (parent as? ViewGroup)?.removeView(this)
            if (current === this) current = null
        }

        // ---- closing swipe + touch handling (the panel eats every touch: nothing reaches the home screen below)

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!opened || closing) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    closeStartX = ev.rawX
                    closeStartY = ev.rawY
                    closeDrag = false
                }
                MotionEvent.ACTION_MOVE -> if (!closeDrag) {
                    val dx = ev.rawX - closeStartX
                    val dy = ev.rawY - closeStartY
                    if (dx < -slop * 2f && abs(dx) > 1.6f * abs(dy)) {
                        closeDrag = true
                        closeBaseX = ev.rawX
                        vt?.recycle()
                        vt = VelocityTracker.obtain()
                    }
                }
            }
            return closeDrag
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (closeDrag) {
                vt?.addMovement(ev)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> setProgress(1f - (closeBaseX - ev.rawX) / width.toFloat().coerceAtLeast(1f))
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        vt?.computeCurrentVelocity(1000)
                        val vx = vt?.xVelocity ?: 0f
                        vt?.recycle()
                        vt = null
                        closeDrag = false
                        val keep = ev.actionMasked == MotionEvent.ACTION_CANCEL || (progress > 0.6f && vx > -900f)
                        if (keep) settle(true) else close(true)
                    }
                }
            }
            return true
        }

        companion object {
            /** Adds a closed panel to the window and returns it (the gesture then drives [drag]). */
            fun open(activity: Activity): Panel? {
                val decor = activity.window?.decorView as? ViewGroup ?: return null
                if (decor.width <= 0) return null
                val p = Panel(activity)
                decor.addView(p, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                p.layout(0, 0, decor.width, decor.height)
                p.setProgress(0f)
                current = p
                GlassLog.d("smart page opened by swipe")
                return p
            }
        }
    }
}
