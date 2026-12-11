package com.thunder.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.graphics.PointF
import android.net.Uri
import android.os.UserHandle
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowInsets
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.call
import com.thunder.glass.internal.callStatic
import com.thunder.glass.internal.field
import com.thunder.glass.internal.findField
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * OEM-style home edit bar. It replaces the stock long-press popup ("Home settings / Widgets / Wallpaper & style")
 * with a row of round glass buttons that takes the place of the dock, like the OEM (ColorOS / nubia) launcher:
 *
 *  - the dock (hotseat) slides down and fades out, the buttons spring up one after the other
 *  - a tap on the free home screen, Back, Home or a vertical swipe closes it again: the buttons sink away and the dock
 *    bounces back. Horizontal swipes keep it open, so pages can still be changed.
 *  - it is a real "edit mode": while it is open the pages show their rounded highlight (like the stock drag look), and a
 *    drag keeps everything as it is - the buttons stay, the dock does NOT come back, and the stock "Remove" drop target at
 *    the top is hidden (the x badges do that job).
 *
 * Plain Views only (no launcher classes are linked): the only things taken from the launcher are the hotseat View
 * handed in by the smali hook, a few string resources and the widgets sheet, reached by reflection.
 * Turn it off with `settings put system thunder_glass_home_edit_bar 0` (the hook then shows the stock popup).
 * Extras (all on Settings.System, `thunder_glass_` prefix): `home_edit_hide_remove` (1), `home_edit_page_highlight` (1),
 * `home_edit_dock_on_drag` (0 = dock stays away while dragging, 1 = old behaviour: dock back, buttons away).
 */
