package com.thunder.glass

import android.app.Activity
import android.appwidget.AppWidgetHostView
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.SurfaceControlViewHost
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import java.util.WeakHashMap

/**
 * Thunder widgets on the home screen, live. The launcher places a widget of the page app's HomeWidgetProvider (a picture, as a
 * fallback). Over each such widget this puts a SurfaceView, and the page app draws the REAL card into it (SurfaceControlViewHost):
 * the same views as on the Smart page, animated and tappable, drawn by the other process, so the launcher's UI thread does no work.
 * Where the surface can't be made the picture underneath stays.
 */
internal object ThunderHomeCards {

    private const val TAG = "ThunderHomeCards"
    private const val PKG = "com.thunder.smartpage"
    private const val CARD_PROVIDER = "$PKG.HomeWidgetProvider"
    private const val GLASS_CLOCK = "$PKG.LiquidGlassClockWidget"
    private const val NOW_PLAYING = "$PKG.NowPlayingWidget"

    /** Now playing widgets that got the engine's glass (the widget then leaves its own slab out). */
    private val musicGlass = WeakHashMap<AppWidgetHostView, Boolean>()

    private class Card(val widgetId: Int, val surface: SurfaceView) {
        var w = 0
        var h = 0
        var started = false
        var live = false
        var held = false // finger resting on it (long press): the picture is shown so the launcher drags a normal view
        var shown = false
        var downX = 0f
        var downY = 0f
        var hold: Runnable? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val cards = WeakHashMap<View, Card>()
    private val watched = WeakHashMap<Activity, Boolean>()
    private var scheduled = false

    /** Liquid glass clocks on the workspace -> what was last reported to each (x,y,w,h,screen,wallpaper offset). */
    private val glassClocks = WeakHashMap<AppWidgetHostView, String>()
    private val reporter = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** The live surfaces' layers: the glass backdrop capture leaves them out (a surface fed by another process inside a capture that runs
     *  every frame is what stalled the launcher). Read on the capture thread. */
    private val excluded = java.util.concurrent.CopyOnWriteArrayList<android.view.SurfaceControl>()

    fun collectExcluded(out: MutableCollection<android.view.SurfaceControl>) {
        for (sc in excluded) if (sc.isValid) out.add(sc)
    }

    private fun refreshExcluded() {
        val now = ArrayList<android.view.SurfaceControl>()
        for (c in cards.values) {
            val sc = try { c.surface.surfaceControl } catch (_: Throwable) { null }
            if (sc != null && sc.isValid) now += sc
        }
        excluded.clear()
        excluded.addAll(now)
    }

    /** Once per launcher activity: looks for our widgets whenever the workspace is laid out. */
    fun install(a: Activity) {
        if (watched.put(a, true) != null) return
        val ws = a.call("getWorkspace") as? View ?: return
        ws.viewTreeObserver.addOnGlobalLayoutListener { requestScan(a) }
        // every drawn frame: a surface does not follow the page's transform / alpha, so it is only shown on a page at rest
        ws.viewTreeObserver.addOnPreDrawListener {
            try { for ((hv, c) in cards) if (c.live) apply(ws, hv as ViewGroup, c) } catch (t: Throwable) { GlassLog.e("$TAG: update failed", t) }
            try { if (glassClocks.isNotEmpty()) reportGlassClocks(a, ws) } catch (t: Throwable) { GlassLog.e("$TAG: glass clock report failed", t) }
            try { if (glassClocks.isNotEmpty()) GlassClockMotion.track(ws, glassClocks.keys.toList()) } catch (t: Throwable) { GlassLog.e("$TAG: glass clock motion failed", t) }
            true
        }
        GlassClockMotion.install(a) { glassClocks.keys.toList() }
        requestScan(a)
    }

    /** The page app (re)connected: every card it drew is gone, draw them again. */
    fun reset() {
        cards.entries.toList().forEach { (hv, c) -> drop(hv as? ViewGroup, c) }
        cards.clear()
        watched.keys.toList().forEach { requestScan(it) }
    }

    private fun requestScan(a: Activity) {
        if (scheduled) return
        scheduled = true
        main.postDelayed({ scheduled = false; try { scan(a) } catch (t: Throwable) { GlassLog.e("$TAG: scan failed", t) } }, 60L)
    }

    /** Off by default: with the live surface on, the launcher's render thread looped on new ImageReaders and the launcher hung (ANR). */
    private fun enabled(a: Activity) =
        android.provider.Settings.System.getInt(a.contentResolver, "thunder_glass_live_cards", 0) == 1

