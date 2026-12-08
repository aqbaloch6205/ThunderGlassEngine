package com.thunder.glass

import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityManager
import android.app.DownloadManager
import android.app.SearchManager
import android.content.ComponentName
import android.content.pm.ResolveInfo
import android.net.Uri
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.WindowInsetsAnimation
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Calendar
import java.util.Locale

/**
 * Everything inside the smart page (see [SmartPage]): a greeting, 10 quick buttons, today (date + how far the year is), the apps
 * you opened last from home (only when there are any), a water counter, battery, storage and memory.
 *
 * Motion: the cards rise in one after the other while the panel is still sliding open ([playIn]); bars and rings fill from 0 and
 * the numbers count up; a card sinks a little under the finger; the list stretches at its ends. A fade under the status bar and
 * above the search pill keeps scrolled cards from running into them.
 * Cards are frosted (a plain translucent fill, no live backdrop sampling): seven glass cards made the page lag. The search pill searches
 * the installed apps while you type (best match first) and ends with "Search Google"; Back first closes the search, then the page.
 * Costs nothing while the page is closed: it is built when the panel is, and [release] lets go of the torch callback.
 */
internal class SmartContent(
    private val activity: Activity,
    private val night: Boolean,
    private val primary: Int,
    private val secondary: Int,
    private val recentPkgs: List<String>,
    private val close: () -> Unit
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Float) = v * density
    private fun dpi(v: Float) = (v * density + 0.5f).toInt()

    private val prefs = activity.getSharedPreferences("thunder_glass_smart", Context.MODE_PRIVATE)
    private val ease = PathInterpolator(0.2f, 0.9f, 0.25f, 1f)
    private val sheetColor = if (night) Color.argb(244, 16, 18, 24) else Color.argb(244, 243, 244, 250)
    private val track = if (night) Color.argb(54, 255, 255, 255) else Color.argb(46, 60, 70, 90)
    private val blue = Color.rgb(10, 132, 255)

    private val items = ArrayList<View>()
    private val starters = ArrayList<(Long) -> Unit>()
    private val toggles = ArrayList<Toggle>()

    // torch
    private var torchOn = false
    private var torchId: String? = null
    private var torchCb: CameraManager.TorchCallback? = null
    private var torchToggle: Toggle? = null

    // water
    private var cups = 0
    private var waterText: TextView? = null
    private var waterSub: TextView? = null
    private var waterBar: ThinBar? = null

    // search
    private class AppEntry(val label: String, val lower: String, val comp: ComponentName, val info: ResolveInfo)

    @Volatile
    private var appCache: List<AppEntry>? = null
    private var loadingApps = false
    private var searching = false
    private var searchEt: EditText? = null
    private var clearBtn: View? = null
    private var resultsBox: LinearLayout? = null
    private var searchInner: LinearLayout? = null
    private var scrollView: ScrollView? = null
    private var firstMatch: AppEntry? = null
    private var bottomInsetPx = 0

    val view: View = build()

    // ---- public

    fun playIn() {
        items.forEachIndexed { i, v ->
            v.alpha = 0f
            v.translationY = dp(30f)
            v.scaleX = 0.97f
            v.scaleY = 0.97f
            v.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setStartDelay(50L + i * 55L).setDuration(560).setInterpolator(ease).start()
        }
        starters.forEachIndexed { i, s -> s(260L + i * 70L) }
        toggles.forEach { it.refresh() }
        view.postDelayed({ loadApps() }, 700L)
    }

    fun isSearching() = searching

    /** Back: the search closes first. True if it was consumed here. */
    fun handleBack(): Boolean {
        if (!searching) return false
        setSearching(false)
        return true
    }

    fun release() {
        searching = false
        try {
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Throwable) {
        }
        try {
            torchCb?.let { (activity.getSystemService(Context.CAMERA_SERVICE) as? CameraManager)?.unregisterTorchCallback(it) }
        } catch (_: Throwable) {
        }
        torchCb = null
    }

    // ---- building blocks

    private fun label(text: String, sp: Float, color: Int, medium: Boolean = false) = TextView(activity).apply {
        this.text = text
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun lp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun card(): LinearLayout {
        val c = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(18f), dpi(16f), dpi(18f), dpi(16f))
            background = frost(dp(28f), false)
            isClickable = true // so it gets the UP / CANCEL that ends the press effect
        }
        pressable(c)
        return c
    }

    /**
     * Frosted look without any live blur: a soft diagonal translucent fill and a hairline highlight. [solid] = more opaque
     * (the search results, which must stay readable over the dimmed page).
     */
    private fun frost(radius: Float, solid: Boolean): GradientDrawable {
        val colors = when {
            solid && night -> intArrayOf(Color.argb(245, 38, 40, 50), Color.argb(245, 30, 32, 40))
            solid -> intArrayOf(Color.argb(250, 255, 255, 255), Color.argb(245, 240, 244, 252))
            night -> intArrayOf(Color.argb(84, 255, 255, 255), Color.argb(48, 255, 255, 255))
            else -> intArrayOf(Color.argb(210, 255, 255, 255), Color.argb(150, 234, 240, 252))
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setStroke(dpi(1f), if (night) Color.argb(48, 255, 255, 255) else Color.argb(175, 255, 255, 255))
        }
    }

    /** The card sinks a little under the finger and springs back. */
    private fun pressable(v: View) {
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.985f).scaleY(0.985f).setStartDelay(0).setDuration(90).setInterpolator(ease).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setStartDelay(0).setDuration(320).setInterpolator(ease).start()
            }
            false
        }
    }

    private fun item(v: View): View {
        items += v
        return v
    }

    private fun header(kind: Int, color: Int, title: String): View {
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val badge = FrameLayout(activity).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.RECTANGLE; cornerRadius = dp(8f); setColor(color) }
        }
        badge.addView(Glyph(activity, kind, Color.WHITE), FrameLayout.LayoutParams(dpi(18f), dpi(18f), Gravity.CENTER))
        row.addView(badge, LinearLayout.LayoutParams(dpi(26f), dpi(26f)))
        row.addView(
            label(title.uppercase(Locale.getDefault()), 12.5f, secondary, true).apply { letterSpacing = 0.08f },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dpi(10f) }
        )
        return row
    }

    private fun countUp(tv: TextView, target: Int, delay: Long, text: (Int) -> String) {
        tv.text = text(0)
        ValueAnimator.ofInt(0, target).apply {
            startDelay = delay
            duration = 900
            interpolator = ease
            addUpdateListener { tv.text = text(it.animatedValue as Int) }
            start()
        }
    }

    // ---- page

    private fun build(): View {
        val topInset = (activity.window?.decorView?.rootWindowInsets?.getInsets(WindowInsets.Type.statusBars())?.top ?: 0)
            .coerceAtLeast(dpi(24f))
        val bottomInset = (activity.window?.decorView?.rootWindowInsets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0)

        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            setPadding(dpi(16f), topInset + dpi(18f), dpi(16f), bottomInset + dpi(110f))
        }
        fun add(v: View, bottom: Float = 12f) {
            col.addView(item(v), lp().apply { bottomMargin = dpi(bottom) })
        }

        add(headerBlock(), 18f)
        add(togglesCard())
        add(todayCard())
        if (recentPkgs.isNotEmpty()) add(recentCard())
        add(waterCard())
        add(batteryCard())
        add(donutRow())

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_ALWAYS // stretches at the ends on Android 12+
            clipToPadding = false
            addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // while searching the page is dimmed: a tap on it ends the search instead of hitting a card
            setOnTouchListener { _, e ->
                if (searching && e.actionMasked == MotionEvent.ACTION_DOWN) {
                    setSearching(false)
                    true
                } else {
                    false
                }
            }
        }
        scrollView = scroll
        bottomInsetPx = bottomInset

        val root = FrameLayout(activity)
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))

        // fades: nothing scrolls into the status bar or under the search pill
        val rgb = sheetColor and 0x00FFFFFF
        root.addView(
            View(activity).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(sheetColor, rgb))
            },
            FrameLayout.LayoutParams(-1, topInset + dpi(22f), Gravity.TOP)
        )
        root.addView(
            View(activity).apply {
                background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(sheetColor, rgb))
            },
            FrameLayout.LayoutParams(-1, bottomInset + dpi(104f), Gravity.BOTTOM)
        )
        // results (hidden until you type) above the search pill; both move up with the keyboard
        val layer = FrameLayout(activity)
        val inner = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        searchInner = inner
        val results = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = frost(dp(24f), true)
            setPadding(0, dpi(6f), 0, dpi(6f))
            isClickable = true
        }
        resultsBox = results
        inner.addView(results, lp().apply { bottomMargin = dpi(10f) })
        inner.addView(searchPill(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpi(52f)))
        layer.addView(inner, FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        items += layer
        root.addView(
            layer,
            FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
                marginStart = dpi(16f); marginEnd = dpi(16f); bottomMargin = bottomInset + dpi(14f)
            }
        )
        // keyboard: the pill follows it while it slides, and settles on the final value
        try {
            root.setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onProgress(insets: WindowInsets, runningAnimations: MutableList<WindowInsetsAnimation>): WindowInsets {
                    shiftForKeyboard(insets)
                    return insets
                }
            })
            root.setOnApplyWindowInsetsListener { v, insets ->
                shiftForKeyboard(insets)
                v.onApplyWindowInsets(insets)
            }
        } catch (_: Throwable) {
        }
        return root
    }

    private fun shiftForKeyboard(insets: WindowInsets) {
        val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
        searchInner?.translationY = -(ime - bottomInsetPx).coerceAtLeast(0).toFloat()
    }

    private fun headerBlock(): View {
        val cal = Calendar.getInstance()
        val h = cal.get(Calendar.HOUR_OF_DAY)
        val greeting = when {
            h < 5 -> "Good night"
            h < 12 -> "Good morning"
            h < 17 -> "Good afternoon"
            h < 22 -> "Good evening"
            else -> "Good night"
        }
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(6f), dpi(6f), dpi(56f), 0) }
        val date = java.text.SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(cal.time)
        col.addView(label(date.uppercase(Locale.getDefault()), 12.5f, secondary, true).apply { letterSpacing = 0.08f })
        col.addView(
            label(greeting, 34f, primary).apply { typeface = Typeface.create("sans-serif-light", Typeface.NORMAL) },
            lp().apply { topMargin = dpi(2f) }
        )
        return col
    }

    // ---- quick buttons

    private inner class Toggle(
        val kind: Int,
        val name: String,
        val state: (() -> Boolean)?,
        val tap: () -> Unit
    ) {
        val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        private val circle = FrameLayout(activity)
        private val glyph = Glyph(activity, kind, primary)
        private val bg = GradientDrawable().apply { shape = GradientDrawable.OVAL }

        init {
            circle.background = bg
            circle.addView(glyph, FrameLayout.LayoutParams(dpi(24f), dpi(24f), Gravity.CENTER))
            box.addView(circle, LinearLayout.LayoutParams(dpi(48f), dpi(48f)))
            box.addView(
                label(name, 11f, secondary).apply { maxLines = 1; gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(6f) }
            )
            box.isClickable = true
            box.setOnClickListener {
                tap()
                refresh()
            }
            box.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> circle.animate().scaleX(0.88f).scaleY(0.88f).setDuration(80).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        circle.animate().scaleX(1f).scaleY(1f).setDuration(340).setInterpolator(android.view.animation.OvershootInterpolator(2.4f)).start()
                }
                false
            }
            refresh()
        }

        fun refresh() {
            val on = try { state?.invoke() ?: false } catch (_: Throwable) { false }
            bg.setColor(if (on) blue else if (night) Color.argb(46, 255, 255, 255) else Color.argb(120, 255, 255, 255))
            glyph.tint = if (on) Color.WHITE else primary
        }
    }

    private fun launch(intent: Intent): Boolean {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.startActivity(intent)
            close()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun togglesCard(): View {
        val c = card()
        initTorch()
        val wifi = { (activity.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.isWifiEnabled == true }
        val bt = { (activity.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true }
        val all = listOf(
            Toggle(Glyph.TORCH, "Torch", { torchOn }) { toggleTorch() }.also { torchToggle = it },
            Toggle(Glyph.WIFI, "Internet", wifi) { launch(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)) },
            Toggle(Glyph.BT, "Bluetooth", bt) { launch(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
            Toggle(Glyph.CALC, "Calculator", null) { launch(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALCULATOR)) },
            Toggle(Glyph.CAMERA, "Camera", null) { launch(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)) },
            Toggle(Glyph.ALARM, "Alarm", null) { launch(Intent(AlarmClock.ACTION_SHOW_ALARMS)) },
            Toggle(Glyph.TIMER, "Timer", null) { launch(Intent(AlarmClock.ACTION_SHOW_TIMERS)) },
            Toggle(Glyph.CALENDAR, "Calendar", null) { launch(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALENDAR)) },
            Toggle(Glyph.FOLDER, "Downloads", null) { launch(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) },
            Toggle(Glyph.SETTINGS, "Settings", null) { launch(Intent(Settings.ACTION_SETTINGS)) }
        )
        toggles += all
        for (r in 0 until 2) {
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            for (i in 0 until 5) {
                row.addView(all[r * 5 + i].box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            c.addView(row, lp().apply { if (r == 1) topMargin = dpi(14f) })
        }
        return c
    }

    private fun initTorch() {
        try {
            val cm = activity.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
            torchId = cm.cameraIdList.firstOrNull {
                val ch = cm.getCameraCharacteristics(it)
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            val cb = object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    if (cameraId == torchId) {
                        torchOn = enabled
                        torchToggle?.refresh()
                    }
                }
            }
            cm.registerTorchCallback(cb, null)
            torchCb = cb
        } catch (_: Throwable) {
        }
    }

    private fun toggleTorch() {
        try {
            val id = torchId ?: return
            (activity.getSystemService(Context.CAMERA_SERVICE) as? CameraManager)?.setTorchMode(id, !torchOn)
        } catch (_: Throwable) {
        }
    }

    // ---- cards

    private fun todayCard(): View {
        val c = card()
        val cal = Calendar.getInstance()
        val day = cal.get(Calendar.DAY_OF_YEAR)
        val total = cal.getActualMaximum(Calendar.DAY_OF_YEAR)
        val pct = day * 100 / total
        c.addView(header(Glyph.CALENDAR, Color.rgb(234, 67, 53), "Today"))
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(label(cal.get(Calendar.DAY_OF_MONTH).toString(), 52f, primary).apply { typeface = Typeface.create("sans-serif-light", Typeface.NORMAL) })
        val side = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        side.addView(label(java.text.SimpleDateFormat("EEEE", Locale.getDefault()).format(cal.time), 20f, primary))
        side.addView(label(
            java.text.SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(cal.time) + "  ·  Week " + cal.get(Calendar.WEEK_OF_YEAR),
            13.5f, secondary
        ))
        row.addView(side, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dpi(14f) })
        c.addView(row, lp().apply { topMargin = dpi(8f) })
        val bar = ThinBar(activity, Color.rgb(255, 69, 58), track)
        starters += { d -> bar.animateTo(day / total.toFloat(), d) }
        c.addView(bar, LinearLayout.LayoutParams(-1, dpi(6f)).apply { topMargin = dpi(14f) })
        c.addView(label("Day $day of $total  ·  ${total - day} days left  ·  $pct% of the year", 12.5f, secondary), lp().apply { topMargin = dpi(10f) })
        return c
    }

    private fun recentCard(): View {
        val c = card()
        c.addView(header(Glyph.TIMER, Color.rgb(255, 149, 0), "Recent from home"))
        val pm = activity.packageManager
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        for (p in recentPkgs) {
            val cell = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                setOnClickListener {
                    pm.getLaunchIntentForPackage(p)?.let { launch(it) }
                }
            }
            val icon = ImageView(activity).apply { try { setImageDrawable(pm.getApplicationIcon(p)) } catch (_: Throwable) { } }
            cell.addView(icon, LinearLayout.LayoutParams(dpi(50f), dpi(50f)))
            val name = try { pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString() } catch (_: Throwable) { p }
            cell.addView(
                label(name, 11f, secondary).apply { maxLines = 1; gravity = Gravity.CENTER; ellipsize = android.text.TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(dpi(62f), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(6f) }
            )
            row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        c.addView(row, lp().apply { topMargin = dpi(12f) })
        return c
    }

    private fun waterCard(): View {
        val c = card()
        val cal = Calendar.getInstance()
        val today = cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
        cups = if (prefs.getInt("water_day", 0) == today) prefs.getInt("water_cups", 0) else 0
        c.addView(header(Glyph.DROP, Color.rgb(41, 168, 224), "Water"))

        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val big = label("$cups / $WATER_GOAL", 40f, primary).apply { typeface = Typeface.create("sans-serif-light", Typeface.NORMAL) }
        waterText = big
        row.addView(big, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(roundButton("−", false) { addCups(-1) }, LinearLayout.LayoutParams(dpi(46f), dpi(46f)))
        row.addView(roundButton("+", true) { addCups(1) }, LinearLayout.LayoutParams(dpi(46f), dpi(46f)).apply { marginStart = dpi(10f) })
        c.addView(row, lp().apply { topMargin = dpi(6f) })

        val sub = label(waterLine(), 13.5f, secondary)
        waterSub = sub
        c.addView(sub, lp().apply { topMargin = dpi(2f) })
        val bar = ThinBar(activity, Color.rgb(41, 168, 224), track)
        waterBar = bar
        starters += { d -> bar.animateTo(cups / WATER_GOAL.toFloat(), d) }
        c.addView(bar, LinearLayout.LayoutParams(-1, dpi(6f)).apply { topMargin = dpi(12f) })
        return c
    }

    private fun waterLine() = "cups  ·  " + "%.2f".format(cups * WATER_CUP_ML / 1000f) + " L of " + "%.1f".format(WATER_GOAL * WATER_CUP_ML / 1000f) + " L"

    private fun addCups(d: Int) {
        val next = (cups + d).coerceIn(0, WATER_MAX)
        if (next == cups) return
        cups = next
        val cal = Calendar.getInstance()
        prefs.edit().putInt("water_day", cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)).putInt("water_cups", cups).apply()
        waterText?.let {
            it.text = "$cups / $WATER_GOAL"
            it.scaleX = 1.08f
            it.scaleY = 1.08f
            it.pivotX = 0f
            it.animate().scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(android.view.animation.OvershootInterpolator(2.2f)).start()
        }
        waterSub?.text = waterLine()
        waterBar?.animateTo((cups / WATER_GOAL.toFloat()).coerceAtMost(1f), 0L)
        try {
            view.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        } catch (_: Throwable) {
        }
    }

    private fun roundButton(text: String, filled: Boolean, onClick: () -> Unit): View = TextView(activity).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
        setTextColor(if (filled) Color.WHITE else Color.rgb(41, 168, 224))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (filled) setColor(Color.rgb(41, 168, 224)) else { setColor(Color.argb(if (night) 30 else 90, 255, 255, 255)); setStroke(dpi(1.2f), Color.argb(120, 41, 168, 224)) }
        }
        isClickable = true
        setOnClickListener { onClick() }
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.86f).scaleY(0.86f).setDuration(70).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(340).setInterpolator(android.view.animation.OvershootInterpolator(2.6f)).start()
            }
            false
        }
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
        c.addView(header(Glyph.BATTERY, Color.rgb(52, 199, 89), "Battery"))
        val big = label(if (pct >= 0) "$pct%" else "-", 44f, primary).apply { typeface = Typeface.create("sans-serif-light", Typeface.NORMAL) }
        c.addView(big, lp().apply { topMargin = dpi(6f); bottomMargin = dpi(8f) })
        if (pct >= 0) starters += { d -> countUp(big, pct, d) { "$it%" } }
        val bar = ThinBar(activity, if (pct in 0..15 && !charging) Color.rgb(255, 69, 58) else Color.rgb(52, 199, 89), track)
        starters += { d -> bar.animateTo(if (pct >= 0) pct / 100f else 0f, d) }
        c.addView(bar, LinearLayout.LayoutParams(-1, dpi(6f)))
        c.addView(label((if (charging) "Charging" else "On battery") + "  ·  " + "%.1f".format(temp) + " °C", 13f, secondary), lp().apply { topMargin = dpi(10f) })
        return c
    }

    private fun donutRow(): View {
        val st = StatFs(Environment.getDataDirectory().path)
        val total = st.blockCountLong * st.blockSizeLong
        val free = st.availableBlocksLong * st.blockSizeLong
        val used = (total - free).coerceAtLeast(0L)
        val mi = ActivityManager.MemoryInfo()
        (activity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(mi)
        val mUsed = (mi.totalMem - mi.availMem).coerceAtLeast(0L)

        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
        row.addView(
            donutCard(Glyph.STORAGE, Color.rgb(10, 110, 230), "Storage", if (total > 0) used.toFloat() / total else 0f,
                "${gb(used)} of ${gb(total)}", "${gb(free)} free"),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpi(6f) }
        )
        row.addView(
            donutCard(Glyph.MEMORY, Color.rgb(255, 149, 0), "Memory", if (mi.totalMem > 0) mUsed.toFloat() / mi.totalMem else 0f,
                "${gb(mUsed)} of ${gb(mi.totalMem)}", "${gb(mi.availMem)} free"),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dpi(6f) }
        )
        return row
    }

    private fun donutCard(kind: Int, color: Int, title: String, fraction: Float, line1: String, line2: String): View {
        val c = card()
        c.setPadding(dpi(14f), dpi(16f), dpi(14f), dpi(16f))
        c.addView(header(kind, color, title))
        val d = Donut(activity, fraction, color, track, primary, secondary)
        starters += { delay -> d.start(delay) }
        c.addView(d, LinearLayout.LayoutParams(dpi(104f), dpi(104f)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dpi(12f); bottomMargin = dpi(10f) })
        c.addView(label(line1, 12.5f, primary).apply { gravity = Gravity.CENTER; maxLines = 1 }, lp())
        c.addView(label(line2, 12f, secondary).apply { gravity = Gravity.CENTER; maxLines = 1 }, lp())
        return c
    }

    private fun gb(bytes: Long) = "%.1f GB".format(bytes / 1_000_000_000.0)

    private fun searchPill(): View {
        val pill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(20f), 0, dpi(12f), 0)
            background = frost(dp(26f), false)
        }
        pill.addView(Glyph(activity, Glyph.SEARCH, secondary), LinearLayout.LayoutParams(dpi(22f), dpi(22f)))
        val et = EditText(activity).apply {
            background = null
            hint = "Search apps and web"
            setHintTextColor(secondary)
            setTextColor(primary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(0, 0, 0, 0)
            // not focusable until touched: otherwise it grabs the initial focus when the page opens
            isFocusable = false
            isFocusableInTouchMode = false
            setOnTouchListener { v, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) setSearching(true)
                false
            }
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEARCH) {
                    openBest()
                    true
                } else {
                    false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    clearBtn?.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    updateResults(s?.toString().orEmpty())
                }
            })
        }
        searchEt = et
        pill.addView(et, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dpi(14f) })
        val clear = label("✕", 15f, secondary).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            isClickable = true
            setOnClickListener { et.setText("") }
        }
        clearBtn = clear
        pill.addView(clear, LinearLayout.LayoutParams(dpi(40f), dpi(40f)))
        return pill
    }

    private fun setSearching(on: Boolean) {
        if (searching == on) return
        searching = on
        val et = searchEt ?: return
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (on) {
            loadApps()
            scrollView?.animate()?.alpha(0.16f)?.setDuration(220)?.setInterpolator(ease)?.start()
            et.isFocusable = true
            et.isFocusableInTouchMode = true
            et.requestFocus()
            et.post { imm?.showSoftInput(et, 0) }
            updateResults(et.text.toString())
        } else {
            et.setText("")
            et.clearFocus()
            et.isFocusable = false
            et.isFocusableInTouchMode = false
            imm?.hideSoftInputFromWindow(et.windowToken, 0)
            hideResults()
            scrollView?.animate()?.alpha(1f)?.setDuration(260)?.setInterpolator(ease)?.start()
        }
    }

    private fun loadApps() {
        if (appCache != null || loadingApps) return
        loadingApps = true
        Thread {
            val pm = activity.packageManager
            val list = try {
                pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0).mapNotNull { ri ->
                    val ai = ri.activityInfo ?: return@mapNotNull null
                    val name = ri.loadLabel(pm)?.toString() ?: return@mapNotNull null
                    AppEntry(name, name.lowercase(Locale.getDefault()), ComponentName(ai.packageName, ai.name), ri)
                }.distinctBy { it.comp }
            } catch (_: Throwable) {
                emptyList()
            }
            appCache = list
            activity.runOnUiThread { if (searching) updateResults(searchEt?.text?.toString().orEmpty()) }
        }.start()
    }

    /** Best match first: name starts with the query, then a word starts with it, then it appears anywhere. */
    private fun rank(name: String, q: String): Int = when {
        name.startsWith(q) -> 0
        name.contains(" $q") -> 1
        else -> 2
    }

    private fun updateResults(q: String) {
        val box = resultsBox ?: return
        val query = q.trim()
        if (!searching || query.isEmpty()) {
            firstMatch = null
            hideResults()
            return
        }
        val lower = query.lowercase(Locale.getDefault())
        val matches = (appCache ?: emptyList())
            .filter { it.lower.contains(lower) }
            .sortedWith(compareBy({ rank(it.lower, lower) }, { it.lower }))
            .take(MAX_APP_RESULTS)
        firstMatch = matches.firstOrNull()
        box.removeAllViews()
        for (m in matches) box.addView(appRow(m))
        box.addView(webRow(query))
        showResults()
    }

    private fun showResults() {
        val box = resultsBox ?: return
        if (box.visibility == View.VISIBLE && box.alpha >= 1f) return
        box.animate().cancel()
        if (box.visibility != View.VISIBLE) {
            box.alpha = 0f
            box.translationY = dp(14f)
            box.visibility = View.VISIBLE
        }
        box.animate().alpha(1f).translationY(0f).setDuration(240).setInterpolator(ease).start()
    }

    private fun hideResults() {
        val box = resultsBox ?: return
        if (box.visibility != View.VISIBLE) return
        box.animate().cancel()
        box.animate().alpha(0f).translationY(dp(10f)).setDuration(150).withEndAction {
            if (!searching || firstMatch == null && searchEt?.text.isNullOrBlank()) {
                box.visibility = View.GONE
                box.removeAllViews()
            }
        }.start()
    }

    private fun appRow(m: AppEntry): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(16f), dpi(7f), dpi(16f), dpi(7f))
            isClickable = true
            setOnClickListener { openApp(m) }
        }
        val icon = ImageView(activity).apply {
            try { setImageDrawable(m.info.loadIcon(activity.packageManager)) } catch (_: Throwable) { }
        }
        row.addView(icon, LinearLayout.LayoutParams(dpi(40f), dpi(40f)))
        row.addView(
            label(m.label, 16f, primary).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dpi(14f) }
        )
        return row
    }

    private fun webRow(q: String): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(16f), dpi(9f), dpi(16f), dpi(9f))
            isClickable = true
            setOnClickListener { webSearch(q) }
        }
        val badge = FrameLayout(activity).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(blue) }
        }
        badge.addView(Glyph(activity, Glyph.SEARCH, Color.WHITE), FrameLayout.LayoutParams(dpi(20f), dpi(20f), Gravity.CENTER))
        row.addView(badge, LinearLayout.LayoutParams(dpi(40f), dpi(40f)))
        row.addView(
            label("Search Google for “$q”", 16f, primary).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dpi(14f) }
        )
        return row
    }

    private fun openApp(m: AppEntry) {
        launch(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(m.comp)
            .addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
    }

    /** Keyboard "search" key: the best app if there is one, otherwise the web. */
    private fun openBest() {
        val q = searchEt?.text?.toString()?.trim().orEmpty()
        if (q.isEmpty()) return
        val m = firstMatch
        if (m != null) openApp(m) else webSearch(q)
    }

    private fun webSearch(q: String) {
        if (!launch(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, q))) {
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))))
        }
    }

    // ---- views

    /** Thin rounded bar that fills (and refills) with a smooth ease. */
    private class ThinBar(context: Context, private val color: Int, private val trackColor: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        private var shown = 0f
        private var anim: ValueAnimator? = null

        fun animateTo(target: Float, delay: Long) {
            anim?.cancel()
            anim = ValueAnimator.ofFloat(shown, target.coerceIn(0f, 1f)).apply {
                startDelay = delay
                duration = 800
                interpolator = PathInterpolator(0.2f, 0.9f, 0.25f, 1f)
                addUpdateListener { shown = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val h = height.toFloat()
            paint.color = trackColor
            r.set(0f, 0f, width.toFloat(), h)
            canvas.drawRoundRect(r, h / 2, h / 2, paint)
            if (shown <= 0.001f) return
            paint.color = color
            r.set(0f, 0f, (width * shown).coerceAtLeast(h), h)
            canvas.drawRoundRect(r, h / 2, h / 2, paint)
        }
    }

    /** Ring that sweeps from 0 to its value, with the percentage counting up in the middle. */
    private class Donut(
        context: Context,
        private val fraction: Float,
        private val color: Int,
        private val trackColor: Int,
        private val textColor: Int,
        private val subColor: Int
    ) : View(context) {
        private val d = resources.displayMetrics
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        private val r = RectF()
        private var shown = 0f

        fun start(delay: Long) {
            ValueAnimator.ofFloat(0f, 1f).apply {
                startDelay = delay
                duration = 1000
                interpolator = PathInterpolator(0.2f, 0.9f, 0.25f, 1f)
                addUpdateListener { shown = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val s = minOf(width, height).toFloat()
            val sw = s * 0.105f
            val cx = width / 2f
            val cy = height / 2f
            val rad = s / 2f - sw / 2f - 1f
            r.set(cx - rad, cy - rad, cx + rad, cy + rad)
            ring.strokeWidth = sw
            ring.color = trackColor
            canvas.drawArc(r, 0f, 360f, false, ring)
            val sweep = 360f * fraction.coerceIn(0f, 1f) * shown
            if (sweep > 0.5f) {
                ring.color = color
                canvas.drawArc(r, -90f, sweep, false, ring)
            }
            val pct = (fraction * 100f * shown).toInt()
            text.color = textColor
            text.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 26f, d)
            text.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            canvas.drawText("$pct%", cx, cy + text.textSize * 0.12f, text)
            text.color = subColor
            text.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f, d)
            text.typeface = Typeface.DEFAULT
            canvas.drawText("USED", cx, cy + text.textSize * 0.12f + TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, d), text)
        }
    }

    /** Small line icons drawn on a 24 x 24 grid (no resources). */
    private class Glyph(context: Context, private val kind: Int, tint0: Int) : View(context) {
        var tint: Int = tint0
            set(v) {
                field = v
                stroke.color = v
                fill.color = v
                invalidate()
            }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1.9f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = tint0
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = tint0 }
        private val r = RectF()
        private val p = Path()

        override fun onDraw(c: Canvas) {
            val s = minOf(width, height) / 24f
            c.save()
            c.translate((width - 24f * s) / 2f, (height - 24f * s) / 2f)
            c.scale(s, s)
            when (kind) {
                TORCH -> {
                    r.set(8.5f, 2.5f, 15.5f, 7f); c.drawRoundRect(r, 1.2f, 1.2f, stroke)
                    r.set(9.5f, 7f, 14.5f, 21f); c.drawRoundRect(r, 2f, 2f, stroke)
                    c.drawCircle(12f, 12.5f, 1.5f, fill)
                }
                WIFI -> {
                    for (rad in floatArrayOf(4f, 8f, 12f)) {
                        r.set(12f - rad, 19f - rad, 12f + rad, 19f + rad)
                        c.drawArc(r, 225f, 90f, false, stroke)
                    }
                    c.drawCircle(12f, 19f, 1.3f, fill)
                }
                BT -> {
                    p.reset()
                    p.moveTo(7f, 8f); p.lineTo(17f, 16f); p.lineTo(12f, 20.5f); p.lineTo(12f, 3.5f); p.lineTo(17f, 8f); p.lineTo(7f, 16f)
                    c.drawPath(p, stroke)
                }
                CALC -> {
                    r.set(5f, 3f, 19f, 21f); c.drawRoundRect(r, 2.5f, 2.5f, stroke)
                    r.set(8f, 6f, 16f, 9.2f); c.drawRoundRect(r, 0.8f, 0.8f, stroke)
                    for (cx in floatArrayOf(9f, 12f, 15f)) for (cy in floatArrayOf(13f, 17f)) c.drawCircle(cx, cy, 1.1f, fill)
                }
                CAMERA -> {
                    r.set(3f, 7f, 21f, 20f); c.drawRoundRect(r, 3f, 3f, stroke)
                    c.drawCircle(12f, 13.5f, 3.6f, stroke)
                    p.reset(); p.moveTo(8.5f, 7f); p.lineTo(9.7f, 4.5f); p.lineTo(14.3f, 4.5f); p.lineTo(15.5f, 7f)
                    c.drawPath(p, stroke)
                }
                ALARM -> {
                    c.drawCircle(12f, 13.5f, 7f, stroke)
                    c.drawLine(12f, 9.5f, 12f, 13.5f, stroke); c.drawLine(12f, 13.5f, 15f, 15.5f, stroke)
                    c.drawLine(4f, 6f, 7f, 3.5f, stroke); c.drawLine(20f, 6f, 17f, 3.5f, stroke)
                }
                TIMER -> {
                    c.drawCircle(12f, 13.5f, 7.2f, stroke)
                    c.drawLine(10f, 2.8f, 14f, 2.8f, stroke); c.drawLine(12f, 2.8f, 12f, 6.2f, stroke)
                    c.drawLine(12f, 13.5f, 15f, 9.8f, stroke)
                }
                CALENDAR -> {
                    r.set(4f, 5f, 20f, 20f); c.drawRoundRect(r, 3f, 3f, stroke)
                    c.drawLine(4f, 10f, 20f, 10f, stroke)
                    c.drawLine(8f, 3f, 8f, 6.8f, stroke); c.drawLine(16f, 3f, 16f, 6.8f, stroke)
                    for (cx in floatArrayOf(8.5f, 12f, 15.5f)) c.drawCircle(cx, 13.5f, 1f, fill)
                    for (cx in floatArrayOf(8.5f, 12f)) c.drawCircle(cx, 17f, 1f, fill)
                }
                FOLDER -> {
                    p.reset()
                    p.moveTo(3f, 7f); p.lineTo(9f, 7f); p.lineTo(11f, 9.5f); p.lineTo(21f, 9.5f); p.lineTo(21f, 19f); p.lineTo(3f, 19f); p.close()
                    c.drawPath(p, stroke)
                }
                SETTINGS -> {
                    c.drawLine(4f, 7f, 20f, 7f, stroke); c.drawLine(4f, 12f, 20f, 12f, stroke); c.drawLine(4f, 17f, 20f, 17f, stroke)
                    c.drawCircle(9f, 7f, 2.2f, fill); c.drawCircle(15f, 12f, 2.2f, fill); c.drawCircle(8f, 17f, 2.2f, fill)
                }
                DROP -> {
                    p.reset()
                    p.moveTo(12f, 3.5f)
                    p.cubicTo(12f, 3.5f, 5.5f, 10.5f, 5.5f, 14.8f)
                    p.cubicTo(5.5f, 18.4f, 8.4f, 21f, 12f, 21f)
                    p.cubicTo(15.6f, 21f, 18.5f, 18.4f, 18.5f, 14.8f)
                    p.cubicTo(18.5f, 10.5f, 12f, 3.5f, 12f, 3.5f)
                    p.close()
                    c.drawPath(p, fill)
                }
                BATTERY -> {
                    r.set(3.5f, 7.5f, 19f, 16.5f); c.drawRoundRect(r, 2.2f, 2.2f, stroke)
                    r.set(20.2f, 10.5f, 21.8f, 13.5f); c.drawRoundRect(r, 0.6f, 0.6f, fill)
                    r.set(5.8f, 9.8f, 13.5f, 14.2f); c.drawRoundRect(r, 0.8f, 0.8f, fill)
                }
                STORAGE -> {
                    r.set(6f, 3.5f, 18f, 8f); c.drawOval(r, stroke)
                    c.drawLine(6f, 5.75f, 6f, 18.2f, stroke); c.drawLine(18f, 5.75f, 18f, 18.2f, stroke)
                    r.set(6f, 8.75f, 18f, 13.25f); c.drawArc(r, 0f, 180f, false, stroke)
                    r.set(6f, 14f, 18f, 18.5f); c.drawArc(r, 0f, 180f, false, stroke)
                }
                MEMORY -> {
                    r.set(6.5f, 6.5f, 17.5f, 17.5f); c.drawRoundRect(r, 2f, 2f, stroke)
                    r.set(9.5f, 9.5f, 14.5f, 14.5f); c.drawRoundRect(r, 0.8f, 0.8f, fill)
                    for (v in floatArrayOf(9.5f, 12f, 14.5f)) {
                        c.drawLine(v, 3.5f, v, 6.5f, stroke); c.drawLine(v, 17.5f, v, 20.5f, stroke)
                        c.drawLine(3.5f, v, 6.5f, v, stroke); c.drawLine(17.5f, v, 20.5f, v, stroke)
                    }
                }
                SEARCH -> {
                    c.drawCircle(10.5f, 10.5f, 5.8f, stroke)
                    c.drawLine(14.8f, 14.8f, 20f, 20f, stroke)
                }
            }
            c.restore()
        }

        companion object {
            const val TORCH = 0
            const val WIFI = 1
            const val BT = 2
            const val CALC = 3
            const val CAMERA = 4
            const val ALARM = 5
            const val TIMER = 6
            const val CALENDAR = 7
            const val FOLDER = 8
            const val SETTINGS = 9
            const val DROP = 10
            const val BATTERY = 11
            const val STORAGE = 12
            const val MEMORY = 13
            const val SEARCH = 14
        }
    }

    private companion object {
        const val WATER_GOAL = 8
        const val WATER_MAX = 20
        const val WATER_CUP_ML = 250
        const val MAX_APP_RESULTS = 5
    }
}