internal class HomeEditBar private constructor(
    private val activity: Activity,
    private val hotseat: View?
) {

    private val res = activity.resources
    private val density = res.displayMetrics.density
    private val night = (res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val handler = Handler(Looper.getMainLooper())

    private var root: FrameLayout? = null
    private var row: View? = null // the button strip as laid out on screen (a scroll view when there are more than 5 buttons)
    private val cells = ArrayList<View>()
    private val icons = ArrayList<View>()

    private var animator: ValueAnimator? = null
    private var closing = false
    private var finished = false
    private var reShown = false

    // dock state to restore
    private var hotAlpha = 1f
    private var hotTy = 0f
    private var hotVis = View.VISIBLE
    private var hotSlide = 0f

    // home screen "steps back" like when a folder opens: workspace shrinks a little, a soft dim comes in
    private var workspace: View? = null
    private var wsScaleX = 1f
    private var wsScaleY = 1f
    private var wsTy = 0f
    private var recedeP = 0f // 0..1 how far the edit-mode "step back" is
    private var pagesP = 0f // 0..1 extra step back while the page cards are open (cards must not cover the icons)
    private var pagesScale = PAGES_SCALE // workspace size with the cards open: measured so it ends PAGES_GAP above the cards
    private var pagesLift = 0f // px the workspace moves up with the cards open (keeps its top edge where it was)
    private var dim = 0

    // "x" badges on the icons while the bar is open
    private val badges = LinkedHashMap<View, BadgeDrawable>()
    private var badgeP = 0f
    private var busy = false
    private var badgeDown: View? = null
    private var iconSizePx = -1
    private val itemInfoClass: Class<*>? by lazy { loadClass("com.android.launcher3.model.data.WorkspaceItemInfo") }
    private val folderInfoClass: Class<*>? by lazy { loadClass("com.android.launcher3.model.data.FolderInfo") }
    private val ticker = object : Runnable {
        override fun run() {
            if (closing) return
            Guard.run(TAG, Unit) { refreshBadges() }
            handler.postDelayed(this, 450L)
        }
    }

    // window hooks
    private var watcher: Window.Callback? = null
    private var previousCallback: Window.Callback? = null
    private var backCallback: OnBackInvokedCallback? = null
    private var lifecycle: Application.ActivityLifecycleCallbacks? = null

    // tap tracking
    private var tracking = false
    private var panelSwipe = false // the touch began on the page cards panel
    private var downX = 0f
    private var downY = 0f
    private val slop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
    private val longPress = Runnable {
        if (tracking && !reShown) {
            tracking = false
            enterDrag()
        }
    }
    private var dragging = false
    private var barShown = true
    private var driveScale = true // the entrance animation owns the workspace scale
    private var enforcer: android.view.ViewTreeObserver.OnPreDrawListener? = null
    private val returnBar = Runnable { if (!closing && !dragging) animateBar(true) }

    private var external = false // our own uninstall screen is on top: the launcher pausing is not a reason to close

    // edit mode extras
    private val hideRemove = ModulePrefs.boolean("home_edit_hide_remove", true)
    private val pageHighlight = ModulePrefs.boolean("home_edit_page_highlight", true)
    private val dockOnDrag = ModulePrefs.boolean("home_edit_dock_on_drag", false)

    // stock drop-target bar ("Remove" pill at the top while dragging)
    private var dropBar: View? = null
    private var dropAlpha = 1f
    private var dropVis = View.INVISIBLE

    // page highlight: the stock one is driven through CellLayout (found by reflection), own outline as fallback
    private val cellClass: Class<*>? by lazy { loadClass("com.android.launcher3.CellLayout") }
    private var hiProbed = false
    private var hiSet: java.lang.reflect.Method? = null
    private var hiField: java.lang.reflect.Field? = null
    private var hiLast = -1f
    private var hiLastAt = 0L
    private val outlines = LinkedHashMap<View, PageOutline>()

    private fun dp(v: Float) = v * density
    private fun dpi(v: Float) = (v * density + 0.5f).toInt()

    // ------------------------------------------------------------------ build / show

    private fun build(): Boolean {
        val decor = activity.window?.decorView as? ViewGroup ?: return false
        if (decor.width <= 0 || decor.height <= 0) return false
        GlassEngine.init(activity)

        val screenW = decor.width
        val navBottom = decor.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())?.bottom ?: 0
        val list = items()
        val visibleCount = minOf(list.size, VISIBLE_BUTTONS)
        // exactly 5 buttons per page; the rest are on the next page (swipe)
        val perView = visibleCount
        val cellW = minOf(dpi(108f), (screenW - dpi(16f)) / perView)
        val circle = minOf(dpi(62f), (cellW * 0.78f).toInt())
        screenWpx = screenW
        barBottom = navBottom + dpi(10f)
        topInset = decor.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())?.top ?: 0

        val rootView = FrameLayout(activity).apply {
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(Color.argb(0, 0, 0, 0))
        }
        val rowView = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        for (item in list) {
            val cell = buildCell(item, circle)
            rowView.addView(cell, LinearLayout.LayoutParams(cellW, ViewGroup.LayoutParams.WRAP_CONTENT))
            cells += cell
        }
        val host: View
        var hostBottom = barBottom
        if (list.size > visibleCount) {
            // more buttons than fit: the strip scrolls sideways. The padding keeps the rising / scaling cells from being
            // clipped (the margin below takes it out again, so the bar stays where it was)
            val padV = dpi(START_RISE)
            // empty slots fill up the last page so it can scroll fully into view
            repeat((perView - list.size % perView) % perView) {
                rowView.addView(View(activity), LinearLayout.LayoutParams(cellW, 1))
            }
            host = PagedStrip(activity, cellW * perView).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                isFillViewport = false
                clipChildren = true
                clipToPadding = false
                setPadding(0, padV, 0, padV)
                addView(rowView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            hostBottom = barBottom - padV
            rootView.addView(
                host,
                FrameLayout.LayoutParams(cellW * perView, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                    .apply { bottomMargin = hostBottom }
            )
        } else {
            host = rowView
            rootView.addView(
                rowView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                ).apply { bottomMargin = hostBottom }
            )
        }
        root = rootView
        row = host

        // dock: remember what to restore, and how far it has to travel
        hotseat?.let {
            hotAlpha = it.alpha
            hotTy = it.translationY
            hotVis = it.visibility
            val h = if (it.height > 0) it.height.toFloat() else dp(90f)
            hotSlide = minOf(h, dp(120f)) + dp(20f)
        }

        workspace = activity.call("getWorkspace") as? View
        workspace?.let { wsScaleX = it.scaleX; wsScaleY = it.scaleY; wsTy = it.translationY }
        IconWiggle.start(workspace)

        if (hideRemove) {
            dropBar = activity.call("getDropTargetBar") as? View
            dropBar?.let { dropAlpha = it.alpha; dropVis = it.visibility }
        }

        // start state: everything hidden until the animation moves it
        cells.forEach { it.alpha = 0f; it.translationY = dp(START_RISE); it.scaleX = START_SCALE; it.scaleY = START_SCALE }

        decor.addView(rootView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        installWindowHooks()
        startShake()
        playShow()
        return true
    }

    // ------------------------------------------------------------------ shake to arrange
    //
    // Shaking the phone while the edit bar is open asks (never does it by itself) whether to tidy the home screen: on every
    // page the icons and folders move up to fill the empty spots, in reading order. Widgets stay where they are, nothing is
    // removed and no page is added or dropped.

    private var sensors: android.hardware.SensorManager? = null
    private var shakeListener: android.hardware.SensorEventListener? = null
    private var shakeHits = 0
    private var shakeFirstAt = 0L
    private var shakeLastAt = 0L
    private var shakeCooldownUntil = 0L

    private fun startShake() {
        try {
            val sm = activity.getSystemService(Context.SENSOR_SERVICE) as? android.hardware.SensorManager ?: return
            val acc = sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER) ?: return
            val l = object : android.hardware.SensorEventListener {
                override fun onSensorChanged(e: android.hardware.SensorEvent) {
                    val g = Math.sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble()) / 9.81
                    if (g < SHAKE_G) return
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now < shakeCooldownUntil || now - shakeLastAt < 90L) return
                    shakeLastAt = now
                    if (now - shakeFirstAt > 900L) { shakeFirstAt = now; shakeHits = 0 }
                    shakeHits++
                    if (shakeHits >= SHAKE_HITS) {
                        shakeHits = 0
                        shakeCooldownUntil = now + 3500L
                        Guard.run(TAG, Unit) { onShake() }
                    }
                }
                override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}
            }
            sm.registerListener(l, acc, android.hardware.SensorManager.SENSOR_DELAY_UI)
            sensors = sm
            shakeListener = l
        } catch (_: Throwable) {
        }
    }

    private fun stopShake() {
        try {
            shakeListener?.let { sensors?.unregisterListener(it) }
        } catch (_: Throwable) {
        }
        shakeListener = null
        sensors = null
    }

    private fun onShake() {
        if (closing || busy || dragging || reordering) return
        try {
            activity.window.decorView.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        } catch (_: Throwable) {
        }
        confirm(
            "Arrange home screen?", "Shake to arrange",
            "Icons and folders on every page move up to fill the empty spots. Widgets stay where they are. Nothing is removed.",
            null, "Arrange"
        ) { arrangeAll() }
    }

    private fun arrangeAll() {
        val ws = workspace ?: return
        val writer = activity.call("getModelWriter")
        if (writer == null || !hasMethod(writer, "moveItemInDatabase") || !hasMethod(ws, "addInScreen")) {
            toast("Can't arrange now")
            return
        }
        class Step(val page: ViewGroup, val v: View, val info: Any, val sid: Int, val x: Int, val y: Int)
        val steps = ArrayList<Step>()
        val pages = pageViews()
        for ((pi, page) in pages.withIndex()) {
            val cl = page as? ViewGroup ?: continue
            val sid = screenIdOf(pi)
            val cx = (cl.call("getCountX") as? Int) ?: continue
            val cy = (cl.call("getCountY") as? Int) ?: continue
            if (sid < 0 || cx <= 0 || cy <= 0) continue
            fun span(v: View, n: String) = ((v.tag.field(n) as? Int) ?: 1).coerceAtLeast(1)
            fun cellX(v: View) = (v.tag.field("cellX") as? Int) ?: 0
            fun cellY(v: View) = (v.tag.field("cellY") as? Int) ?: 0
            val movable = pageItems(page).filter { span(it, "spanX") == 1 && span(it, "spanY") == 1 }
                .sortedWith(compareBy<View>({ cellY(it) }, { cellX(it) }))
            if (movable.isEmpty()) continue
            // cells taken by anything the move must not touch (widgets, the search row, ...): occupied and not one of ours
            val own = HashSet<Int>()
            movable.forEach { own += cellY(it) * cx + cellX(it) }
            val slots = ArrayList<Int>()
            for (i in 0 until cx * cy) {
                val x = i % cx
                val y = i / cx
                val taken = cl.call("isOccupied", x, y) != false // anything but a clear "false" counts as taken
                if (!taken || i in own) slots += i
            }
            if (slots.size < movable.size) continue // never guess: leave this page alone
            movable.forEachIndexed { k, v ->
                val target = slots[k]
                if (target != cellY(v) * cx + cellX(v)) steps += Step(cl, v, v.tag!!, sid, target % cx, target / cx)
            }
        }
        if (steps.isEmpty()) {
            toast("Already arranged")
            return
        }
        busy = true
        steps.forEach { it.v.animate().cancel(); it.v.animate().alpha(0f).setDuration(120).start() }
        handler.postDelayed({
            try {
                // take them all off first so no target cell is still held by an item that is about to move
                steps.forEach { it.page.removeView(it.v) }
                for (st in steps) {
                    writer.call("moveItemInDatabase", st.info, -100, st.sid, st.x, st.y)
                    ws.call("addInScreen", st.v, -100, st.sid, st.x, st.y, 1, 1)
                    st.v.alpha = 0f
                    st.v.animate().alpha(1f).setDuration(260).setInterpolator(IOS).start()
                }
            } catch (t: Throwable) {
                GlassLog.e("home edit bar: arrange failed", t)
            }
            handler.postDelayed({
                busy = false
                refreshBadges()
                if (pagesMode) fillPanel()
            }, 400L)
            toast("Arranged ${steps.size} ${if (steps.size == 1) "item" else "items"}")
        }, 140L)
    }

    private class Item(val kind: Int, val label: String)

    private class PagedStrip(context: Context, private val pageW: Int) : HorizontalScrollView(context) {
        private var flung = false

        override fun fling(velocityX: Int) {
            flung = true
            val x = scrollX / pageW.toFloat()
            val page = if (velocityX > 0) kotlin.math.ceil(x) else kotlin.math.floor(x)
            smoothScrollTo(page.toInt() * pageW, 0)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) flung = false
            val handled = super.onTouchEvent(ev)
            val end = ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL
            if (end && !flung) smoothScrollTo((scrollX + pageW / 2) / pageW * pageW, 0)
            return handled
        }
    }

    // ---- grid layout: uses Launcher3's own grid provider, which also moves the icons into the new grid

    private class Grid(val name: String, val cols: Int, val rows: Int, val current: Boolean)

    /** Read straight from the launcher's own res/xml/device_profiles.xml (the grid provider is not always usable). */
    private fun grids(): List<Grid> = try {
        val out = ArrayList<Grid>()
        val inv = try { idp() } catch (_: Throwable) { null }
        val cols = inv?.field("numColumns")
        val rows = inv?.field("numRows")
        val ns = "http://schemas.android.com/apk/res-auto"
        val id = res.getIdentifier("device_profiles", "xml", activity.packageName)
        res.getXml(id).use { x ->
            while (x.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (x.eventType != org.xmlpull.v1.XmlPullParser.START_TAG || x.name != "grid-option") continue
                val name = x.getAttributeValue(ns, "name") ?: continue
                val c = x.getAttributeValue(ns, "numColumns")?.toIntOrNull() ?: continue
                val r = x.getAttributeValue(ns, "numRows")?.toIntOrNull() ?: continue
                // deviceCategory is compiled to bit flags (1 = phone) or stays as text
                val category = x.getAttributeValue(ns, "deviceCategory")
                val flags = category?.let { Integer.decode(it.takeIf { t -> t.firstOrNull()?.isDigit() == true } ?: "-1") } ?: -1
                val phone = if (flags >= 0) flags and 1 != 0 else category == null || category.contains("phone")
                if (phone) out += Grid(name, c, r, c == cols && r == rows)
            }
        }
        out
    } catch (t: Throwable) {
        GlassLog.i("home edit bar: grid list failed ($t)")
        emptyList()
    }

    private fun showGridPicker() {
        val list = grids()
        if (list.size < 2) {
            toast("Could not read grid layouts")
            return
        }
        val options = list.map { g ->
            GridPicker.Option(g.name, "${g.cols} x ${g.rows}", g.current) { canvas, paint, width, height ->
                val pad = width * 0.1f
                val w = (width - 2 * pad) / g.cols
                val h = (height - 2 * pad) / g.rows
                for (x in 0 until g.cols) for (y in 0 until g.rows) {
                    canvas.drawCircle(pad + w * (x + 0.5f), pad + h * (y + 0.5f), minOf(w, h) * 0.32f, paint)
                }
            }
        }
        if (!GridPicker.show(activity, "Grid layout", 150f, options) { applyGrid(it) }) toast("Not available")
    }

    private fun applyGrid(name: String) {
        dismiss(false)
        if (!setGridDirect(name) && !setGridByProvider(name)) toast("Could not change grid")
    }

    /** InvariantDeviceProfile.INSTANCE.get(context) */
    private fun idp(): Any {
        val type = loadClass("com.android.launcher3.InvariantDeviceProfile")!!
        val holder = type.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)!!
        return holder.javaClass.methods.first { it.name == "get" && it.parameterTypes.size == 1 }
            .invoke(holder, activity.applicationContext)!!
    }

    private fun setGridDirect(name: String): Boolean = try {
        val idp = idp()
        idp.javaClass.getMethod("setCurrentGrid", String::class.java).invoke(idp, name)
        true
    } catch (t: Throwable) {
        GlassLog.i("home edit bar: setCurrentGrid failed ($t)")
        false
    }

    private fun setGridByProvider(name: String): Boolean = try {
        val values = android.content.ContentValues().apply { put("name", name) }
        val uri = Uri.parse("content://com.android.launcher3.grid_control/default_grid")
        activity.contentResolver.update(uri, values, null, null) > 0
    } catch (t: Throwable) {
        GlassLog.i("home edit bar: grid provider failed ($t)")
        false
    }

    // ---- icon shape: ThemeManager listens to PREF_ICON_SHAPE and redraws the icons itself

    private fun showShapePicker() {
        try {
            val idp = idp()
            val prefs = idp.javaClass.getMethod("getLauncherPrefs").invoke(idp)!!
            val item = loadClass("com.android.launcher3.graphics.ThemeManager")!!
                .getDeclaredField("PREF_ICON_SHAPE").apply { isAccessible = true }.get(null)!!
            fun method(name: String, count: Int) = prefs.javaClass.methods.first {
                it.name == name && it.parameterTypes.size == count && it.parameterTypes[0].isInstance(item)
            }
            val current = method("get", 1).invoke(prefs, item) as? String ?: ""
            val provider = loadClass("com.android.launcher3.shapes.ShapesProvider")!!
            val shapes = provider.getMethod("getIconShapes").invoke(provider.getField("INSTANCE").get(null)) as Array<*>
            val options = ArrayList<GridPicker.Option>()
            options += shapeOption("", "System", current == "", null)
            for (shape in shapes.filterNotNull()) {
                val key = shape.call("getKey") as String
                val title = try {
                    activity.getString(shape.call("getTitleId") as Int)
                } catch (_: Throwable) {
                    key.replace('_', ' ')
                }
                options += shapeOption(key, title, key == current, shape.call("getPathString") as? String)
            }
            GridPicker.show(activity, "Icon shape", 92f, options) { key ->
                dismiss(false)
                try {
                    method("put", 2).invoke(prefs, item, key)
                } catch (t: Throwable) {
                    GlassLog.i("home edit bar: icon shape change failed ($t)")
                    toast("Could not change icon shape")
                }
            }
        } catch (t: Throwable) {
            GlassLog.i("home edit bar: icon shapes failed ($t)")
            toast("Not available")
        }
    }

    /** Preview of one shape; the path data is drawn on a 100 x 100 field, a circle stands in when there is none. */
    private fun shapeOption(key: String, label: String, current: Boolean, data: String?): GridPicker.Option {
        val path = try {
            data?.let {
                Class.forName("android.util.PathParser").getMethod("createPathFromPathData", String::class.java)
                    .invoke(null, it) as? android.graphics.Path
            }
        } catch (_: Throwable) {
            null
        }
        return GridPicker.Option(key, label, current) { canvas, paint, width, height ->
            val size = minOf(width, height) * 0.62f
            canvas.translate((width - size) / 2f, (height - size) / 2f)
            canvas.scale(size / 100f, size / 100f)
            if (path != null) canvas.drawPath(path, paint) else canvas.drawCircle(50f, 50f, 50f, paint)
        }
    }

    private fun items(): List<Item> = listOf(
        Item(KIND_PAGES, "Pages"),
        Item(KIND_TRANSITION, "Transition"),
        Item(KIND_APPANIM, "App animation"),
        Item(KIND_UNLOCK, "Unlock style"),
        Item(KIND_WALLPAPER, launcherString("styles_wallpaper_button_text", "Wallpaper & style")),
        Item(KIND_WIDGETS, launcherString("widget_button_text", "Widgets")),
        Item(KIND_GRID, "Grid layout"),
        Item(KIND_SHAPE, "Icon shape"),
        Item(KIND_SETTINGS, launcherString("settings_button_text", "Home settings"))
    )

    private fun launcherString(name: String, fallback: String): String = try {
        val id = res.getIdentifier(name, "string", activity.packageName)
        if (id != 0) activity.getString(id) else fallback
    } catch (_: Throwable) {
        fallback
    }

    private fun buildCell(item: Item, circle: Int): View {
        val cell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = true
            clipChildren = false
        }
        val icon = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(Glyph(item.kind, (circle * 0.44f).toInt()))
            // translucent grey disc; the live glass is drawn underneath it by the engine
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (night) Color.argb(58, 255, 255, 255) else Color.argb(84, 52, 56, 66))
            }
        }
        cell.addView(icon, LinearLayout.LayoutParams(circle, circle))
        GlassEngine.attach(icon, PrefKeys.POPUP)

        val label = TextView(activity).apply {
            text = item.label
            setTextColor(Color.WHITE)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(dp(3f), 0f, dp(1f), Color.argb(120, 0, 0, 0))
        }
        cell.addView(
            label,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dpi(6f); marginStart = dpi(1f); marginEnd = dpi(1f) }
        )

        cell.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> press(icon, true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> press(icon, false)
            }
            false
        }
        cell.setOnClickListener { onItem(item.kind) }
        icons += icon
        return cell
    }

    /** Press feedback for the page cards' controls; never consumes the touch. */
    private fun springTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> press(v, true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> press(v, false)
        }
        return false
    }

    /** Springy press: the disc shrinks fast and pops back with a little overshoot. */
    private fun press(v: View, down: Boolean) {
        v.animate().cancel()
        if (down) {
            v.animate().scaleX(0.88f).scaleY(0.88f).setDuration(90).setInterpolator(DecelerateInterpolator()).start()
        } else {
            v.animate().scaleX(1f).scaleY(1f).setDuration(280).setInterpolator(OvershootInterpolator(2.4f)).start()
        }
    }

    // ------------------------------------------------------------------ animation

    private fun showTotalMs() = CELL_DELAY + STAGGER * (cells.size - 1).coerceAtLeast(0) + CELL_MS

    private fun playShow() {
        val total = showTotalMs()
        renderShow(0f)
        refreshBadges()
        handler.postDelayed(ticker, 450L)
        installEnforcer()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = total.toLong()
            interpolator = LinearInterpolator()
            addUpdateListener { renderShow(it.animatedFraction * total) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) {
                    driveScale = false
                    if (animator === a) animator = null
                }
                override fun onAnimationCancel(a: Animator) { driveScale = false }
            })
            start()
        }
    }

    private fun renderShow(ms: Float) {
        val hp = HOT_OUT.getInterpolation((ms / HOT_OUT_MS).coerceIn(0f, 1f))
        hotseat?.let {
            it.alpha = hotAlpha * (1f - hp)
            it.translationY = hotTy + hotSlide * hp
            // fully gone: make it INVISIBLE so its (invisible) icons can't take taps through the gaps of the bar
            it.visibility = if (hp >= 1f) View.INVISIBLE else hotVis
        }
        setRecede(RECEDE.getInterpolation((ms / RECEDE_MS).coerceIn(0f, 1f)))
        setBadgeP(BADGE_SPRING.getInterpolation(((ms - BADGE_DELAY) / BADGE_MS).coerceIn(0f, 1f)))
        cells.forEachIndexed { i, c ->
            val local = ((ms - CELL_DELAY - i * STAGGER) / CELL_MS).coerceIn(0f, 1f)
            val move = SPRING.getInterpolation(local)
            c.alpha = FADE.getInterpolation((local * 1.6f).coerceAtMost(1f))
            c.translationY = (1f - move) * dp(START_RISE)
            val s = START_SCALE + (1f - START_SCALE) * move
            c.scaleX = s
            c.scaleY = s
        }
    }

    /**
     * The launcher resets the dock and the workspace scale itself (after a drag, a state change...). While the bar is open
     * the edit-mode look is therefore re-applied before every frame: workspace stepped back, dock away.
     */
    private fun installEnforcer() {
        val vto = root?.viewTreeObserver ?: return
        val l = android.view.ViewTreeObserver.OnPreDrawListener {
            if (!closing) {
                workspace?.let { ws ->
                    if (!driveScale) {
                        val tx = wsScaleX * wsFactor()
                        val ty = wsScaleY * wsFactor()
                        if (abs(ws.scaleX - tx) > 0.002f || abs(ws.scaleY - ty) > 0.002f) {
                            ws.scaleX = tx
                            ws.scaleY = ty
                        }
                        val tty = wsTy - pagesLift * pagesP
                        if (abs(ws.translationY - tty) > 0.5f) ws.translationY = tty
                    }
                }
                if (!driveScale) applyPageHighlight(1f)
                if (pagesP > 0.01f || ghostLayer != null) Guard.run(TAG, Unit) { updateGhosts() }
                if (hideRemove) hideDropTargets()
                // the dock stays away while dragging too (unless the old behaviour is switched on)
                if (barShown && (!dragging || !dockOnDrag) && animator == null) {
                    hotseat?.let { h ->
                        if (h.visibility != View.INVISIBLE || h.alpha != 0f || h.translationY != hotTy + hotSlide) {
                            h.alpha = 0f
                            h.translationY = hotTy + hotSlide
                            h.visibility = View.INVISIBLE
                        }
                    }
                }
            }
            true
        }
        enforcer = l
        vto.addOnPreDrawListener(l)
    }

    private fun removeEnforcer() {
        val l = enforcer ?: return
        enforcer = null
        try {
            val vto = root?.viewTreeObserver
            if (vto != null && vto.isAlive) vto.removeOnPreDrawListener(l)
        } catch (_: Throwable) {
        }
    }

    /**
     * A drag starts. Edit mode stays exactly as it is: buttons, badges, stepped-back screen, page highlight, and the dock
     * stays away (the enforcer keeps it so, the launcher tries to bring it back for the drag). Only with
     * `home_edit_dock_on_drag` = 1 the old behaviour is used: buttons give way, dock comes back to drop on.
     */
    private fun enterDrag() {
        if (closing || dragging) return
        dragging = true
        handler.removeCallbacks(returnBar)
        if (pagesMode) hidePages()
        if (dockOnDrag) animateBar(false)
    }

    /** The stock drop-target bar ("Remove" / "Uninstall" pills): invisible and not a drop target while the bar is open. */
    private fun hideDropTargets() {
        val bar = dropBar ?: return
        if (bar.alpha != 0f) bar.alpha = 0f
        if (bar.visibility != View.INVISIBLE) bar.visibility = View.INVISIBLE
        if (bar is ViewGroup) {
            for (i in 0 until bar.childCount) {
                val c = bar.getChildAt(i)
                // ButtonDropTarget.isDropEnabled() == mActive: an invisible pill must not delete what is dropped on it
                val f = c.javaClass.findField("mActive") ?: continue
                try {
                    if (f.type == java.lang.Boolean.TYPE && f.getBoolean(c)) f.setBoolean(c, false)
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ page highlight

    /** Finds how the stock launcher highlights the pages (drag / spring-loaded look). Done once, on the first page. */
    private fun probeHighlight(cl: View) {
        hiProbed = true
        val types = generateSequence<Class<*>>(cl.javaClass) { it.superclass }.toList()
        for ((suffix, fieldName) in arrayOf("SpringLoadedProgress" to "mSpringLoadedProgress", "BackgroundAlpha" to "mBackgroundAlpha")) {
            val m = types.flatMap { it.declaredMethods.asList() }.firstOrNull {
                it.name == "set$suffix" && it.parameterTypes.size == 1 && it.parameterTypes[0] == java.lang.Float.TYPE
            } ?: continue
            m.isAccessible = true
            hiSet = m
            hiField = cl.javaClass.findField(fieldName)?.takeIf { it.type == java.lang.Float.TYPE }
            break
        }
        GlassLog.i("home edit bar: page highlight via ${hiSet?.name ?: "own outline"} (state field ${hiField?.name})")
    }

    /** [p] 0..1: how strongly the rounded page outline shows on every workspace page. */
    private fun applyPageHighlight(p: Float) {
        if (!pageHighlight) return
        val type = cellClass ?: return
        val ws = workspace as? ViewGroup ?: return
        val now = android.os.SystemClock.uptimeMillis()
        val due = p != hiLast || now - hiLastAt >= 120L
        for (i in 0 until ws.childCount) {
            val cl = ws.getChildAt(i)
            if (!type.isInstance(cl)) continue
            if (!hiProbed) probeHighlight(cl)
            val m = hiSet
            if (m != null) {
                val cur = hiField?.let { try { it.getFloat(cl) } catch (_: Throwable) { null } }
                // the launcher resets it after a drag / state change: compare, so a steady value costs nothing
                if (cur != null) { if (abs(cur - p) < 0.004f) continue } else if (!due) continue
                try {
                    m.invoke(cl, p)
                } catch (t: Throwable) {
                    GlassLog.d("home edit bar: page highlight failed: $t")
                    hiSet = null
                }
            } else {
                val o = outlines.getOrPut(cl) { PageOutline(cl).also { cl.overlay.add(it) } }
                o.level = p
            }
        }
        if (due) { hiLast = p; hiLastAt = now }
    }

    private fun removePageHighlight() {
        if (hiSet != null) applyPageHighlight(0f)
        outlines.forEach { (v, d) -> try { v.overlay.remove(d) } catch (_: Throwable) { } }
        outlines.clear()
    }

    /** Fallback when the launcher has no page highlight to drive: soft rounded outline in the overlay of each page. */
    private inner class PageOutline(private val host: View) : Drawable() {
        var level = 0f
            set(v) {
                if (field != v) {
                    field = v
                    setBounds(0, 0, host.width, host.height) // an overlay only invalidates inside the drawable's bounds
                    invalidateSelf()
                }
            }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.6f); color = Color.WHITE }
        private val box = RectF()

        override fun draw(canvas: Canvas) {
            if (level <= 0.01f) return
            fill.alpha = (level * 22f).toInt()
            line.alpha = (level * 120f).toInt()
            val inset = dp(2f)
            box.set(inset, inset, host.width - inset, host.height - inset)
            canvas.drawRoundRect(box, dp(24f), dp(24f), fill)
            canvas.drawRoundRect(box, dp(24f), dp(24f), line)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** Buttons + dock only: [show] true = dock away, buttons in (like the entrance); false = buttons away, dock back. */
    private fun animateBar(show: Boolean) {
        if (closing || cells.isEmpty()) return
        if (show == barShown && animator == null) return
        barShown = show
        animator?.cancel()
        val n = cells.size
        val sA = FloatArray(n) { cells[it].alpha }
        val sT = FloatArray(n) { cells[it].translationY }
        val sS = FloatArray(n) { cells[it].scaleX }
        val hA = hotseat?.alpha ?: 0f
        val hT = hotseat?.translationY ?: 0f
        cells.forEach { it.visibility = View.VISIBLE }
        hotseat?.visibility = hotVis
        val total = if (show) 440f else 300f
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = total.toLong()
        anim.interpolator = LinearInterpolator()
        anim.addUpdateListener {
            val ms = it.animatedFraction * total
            cells.forEachIndexed { i, c ->
                if (show) {
                    val local = ((ms - 70f - i * 40f) / 300f).coerceIn(0f, 1f)
                    val move = SPRING.getInterpolation(local)
                    c.alpha = sA[i] + (1f - sA[i]) * FADE.getInterpolation((local * 1.6f).coerceAtMost(1f))
                    c.translationY = sT[i] * (1f - move)
                    val s = sS[i] + (1f - sS[i]) * move
                    c.scaleX = s
                    c.scaleY = s
                } else {
                    val local = ((ms - (n - 1 - i) * 22f) / 200f).coerceIn(0f, 1f)
                    val p = LEAVE.getInterpolation(local)
                    c.alpha = sA[i] * (1f - p)
                    c.translationY = sT[i] + (dp(LEAVE_SINK) - sT[i]) * p
                    val s = sS[i] + (LEAVE_SCALE - sS[i]) * p
                    c.scaleX = s
                    c.scaleY = s
                }
            }
            hotseat?.let { h ->
                if (show) {
                    val hp = HOT_OUT.getInterpolation((ms / HOT_OUT_MS).coerceIn(0f, 1f))
                    h.alpha = hA * (1f - hp)
                    h.translationY = hT + (hotTy + hotSlide - hT) * hp
                } else {
                    val local = ((ms - 40f) / 260f).coerceIn(0f, 1f)
                    h.alpha = hA + (hotAlpha - hA) * FADE.getInterpolation((local * 1.5f).coerceAtMost(1f))
                    h.translationY = hT + (hotTy - hT) * HOT_BOUNCE.getInterpolation(local)
                }
            }
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(a: Animator) { cancelled = true }
            override fun onAnimationEnd(a: Animator) {
                if (cancelled) return
                if (animator === a) animator = null
                if (show) hotseat?.visibility = View.INVISIBLE else cells.forEach { it.visibility = View.INVISIBLE }
            }
        })
        animator = anim
        anim.start()
    }

    /** [p] 0 = home screen as it was, 1 = stepped back (workspace [RECEDE_SCALE], dim [RECEDE_DIM]). */
    private fun setRecede(p: Float) {
        recedeP = p
        applyWorkspace()
        dim = (RECEDE_DIM * 255f * p).toInt().coerceIn(0, 255)
        root?.setBackgroundColor(Color.argb(dim, 0, 0, 0))
        applyPageHighlight(p.coerceIn(0f, 1f))
    }

    /** Scale of the stepped-back workspace at full edit mode: a bit more while the page cards are open. */
    private fun wsFactor() = RECEDE_SCALE + (pagesScale - RECEDE_SCALE) * pagesP

    private fun applyWorkspace() {
        val ws = workspace ?: return
        val p = recedeP
        val f = wsFactor()
        ws.scaleX = wsScaleX + (wsScaleX * f - wsScaleX) * p
        ws.scaleY = wsScaleY + (wsScaleY * f - wsScaleY) * p
        ws.translationY = wsTy - pagesLift * pagesP * p
    }

    /** Closes the bar. [animated] false = instant (used when the activity pauses). */
    fun dismiss(animated: Boolean) {
        GridPicker.dismiss()
        if (closing) {
            if (!animated) finish()
            return
        }
        closing = true
        refreshBackGesture()
        handler.removeCallbacks(longPress)
        handler.removeCallbacks(returnBar)
        handler.removeCallbacks(pagesTicker)
        pagesAnim?.cancel()
        pagesAnim = null
        pagesMode = false
        cancelReorder()
        removeGhosts()
        panel?.animate()?.alpha(0f)?.translationY(dp(30f))?.setDuration(200)?.start()
        animator?.cancel()
        animator = null
        cells.forEach { it.visibility = View.VISIBLE }
        if (!animated || cells.isEmpty()) {
            finish()
            return
        }

        val n = cells.size
        val sA = FloatArray(n) { cells[it].alpha }
        val sT = FloatArray(n) { cells[it].translationY }
        val sS = FloatArray(n) { cells[it].scaleX }
        val hA = hotseat?.alpha ?: 0f
        val hT = hotseat?.translationY ?: 0f
        val bp0 = badgeP
        val rStart = recedeP
        val pg0 = pagesP
        hotseat?.visibility = hotVis // it must be drawable again before it fades back in

        val total = maxOf(LEAVE_MS + LEAVE_STAGGER * (n - 1), HOT_BACK_DELAY + HOT_BACK_MS, RECEDE_BACK_MS)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = total.toLong()
            interpolator = LinearInterpolator()
            addUpdateListener {
                val ms = it.animatedFraction * total
                setBadgeP(bp0 * (1f - LEAVE.getInterpolation((ms / BADGE_OUT_MS).coerceIn(0f, 1f))))
                val back = RECEDE_BACK.getInterpolation((ms / RECEDE_BACK_MS).coerceIn(0f, 1f))
                pagesP = pg0 * (1f - back)
                setRecede(rStart * (1f - back))
                cells.forEachIndexed { i, c ->
                    // the last button leaves first, so it reads as the reverse of the entrance
                    val local = ((ms - (n - 1 - i) * LEAVE_STAGGER) / LEAVE_MS).coerceIn(0f, 1f)
                    val p = LEAVE.getInterpolation(local)
                    c.alpha = sA[i] * (1f - p)
                    c.translationY = sT[i] + (dp(LEAVE_SINK) - sT[i]) * p
                    val s = sS[i] + (LEAVE_SCALE - sS[i]) * p
                    c.scaleX = s
                    c.scaleY = s
                }
                hotseat?.let { h ->
                    val local = ((ms - HOT_BACK_DELAY) / HOT_BACK_MS).coerceIn(0f, 1f)
                    h.alpha = hA + (hotAlpha - hA) * FADE.getInterpolation((local * 1.5f).coerceAtMost(1f))
                    h.translationY = hT + (hotTy - hT) * HOT_BOUNCE.getInterpolation(local)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(a: Animator) { cancelled = true }
                override fun onAnimationEnd(a: Animator) { if (!cancelled) finish() }
            })
            start()
        }
    }

    /** Removes everything and puts the dock back exactly as it was. Safe to call more than once. */
    private fun finish() {
        if (finished) return
        finished = true
        closing = true
        removing = false
        pagesP = 0f
        refreshBackGesture()
        handler.removeCallbacks(longPress)
        animator?.cancel()
        animator = null
        hotseat?.let {
            it.alpha = hotAlpha
            it.translationY = hotTy
            it.visibility = hotVis
        }
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(returnBar)
        handler.removeCallbacks(pagesTicker)
        cancelReorder()
        stopShake()
        removeGhosts()
        pagesAnim?.cancel()
        pagesAnim = null
        panel = null
        panelRow = null
        cards.clear()
        removeEnforcer()
        dropBar?.let {
            it.alpha = dropAlpha
            it.visibility = dropVis
        }
        dropBar = null
        removePageHighlight()
        EditConfirmDialog.dismissCurrent(false)
        TransitionPicker.dismissCurrent(false)
        AppAnimPicker.dismissCurrent(false)
        UnlockStylePicker.dismissCurrent(false)
        WorkspaceFx.paused = false
        IconWiggle.stop()
        badges.forEach { (v, d) -> try { v.overlay.remove(d) } catch (_: Throwable) { } }
        badges.clear()
        badgeDown = null
        workspace?.let {
            it.scaleX = wsScaleX
            it.scaleY = wsScaleY
            it.translationY = wsTy
        }
        workspace = null
        removeWindowHooks()
        root?.let { (it.parent as? ViewGroup)?.removeView(it) }
        root = null
        row = null
        cells.clear()
        icons.clear()
        if (current === this) current = null
    }

    // ------------------------------------------------------------------ actions

    private fun onItem(kind: Int) {
        if (closing) return
        try {
            activity.window.decorView.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        } catch (_: Throwable) {
        }
        when (kind) {
            KIND_PAGES -> { showPages(); return }
            KIND_GRID -> { showGridPicker(); return }
            KIND_SHAPE -> { showShapePicker(); return }
            KIND_TRANSITION -> {
                if (!TransitionPicker.show(activity)) Toast.makeText(activity, "Not available", Toast.LENGTH_SHORT).show()
                return
            }
            KIND_APPANIM -> {
                if (!AppAnimPicker.show(activity)) Toast.makeText(activity, "Not available", Toast.LENGTH_SHORT).show()
                return
            }
            KIND_UNLOCK -> {
                if (!UnlockStylePicker.show(activity)) Toast.makeText(activity, "Not available", Toast.LENGTH_SHORT).show()
                return
            }
        }
        val ok = when (kind) {
            KIND_WALLPAPER -> openWallpaper()
            KIND_WIDGETS -> openWidgets()
            else -> openHomeSettings()
        }
        if (!ok) Toast.makeText(activity, "Not available", Toast.LENGTH_SHORT).show()
        dismiss(true)
    }

    private fun openWallpaper(): Boolean {
        // Thunder Styles (system app, no app-drawer icon): wallpapers + every other style; the stock picker is the fallback
        val styles = Intent()
            .setClassName(STYLES_PACKAGE, "$STYLES_PACKAGE.HomeActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (start(styles)) {
            GlassLog.i("home edit bar: wallpaper & style opened in $STYLES_PACKAGE")
            return true
        }
        val pkg = launcherString("wallpaper_picker_package", "")
        fun intent(withPackage: Boolean) = Intent(Intent.ACTION_SET_WALLPAPER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("com.android.wallpaper.LAUNCH_SOURCE", "app_launched_launcher")
            .also { if (withPackage && pkg.isNotEmpty()) it.setPackage(pkg) }
        return start(intent(true)) || start(intent(false))
    }

    private fun openHomeSettings(): Boolean = start(
        Intent(Intent.ACTION_APPLICATION_PREFERENCES)
            .setPackage(activity.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )

    private fun start(intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (t: Throwable) {
        GlassLog.d("home edit bar: cannot start $intent: $t")
        false
    }

    /**
     * Widgets picker. The sheet class is not linked (the engine lives in framework.jar), so it is found by name, then by
     * scanning the launcher's dex for `...widget...Sheet` classes, and as last resort through the stock long-press options.
     * Every step is logged with the tag ThunderGlass ("home edit bar: ...") to see what this build really has.
     */
    private fun openWidgets(): Boolean {
        // the Thunder Smart Page app's picker (Thunder widgets + Android widgets) over home; the stock sheet is the fallback
        try {
            if (SmartPage.openPickerFromHome(activity)) {
                GlassLog.i("home edit bar: widgets opened through the smart page picker")
                return true
            }
        } catch (t: Throwable) {
            GlassLog.i("home edit bar: smart page picker failed: $t")
        }
        val names = LinkedHashSet<String>()
        names.addAll(WIDGET_SHEETS)
        names.addAll(scanWidgetSheets())
        GlassLog.i("home edit bar: widget sheet candidates $names")
        for (name in names) {
            val type = try {
                Class.forName(name, true, activity.classLoader)
            } catch (_: Throwable) {
                null
            } ?: continue
            if (invokeShow(null, type)) {
                GlassLog.i("home edit bar: widgets opened through $name")
                return true
            }
            val companion = try {
                type.findField("Companion")?.get(null)
            } catch (_: Throwable) {
                null
            }
            if (companion != null && invokeShow(companion, companion.javaClass)) {
                GlassLog.i("home edit bar: widgets opened through $name.Companion")
                return true
            }
        }
        return openWidgetsFromStockOptions()
    }

    private fun scanWidgetSheets(): List<String> = try {
        val out = ArrayList<String>()
        @Suppress("DEPRECATION")
        val dex = dalvik.system.DexFile(activity.packageCodePath)
        val e = dex.entries()
        while (e.hasMoreElements()) {
            val n = e.nextElement()
            if (n.startsWith("com.android.launcher3.") && n.contains("widget", true) && n.contains("Sheet") && !n.contains('$')) out += n
        }
        dex.close()
        out.sortedBy { if (it.endsWith(".WidgetsFullSheet")) 0 else 1 }
    } catch (t: Throwable) {
        GlassLog.d("home edit bar: dex scan failed: $t")
        emptyList()
    }

    private fun invokeShow(target: Any?, type: Class<*>): Boolean {
        for (m in type.declaredMethods) {
            if (m.name != "show") continue
            val pt = m.parameterTypes
            if (target == null && !java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
            if (pt.isEmpty() || pt.size > 2 || !pt[0].isInstance(activity)) continue
            if (pt.size == 2 && pt[1] != java.lang.Boolean.TYPE) continue
            try {
                m.isAccessible = true
                val r = if (pt.size == 2) m.invoke(target, activity, true) else m.invoke(target, activity)
                if (r != null || m.returnType == Void.TYPE) return true
            } catch (t: Throwable) {
                GlassLog.i("home edit bar: ${type.name}.show failed: ${t.cause ?: t}")
            }
        }
        return false
    }

    /** Last resort: find the stock "Widgets" option and run its own click handler. */
    private fun openWidgetsFromStockOptions(): Boolean {
        try {
            val type = Class.forName("com.android.launcher3.popup.WorkspaceLongPressOptions", true, activity.classLoader)
            val list = type.callStatic("getAll", activity) as? List<*> ?: return false
            val label = launcherString("widget_button_text", "Widgets")
            val anchor = row ?: activity.window.decorView
            for (item in list) {
                if (item == null) continue
                val fields = generateSequence<Class<*>>(item.javaClass) { it.superclass }
                    .flatMap { it.declaredFields.asSequence() }
                    .onEach { it.isAccessible = true }
                    .toList()
                GlassLog.i("home edit bar: stock option ${item.javaClass.name} " + fields.joinToString { it.name + ":" + it.type.simpleName })
                val values = fields.mapNotNull { f -> try { f.get(item) } catch (_: Throwable) { null } }
                val matches = values.any { v ->
                    (v is CharSequence && v.toString() == label) ||
                        (v is Int && try { activity.getString(v) == label } catch (_: Throwable) { false })
                }
                if (!matches) continue
                for (v in values) {
                    when {
                        v is View.OnClickListener -> { v.onClick(anchor); return true }
                        v is View.OnLongClickListener -> { v.onLongClick(anchor); return true }
                        v is Runnable -> { v.run(); return true }
                        v.javaClass.name.startsWith("kotlin.jvm.functions.Function") || v.javaClass.interfaces.any { it.name.startsWith("kotlin.jvm.functions.Function") } -> {
                            val n = v.javaClass.methods.firstOrNull { it.name == "invoke" && it.parameterTypes.size <= 1 } ?: continue
                            if (n.parameterTypes.isEmpty()) n.invoke(v) else n.invoke(v, anchor)
                            return true
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            GlassLog.i("home edit bar: stock widgets option failed: ${t.cause ?: t}")
        }
        return false
    }

    // ------------------------------------------------------------------ closing triggers

    private fun installWindowHooks() {
        val window = activity.window ?: return
        // taps / swipes / Back: seen on the way to the launcher, never consumed (pages still swipe, icons still open)
        previousCallback = window.callback
        previousCallback?.let {
            val w = Watcher(it)
            watcher = w
            window.callback = w
        }
        try {
            val cb = OnBackInvokedCallback { onBack() }
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
            backCallback = cb
        } catch (t: Throwable) {
            GlassLog.d("home edit bar: back callback failed: $t")
        }
        val lc = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, s: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) { if (a === activity) external = false }
            override fun onActivityPaused(a: Activity) { if (a === activity && !external) dismiss(false) }
            override fun onActivityStopped(a: Activity) { if (a === activity && !external) dismiss(false) }
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
            override fun onActivityDestroyed(a: Activity) { if (a === activity) dismiss(false) }
        }
        lifecycle = lc
        activity.registerActivityLifecycleCallbacks(lc)
    }

    private fun removeWindowHooks() {
        try {
            val window = activity.window
            if (window != null && window.callback === watcher && previousCallback != null) window.callback = previousCallback
        } catch (_: Throwable) {
        }
        watcher = null
        previousCallback = null
        backCallback?.let {
            try {
                activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            } catch (_: Throwable) {
            }
        }
        backCallback = null
        lifecycle?.let {
            try {
                activity.unregisterActivityLifecycleCallbacks(it)
            } catch (_: Throwable) {
            }
        }
        lifecycle = null
    }

    private inner class Watcher(private val base: Window.Callback) : Window.Callback by base {

        override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
            if (event != null && !EditConfirmDialog.isShowing() && !TransitionPicker.isShowing() && !AppAnimPicker.isShowing() && !UnlockStylePicker.isShowing() && !GridPicker.isShowing()) {
                if (Guard.run(TAG, false) { handleBadgeTouch(event) }) return true
                Guard.run(TAG, Unit) { track(event) }
            }
            return base.dispatchTouchEvent(event)
        }

        override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
            if (event != null && !closing && event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) {
                    if (GridPicker.isShowing()) GridPicker.dismiss()
                    else if (TransitionPicker.isShowing()) TransitionPicker.dismissCurrent(true)
                    else if (AppAnimPicker.isShowing()) AppAnimPicker.dismissCurrent(true)
                    else if (UnlockStylePicker.isShowing()) UnlockStylePicker.dismissCurrent(true)
                    else if (EditConfirmDialog.isShowing()) EditConfirmDialog.dismissCurrent(true) else onBack()
                }
                return true
            }
            return base.dispatchKeyEvent(event)
        }
    }

    /** A page card (buttons, preview, name) is under this point. */
    private fun overCard(rawX: Float, rawY: Float): Boolean {
        val h = panelRow ?: return false
        val loc = IntArray(2)
        for (i in 0 until h.childCount) {
            val c = h.getChildAt(i)
            c.getLocationOnScreen(loc)
            if (rawX >= loc[0] && rawX <= loc[0] + c.width && rawY >= loc[1] && rawY <= loc[1] + c.height) return true
        }
        return false
    }

    private fun insideBar(rawX: Float, rawY: Float): Boolean {
        if (!barShown) return false
        val r: View = (if (pagesMode) panel else row) ?: return false
        val loc = IntArray(2)
        r.getLocationOnScreen(loc)
        val pad = dp(6f)
        return rawX >= loc[0] - pad && rawX <= loc[0] + r.width + pad &&
            rawY >= loc[1] - pad && rawY <= loc[1] + r.height + pad
    }

    /**
     * tap on the free home screen -> close; vertical swipe (all apps / shade) -> close; long-press (a drag starts) -> stay
     * open, the edit mode just continues; horizontal swipe (changing page) -> stay open.
     */
    private fun track(e: MotionEvent) {
        if (closing) return
        if (dragging && (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL)) {
            dragging = false
            handler.removeCallbacks(returnBar)
            handler.postDelayed(returnBar, 260L)
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handler.removeCallbacks(longPress)
                val inBar = insideBar(e.rawX, e.rawY)
                panelSwipe = inBar && pagesMode
                // page cards open: the empty space between / around the cards counts as free space (tap = close the cards)
                tracking = !inBar || (pagesMode && !overCard(e.rawX, e.rawY))
                downX = e.rawX
                downY = e.rawY
                if (tracking) {
                    reShown = false
                    // a little after the launcher's own long-press, which would just call show() again on empty space
                    if (!inBar) handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong() + 150L)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.rawX - downX
                val dy = e.rawY - downY
                // swipe down on the page cards (like the OEM sheet) closes just the cards
                if (panelSwipe && pagesMode && !reordering && dy > slop * 2f && dy > abs(dx) * 1.6f) {
                    panelSwipe = false
                    tracking = false
                    handler.removeCallbacks(longPress)
                    hidePages()
                } else if (tracking && hypot(dx, dy) > slop) {
                    handler.removeCallbacks(longPress)
                    tracking = false
                    if (abs(dy) > abs(dx)) {
                        if (pagesMode && dy > 0f) hidePages() else dismiss(true)
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPress)
                panelSwipe = false
                if (tracking) {
                    tracking = false
                    if (!reShown) onOutsideTap()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                handler.removeCallbacks(longPress)
                panelSwipe = false
                tracking = false
            }
        }
    }

    // ------------------------------------------------------------------ pages panel

    // "Pages" turns the button row into a strip of page cards (thumbnail, default / remove buttons, "Add page"); Back returns.
    private var panel: HorizontalScrollView? = null
    private var panelRow: LinearLayout? = null
    private var pagesMode = false
    private var pagesAnim: ValueAnimator? = null
    private var barBottom = 0
    private var topInset = 0
    private var screenWpx = 0
    private var selected = -1

    private class Card(
        val index: Int, val thumb: PageThumb, val label: TextView, val root: View, val top: View,
        val home: ImageView, val close: ImageView, var isDef: Boolean
    )

    private val cards = ArrayList<Card>()
    private val pagesTicker = object : Runnable {
        override fun run() {
            if (!pagesMode || closing) return
            Guard.run(TAG, Unit) { syncSelection() }
            handler.postDelayed(this, 220L)
        }
    }

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()

    /**
     * The launcher turns the system Back gesture off on the plain home screen (shouldDisableBackGesture, a gesture exclusion
     * on both edges) because it has nothing to go back from. The edit bar is not one of its views, so ask it to re-evaluate
     * (the smali hook answers "allowed" while the bar is open).
     */
    private fun refreshBackGesture() {
        try {
            activity.call("updateDisallowBack")
        } catch (_: Throwable) {
        }
    }

    private fun onBack() {
        if (pagesMode) hidePages() else dismiss(true)
    }

    private fun onOutsideTap() {
        if (pagesMode) hidePages() else dismiss(true)
    }

    private fun pageIndex(): Int =
        (workspace.call("getNextPage") as? Int) ?: (workspace.call("getCurrentPage") as? Int) ?: 0

    private fun pageViews(): List<View> {
        val ws = workspace as? ViewGroup ?: return emptyList()
        val type = cellClass ?: return emptyList()
        return (0 until ws.childCount).map { ws.getChildAt(it) }.filter { type.isInstance(it) }
    }

    /** Every icon / folder / widget on a page (anything whose tag is an ItemInfo). */
    private fun pageItems(page: View): List<View> {
        val container = page.call("getShortcutsAndWidgets") as? ViewGroup ?: return emptyList()
        return (0 until container.childCount).map { container.getChildAt(it) }
            .filter { it.tag != null && it.tag.field("itemType") is Int }
    }

    private fun screenIdOf(index: Int): Int = (workspace.call("getScreenIdForPageIndex", index) as? Int) ?: -1

    /** Index of the default page: the saved one, else the first. */
    private fun defaultIndex(count: Int): Int {
        val saved = defaultScreenId(activity)
        for (i in 0 until count) if (screenIdOf(i) == saved) return i
        return 0
    }

    private fun disc(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    /** Round glass button on the page cards: soft translucent fill + hairline ring; blue (with a lighter ring) when on. */
    private fun glassDisc(on: Boolean) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        if (on) {
            setColor(BLUE)
            setStroke(dpi(1.5f), Color.argb(120, 170, 205, 255))
        } else {
            setColor(if (night) Color.argb(58, 255, 255, 255) else Color.argb(96, 40, 44, 56))
            setStroke(dpi(1f), Color.argb(70, 255, 255, 255))
        }
    }

    private fun greyDisc() = disc(if (night) Color.argb(70, 255, 255, 255) else Color.argb(96, 52, 56, 66))

    private fun showPages() {
        if (closing || pagesMode || busy) return
        val rootView = root ?: return
        if (pageViews().isEmpty()) {
            toast("Not available")
            return
        }
        pagesMode = true
        pagesLift = dp(PAGES_LIFT)
        val scroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            // the strip scrolls sideways: whatever is scrolled out must be CUT at the sheet's edge, not drawn outside it
            clipChildren = true
            clipToPadding = false
            alpha = 0f
            // floating rounded glass sheet behind the cards (live glass is attached below)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(32f)
                setColor(if (night) Color.argb(44, 255, 255, 255) else Color.argb(66, 36, 40, 52))
                setStroke(dpi(1f), Color.argb(56, 255, 255, 255))
            }
            setPadding(0, dpi(16f), 0, dpi(14f))
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        scrollAnim?.cancel()
                        stripFinger = true
                        handler.removeCallbacks(stripSnap)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        stripFinger = false
                        handler.removeCallbacks(stripSnap)
                        handler.postDelayed(stripSnap, 120L)
                    }
                }
                false
            }
            // fling / drag: once the strip stops, it settles on a card (step by step, like a ladder)
            setOnScrollChangeListener { _, _, _, _, _ ->
                updateCoverflow()
                if (pagesMode && !reordering && !stripFinger) {
                    handler.removeCallbacks(stripSnap)
                    handler.postDelayed(stripSnap, 110L)
                }
            }
            // The cards must never be drawn outside the glass sheet. clipChildren only clips a child to ITS OWN bounds,
            // so the sheet itself is clipped to its bounds here (clipBounds works on the view and everything inside it).
            addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
                v.clipBounds = android.graphics.Rect(0, 0, r - l, b - t)
            }
        }
        val holder = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            setPadding(dpi(8f), 0, dpi(8f), 0)
        }
        scroll.addView(holder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        rootView.addView(
            scroll,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
                .apply { bottomMargin = barBottom; marginStart = dpi(10f); marginEnd = dpi(10f) }
        )
        GlassEngine.attach(scroll, PrefKeys.POPUP)
        // as soon as the cards are laid out: shrink the home screen so its bottom edge sits PAGES_GAP above them
        var fittedH = 0
        scroll.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (scroll.height <= 0) return
                try {
                    scroll.viewTreeObserver.removeOnGlobalLayoutListener(this)
                } catch (_: Throwable) {
                }
                // normally already right (measured below, before the animation); only fix a real difference
                if (abs(scroll.height - fittedH) > dpi(3f)) Guard.run(TAG, Unit) { fitWorkspaceAboveCards(scroll.height) }
            }
        })
        panel = scroll
        panelRow = holder
        fillPanel()
        // measure the sheet NOW and size the home-screen card for it before the first animation frame: the card then
        // moves straight to its final size instead of jumping when the layout arrives half way through the animation
        val sheetW = rootView.width - dpi(20f)
        if (sheetW > 0) {
            Guard.run(TAG, Unit) {
                scroll.measure(
                    View.MeasureSpec.makeMeasureSpec(sheetW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                fittedH = scroll.measuredHeight
                if (fittedH > 0) fitWorkspaceAboveCards(fittedH)
            }
        }
        animatePages(true) { }
        handler.removeCallbacks(pagesTicker)
        handler.postDelayed(pagesTicker, 220L)
    }

    /**
     * Home screen as one card centred in the free space between the status bar and the page cards (OEM style): the card is
     * sized to fit that space (at most [PAGES_MAX]) and moved so equal room is left above and below it.
     */
    private fun fitWorkspaceAboveCards(sheetH: Int) {
        val ws = workspace ?: return
        val r = root ?: return
        val parent = ws.parent as? View ?: return
        if (ws.height <= 0 || r.height <= 0) return
        val pl = IntArray(2)
        parent.getLocationOnScreen(pl)
        val rl = IntArray(2)
        r.getLocationOnScreen(rl)
        val pages = pageViews()
        val page = pages.getOrNull(pageIndex()) ?: pages.firstOrNull()
        val hasPage = page != null && page.height > 0
        val pt = if (hasPage) page!!.top.toFloat() else 0f
        val pb = if (hasPage) page!!.bottom.toFloat() else ws.height.toFloat()
        val areaTop = rl[1] + topInset + dp(PAGES_TOP)
        val areaBottom = rl[1] + r.height - barBottom - sheetH - dp(PAGES_GAP)
        val total = ((areaBottom - areaTop) / (pb - pt).coerceAtLeast(1f)).coerceIn(0.55f, PAGES_MAX)
        // screen y of a point at local y: base + wsTy - lift + pivotY + (y - pivotY) * total
        val base = pl[1] + ws.top + wsTy
        val c = (pt + pb) / 2f
        pagesScale = total / wsScaleY
        pagesLift = base + ws.pivotY + (c - ws.pivotY) * total - (areaTop + areaBottom) / 2f
        applyWorkspace()
    }

    private fun hidePages() {
        if (!pagesMode) return
        pagesMode = false
        cancelReorder()
        handler.removeCallbacks(pagesTicker)
        animatePages(false) {
            panel?.let { (it.parent as? ViewGroup)?.removeView(it) }
            panel = null
            panelRow = null
            cards.clear()
            removeGhosts()
        }
    }

    /**
     * Buttons <-> page cards in one motion on the iOS sheet curve: the home screen steps back and the glass sheet rises
     * together, the cards follow one after the other. Closing is the same curve in reverse, a little quicker.
     */
    private fun animatePages(toPages: Boolean, end: () -> Unit) {
        pagesAnim?.cancel()
        val r = row ?: return
        val p = panel ?: return
        val holder = panelRow
        val r0 = r.alpha
        val rTy = r.translationY
        val p0 = p.alpha
        val pTy = if (toPages) dp(64f) else p.translationY
        val pg0 = pagesP
        r.visibility = View.VISIBLE
        p.visibility = View.VISIBLE
        val total = if (toPages) 640f else 400f
        val main = if (toPages) 520f else 380f
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = total.toLong()
        a.interpolator = LinearInterpolator()
        a.addUpdateListener {
            val ms = it.animatedFraction * total
            val t = (ms / main).coerceIn(0f, 1f)
            val e = IOS.getInterpolation(t)
            pagesP = if (toPages) pg0 + (1f - pg0) * e else pg0 * (1f - e)
            applyWorkspace()
            if (toPages) {
                r.alpha = r0 * (1f - (t * 2.6f).coerceAtMost(1f))
                r.translationY = rTy + (dp(18f) - rTy) * e
                p.alpha = p0 + (1f - p0) * (t * 3.2f).coerceIn(0f, 1f)
                p.translationY = pTy * (1f - e)
                if (holder != null) for (i in 0 until holder.childCount) {
                    val local = ((ms - 70f - i * 34f) / 420f).coerceIn(0f, 1f)
                    val le = IOS.getInterpolation(local)
                    val c = holder.getChildAt(i)
                    c.alpha = le
                    c.translationY = (1f - le) * dp(30f)
                }
            } else {
                p.alpha = p0 * (1f - (t * 2.2f).coerceAtMost(1f))
                p.translationY = pTy + (dp(44f) - pTy) * e
                r.alpha = r0 + (1f - r0) * ((t - 0.2f) * 1.7f).coerceIn(0f, 1f)
                r.translationY = rTy * (1f - e)
            }
        }
        a.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) { cancelled = true }
            override fun onAnimationEnd(animation: Animator) {
                if (cancelled) return
                if (pagesAnim === animation) pagesAnim = null
                if (toPages) {
                    r.visibility = View.INVISIBLE // its buttons must not take taps under the cards
                    r.alpha = 0f
                    p.alpha = 1f
                    p.translationY = 0f
                    if (holder != null) for (i in 0 until holder.childCount) holder.getChildAt(i).let { c -> c.alpha = 1f; c.translationY = 0f }
                } else {
                    r.alpha = 1f
                    r.translationY = 0f
                }
                end()
            }
        })
        if (toPages) {
            p.translationY = pTy
            p.alpha = 0f
            if (holder != null) for (i in 0 until holder.childCount) holder.getChildAt(i).let { c -> c.alpha = 0f; c.translationY = dp(30f) }
        }
        pagesAnim = a
        a.start()
    }

    private fun fillPanel(smooth: Boolean = false) {
        val holder = panelRow ?: return
        holder.removeAllViews()
        cards.clear()
        val pages = pageViews()
        val def = defaultIndex(pages.size)
        val thumbW = (screenWpx * 0.25f).toInt()
        val first = pages.firstOrNull()
        val aspect = if (first != null && first.width > 0) (first.height.toFloat() / first.width).coerceIn(1.2f, 1.9f) else 1.55f
        val thumbH = minOf((thumbW * aspect).toInt(), ((root?.height ?: 0) * 0.2f).toInt().coerceAtLeast(dpi(150f)))
        pages.forEachIndexed { i, page ->
            holder.addView(pageCard(i, page, i == def, thumbW, thumbH), cardParams(thumbW))
        }
        holder.addView(addCard(thumbW, thumbH), cardParams(thumbW))
        // room on both sides: the first and the last card can be centred just like the others
        val sheetW = panel?.width?.takeIf { it > 0 } ?: (screenWpx - dpi(20f))
        val side = ((sheetW - thumbW) / 2 - dpi(7f)).coerceAtLeast(dpi(8f))
        holder.setPadding(side, 0, side, 0)
        selected = -1
        smoothRefill = smooth
        syncSelection()
        smoothRefill = false
        panel?.post { updateCoverflow() }
    }

    /** A freshly built card grows in (iOS pop): from 0.6 and transparent to full size. */
    private fun popCardIn(index: Int) {
        val holder = panelRow ?: return
        val c = holder.getChildAt(index) ?: return
        c.pivotX = c.width / 2f
        c.pivotY = 0f
        c.alpha = 0f
        c.scaleX = 0.6f
        c.scaleY = 0.6f
        c.post {
            c.pivotX = c.width / 2f
            c.animate().cancel()
            c.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(IOS).start()
        }
    }

    private fun cardParams(w: Int) = LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { marginStart = dpi(7f); marginEnd = dpi(7f) }

    private fun pageCard(index: Int, page: View, isDefault: Boolean, w: Int, h: Int): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
        }
        // buttons + preview form one block that scales together (pivot: its bottom edge), the name below stays put
        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                v.pivotX = v.width / 2f
                v.pivotY = v.height.toFloat()
            }
        }
        val btn = dpi(BTN_DP)
        val pad = dpi(CAPSULE_PAD)
        // OEM style: home + close sit together in ONE small glass capsule centred above the page. Same place and size on
        // every card (no buttons in the corners), the default page's house is a blue disc inside it.
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(40f)
                setColor(if (night) Color.argb(58, 255, 255, 255) else Color.argb(90, 40, 44, 56))
                setStroke(dpi(1f), Color.argb(70, 255, 255, 255))
            }
        }
        val home = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(Glyph(KIND_DEFAULT, (btn * 0.56f).toInt()).also { it.on = isDefault })
            if (isDefault) background = glassDisc(true)
            isClickable = true
            setOnClickListener { setDefaultPage(index) }
            setOnTouchListener { v, ev -> springTouch(v, ev) }
        }
        val close = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(Glyph(KIND_CLOSE, (btn * 0.46f).toInt()))
            isClickable = true
            setOnClickListener { askRemovePageAt(index) }
            setOnTouchListener { v, ev -> springTouch(v, ev) }
        }
        bar.addView(home, LinearLayout.LayoutParams(btn, btn))
        // the Home (default) page can't be deleted: it gets no X at all (width 0, so it can grow back smoothly later)
        bar.addView(
            close,
            if (isDefault) LinearLayout.LayoutParams(0, btn) else LinearLayout.LayoutParams(btn, btn).apply { marginStart = dpi(2f) }
        )
        if (isDefault) close.alpha = 0f
        top.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dpi(9f)
        })

        val thumb = PageThumb(page).apply {
            isClickable = true
            setOnClickListener { goToPage(index) }
            setOnTouchListener { v, ev -> cardTouch(v, ev, index) }
        }
        top.addView(thumb, LinearLayout.LayoutParams(w, h))
        card.addView(top, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))

        val label = TextView(activity).apply {
            text = if (isDefault) "Home" else "Page ${index + 1}"
            setTextColor(Color.WHITE)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
            setShadowLayer(dp(3f), 0f, dp(1f), Color.argb(120, 0, 0, 0))
        }
        card.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(10f) })
        cards += Card(index, thumb, label, card, top, home, close, isDefault)
        return card
    }

    private fun addCard(w: Int, h: Int): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            setOnClickListener { addPage() }
            setOnTouchListener { v, ev -> springTouch(v, ev) }
        }
        val capsuleH = dpi(BTN_DP) + 2 * dpi(CAPSULE_PAD)
        card.addView(View(activity), LinearLayout.LayoutParams(1, capsuleH).apply { bottomMargin = dpi(9f) }) // same height as the others' capsule
        val box = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14f)
                setColor(Color.argb(20, 255, 255, 255))
                setStroke(dpi(1.6f), Color.argb(150, 255, 255, 255), dp(7f), dp(6f))
            }
        }
        val plus = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(Glyph(KIND_PLUS, (w * 0.2f).toInt()))
            background = greyDisc()
        }
        val d = (w * 0.38f).toInt()
        box.addView(plus, FrameLayout.LayoutParams(d, d, Gravity.CENTER))
        card.addView(box, LinearLayout.LayoutParams(w, h))
        val label = TextView(activity).apply {
            text = "Add page"
            setTextColor(Color.WHITE)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
            setShadowLayer(dp(3f), 0f, dp(1f), Color.argb(120, 0, 0, 0))
        }
        card.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(10f) })
        return card
    }

    /** Blue frame + blue name on the page that is on screen. */
    private fun syncSelection() {
        if (reordering || removing) return
        val cur = pageIndex()
        if (cur == selected) return
        val first = selected < 0 && !smoothRefill
        selected = cur
        applySelection(cur, !first)
    }

    /** The page on screen: blue frame + blue name + full size; the others sit a little smaller. Centred in the strip. */
    private fun applySelection(cur: Int, animate: Boolean) {
        cards.forEach {
            val on = it.index == cur
            it.thumb.current = on
            it.label.setTextColor(if (on) BLUE_TEXT else Color.WHITE)
            it.label.typeface = if (on) android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            else android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        centerOn(cur, animate)
        panel?.post { updateCoverflow() }
    }

    private var scrollAnim: ValueAnimator? = null
    private var stripFinger = false
    private var removing = false // a page is being removed: the strip must not re-centre on stale cards
    private var smoothRefill = false // the next fillPanel() glides to the selected card instead of jumping
    private val stripSnap = Runnable { Guard.run(TAG, Unit) { snapStripToCard() } }

    /** Strip stopped between two cards: glide so the nearest card sits in the middle (one clean step, nothing half cut). */
    private fun snapStripToCard() {
        val sv = panel ?: return
        val holder = panelRow ?: return
        if (!pagesMode || closing || reordering || stripFinger || scrollAnim?.isRunning == true) return
        val mid = sv.scrollX + sv.width / 2
        var best = -1
        var bestD = Int.MAX_VALUE
        for (i in 0 until holder.childCount) {
            val c = holder.getChildAt(i) ?: continue
            val d = abs(holder.left + c.left + c.width / 2 - mid)
            if (d < bestD) { bestD = d; best = i }
        }
        if (best >= 0) {
            centerOn(best, true)
            // the card in the middle IS the page on screen: the home screen follows it
            if (best < pageViews().size && best != pageIndex()) goToPage(best)
        }
    }

    /**
     * Cover-flow: the card in the middle of the sheet is full size, the ones to its left and right get smaller the further
     * they are (all standing on the same baseline, like steps). Runs on every scroll frame, so the size changes smoothly
     * while the strip glides to the next card.
     */
    private fun updateCoverflow() {
        val sv = panel ?: return
        val holder = panelRow ?: return
        if (sv.width <= 0 || cards.isEmpty()) return
        val mid = sv.width / 2f
        val slot = (cards.first().root.width + dpi(14f)).toFloat().coerceAtLeast(1f)
        for (c in cards) {
            val view = c.root
            val cx = holder.left + view.left + view.width / 2f - sv.scrollX
            val d = (abs(cx - mid) / slot).coerceIn(0f, 1.6f)
            val k = if (d >= 1f) 1f else d * d * (3f - 2f * d) // smoothstep: eases in and out around the middle
            val sc = 1f - (1f - COVER_MIN) * k - (if (d > 1f) (d - 1f) * 0.08f else 0f)
            c.top.scaleX = sc
            c.top.scaleY = sc
            c.label.alpha = 1f - 0.45f * k
        }
        // the dashed "Add page" card follows the same rule
        val add = holder.getChildAt(holder.childCount - 1)
        if (add != null && cards.none { it.root === add }) {
            val cx = holder.left + add.left + add.width / 2f - sv.scrollX
            val d = (abs(cx - mid) / slot).coerceIn(0f, 1.6f)
            val k = if (d >= 1f) 1f else d * d * (3f - 2f * d)
            add.pivotX = add.width / 2f
            add.pivotY = add.height.toFloat()
            val sc = 1f - (1f - COVER_MIN) * k
            add.scaleX = sc
            add.scaleY = sc
        }
    }

    /** Strip glides so the card is centred (iOS curve; a finger on the strip stops it). */
    private fun centerOn(index: Int, animate: Boolean) {
        val sv = panel ?: return
        val holder = panelRow ?: return
        sv.post {
            val c = holder.getChildAt(index) ?: return@post
            val max = (holder.width - sv.width).coerceAtLeast(0)
            val target = (holder.left + c.left + c.width / 2 - sv.width / 2).coerceIn(0, max)
            scrollAnim?.cancel()
            val from = sv.scrollX
            if (!animate || abs(target - from) < 2) {
                sv.scrollTo(target, 0)
                return@post
            }
            scrollAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 440L
                interpolator = IOS
                addUpdateListener { sv.scrollTo((from + (target - from) * it.animatedFraction).toInt(), 0) }
                start()
            }
        }
    }

    private fun goToPage(index: Int) {
        workspace.call("snapToPage", index)
        selected = index
        try {
            activity.window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        } catch (_: Throwable) {
        }
        applySelection(index, true)
    }

    /** Small drawn preview of a workspace page: the real icons at their cells, folders / widgets as soft tiles. */
    private inner class PageThumb(page: View) : View(activity) {
        private inner class Piece(val kind: Int, val cx: Int, val cy: Int, val sx: Int, val sy: Int, val icon: Drawable?)

        private val pieces = ArrayList<Piece>()
        private var gx = 4
        private var gy = 6
        var current = false
            set(v) { if (field != v) { field = v; invalidate() } }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.argb(46, 255, 255, 255) }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val chip = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val box = RectF()

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            fill.shader = android.graphics.LinearGradient(
                0f, 0f, 0f, h.toFloat(), Color.argb(80, 255, 255, 255), Color.argb(34, 255, 255, 255), android.graphics.Shader.TileMode.CLAMP
            )
        }

        init {
            gx = ((page.call("getCountX") as? Int) ?: 4).coerceAtLeast(1)
            gy = ((page.call("getCountY") as? Int) ?: 6).coerceAtLeast(1)
            for (v in pageItems(page)) {
                val tag = v.tag
                val cx = (tag.field("cellX") as? Int) ?: continue
                val cy = (tag.field("cellY") as? Int) ?: continue
                val sx = ((tag.field("spanX") as? Int) ?: 1).coerceAtLeast(1)
                val sy = ((tag.field("spanY") as? Int) ?: 1).coerceAtLeast(1)
                if (cx < 0 || cy < 0) continue
                val kind = if (isFolder(tag)) 1 else if (isApp(tag)) 0 else 2
                // a copy: the real icon's bounds must not be touched
                var icon: Drawable? = null
                if (kind == 0) {
                    try {
                        icon = (v as? TextView)?.compoundDrawablesRelative?.getOrNull(1)?.constantState?.newDrawable()?.mutate()
                    } catch (_: Throwable) {
                    }
                }
                pieces += Piece(kind, cx, cy, sx, sy, icon)
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = dp(16f)
            val half = dp(3f)
            box.set(half, half, w - half, h - half)
            canvas.drawRoundRect(box, r, r, fill)
            val pad = dp(7f)
            val cw = (w - 2 * pad) / gx
            val ch = (h - 2 * pad) / gy
            for (p in pieces) {
                val l = pad + p.cx * cw
                val t = pad + p.cy * ch
                val pw = p.sx * cw
                val ph = p.sy * ch
                if (p.kind == 0) {
                    val sz = minOf(cw, ch) * 0.74f
                    val x = l + (pw - sz) / 2f
                    val y = t + (ph - sz) / 2f
                    val ic = p.icon
                    if (ic != null) {
                        ic.setBounds(x.toInt(), y.toInt(), (x + sz).toInt(), (y + sz).toInt())
                        ic.draw(canvas)
                    } else {
                        chip.color = Color.argb(150, 255, 255, 255)
                        canvas.drawRoundRect(x, y, x + sz, y + sz, sz * 0.26f, sz * 0.26f, chip)
                    }
                } else {
                    val g = dp(1.5f)
                    chip.color = Color.argb(if (p.kind == 1) 80 else 60, 255, 255, 255)
                    canvas.drawRoundRect(l + g, t + g, l + pw - g, t + ph - g, dp(6f), dp(6f), chip)
                    // 2 x 2 little squares, like the OEM page preview
                    val q = minOf(pw, ph) * 0.2f
                    val gap = q * 0.35f
                    val ox = l + pw / 2f - q - gap / 2f
                    val oy = t + ph / 2f - q - gap / 2f
                    for (k in 0..3) {
                        chip.color = TILE_COLORS[k]
                        val qx = ox + (k % 2) * (q + gap)
                        val qy = oy + (k / 2) * (q + gap)
                        canvas.drawRoundRect(qx, qy, qx + q, qy + q, q * 0.3f, q * 0.3f, chip)
                    }
                }
            }
            if (current) {
                line.strokeWidth = dp(6f)
                line.color = Color.argb(64, 66, 133, 244)
                canvas.drawRoundRect(box, r, r, line)
            }
            line.strokeWidth = if (current) dp(2.4f) else dp(1f)
            line.color = if (current) BLUE else Color.argb(84, 255, 255, 255)
            canvas.drawRoundRect(box, r, r, line)
        }
    }

    /** New empty page at the end. (The launcher drops empty pages again after a drop elsewhere.) */
    private fun addPage() {
        val ws = workspace as? ViewGroup ?: return
        val pages = pageViews()
        ws.call("addExtraEmptyScreens")
        val ids = ws.call("commitExtraEmptyScreens").call("getArray")
        val size = (ids.call("size") as? Int) ?: 0
        val id = if (size > 0) ids.call("get", 0) as? Int else null
        if (id == null) {
            val last = pages.lastOrNull()
            if (last != null && pageItems(last).isEmpty()) {
                goToPage(pages.size - 1)
                toast("The last page is already empty")
            } else {
                toast("Can't add a page")
            }
            return
        }
        handler.postDelayed({
            val idx = (ws.call("getPageIndexForScreenId", id) as? Int) ?: -1
            if (pagesMode) {
                fillPanel()
                if (idx >= 0) popCardIn(idx)
            }
            if (idx >= 0) goToPage(idx)
        }, 160L)
    }

    private fun askRemovePageAt(index: Int) {
        if (busy) return
        val pages = pageViews()
        if (pages.size <= 1) {
            toast("Can't remove the only page")
            return
        }
        if (index !in pages.indices) return
        if (index == defaultIndex(pages.size)) {
            toast("Home page can't be removed")
            return
        }
        val items = pageItems(pages[index])
        val id = screenIdOf(index)
        if (items.isEmpty()) {
            removePage(items, id, pages[index], index)
            return
        }
        // OEM behaviour: nothing is lost. Everything on the page moves to free spots on the other pages; if there is not
        // enough room for all of it the page stays exactly as it is.
        val plan = planMoves(index, items)
        if (plan == null) {
            toast("Not enough space on the other pages")
            return
        }
        moveAndRemove(index, id, plan)
    }

    private class Move(val view: View, val info: Any, val screenId: Int, val x: Int, val y: Int)

    /** First free spot (nearest page first) for every item of page [index]; null when even one does not fit anywhere. */
    private fun planMoves(index: Int, items: List<View>): List<Move>? {
        val ws = workspace ?: return null
        val writer = activity.call("getModelWriter") ?: return null
        if (!hasMethod(writer, "moveItemInDatabase") || !hasMethod(ws, "addInScreen")) return null
        val pages = pageViews()
        val targets = pages.indices.filter { it != index }.sortedBy { abs(it - index) }
        if (targets.isEmpty()) return null
        val reserved = HashSet<Long>()
        fun key(screen: Int, x: Int, y: Int) = screen * 1_000_000L + y * 1_000L + x
        fun spanOf(v: View, name: String): Int = ((v.tag.field(name) as? Int) ?: 1).coerceAtLeast(1)

        fun fits(cl: View, sid: Int, x: Int, y: Int, sx: Int, sy: Int): Boolean {
            for (dy in 0 until sy) for (dx in 0 until sx) {
                // anything but a clear "false" counts as occupied, so a failing reflection call can never stack two items
                if (cl.call("isOccupied", x + dx, y + dy) != false || key(sid, x + dx, y + dy) in reserved) return false
            }
            return true
        }

        val out = ArrayList<Move>()
        // big things (widgets) first, they are the hardest to fit
        for (v in items.sortedByDescending { spanOf(it, "spanX") * spanOf(it, "spanY") }) {
            val info = v.tag ?: return null
            val sx = spanOf(v, "spanX")
            val sy = spanOf(v, "spanY")
            var spot: Move? = null
            for (pi in targets) {
                val sid = screenIdOf(pi)
                if (sid < 0) continue
                val cl = pages[pi]
                val cx = (cl.call("getCountX") as? Int) ?: continue
                val cy = (cl.call("getCountY") as? Int) ?: continue
                var found = false
                for (y in 0..(cy - sy)) {
                    for (x in 0..(cx - sx)) {
                        if (fits(cl, sid, x, y, sx, sy)) {
                            spot = Move(v, info, sid, x, y)
                            found = true
                            break
                        }
                    }
                    if (found) break
                }
                if (found) break
            }
            val m = spot ?: return null
            for (dy in 0 until sy) for (dx in 0 until sx) reserved += key(m.screenId, m.x + dx, m.y + dy)
            out += m
        }
        return out
    }

    private fun moveAndRemove(index: Int, pageId: Int, plan: List<Move>) {
        val ws = workspace ?: return
        val writer = activity.call("getModelWriter") ?: return
        val from = pageViews().getOrNull(index) as? ViewGroup ?: return
        busy = true
        plan.forEach {
            it.view.animate().cancel()
            it.view.animate().alpha(0f).scaleX(0.7f).scaleY(0.7f).setDuration(150).setInterpolator(IOS).start()
        }
        handler.postDelayed({
            try {
                for (m in plan) {
                    val v = m.view
                    from.removeView(v) // the page's own removeView keeps its cell bookkeeping right
                    writer.call("moveItemInDatabase", m.info, -100, m.screenId, m.x, m.y)
                    ws.call("addInScreen", v, -100, m.screenId, m.x, m.y, (m.info.field("spanX") as? Int) ?: 1, (m.info.field("spanY") as? Int) ?: 1)
                    v.alpha = 0f
                    v.scaleX = 0.6f
                    v.scaleY = 0.6f
                    v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(340).setInterpolator(IOS).start()
                }
            } catch (t: Throwable) {
                GlassLog.e("home edit bar: moving page items failed", t)
            }
            removePage(emptyList(), pageId, from, index)
            toast("Moved ${plan.size} ${if (plan.size == 1) "item" else "items"} to other pages")
        }, 160L)
    }

    private fun removePage(items: List<View>, screenId: Int, pageView: View? = null, cardIndex: Int = -1) {
        val ws = workspace ?: return
        busy = true
        removing = true
        WorkspaceFx.paused = true // the page transition must not fight the glide below
        // the launcher strips EVERY empty page after a removal; for the next moments only this one may go (see canStrip)
        holdStrip(screenId)
        items.forEach { it.animate().cancel(); it.animate().scaleX(0.1f).scaleY(0.1f).alpha(0f).setDuration(190).start() }
        handler.postDelayed({
            for (v in items) {
                val info = v.tag ?: continue
                activity.call("removeItem", v, info, true, "home edit bar remove page")
            }
            // 1) the card folds away in the strip and the page shrinks, while the cards behind it slide over
            val animated = Guard.run(TAG, false) { animatePageOut(pageView, cardIndex) }
            handler.postDelayed({
                // 2) the launcher drops the empty page; the pages next to it glide to their new places (no jump)
                val wsg = ws as? ViewGroup
                val before = HashMap<View, Float>()
                val beforeCount = pageViews().size
                if (wsg != null) for (pg in pageViews()) before[pg] = pagePos(wsg, pg)
                ws.call("removeExtraEmptyScreenDelayed", 0, true, Runnable { })
                if (wsg != null) glidePagesAfterRemoval(wsg, before, beforeCount)
                handler.postDelayed({
                    busy = false
                    removing = false
                    WorkspaceFx.paused = false
                    refreshBadges()
                    // if the launcher kept the page after all, it must not stay shrunk / transparent
                    pageView?.let {
                        if (it.parent != null) {
                            it.animate().cancel()
                            it.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(IOS).start()
                        }
                    }
                    if (pagesMode) fillPanel(true)
                }, FLIP_MS + 80L)
            }, if (animated) OUT_MS else 0L)
        }, if (items.isEmpty()) 0L else 210L)
    }

    /** Where a workspace page is on screen (inside the workspace), translation included. */
    private fun pagePos(ws: ViewGroup, p: View): Float = p.left + p.translationX - ws.scrollX

    /** Card [cardIndex] folds away (shrinks, fades, floats up a little) and the ones after it slide over; the page itself shrinks. */
    private fun animatePageOut(pageView: View?, cardIndex: Int): Boolean {
        var any = false
        pageView?.let {
            it.animate().cancel()
            it.animate().alpha(0f).scaleX(0.82f).scaleY(0.82f).setDuration(OUT_MS).setInterpolator(IOS).start()
            any = true
        }
        val holder = panelRow
        if (pagesMode && holder != null && cardIndex in 0 until holder.childCount) {
            val card = holder.getChildAt(cardIndex)
            val lp = card.layoutParams as? ViewGroup.MarginLayoutParams
            val slot = (card.width + (lp?.marginStart ?: 0) + (lp?.marginEnd ?: 0)).toFloat()
            card.pivotX = card.width / 2f
            card.pivotY = card.height * 0.35f
            card.animate().cancel()
            card.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).translationY(-dp(18f)).setDuration(OUT_MS).setInterpolator(IOS).start()
            for (i in cardIndex + 1 until holder.childCount) {
                holder.getChildAt(i)?.animate()?.cancel()
                holder.getChildAt(i)?.animate()?.translationX(-slot)?.setDuration(OUT_MS + 80L)?.setInterpolator(IOS)?.start()
            }
            any = true
        }
        return any
    }

    /**
     * FLIP: [before] holds where every page was. As soon as the launcher has really dropped the page (first frame after it,
     * before anything is drawn) each remaining page is put back where the eye last saw it and then glides to its new place.
     * Without this the pages jump by one page width.
     */
    private fun glidePagesAfterRemoval(ws: ViewGroup, before: Map<View, Float>, beforeCount: Int) {
        val vto = ws.viewTreeObserver
        if (!vto.isAlive) return
        var frames = 0
        val l = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                frames++
                val now = pageViews()
                val dropped = now.size < beforeCount
                if (!dropped && frames < 45) return true
                val t = ws.viewTreeObserver
                if (t.isAlive) t.removeOnPreDrawListener(this)
                if (dropped) Guard.run(TAG, Unit) { startGlide(ws, before, now) }
                return true
            }
        }
        vto.addOnPreDrawListener(l)
    }

    private fun startGlide(ws: ViewGroup, before: Map<View, Float>, now: List<View>) {
        val views = ArrayList<View>()
        val bases = ArrayList<Float>()
        val offs = ArrayList<Float>()
        for (p in now) {
            val old = before[p] ?: continue
            val off = old - pagePos(ws, p)
            if (abs(off) < 1f) continue
            views += p
            bases += p.translationX
            offs += off
            p.translationX = p.translationX + off
        }
        if (views.isEmpty()) return
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = FLIP_MS
            interpolator = IOS
            addUpdateListener {
                val k = 1f - it.animatedFraction
                for (i in views.indices) views[i].translationX = bases[i] + offs[i] * k
            }
            addListener(object : AnimatorListenerAdapter() {
                private fun settle() { for (i in views.indices) views[i].translationX = bases[i] }
                override fun onAnimationEnd(a: Animator) = settle()
                override fun onAnimationCancel(a: Animator) = settle()
            })
            start()
        }
    }

    private fun setDefaultPage(index: Int) {
        val id = screenIdOf(index)
        if (id < 0) {
            toast("Not available")
            return
        }
        if (index == defaultIndex(pageViews().size)) {
            toast("This is already the Home page")
            return
        }
        activity.getSharedPreferences(PAGE_PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_DEFAULT_SCREEN, id).apply()
        try {
            activity.window.decorView.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        } catch (_: Throwable) {
        }
        // no rebuild of the strip (that made it jump): every card changes in place, then the strip glides to the new Home
        applyDefaultInPlace(index)
        goToPage(index)
        toast("Set as default page")
    }

    private fun applyDefaultInPlace(newDef: Int) {
        val btn = dpi(BTN_DP)
        for (c in cards) {
            val want = c.index == newDef
            if (want == c.isDef) continue
            c.isDef = want
            // house: blue disc fades in / out, the glyph switches outline <-> filled
            (c.home.drawable as? Glyph)?.let { it.on = want; it.invalidateSelf() }
            val disc = glassDisc(true)
            val fromA = if (want) 0 else 255
            val toA = if (want) 255 else 0
            disc.alpha = fromA
            c.home.background = disc
            ValueAnimator.ofInt(fromA, toA).apply {
                duration = 320L
                interpolator = IOS
                addUpdateListener { disc.alpha = it.animatedValue as Int }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a: Animator) { if (!want && c.home.background === disc) c.home.background = null }
                })
                start()
            }
            // X: the capsule shrinks / grows around it
            val lp = c.close.layoutParams as LinearLayout.LayoutParams
            val w0 = lp.width
            val w1 = if (want) 0 else btn
            ValueAnimator.ofInt(w0, w1).apply {
                duration = 320L
                interpolator = IOS
                addUpdateListener {
                    val v = it.animatedValue as Int
                    lp.width = v
                    lp.marginStart = (dpi(2f) * (v / btn.toFloat())).toInt()
                    c.close.alpha = v / btn.toFloat()
                    c.close.layoutParams = lp
                }
                start()
            }
            // name: Home <-> Page N with a small pop
            c.label.text = if (want) "Home" else "Page ${c.index + 1}"
            c.label.animate().cancel()
            c.label.scaleX = 1.22f
            c.label.scaleY = 1.22f
            c.label.animate().scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(IOS).start()
        }
    }

    // ------------------------------------------------------------------ neighbour pages
    //
    // With the cards open the home screen is small enough to show a slice of the pages next to the current one, but the
    // launcher culls every page outside its own viewport (it only knows the unscaled size). Those pages are drawn by hand
    // by one layer, at the launcher's exact position, split geometrically so the two never need to hand over.

    /**
     * One full-screen layer that draws the pages the launcher does not draw itself, at exactly the place and size the launcher
     * would put them. The position is read at DRAW time (not one frame earlier), so while the pages scroll the neighbours move
     * in lockstep with the launcher's own pages. The split is purely geometric: a page that touches the launcher's viewport is
     * the launcher's, a page completely outside it is ours. So nothing is handed over when a swipe starts or ends, there is
     * nothing to flash, and nothing is drawn twice (except a thin [GHOST_OVERLAP] strip, so there can never be a gap).
     */
    private inner class GhostLayer : View(activity) {
        var dimColor = 0
        private val a = IntArray(2)
        private val b = IntArray(2)

        override fun onDraw(canvas: Canvas) {
            val ws = workspace as? ViewGroup ?: return
            val r = root ?: return
            val parent = ws.parent as? View ?: return
            if (ws.width <= 0 || width <= 0) return
            parent.getLocationOnScreen(a)
            r.getLocationOnScreen(b)
            val sx = ws.scaleX
            val sy = ws.scaleY
            val px = ws.pivotX
            val py = ws.pivotY
            val viewW = ws.width.toFloat()
            val tol = dp(GHOST_OVERLAP)
            val ox = a[0] - b[0] + ws.left + ws.translationX + px
            val oy = a[1] - b[1] + ws.top + ws.translationY + py
            val scrollX = ws.scrollX
            val scrollY = ws.scrollY
            var layer = -1
            for (p in pageViews()) {
                if (p.width <= 0 || p.height <= 0) continue
                val lx = p.left + p.translationX - scrollX
                val ly = p.top + p.translationY - scrollY
                val right = lx + p.width
                if (right > tol && lx < viewW - tol) continue // touches the viewport: the launcher draws it
                val sl = ox + (lx - px) * sx
                val sr = ox + (right - px) * sx
                if (sr < 0f || sl > width) continue // nowhere near the screen
                if (layer < 0) layer = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
                val c = canvas.save()
                canvas.translate(ox, oy)
                canvas.scale(sx, sy)
                canvas.translate(lx - px, ly - py)
                canvas.clipRect(0, 0, p.width, p.height)
                p.draw(canvas)
                canvas.restoreToCount(c)
            }
            if (layer >= 0) {
                // same soft dim the launcher's own pages get from the edit-mode backdrop
                if (dimColor != 0) canvas.drawColor(dimColor, PorterDuff.Mode.SRC_ATOP)
                canvas.restoreToCount(layer)
            }
        }
    }

    private var ghostLayer: GhostLayer? = null
    private var ghostInvAt = 0L
    private var gScrollX = Int.MIN_VALUE
    private var gSx = 0f
    private var gSy = 0f
    private var gTx = 0f
    private var gTy = 0f
    private var gDim = -1
    private var gCount = -1

    private fun updateGhosts() {
        val ws = workspace as? ViewGroup ?: return
        val r = root ?: return
        val show = pagesP > 0.01f && !closing
        var g = ghostLayer
        if (!show) {
            g?.visibility = View.INVISIBLE
            return
        }
        if (g == null) {
            g = GhostLayer()
            ghostLayer = g
            g.visibility = View.INVISIBLE
            r.addView(g, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        g.alpha = (pagesP * recedeP).coerceIn(0f, 1f)
        val now = android.os.SystemClock.uptimeMillis()
        var redraw = false
        if (g.visibility != View.VISIBLE) { g.visibility = View.VISIBLE; redraw = true }
        val dimNow = Color.argb(dim, 0, 0, 0)
        if (g.dimColor != dimNow) { g.dimColor = dimNow; redraw = true }
        // anything that moves a page on screen: redraw this very frame (the layer reads the live values while drawing)
        if (ws.scrollX != gScrollX || ws.scaleX != gSx || ws.scaleY != gSy ||
            ws.translationX != gTx || ws.translationY != gTy || ws.childCount != gCount || dim != gDim
        ) {
            gScrollX = ws.scrollX; gSx = ws.scaleX; gSy = ws.scaleY
            gTx = ws.translationX; gTy = ws.translationY; gCount = ws.childCount; gDim = dim
            redraw = true
        }
        // live content (badges, folder previews) changes without moving anything
        if (now - ghostInvAt > 120L) { ghostInvAt = now; redraw = true }
        if (redraw) g.invalidate()
    }

    private fun removeGhosts() {
        val g = ghostLayer ?: return
        ghostLayer = null
        try {
            root?.removeView(g)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ reorder pages (hold a card, drag sideways)

    private var reordering = false
    private var rPending = -1
    private var rFrom = -1
    private var rTo = -1
    private var rCard: View? = null
    private var rDownX = 0f
    private var rDownY = 0f
    private var rRawX = 0f
    private var rScroll0 = 0
    private var rSlot = 0f
    private val reorderPress = Runnable { Guard.run(TAG, Unit) { startReorder() } }
    private val reorderTick = object : Runnable {
        override fun run() {
            if (!reordering || closing) return
            Guard.run(TAG, Unit) {
                autoScroll()
                updateReorder()
            }
            handler.postDelayed(this, 16L)
        }
    }

    /** Touch on a page preview: hold = lift the card and drag it; otherwise the usual press feedback and tap. */
    private fun cardTouch(v: View, e: MotionEvent, index: Int): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                rPending = index
                rDownX = e.rawX
                rDownY = e.rawY
                rRawX = e.rawX
                handler.removeCallbacks(reorderPress)
                if (!busy && !reordering && pageViews().size > 1) handler.postDelayed(reorderPress, REORDER_HOLD_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                if (reordering) {
                    rRawX = e.rawX
                    return true
                }
                if (hypot(e.rawX - rDownX, e.rawY - rDownY) > slop) handler.removeCallbacks(reorderPress)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(reorderPress)
                if (reordering) {
                    endReorder(e.actionMasked == MotionEvent.ACTION_UP)
                    return true
                }
            }
        }
        return springTouch(v, e)
    }

    /** The stock QuickSpace / search row is pinned to the first page: that page stays first. */
    private fun firstPagePinned(): Boolean {
        val pinned = workspace.field("mFirstPagePinnedItem") as? View ?: return false
        val first = pageViews().firstOrNull() ?: return false
        var p: android.view.ViewParent? = pinned.parent
        while (p != null) {
            if (p === first) return true
            p = p.parent
        }
        return false
    }

    private fun minSlot() = if (firstPagePinned()) 1 else 0

    private fun startReorder() {
        val from = rPending
        val pages = pageViews()
        if (closing || !pagesMode || busy || reordering || from !in pages.indices || pages.size < 2) return
        if (from < minSlot()) {
            toast("This page can't be moved")
            return
        }
        val holder = panelRow ?: return
        val card = holder.getChildAt(from) ?: return
        reordering = true
        rFrom = from
        rTo = from
        rCard = card
        rScroll0 = panel?.scrollX ?: 0
        rSlot = if (holder.childCount > 1) (holder.getChildAt(1).left - holder.getChildAt(0).left).toFloat() else card.width + dp(14f)
        cards.getOrNull(from)?.thumb?.let {
            it.cancelPendingInputEvents()
            it.isPressed = false
            it.animate().cancel()
            it.scaleX = 1f
            it.scaleY = 1f
        }
        scrollAnim?.cancel()
        panel?.requestDisallowInterceptTouchEvent(true)
        try {
            activity.window.decorView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        } catch (_: Throwable) {
        }
        card.animate().cancel()
        card.translationZ = dp(14f)
        card.animate().scaleX(1.08f).scaleY(1.08f).alpha(0.96f).setDuration(260).setInterpolator(OvershootInterpolator(1.4f)).start()
        handler.removeCallbacks(reorderTick)
        handler.post(reorderTick)
    }

    /** Near the left / right edge of the strip while dragging: the strip scrolls on its own. */
    private fun autoScroll() {
        val sv = panel ?: return
        val loc = IntArray(2)
        sv.getLocationOnScreen(loc)
        val edge = dp(70f)
        val step = when {
            rRawX < loc[0] + edge -> -dp(9f)
            rRawX > loc[0] + sv.width - edge -> dp(9f)
            else -> 0f
        }
        if (step != 0f) sv.scrollBy(step.toInt(), 0)
    }

    private fun updateReorder() {
        val holder = panelRow ?: return
        val card = rCard ?: return
        val sv = panel ?: return
        val n = pageViews().size
        val dx = (rRawX - rDownX) + (sv.scrollX - rScroll0)
        card.translationX = dx
        val center = card.left + card.width / 2f + dx
        var to = 0
        for (i in 0 until n) {
            if (i == rFrom) continue
            val c = holder.getChildAt(i) ?: continue
            if (c.left + c.width / 2f < center) to++
        }
        to = to.coerceIn(minSlot(), (n - 1).coerceAtLeast(0))
        if (to != rTo) {
            rTo = to
            try {
                activity.window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            } catch (_: Throwable) {
            }
            shiftOthers()
        }
    }

    /** The cards between the old and the new slot step aside. */
    private fun shiftOthers() {
        val holder = panelRow ?: return
        val n = pageViews().size
        for (i in 0 until n) {
            if (i == rFrom) continue
            val c = holder.getChildAt(i) ?: continue
            val t = when {
                rFrom < rTo && i in (rFrom + 1)..rTo -> -rSlot
                rFrom > rTo && i in rTo until rFrom -> rSlot
                else -> 0f
            }
            c.animate().cancel()
            c.animate().translationX(t).setDuration(280).setInterpolator(IOS).start()
        }
    }

    private fun endReorder(commit: Boolean) {
        val card = rCard
        val holder = panelRow
        val from = rFrom
        val to = if (commit) rTo else rFrom
        reordering = false
        rCard = null
        handler.removeCallbacks(reorderTick)
        if (card == null || holder == null) return
        val n = pageViews().size
        if (to == from) {
            // nothing moved: everything glides back
            for (i in 0 until n) holder.getChildAt(i)?.animate()?.translationX(0f)?.setDuration(260)?.setInterpolator(IOS)?.start()
            card.animate().translationX(0f).alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(IOS)
                .withEndAction { card.translationZ = 0f; syncAfterReorder(false) }.start()
            return
        }
        val target = (holder.getChildAt(to).left - holder.getChildAt(from).left).toFloat()
        busy = true
        card.animate().translationX(target).alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(IOS)
            .withEndAction {
                card.translationZ = 0f
                val ok = Guard.run(TAG, false) { reorderPages(from, to) }
                busy = false
                if (!ok) toast("Can't move this page")
                syncAfterReorder(ok)
            }.start()
    }

    private fun syncAfterReorder(rebuild: Boolean) {
        if (!pagesMode || closing) return
        if (rebuild) {
            fillPanel()
        } else {
            selected = -1
            syncSelection()
        }
    }

    private fun cancelReorder() {
        scrollAnim?.cancel()
        handler.removeCallbacks(reorderPress)
        handler.removeCallbacks(reorderTick)
        reordering = false
        rCard = null
    }

    /**
     * Moves page [from] to index [to]. The launcher keeps the order of the pages as the sorted screen ids of the items, so the
     * ids stay as they are (same set, same order) and the PAGES swap ids instead: every item of a moved page is written to
     * the database with its new screen id, the page views are re-ordered in the workspace, and the "default page" follows
     * its page to the new id.
     */
    private fun reorderPages(from: Int, to: Int): Boolean {
        val ws = workspace as? ViewGroup ?: return false
        val pages = pageViews()
        if (from == to || from !in pages.indices || to !in pages.indices || ws.childCount != pages.size) return false
        if (from < minSlot() || to < minSlot()) return false
        val ids = pages.indices.map { screenIdOf(it) }
        if (ids.any { it < 0 }) return false
        val sorted = ids.sorted()
        val order = pages.toMutableList()
        order.add(to, order.removeAt(from))
        val idOf = HashMap<View, Int>()
        pages.forEachIndexed { i, v -> idOf[v] = ids[i] }
        val remap = HashMap<Int, Int>() // old screen id -> new screen id
        order.forEachIndexed { p, v -> remap[idOf[v]!!] = sorted[p] }

        val map = ws.field("mWorkspaceScreens") ?: return false
        val writer = activity.call("getModelWriter")
        val current = pages.getOrNull(pageIndex())

        // 1) data: the items of every page whose id changes
        order.forEachIndexed { p, v ->
            val oldId = idOf[v]!!
            val newId = sorted[p]
            if (oldId == newId) return@forEachIndexed
            for (item in pageItems(v)) {
                val info = item.tag ?: continue
                val container = (info.field("container") as? Int) ?: -100
                val cx = (info.field("cellX") as? Int) ?: 0
                val cy = (info.field("cellY") as? Int) ?: 0
                writer.call("addOrMoveItemInDatabase", info, container, newId, cx, cy)
                try {
                    info.javaClass.findField("screenId")?.set(info, newId)
                } catch (_: Throwable) {
                }
            }
        }
        // 2) the launcher's own id -> page table
        order.forEachIndexed { p, v -> map.call("put", sorted[p], v) }
        // 3) the views: re-attached in the new order without the add / remove callbacks (page dots, current page ...)
        val detachAll = ViewGroup::class.java.getDeclaredMethod("detachAllViewsFromParent").apply { isAccessible = true }
        val attach = ViewGroup::class.java.getDeclaredMethod(
            "attachViewToParent", View::class.java, Int::class.javaPrimitiveType, ViewGroup.LayoutParams::class.java
        ).apply { isAccessible = true }
        val params = order.map { it.layoutParams }
        detachAll.invoke(ws)
        order.forEachIndexed { i, v -> attach.invoke(ws, v, i, params[i]) }
        ws.requestLayout()
        ws.invalidate()
        // the moved page is the one on screen afterwards
        ws.call("setCurrentPage", to)
        // 4) default page keeps pointing at the same page
        val prefs = activity.getSharedPreferences(PAGE_PREFS, Context.MODE_PRIVATE)
        val savedDefault = prefs.getInt(KEY_DEFAULT_SCREEN, -1)
        val mapped = remap[savedDefault]
        if (savedDefault >= 0 && mapped != null && mapped != savedDefault) prefs.edit().putInt(KEY_DEFAULT_SCREEN, mapped).apply()
        GlassLog.i("pages reordered $from -> $to, ids $ids -> ${order.map { remap[idOf[it]!!] }} (was current: ${pages.indexOf(current)})")
        try {
            activity.window.decorView.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        } catch (_: Throwable) {
        }
        refreshBadges()
        return true
    }

    // ------------------------------------------------------------------ x badges, uninstall / delete folder

    private fun loadClass(name: String): Class<*>? = try {
        Class.forName(name, false, activity.classLoader)
    } catch (_: Throwable) {
        null
    }

    private fun isFolder(tag: Any?) = tag != null && folderInfoClass?.isInstance(tag) == true
    private fun isApp(tag: Any?) = tag != null && itemInfoClass?.isInstance(tag) == true

    /** Every icon / folder on every workspace page. */
    private fun forEachItemView(block: (View) -> Unit) {
        val ws = workspace as? ViewGroup ?: return
        for (i in 0 until ws.childCount) {
            val page = ws.getChildAt(i)
            val container = page.call("getShortcutsAndWidgets") as? ViewGroup ?: continue
            for (j in 0 until container.childCount) {
                val v = container.getChildAt(j)
                val tag = v.tag
                if (isApp(tag) || isFolder(tag)) block(v)
            }
        }
    }

    /** Gives new icons a badge (e.g. apps that just left a deleted folder) and drops the ones of removed icons. */
    private fun refreshBadges() {
        if (closing) return
        val seen = HashSet<View>()
        forEachItemView { v ->
            seen += v
            val d = badges[v]
            if (d == null) {
                val nd = BadgeDrawable(v)
                nd.setBounds(0, 0, v.width, v.height)
                badges[v] = nd
                v.overlay.add(nd)
                if (badgeP >= 0.99f) nd.popIn()
            } else if (d.bounds.width() != v.width || d.bounds.height() != v.height) {
                d.setBounds(0, 0, v.width, v.height)
            }
        }
        val it = badges.entries.iterator()
        while (it.hasNext()) {
            val (v, d) = it.next()
            if (v !in seen || !v.isAttachedToWindow) {
                try { v.overlay.remove(d) } catch (_: Throwable) { }
                it.remove()
            }
        }
    }

    private fun setBadgeP(p: Float) {
        badgeP = p
        badges.values.forEach { it.invalidateSelf() }
    }

    /** Centre of the badge in the icon's own coordinates: top-left corner of the icon (or of a resized folder tile). */
    private fun badgeCenter(v: View): PointF {
        val r = dp(BADGE_R)
        val tag = v.tag
        if (isFolder(tag)) {
            val sx = (tag.field("spanX") as? Int) ?: 1
            val sy = (tag.field("spanY") as? Int) ?: 1
            if (sx > 1 || sy > 1) return PointF(dp(6f) + r, dp(6f) + r)
        }
        var iconW = (v as? TextView)?.compoundDrawablesRelative?.getOrNull(1)?.bounds?.width() ?: 0
        if (iconW <= 0) {
            if (iconSizePx < 0) iconSizePx = (activity.call("getDeviceProfile").field("iconSizePx") as? Int) ?: 0
            iconW = iconSizePx
        }
        if (iconW <= 0 || iconW > v.width) iconW = v.width
        return PointF((v.width - iconW) / 2f + r * 0.55f, v.paddingTop + r * 0.55f)
    }

    private inner class BadgeDrawable(private val host: View) : Drawable() {
        var pop = 1f
        private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(60, 0, 0, 0) }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(248, 250, 250, 252) }
        private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.1f)
            strokeCap = Paint.Cap.ROUND
            color = Color.rgb(36, 38, 44)
        }

        fun popIn() {
            pop = 0f
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 300
                interpolator = OvershootInterpolator(2.2f)
                addUpdateListener { pop = it.animatedValue as Float; invalidateSelf() }
                start()
            }
        }

        override fun draw(canvas: Canvas) {
            val s = badgeP * pop
            if (s <= 0.01f) return
            val c = badgeCenter(host)
            val r = dp(BADGE_R)
            canvas.save()
            canvas.scale(s, s, c.x, c.y)
            canvas.drawCircle(c.x, c.y + dp(1.2f), r + dp(0.8f), shadow)
            canvas.drawCircle(c.x, c.y, r, fill)
            val k = r * 0.34f
            canvas.drawLine(c.x - k, c.y - k, c.x + k, c.y + k, cross)
            canvas.drawLine(c.x - k, c.y + k, c.x + k, c.y - k, cross)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private fun hitBadge(x: Float, y: Float): View? {
        val s = workspace?.scaleX ?: 1f
        val dm = res.displayMetrics
        val loc = IntArray(2)
        var best: View? = null
        var bestD = Float.MAX_VALUE
        // Only the page on screen can be tapped. Other pages may lie invisibly over it (page transition effects),
        // and isShown() does not notice that, so their badges would catch taps on empty space.
        val page = (workspace as? ViewGroup)?.getChildAt(pageIndex()) ?: return null
        val current = page.call("getShortcutsAndWidgets") as? ViewGroup ?: return null
        for (v in badges.keys) {
            if (v.parent !== current || v.width == 0 || !v.isShown) continue
            v.getLocationOnScreen(loc)
            val c = badgeCenter(v)
            val cx: Float = loc[0] + c.x * s
            val cy: Float = loc[1] + c.y * s
            if (cx < 0f || cx > dm.widthPixels || cy < 0f || cy > dm.heightPixels) continue
            val d: Float = hypot(x - cx, y - cy)
            if (d < dp(HIT_R) && d < bestD) {
                best = v
                bestD = d
            }
        }
        return best
    }

    /** A touch that starts on a badge belongs to us (the icon underneath must not launch); true = consumed. */
    private fun handleBadgeTouch(e: MotionEvent): Boolean {
        if (closing || busy || badges.isEmpty()) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (badgeP < 0.5f) return false
                val hit = hitBadge(e.rawX, e.rawY) ?: return false
                badgeDown = hit
                tracking = false
                handler.removeCallbacks(longPress)
                return true
            }
            MotionEvent.ACTION_UP -> {
                val v = badgeDown ?: return false
                badgeDown = null
                if (hitBadge(e.rawX, e.rawY) === v) onBadgeTap(v)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (badgeDown == null) return false
                badgeDown = null
                return true
            }
        }
        return badgeDown != null
    }

    private fun onBadgeTap(v: View) {
        val info = v.tag ?: return
        try {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        } catch (_: Throwable) {
        }
        val label = info.field("title")?.toString()?.trim().orEmpty()
        if (isFolder(info)) askDeleteFolder(v, info, label) else askRemoveApp(v, info, label)
    }

    private fun confirm(title: String, name: String, message: String, icon: Drawable?, confirmLabel: String, action: () -> Unit) {
        if (!EditConfirmDialog.show(activity, title, name, message, icon, confirmLabel, "Cancel", action)) action()
    }

    // ---- app: uninstall (or remove from Home when it can't be uninstalled)

    private fun askRemoveApp(v: View, info: Any, label: String) {
        val type = (info.field("itemType") as? Int) ?: -1
        val user = info.field("user") as? UserHandle
        val pkg = (info.call("getTargetPackage") as? String)
            ?: (info.call("getTargetComponent") as? ComponentName)?.packageName
        val icon = (v as? TextView)?.compoundDrawablesRelative?.getOrNull(1)?.constantState?.newDrawable()?.mutate()
        val name = label.ifEmpty { "App" }
        if (type == 0 && pkg != null && canUninstall(pkg)) {
            // the system's own uninstall sheet is already the OEM look: no second dialog of ours
            deleteIntent(pkg, user)
        } else {
            val msg = if (type == 0) "It is a system app, so it stays in the app drawer." else "This shortcut will be removed."
            confirm("Remove from Home screen?", name, msg, icon, "Remove") { removeFromHome(v, info) }
        }
    }

    private fun canUninstall(pkg: String): Boolean = try {
        @Suppress("DEPRECATION")
        val ai = activity.packageManager.getApplicationInfo(pkg, 0)
        val system = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val updated = (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        !system || updated
    } catch (_: Throwable) {
        false
    }

    /** Silent when the launcher may (PackageInstaller), otherwise the system's own confirm screen is shown. */
    private fun uninstall(pkg: String, user: UserHandle?, onFail: () -> Unit) {
        if (user != null && user != android.os.Process.myUserHandle()) {
            onFail()
            deleteIntent(pkg, user)
            return
        }
        GlassLog.i("home edit bar: uninstall $pkg DELETE_PACKAGES=" + activity.checkSelfPermission("android.permission.DELETE_PACKAGES"))
        try {
            val action = "com.thunder.glass.UNINSTALL_RESULT.$pkg"
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                    GlassLog.i("home edit bar: uninstall status=$status " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                        val confirmIntent = i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        onFail() // the system asks the user itself, the icon stays until it is really gone
                        if (confirmIntent != null) {
                            confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            external = true
                            if (!start(confirmIntent)) external = false
                        }
                        return // the real result arrives later
                    }
                    if (status != PackageInstaller.STATUS_SUCCESS) {
                        onFail()
                        if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                            Toast.makeText(activity, "Couldn't uninstall", Toast.LENGTH_SHORT).show()
                        }
                    }
                    try {
                        activity.unregisterReceiver(this)
                    } catch (_: Throwable) {
                    }
                }
            }
            activity.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
            val pi = PendingIntent.getBroadcast(
                activity, pkg.hashCode(), Intent(action).setPackage(activity.packageName),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            activity.packageManager.packageInstaller.uninstall(pkg, pi.intentSender)
        } catch (t: Throwable) {
            GlassLog.i("home edit bar: PackageInstaller uninstall failed ($t), using ACTION_DELETE")
            onFail()
            deleteIntent(pkg, user)
        }
    }

    private fun deleteIntent(pkg: String, user: UserHandle?) {
        val i = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (user != null) i.putExtra(Intent.EXTRA_USER, user)
        external = true // the system's uninstall screen pauses the launcher; edit mode must survive it
        if (!start(i)) {
            external = false
            Toast.makeText(activity, "Couldn't uninstall", Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeFromHome(v: View, info: Any) {
        busy = true
        popOut(v) {
            activity.call("removeItem", v, info, true, "home edit bar remove")
            handler.postDelayed({ busy = false; refreshBadges() }, 350L)
        }
    }

    // ---- folder: delete it, the apps inside go back onto the home screen (free cells, new page when full)

    private fun askDeleteFolder(v: View, info: Any, label: String) {
        val count = (info.call("getContents") as? List<*>)?.size ?: 0
        val name = label.ifEmpty { "folder" }
        val msg = if (count > 0) "The $count ${if (count == 1) "app" else "apps"} inside will go back to your Home screen." else "This empty folder will be removed."
        confirm("Delete this folder?", name, msg, null, "Delete") { deleteFolder(v, info) }
    }

    private fun deleteFolder(v: View, info: Any) {
        val contents = (info.call("getContents") as? List<*>)?.filterNotNull()?.let { ArrayList(it) }
        val ws = workspace
        val writer = activity.call("getModelWriter")
        val ready = contents != null && ws != null && writer != null &&
            hasMethod(ws, "getScreenOrder") && hasMethod(ws, "getScreenWithId") && hasMethod(ws, "insertNewWorkspaceScreen") &&
            hasMethod(activity, "inflateAndBindItemWithAnimation") && hasMethod(writer, "addItemToDatabase") &&
            hasMethod(activity, "removeItem")
        if (!ready || contents == null) {
            // nothing has been touched: refuse rather than risk losing the apps
            GlassLog.i("home edit bar: folder delete unavailable (contents=${contents?.size} ws=$ws writer=$writer)")
            Toast.makeText(activity, "Can't delete this folder", Toast.LENGTH_SHORT).show()
            return
        }
        busy = true
        popOut(v) {
            val removed = activity.call("removeItem", v, info, true, "home edit bar delete folder")
            if (removed != true) {
                GlassLog.i("home edit bar: removeItem returned $removed")
                v.scaleX = 1f; v.scaleY = 1f; v.alpha = 1f
                Toast.makeText(activity, "Can't delete this folder", Toast.LENGTH_SHORT).show()
            } else {
                try {
                    placeFolderApps(contents, info, ws!!, writer!!)
                } catch (t: Throwable) {
                    GlassLog.e("home edit bar: placing folder apps failed", t)
                }
            }
            handler.postDelayed({ busy = false; refreshBadges() }, 600L)
        }
    }

    private fun hasMethod(target: Any, name: String): Boolean = target.javaClass.methods.any { it.name == name }

    /**
     * The folder is gone (view + db rows); every app goes back onto the home screen: first the free cells of the folder's own
     * page (starting at the folder's cell), then the other pages, and a brand new page when everything is full.
     */
    private fun placeFolderApps(items: List<Any>, folder: Any, ws: View, writer: Any) {
        val order = ws.call("getScreenOrder")
        val ids = ArrayList<Int>()
        val size = (order.call("size") as? Int) ?: 0
        for (i in 0 until size) (order.call("get", i) as? Int)?.let { if (it >= 0) ids += it }
        val home = (folder.field("screenId") as? Int) ?: -1
        val startCell = ((folder.field("cellY") as? Int) ?: 0) to ((folder.field("cellX") as? Int) ?: 0)
        val pages = ArrayList<Int>()
        if (home in ids) pages += home
        ids.filter { it != home }.forEach { pages += it }
        val reserved = HashSet<Long>()
        fun key(screen: Int, x: Int, y: Int) = screen * 1_000_000L + y * 1_000L + x

        fun findFree(screen: Int, firstPage: Boolean): Pair<Int, Int>? {
            val cl = ws.call("getScreenWithId", screen) ?: return null
            val cx = (cl.call("getCountX") as? Int) ?: return null
            val cy = (cl.call("getCountY") as? Int) ?: return null
            if (cx <= 0 || cy <= 0) return null
            val start = if (firstPage && screen == home) (startCell.first.coerceIn(0, cy - 1) * cx + startCell.second.coerceIn(0, cx - 1)) else 0
            for (k in 0 until cx * cy) {
                val idx = (start + k) % (cx * cy)
                val x = idx % cx
                val y = idx / cx
                // anything but a clear "false" counts as occupied, so a failing reflection call can never stack two apps
                if (cl.call("isOccupied", x, y) == false && key(screen, x, y) !in reserved) return x to y
            }
            return null
        }

        for (item in items) {
            var spot: Triple<Int, Int, Int>? = null
            for (page in pages) {
                val f = findFree(page, true) ?: continue
                spot = Triple(page, f.first, f.second)
                break
            }
            if (spot == null) {
                val newId = (pages.maxOrNull() ?: -1) + 1
                ws.call("insertNewWorkspaceScreen", newId)
                pages += newId
                spot = Triple(newId, 0, 0)
                GlassLog.i("home edit bar: new page $newId for the apps of the deleted folder")
            }
            reserved += key(spot.first, spot.second, spot.third)
            // container -100 = CONTAINER_DESKTOP; the writer gives the item a fresh row id
            writer.call("addItemToDatabase", item, -100, spot.first, spot.second, spot.third)
            activity.call("inflateAndBindItemWithAnimation", item)
        }
    }

    /** Pop up a little, then shrink away. */
    private fun popOut(v: View, then: () -> Unit) {
        v.animate().cancel()
        v.animate().scaleX(1.12f).scaleY(1.12f).setDuration(110).setInterpolator(DecelerateInterpolator()).withEndAction {
            v.animate().scaleX(0.1f).scaleY(0.1f).alpha(0f).setDuration(190).setInterpolator(AccelerateInterpolator(1.4f))
                .withEndAction { then() }.start()
        }.start()
    }

    // ------------------------------------------------------------------ glyphs

    /** White line icons drawn from paths on a 24 unit grid (no launcher resources needed). */
    private class Glyph(private val kind: Int, private val size: Int) : Drawable() {

        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = 1.9f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val rect = RectF()
        private val path = Path()

        /** KIND_DEFAULT: house filled = this page is the default. */
        var on = false
            set(v) { if (field != v) { field = v; invalidateSelf() } }

        override fun getIntrinsicWidth() = size
        override fun getIntrinsicHeight() = size

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            val s = b.width() / 24f
            canvas.scale(s, s)
            when (kind) {
                KIND_WALLPAPER -> {
                    rect.set(3.2f, 4.2f, 20.8f, 19.8f)
                    canvas.drawRoundRect(rect, 3.6f, 3.6f, stroke)
                    canvas.drawCircle(8.6f, 9.4f, 1.7f, fill)
                    path.reset()
                    path.moveTo(3.6f, 17.4f)
                    path.lineTo(9.4f, 12.2f)
                    path.lineTo(13.1f, 15.6f)
                    path.lineTo(15.6f, 13.4f)
                    path.lineTo(20.4f, 17.8f)
                    canvas.drawPath(path, stroke)
                }
                KIND_SHAPE -> {
                    rect.set(4f, 4f, 20f, 20f)
                    canvas.drawRoundRect(rect, 6f, 6f, stroke)
                }
                KIND_GRID -> {
                    for (row in 0..2) for (col in 0..2) canvas.drawCircle(5.5f + col * 6.5f, 5.5f + row * 6.5f, 1.9f, fill)
                }
                KIND_WIDGETS -> {
                    rect.set(4f, 4f, 10.4f, 10.4f)
                    canvas.drawRoundRect(rect, 2f, 2f, stroke)
                    rect.set(4f, 13.6f, 10.4f, 20f)
                    canvas.drawRoundRect(rect, 2f, 2f, stroke)
                    rect.set(13.6f, 13.6f, 20f, 20f)
                    canvas.drawRoundRect(rect, 2f, 2f, stroke)
                    canvas.save()
                    canvas.rotate(45f, 16.8f, 7.2f)
                    rect.set(13.9f, 4.3f, 19.7f, 10.1f)
                    canvas.drawRoundRect(rect, 1.8f, 1.8f, stroke)
                    canvas.restore()
                }
                KIND_PAGES -> {
                    // two cards, the front one on top of the back one
                    rect.set(3.6f, 7.4f, 15.6f, 20.6f)
                    canvas.save()
                    canvas.clipOutRect(rect)
                    rect.set(8.4f, 3.4f, 20.4f, 16.6f)
                    canvas.drawRoundRect(rect, 2.6f, 2.6f, stroke)
                    canvas.restore()
                    rect.set(3.6f, 7.4f, 15.6f, 20.6f)
                    canvas.drawRoundRect(rect, 2.6f, 2.6f, stroke)
                }
                KIND_APPANIM -> {
                    // a window growing out of a small icon
                    rect.set(3.2f, 3.2f, 20.8f, 20.8f)
                    canvas.drawRoundRect(rect, 4.2f, 4.2f, stroke)
                    rect.set(6.2f, 14.2f, 10.6f, 18.6f)
                    canvas.drawRoundRect(rect, 1.4f, 1.4f, fill)
                    path.reset()
                    path.moveTo(11.8f, 12.4f)
                    path.lineTo(16.6f, 7.6f)
                    path.moveTo(12.6f, 7.6f)
                    path.lineTo(16.6f, 7.6f)
                    path.lineTo(16.6f, 11.6f)
                    canvas.drawPath(path, stroke)
                }
                KIND_TRANSITION -> {
                    // a page in the middle, the next pages turning away on both sides
                    rect.set(7.6f, 4.4f, 16.4f, 19.6f)
                    canvas.drawRoundRect(rect, 2.6f, 2.6f, stroke)
                    path.reset()
                    path.moveTo(4.6f, 8.2f)
                    path.lineTo(4.6f, 15.8f)
                    path.moveTo(2.4f, 9.8f)
                    path.lineTo(2.4f, 14.2f)
                    path.moveTo(19.4f, 8.2f)
                    path.lineTo(19.4f, 15.8f)
                    path.moveTo(21.6f, 9.8f)
                    path.lineTo(21.6f, 14.2f)
                    canvas.drawPath(path, stroke)
                }
                KIND_UNLOCK -> {
                    // a padlock with its shackle
                    rect.set(5.6f, 10.6f, 18.4f, 20.6f)
                    canvas.drawRoundRect(rect, 2.6f, 2.6f, stroke)
                    path.reset()
                    path.moveTo(8.6f, 10.6f)
                    path.lineTo(8.6f, 7.8f)
                    rect.set(8.6f, 3.4f, 15.4f, 10.2f)
                    path.arcTo(rect, 180f, 180f, false)
                    path.lineTo(15.4f, 10.6f)
                    canvas.drawPath(path, stroke)
                    canvas.drawCircle(12f, 15.4f, 1.3f, fill)
                }
                KIND_CLOSE -> {
                    canvas.drawLine(6.2f, 6.2f, 17.8f, 17.8f, stroke)
                    canvas.drawLine(17.8f, 6.2f, 6.2f, 17.8f, stroke)
                }
                KIND_PLUS -> {
                    canvas.drawLine(12f, 4.5f, 12f, 19.5f, stroke)
                    canvas.drawLine(4.5f, 12f, 19.5f, 12f, stroke)
                }
                KIND_DEFAULT -> {
                    path.reset()
                    path.moveTo(4f, 11.4f)
                    path.lineTo(12f, 4.2f)
                    path.lineTo(20f, 11.4f)
                    path.lineTo(18f, 11.4f)
                    path.lineTo(18f, 19.6f)
                    path.lineTo(6f, 19.6f)
                    path.lineTo(6f, 11.4f)
                    path.close()
                    stroke.pathEffect = CornerPathEffect(1.6f)
                    canvas.drawPath(path, if (on) fill else stroke)
                    stroke.pathEffect = null
                    if (!on) canvas.drawRoundRect(RectF(10.2f, 14f, 13.8f, 19.6f), 1f, 1f, stroke)
                }
                else -> {
                    path.reset()
                    for (k in 0..5) {
                        val a = Math.toRadians(-90.0 + 60.0 * k)
                        val x = (12.0 + 9.2 * cos(a)).toFloat()
                        val y = (12.0 + 9.2 * sin(a)).toFloat()
                        if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    path.close()
                    stroke.pathEffect = CornerPathEffect(2.6f)
                    canvas.drawPath(path, stroke)
                    stroke.pathEffect = null
                    canvas.drawCircle(12f, 12f, 3.3f, stroke)
                }
            }
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) {
            stroke.alpha = alpha
            fill.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            stroke.colorFilter = colorFilter
            fill.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    // ------------------------------------------------------------------ entry

    companion object {
        private const val TAG = "HomeEditBar"

        private const val KIND_WALLPAPER = 0
        private const val STYLES_PACKAGE = "com.thunder.styles"
        private const val KIND_WIDGETS = 1
        private const val KIND_SETTINGS = 2
        private const val KIND_PAGES = 3
        private const val KIND_CLOSE = 4
        private const val KIND_DEFAULT = 5
        private const val KIND_PLUS = 6
        private const val KIND_TRANSITION = 7
        private const val KIND_APPANIM = 8
        private const val KIND_GRID = 9
        private const val KIND_SHAPE = 10
        private const val KIND_UNLOCK = 11
        private const val VISIBLE_BUTTONS = 5 // buttons visible at once in the bar; more scroll sideways

        private val BLUE = Color.rgb(66, 133, 244)
        private val BLUE_TEXT = Color.rgb(138, 180, 255)
        private val TILE_COLORS = intArrayOf(
            Color.rgb(240, 150, 150), Color.rgb(232, 232, 150), Color.rgb(150, 226, 160), Color.rgb(150, 210, 240)
        )

        private const val PAGE_PREFS = "thunder_glass_home"
        private const val KEY_DEFAULT_SCREEN = "default_screen_id"

        // entrance
        private const val HOT_OUT_MS = 240f
        private const val CELL_DELAY = 90f
        private const val STAGGER = 45f
        private const val CELL_MS = 440f
        private const val START_RISE = 34f // dp
        private const val START_SCALE = 0.7f

        // the home screen stepping back (same idea as the folder open)
        private const val RECEDE_MS = 380f
        private const val RECEDE_BACK_MS = 320f
        private const val RECEDE_SCALE = 0.93f
        private const val RECEDE_DIM = 0.14f
        private const val PAGES_SCALE = 0.85f // workspace size while the page cards are open (tune: smaller = more room)
        private const val PAGES_LIFT = 34f // dp, only used until the real size is measured
        private const val PAGES_GAP = 14f // dp: free room between the home-screen card and the page cards
        private const val PAGES_TOP = 12f // dp: free room between the status bar and the home-screen card
        private const val PAGES_MAX = 0.86f // biggest size of the home-screen card
        private const val REORDER_HOLD_MS = 340L // hold a page card this long to lift it
        private const val OUT_MS = 300L // a removed page folds away (card + page)
        private const val FLIP_MS = 420L // the pages beside it glide into place
        private const val COVER_MIN = 0.78f // size of a card one step away from the middle (the middle one is 1)
        private const val SHAKE_G = 2.5f // force (in g) that counts as one shake hit
        private const val SHAKE_HITS = 3 // hits within a second = a shake
        private const val BTN_DP = 30f // home / close discs inside the capsule above a page card
        private const val CAPSULE_PAD = 3f // dp around them inside the capsule
        private const val GHOST_OVERLAP = 14f // dp: neighbour pages are drawn this far into the launcher's own area, so no gap
        // iOS sheet curve: fast start, long soft landing (used for every move in the page cards)
        private val IOS = PathInterpolator(0.32f, 0.72f, 0f, 1f)

        // x badges
        private const val BADGE_DELAY = 200f
        private const val BADGE_MS = 380f
        private const val BADGE_OUT_MS = 160f
        private const val BADGE_R = 11.5f // dp
        private const val HIT_R = 25f // dp
        private val BADGE_SPRING = OvershootInterpolator(2.2f)

        // exit
        private const val LEAVE_MS = 200f
        private const val LEAVE_STAGGER = 28f
        private const val LEAVE_SINK = 26f // dp
        private const val LEAVE_SCALE = 0.82f
        private const val HOT_BACK_DELAY = 70f
        private const val HOT_BACK_MS = 380f

        private val RECEDE = DecelerateInterpolator(1.8f)
        private val RECEDE_BACK = DecelerateInterpolator(1.4f)
        private val HOT_OUT = AccelerateInterpolator(1.4f)
        private val SPRING = OvershootInterpolator(1.25f)
        private val FADE = DecelerateInterpolator(1.4f)
        private val LEAVE = AccelerateInterpolator(1.3f)
        private val HOT_BOUNCE = OvershootInterpolator(0.9f)

        private val WIDGET_SHEETS = arrayOf(
            "com.android.launcher3.widget.picker.WidgetsFullSheet",
            "com.android.launcher3.widget.WidgetsFullSheet"
        )

        @Volatile
        private var current: HomeEditBar? = null

        /** true = handled (shown or already open), false = host should show its stock popup. */
        fun show(activity: Activity, hotseat: View?): Boolean {
            if (!ModulePrefs.boolean("home_edit_bar", true)) return false
            UnlockSettle.cancel() // icons back in place before the edit bar takes the dock
            val open = current
            if (open != null) {
                if (open.activity === activity && !open.closing) {
                    open.reShown = true // long-press on empty space while it is open: just keep it
                    return true
                }
                open.finish() // an older one still sinking away: end it so the dock state is clean
            }
            val bar = HomeEditBar(activity, hotseat)
            current = bar
            val ok = try {
                bar.build()
            } catch (t: Throwable) {
                GlassLog.e("home edit bar failed", t)
                false
            }
            if (!ok) {
                bar.finish()
                current = null
            } else {
                bar.refreshBackGesture()
            }
            return ok
        }

        @Volatile
        private var stripOnly = -1
        private val mainHandler = Handler(Looper.getMainLooper())

        /** Only [screenId] may be stripped as an empty page for the next moments (-1 = no limit, the launcher's own rule). */
        fun holdStrip(screenId: Int) {
            stripOnly = if (screenId > 0) screenId else -1
            mainHandler.removeCallbacksAndMessages(STRIP_TOKEN)
            if (stripOnly >= 0) mainHandler.postAtTime({ stripOnly = -1 }, STRIP_TOKEN, android.os.SystemClock.uptimeMillis() + 2200L)
        }

        /** Workspace.canRemoveEmptyScreen (smali): may the launcher strip this empty page now? */
        fun canStrip(screenId: Int): Boolean = stripOnly < 0 || stripOnly == screenId

        private val STRIP_TOKEN = Any()
        private val returnHooked = java.util.WeakHashMap<Activity, Boolean>()

        /**
         * Coming back to the launcher from an app (swipe up, Home, Back) opens the default page, like on the OEM launcher.
         * Done on onStart, before the home screen is visible, with no animation. Not done when the screen was only switched
         * off, or when the launcher was left from the edit bar (Settings / uninstall opened from it).
         */
        fun installReturnToDefault(ws: View) {
            var ctx: Context? = ws.context
            while (ctx is android.content.ContextWrapper && ctx !is Activity) ctx = ctx.baseContext
            val activity = ctx as? Activity ?: return
            // swipe-up Home on the launcher itself: always watched
            installHomeGestureWatcher(activity, ws)
            // Coming back from an app keeps the page you left (like the OEM launcher). Only when the person turns it on
            // (settings key home_return_default = 1) the default page opens on return as well.
            if (!ModulePrefs.boolean("home_return_default", false)) return
            if (returnHooked.put(activity, true) != null) return
            var away = false
            var skip = false
            activity.application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(a: Activity, s: Bundle?) {}
                override fun onActivityStarted(a: Activity) {
                    if (a !== activity) return
                    val go = away
                    away = false
                    GlassLog.i("default page: launcher started, came from an app=$go")
                    if (go) {
                        Guard.run(TAG, Unit) { openDefaultNow(ws) }
                        // the launcher may put its own page back right after: ONE more look (only moves if it is wrong and idle)
                        ws.postDelayed({ Guard.run(TAG, Unit) { settleOnDefault(ws, false, "return from app, check") } }, 250L)
                    }
                }
                override fun onActivityResumed(a: Activity) {}
                override fun onActivityPaused(a: Activity) {
                    if (a === activity && isShown()) skip = true
                }
                override fun onActivityStopped(a: Activity) {
                    if (a !== activity) return
                    val pm = a.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                    away = !skip && (pm?.isInteractive != false)
                    skip = false
                }
                override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
                override fun onActivityDestroyed(a: Activity) {
                    if (a === activity) {
                        try {
                            a.application.unregisterActivityLifecycleCallbacks(this)
                        } catch (_: Throwable) {
                        }
                        returnHooked.remove(a)
                    }
                }
            })
        }

        private val gestureHooked = java.util.WeakHashMap<Activity, Boolean>()

        /**
         * Swipe-up Home on the launcher itself (Hint -> Normal): the launcher only calls its own "go to default page" for
         * some presses, so from some pages nothing moved. This watches the state changes and always brings the chosen
         * default page up, from ANY page (the same as an OEM launcher does).
         */
        private fun installHomeGestureWatcher(activity: Activity, ws: View) {
            if (gestureHooked.put(activity, true) != null) return
            try {
                val sm = activity.call("getStateManager") ?: return
                val iface = Class.forName("com.android.launcher3.statemanager.StateManager\$StateListener", false, activity.classLoader)
                var hintAt = 0L // when the swipe-up hint began; 0 = none (or the swipe turned into something else)
                val proxy = java.lang.reflect.Proxy.newProxyInstance(activity.classLoader, arrayOf(iface)) { self, m, args ->
                    when (m.name) {
                        "equals" -> return@newProxyInstance self === args?.firstOrNull()
                        "hashCode" -> return@newProxyInstance System.identityHashCode(self)
                        "toString" -> return@newProxyInstance "ThunderHomeGestureWatcher"
                    }
                    if (m.name == "onStateTransitionStart" || m.name == "onStateTransitionComplete") {
                        val name = args?.firstOrNull()?.toString() ?: ""
                        val now = android.os.SystemClock.uptimeMillis()
                        when {
                            name.equals("Hint", true) -> hintAt = now
                            // Hint -> Normal straight away = swipe Home. Anything else in between (Recents / Overview, All apps,
                            // a folder ...) is another gesture and must not move the page.
                            name.equals("Normal", true) -> {
                                if (m.name == "onStateTransitionStart" && hintAt != 0L && now - hintAt < 2500L) {
                                    hintAt = 0L
                                    // ONE move, a moment after the launcher's own handling
                                    ws.postDelayed({ Guard.run(TAG, Unit) { settleOnDefault(ws, true, "home gesture") } }, 70L)
                                } else if (m.name == "onStateTransitionStart") {
                                    hintAt = 0L
                                }
                            }
                            else -> hintAt = 0L
                        }
                    }
                    null
                }
                sm.call("addStateListener", proxy)
                GlassLog.i("default page: home gesture watcher installed")
            } catch (t: Throwable) {
                gestureHooked.remove(activity)
                GlassLog.e("default page: home gesture watcher failed", t)
            }
        }

        /**
         * Brings the chosen default page up ONCE (no repeats, no fighting the user): skipped when the edit bar is open, no
         * default is chosen, the home screen is in a special state, a finger is on it, or we are already there.
         */
        fun settleOnDefault(ws: View, animated: Boolean, why: String): Boolean {
            if (isShown()) return false
            var ctx: Context? = ws.context
            while (ctx is android.content.ContextWrapper && ctx !is Activity) ctx = ctx.baseContext
            val activity = ctx as? Activity ?: return false
            if (defaultScreenId(activity) < 0) return false
            if (ws.call("workspaceInModalState") == true) return false
            if (ws.call("isHandlingTouch") == true) return false
            val idx = defaultPageIndexOf(ws)
            val next = (ws.call("getNextPage") as? Int) ?: return false
            GlassLog.i("default page: $why now=$next target=$idx")
            if (next == idx) return false
            if (animated) goToPageSure(ws, idx) else ws.call("setCurrentPage", idx)
            return true
        }

        private fun openDefaultNow(ws: View) {
            val act = ws.context
            var ctx: Context? = act
            while (ctx is android.content.ContextWrapper && ctx !is Activity) ctx = ctx.baseContext
            val activity = ctx as? Activity ?: return
            if (defaultScreenId(activity) < 0) return // none chosen: leave the page as it is
            if (ws.call("workspaceInModalState") == true) return
            val idx = defaultPageIndexOf(ws)
            val now = (ws.call("getNextPage") as? Int) ?: (ws.call("getCurrentPage") as? Int) ?: return
            GlassLog.i("default page: return to home, now=$now target=$idx")
            if (idx != now) ws.call("setCurrentPage", idx)
        }

        /**
         * Scroll to page [idx] from ANY page (also over several pages, e.g. 1 -> 3). The launcher's snapToPage answers false
         * when it refuses (a scroll still running, page not laid out yet): then jump there without animation instead of
         * staying where we are.
         */
        fun goToPageSure(ws: View, idx: Int) {
            if (idx < 0) return
            val ok = ws.call("snapToPage", idx) as? Boolean
            if (ok == false) {
                GlassLog.i("default page: snapToPage($idx) refused, jumping")
                ws.call("setCurrentPage", idx)
            }
        }

        /** Screen id chosen with "Default page", -1 = none (the launcher's own first page stays the default). */
        fun defaultScreenId(activity: Activity): Int =
            activity.getSharedPreferences(PAGE_PREFS, Context.MODE_PRIVATE).getInt(KEY_DEFAULT_SCREEN, -1)

        /**
         * Home pressed while already on the home screen: the launcher scrolls to its first page, a moment later this scrolls
         * on to the chosen default page (same "already on home" test as the launcher's own onNewIntent).
         */
        fun moveToDefaultPage(activity: Activity, intent: Intent?) {
            GlassLog.i("default page: onNewIntent action=${intent?.action} focus=${activity.hasWindowFocus()}")
            if (intent == null || Intent.ACTION_MAIN != intent.action) return
            GlassLog.i("default page: MAIN intent seen")
            val broughtToFront = (intent.flags and Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT) == Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT
            if (!activity.hasWindowFocus() || broughtToFront) return
            val id = defaultScreenId(activity)
            GlassLog.i("default page: Home intent, saved screen id=$id focus=${activity.hasWindowFocus()} flags=${intent.flags}")
            if (id < 0) return
            val ws = activity.call("getWorkspace") as? View ?: return
            // The launcher is already scrolling to its first page when this runs, so getCurrentPage() still reports the OLD
            // page: compare with getNextPage() (where the scroll is heading) and look again a bit later in case the
            // launcher's own scroll / state animation lands after the first try.
            // ONE move, a moment after the launcher's own handling (no second / third tries)
            ws.postDelayed({ Guard.run(TAG, Unit) { settleOnDefault(ws, true, "home pressed") } }, 70L)
        }

        /** Page index of the chosen default page (0 when none is chosen or it no longer exists). */
        fun defaultPageIndexOf(ws: View): Int {
            val id = ws.context.getSharedPreferences(PAGE_PREFS, Context.MODE_PRIVATE).getInt(KEY_DEFAULT_SCREEN, -1)
            if (id < 0) return 0
            val idx = (ws.call("getPageIndexForScreenId", id) as? Int) ?: -1
            GlassLog.i("default page: default screen id=$id -> index=$idx, now on ${(ws.call("getNextPage") as? Int)}")
            return if (idx >= 0) idx else 0
        }

        private val openedOnDefault = java.util.WeakHashMap<View, Boolean>()

        /** First bind of a workspace (cold start): open on the chosen default page instead of page 0. */
        fun openOnDefaultPage(ws: View) {
            if (openedOnDefault.put(ws, true) != null) return
            val go = Runnable {
                Guard.run(TAG, Unit) {
                    val idx = defaultPageIndexOf(ws)
                    val now = (ws.call("getNextPage") as? Int) ?: 0
                    if (idx > 0 && now == 0 && !isShown()) ws.call("setCurrentPage", idx)
                }
            }
            go.run()
            ws.postDelayed(go, 400L) // the launcher may still put the first page back right after the bind
        }

        fun dismissCurrent(animated: Boolean) {
            current?.dismiss(animated)
        }

        fun isShown(): Boolean = current?.let { !it.closing } ?: false
    }
}