    private fun scan(a: Activity) {
        val ws = a.call("getWorkspace") as? ViewGroup ?: return
        val found = ArrayList<AppWidgetHostView>()
        val clocks = ArrayList<AppWidgetHostView>()
        val music = ArrayList<AppWidgetHostView>()
        collect(ws, found, clocks, music, 0)
        for (hv in music) {
            glassMusic(a, hv)
            if (musicGlass[hv] == true) NowPlayingSeekGlow.attach(hv) else NowPlayingSeekGlow.detach(hv)
        }
        glassClocks.keys.retainAll(clocks.toSet())
        for (hv in clocks) if (!glassClocks.containsKey(hv)) glassClocks[hv] = ""
        if (clocks.isNotEmpty()) reportGlassClocks(a, ws)
        if (!enabled(a)) {
            // switched off (or never on): take any surface away so the picture shows
            cards.entries.toList().forEach { (hv, c) -> drop(hv as? ViewGroup, c); SmartPage.releaseCard(c.widgetId) }
            cards.clear()
            excluded.clear()
            return
        }
        for (hv in found) {
            val c = cards[hv]
            if (c == null) create(a, hv) else if (c.live) apply(ws, hv, c)
        }
        refreshExcluded()
    }

    private fun collect(
        v: View,
        cardsOut: MutableList<AppWidgetHostView>,
        clocksOut: MutableList<AppWidgetHostView>,
        musicOut: MutableList<AppWidgetHostView>,
        depth: Int
    ) {
        if (depth > 5) return
        if (v is AppWidgetHostView) {
            when (v.appWidgetInfo?.provider?.className) {
                CARD_PROVIDER -> cardsOut += v
                GLASS_CLOCK -> clocksOut += v
                NOW_PLAYING -> musicOut += v
            }
            return
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i), cardsOut, clocksOut, musicOut, depth + 1)
    }

    /**
     * Now playing: the engine's own live glass behind the widget ("music_widget" surface: blur 12, refraction / reflection / rim /
     * shadow 200, tint 5, saturation 130 unless set), shaped as the widget's rounded slab, and the widget told to drop its picture slab.
     */
    private fun glassMusic(a: Activity, hv: AppWidgetHostView) {
        val on = GlassConfig.active(PrefKeys.MUSIC_WIDGET)
        if (musicGlass[hv] == on) return
        if (!on) {
            // glass off: the widget draws its own slab again
            if (musicGlass[hv] == true) GlassEngine.detach(hv)
            musicGlass[hv] = false
            reportMusicGlass(a, hv.appWidgetId, false)
            return
        }
        val d = hv.resources.displayMetrics.density
        hv.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 28f * d
            setColor(android.graphics.Color.TRANSPARENT)
        }
        hv.clipToOutline = true
        GlassEngine.attach(hv, PrefKeys.MUSIC_WIDGET)
        musicGlass[hv] = true
        reportMusicGlass(a, hv.appWidgetId, true)
    }

    private fun reportMusicGlass(a: Activity, id: Int, on: Boolean) {
        val mgr = android.appwidget.AppWidgetManager.getInstance(a)
        reporter.execute {
            try { mgr.updateAppWidgetOptions(id, android.os.Bundle().apply { putBoolean("thunder_glass", on) }) } catch (t: Throwable) {
                GlassLog.e("$TAG: music glass option for $id failed", t)
            }
        }
    }

    /**
     * Tells each liquid glass clock where it sits on the screen and how far the wallpaper is scrolled on its page, so the page app
     * can bend the right part of the wallpaper. Only for a page at rest, and only when something changed (a binder call then).
     */
    private fun reportGlassClocks(a: Activity, ws: View) {
        if (!ws.isShown || ws.alpha < 0.99f || kotlin.math.abs(ws.scaleX - 1f) > 0.005f) return
        val root = ws.rootView
        val loc = IntArray(2)
        for ((hv, last) in glassClocks.entries.toList()) {
            if (!hv.isAttachedToWindow || hv.width <= 0) continue
            if (hv.scaleX != 1f || hv.scaleY != 1f || hv.translationY != 0f) continue // mid-entrance: the rect would be off
            var page: View = hv
            while (page.parent !== ws) page = page.parent as? View ?: break
            if (page.parent !== ws) continue
            val off = (page.left + page.width / 2f) - (ws.scrollX + ws.width / 2f)
            if (kotlin.math.abs(off) >= 2f) continue
            hv.getLocationOnScreen(loc)
            val wpX = (ws.field("mWallpaperOffset")?.call("wallpaperOffsetForScroll", ws.scrollX) as? Float) ?: 0.5f
            val key = "${loc[0]},${loc[1]},${hv.width},${hv.height},${root.width},${root.height},${(wpX * 1000).toInt()}"
            if (key == last) continue
            glassClocks[hv] = key
            val id = hv.appWidgetId
            val opts = android.os.Bundle().apply {
                putIntArray("thunder_rect", intArrayOf(loc[0], loc[1], hv.width, hv.height))
                putIntArray("thunder_screen", intArrayOf(root.width, root.height))
                putFloat("thunder_wp_x", wpX)
            }
            val mgr = android.appwidget.AppWidgetManager.getInstance(a)
            // merged into the widget's options by the system, which sends the provider onAppWidgetOptionsChanged
            reporter.execute { try { mgr.updateAppWidgetOptions(id, opts) } catch (t: Throwable) { GlassLog.e("$TAG: options for $id failed", t) } }
        }
    }

    private fun create(a: Activity, hv: AppWidgetHostView) {
        if (!SmartPage.isConnected()) return // retried when the page app connects (reset)
        val id = hv.appWidgetId
        if (id <= 0) return
        val sv = SurfaceView(a)
        sv.setZOrderMediaOverlay(true)
        // Android 14+: hiding the view keeps the surface, so it does not get rebuilt after every swipe
        if (android.os.Build.VERSION.SDK_INT >= 34) sv.call("setSurfaceLifecycle", 2)
        sv.holder.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
        sv.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(holder: android.view.SurfaceHolder) { refreshExcluded() }
            override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: android.view.SurfaceHolder) { main.post { refreshExcluded() } }
        })
        val c = Card(id, sv)
        cards[hv] = c
        touches(c)
        hv.addView(sv, FrameLayout.LayoutParams(-1, -1))
        sv.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ -> onSize(a, c, r - l, b - t) }
        sv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                // never remove the view from inside its own detach: the view is still in the parent then, removeView detaches it
                // again, which calls this again, thousands deep (this hung the launcher)
                v.removeOnAttachStateChangeListener(this)
                if (cards[hv] === c) { cards.remove(hv); SmartPage.releaseCard(c.widgetId) }
                main.post { if (sv.parent === hv) hv.removeView(sv) }
            }
        })
        GlassLog.i("$TAG: live card for widget $id")
    }

    private fun onSize(a: Activity, c: Card, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (c.started) {
            if (w != c.w || h != c.h) { c.w = w; c.h = h; SmartPage.resizeCard(c.widgetId, w, h) }
            return
        }
        val token = c.surface.call("getHostToken") as? IBinder ?: return
        c.started = true
        c.w = w
        c.h = h
        val display = a.display?.displayId ?: 0
        Thread {
            val pkg = SmartPage.attachCard(c.widgetId, token, display, w, h)
            main.post {
                if (pkg == null) { GlassLog.i("$TAG: no card for widget ${c.widgetId}, the picture stays"); c.started = false; return@post }
                try {
                    c.surface.setChildSurfacePackage(pkg)
                    c.live = true
                    refreshExcluded()
                    c.surface.invalidate() // the next frame swaps the picture for the card
                } catch (t: Throwable) {
                    GlassLog.e("$TAG: surface package failed", t)
                }
            }
        }.start()
    }

    /** The surface is behind the launcher window, so the card never gets touches itself: taps are passed on to the page app.
     *  Long press and page swipes stay with the launcher (it cancels this view's gesture). */
    private fun touches(c: Card) {
        val sv = c.surface
        sv.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    c.downX = e.x
                    c.downY = e.y
                    c.hold?.let { main.removeCallbacks(it) }
                    val r = Runnable { c.held = true; sv.rootView.invalidate() }
                    c.hold = r
                    main.postDelayed(r, (android.view.ViewConfiguration.getLongPressTimeout() * 0.6f).toLong())
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    c.hold?.let { main.removeCallbacks(it) }
                    if (c.held) main.postDelayed({ c.held = false; sv.rootView.invalidate() }, 1200L)
                }
            }
            false
        }
        sv.setOnClickListener { if (c.live) SmartPage.tapCard(c.widgetId, c.downX, c.downY) }
    }

    /** Live card only while its page is the one at rest and the home screen is not scaled / faded; otherwise the picture. */
    private fun apply(ws: View, hv: ViewGroup, c: Card) {
        var page: View = hv
        while (page.parent !== ws) page = page.parent as? View ?: return
        val off = (page.left + page.width / 2f) - (ws.scrollX + ws.width / 2f)
        val show = !c.held && !menuOpen(ws) && kotlin.math.abs(off) < 2f && ws.isShown && ws.alpha > 0.99f && kotlin.math.abs(ws.scaleX - 1f) < 0.005f
        val want = if (show) View.VISIBLE else View.INVISIBLE
        if (c.surface.visibility != want) c.surface.visibility = want
        val picture = if (show) View.INVISIBLE else View.VISIBLE
        for (i in 0 until hv.childCount) {
            val v = hv.getChildAt(i)
            if (v !== c.surface && v.visibility != picture) v.visibility = picture
        }
        if (c.shown != show) { c.shown = show; refreshExcluded() }
    }

    /** The widget's long press menu or resize frame is up (both are added to the drag layer, the workspace's parent). */
    private fun menuOpen(ws: View): Boolean {
        val layer = ws.parent as? ViewGroup ?: return false
        for (i in 0 until layer.childCount) {
            val v = layer.getChildAt(i)
            if (v.visibility != View.VISIBLE) continue
            val n = v.javaClass.name
            if (n.contains("ResizeFrame") || n.contains("PopupContainer")) return true
        }
        return false
    }

    private fun drop(hv: ViewGroup?, c: Card) {
        try { hv?.removeView(c.surface) } catch (_: Throwable) { }
    }
}
