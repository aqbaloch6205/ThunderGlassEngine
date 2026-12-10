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

    private class Card(val widgetId: Int, val surface: SurfaceView) {
        var w = 0
        var h = 0
        var started = false
        var live = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val cards = WeakHashMap<View, Card>()
    private val watched = WeakHashMap<Activity, Boolean>()
    private var scheduled = false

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
        if (!enabled(a)) {
            // switched off (or never on): take any surface away so the picture shows
            cards.entries.toList().forEach { (hv, c) -> drop(hv as? ViewGroup, c); SmartPage.releaseCard(c.widgetId) }
            cards.clear()
            excluded.clear()
            return
        }
        val found = ArrayList<AppWidgetHostView>()
        collect(ws, found, 0)
        for (hv in found) {
            val c = cards[hv]
            if (c == null) create(a, hv) else if (c.live) hideOthers(hv, c.surface)
        }
        refreshExcluded()
    }

    private fun collect(v: View, out: MutableList<AppWidgetHostView>, depth: Int) {
        if (depth > 5) return
        if (v is AppWidgetHostView) {
            if (v.appWidgetInfo?.provider?.packageName == PKG) out += v
            return
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i), out, depth + 1)
    }

    private fun create(a: Activity, hv: AppWidgetHostView) {
        if (!SmartPage.isConnected()) return // retried when the page app connects (reset)
        val id = hv.appWidgetId
        if (id <= 0) return
        val sv = SurfaceView(a)
        sv.setZOrderMediaOverlay(true)
        sv.holder.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
        sv.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(holder: android.view.SurfaceHolder) { refreshExcluded() }
            override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: android.view.SurfaceHolder) { main.post { refreshExcluded() } }
        })
        val c = Card(id, sv)
        cards[hv] = c
        hv.addView(sv, FrameLayout.LayoutParams(-1, -1))
        sv.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ -> onSize(a, c, r - l, b - t) }
        sv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                if (cards[hv] === c) { cards.remove(hv); SmartPage.releaseCard(c.widgetId) }
                try { hv.removeView(sv) } catch (_: Throwable) { }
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
                    (c.surface.parent as? ViewGroup)?.let { hideOthers(it, c.surface) }
                } catch (t: Throwable) {
                    GlassLog.e("$TAG: surface package failed", t)
                }
            }
        }.start()
    }

    /** The live card replaces the picture: the widget's own content stays but is not drawn. */
    private fun hideOthers(hv: ViewGroup, keep: View) {
        for (i in 0 until hv.childCount) {
            val v = hv.getChildAt(i)
            if (v !== keep && v.visibility == View.VISIBLE) v.visibility = View.INVISIBLE
        }
    }

    private fun drop(hv: ViewGroup?, c: Card) {
        try { hv?.removeView(c.surface) } catch (_: Throwable) { }
    }
}
