package com.thunder.glass

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.call
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * "Smart page" = the -1 page, now a separate system app (com.thunder.smartpage, repo ThunderSmartPage).
 * This file is only the launcher side: it sees the swipe on the first home page and forwards it over a tiny Binder protocol;
 * the page itself (opaque full-screen window, all views, search, tiles) lives and draws in the other process.
 * If the app is not installed the swipe does nothing (stock behaviour). Setting `thunder_glass_smart_page` (default 1, 0 = off).
 */
internal object SmartPage {

    private const val TAG = "SmartPage"
    private const val SETTING = "thunder_glass_smart_page"
    private const val PKG = "com.thunder.smartpage"
    private const val CLS = "com.thunder.smartpage.PageService"
    private const val DESC = "com.thunder.smartpage.IPage"
    private const val CB_DESC = "com.thunder.smartpage.IPageCallback"
    private const val BEGIN = 1
    private const val SCROLL = 2
    private const val END = 3
    private const val CLOSE = 4
    private const val RECORD = 5
    private const val CB_PROGRESS = 1
    private const val CB_OPENED = 2
    private const val CB_CLOSED = 3
    private const val PARALLAX = 0.25f // how far the home screen slides right while the page opens (fraction of width)
    private const val PENDING_FILE = "thunder_glass_smart"
    private const val PENDING_KEY = "pending_recent"

    private val installed = WeakHashMap<Activity, Boolean>()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var remote: IBinder? = null
    private var binding = false
    @Volatile private var showing = false
    private var host: Activity? = null

    fun isShowing(): Boolean = showing

    fun dismissCurrent(animated: Boolean) {
        if (showing) send(CLOSE, true) { it.writeInt(if (animated) 1 else 0) }
    }

    // ------------------------------------------------------------------ binder

    private fun send(code: Int, oneway: Boolean, write: (Parcel) -> Unit = {}): Int {
        val r = remote ?: return -1
        val data = Parcel.obtain()
        val reply = if (oneway) null else Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESC)
            write(data)
            r.transact(code, data, reply, if (oneway) IBinder.FLAG_ONEWAY else 0)
            if (reply != null) {
                reply.readException()
                reply.readInt()
            } else 1
        } catch (t: Throwable) {
            GlassLog.d("smart page: transact $code failed: $t")
            -1
        } finally {
            data.recycle()
            reply?.recycle()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binding = false
            remote = service
            try {
                service.linkToDeath({ remote = null; main.post { resetHome() } }, 0)
            } catch (_: Throwable) {
            }
            flushPending()
            GlassLog.d("smart page: connected")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            remote = null
            main.post { resetHome() }
        }

        override fun onBindingDied(name: ComponentName) {
            remote = null
            binding = false
        }

        override fun onNullBinding(name: ComponentName) {
            binding = false
        }
    }

    private fun ensureBound(context: Context) {
        if (remote != null || binding) return
        try {
            binding = context.applicationContext.bindService(
                Intent().setComponent(ComponentName(PKG, CLS)), connection, Context.BIND_AUTO_CREATE
            )
            if (!binding) GlassLog.d("smart page: app $PKG is not installed")
        } catch (t: Throwable) {
            binding = false
        }
    }

    /** the page tells us how far it is open (we move the home screen a little) and when it is gone */
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code < CB_PROGRESS || code > CB_CLOSED) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(CB_DESC)
            when (code) {
                CB_PROGRESS -> {
                    val p = data.readFloat()
                    main.post { parallax(p) }
                }
                CB_OPENED -> {}
                CB_CLOSED -> main.post { resetHome() }
            }
            return true
        }
    }

    private fun parallax(p: Float) {
        val a = host ?: return
        val ws = a.call("getWorkspace") as? View ?: return
        ws.translationX = p * ws.width * PARALLAX
    }

    private fun resetHome() {
        showing = false
        val a = host ?: return
        (a.call("getWorkspace") as? View)?.translationX = 0f
    }

    // ------------------------------------------------------------------ install

    /** Once per launcher activity (safe to call many times). */
    fun install(workspace: View) {
        var ctx: Context? = workspace.context
        while (ctx is android.content.ContextWrapper && ctx !is Activity) ctx = ctx.baseContext
        val activity = ctx as? Activity ?: return
        if (installed.put(activity, true) != null) return
        val window = activity.window ?: return
        host = activity
        ensureBound(activity)
        window.callback = Gesture(activity, window.callback)
        activity.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, s: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) { if (a === activity && showing) { send(CLOSE, true) { it.writeInt(0) }; resetHome() } }
            override fun onActivityStopped(a: Activity) { if (a === activity && showing) { send(CLOSE, true) { it.writeInt(0) }; resetHome() } }
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
            override fun onActivityDestroyed(a: Activity) { if (a === activity) { if (showing) send(CLOSE, true) { it.writeInt(0) }; resetHome(); host = null } }
        })
    }

    // ------------------------------------------------------------------ recent apps (opened from the home screen)

    /** BubbleTextView.performClick: tell the page app (kept in a small queue if it is not connected yet). */
    fun onIconClick(view: View) {
        val pkg = view.tag.call("getTargetPackage") as? String ?: return
        if (remote != null && send(RECORD, true) { it.writeString(pkg) } >= 0) return
        val prefs = view.context.getSharedPreferences(PENDING_FILE, Context.MODE_PRIVATE)
        val list = (prefs.getString(PENDING_KEY, "") ?: "").split(',').filter { it.isNotEmpty() && it != pkg }.toMutableList()
        list.add(0, pkg)
        while (list.size > 8) list.removeAt(list.size - 1)
        prefs.edit().putString(PENDING_KEY, list.joinToString(",")).apply()
        ensureBound(view.context)
    }

    private fun flushPending() {
        val a = host ?: return
        val prefs = a.getSharedPreferences(PENDING_FILE, Context.MODE_PRIVATE)
        val list = (prefs.getString(PENDING_KEY, "") ?: "").split(',').filter { it.isNotEmpty() }
        if (list.isEmpty()) return
        list.reversed().forEach { pkg -> send(RECORD, true) { it.writeString(pkg) } }
        prefs.edit().remove(PENDING_KEY).apply()
    }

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
                        val w = activity.window.decorView.width.toFloat().coerceAtLeast(1f)
                        send(SCROLL, true) { it.writeFloat((e.rawX - startX) / w) }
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
                        // the home screen has not seen this swipe as a scroll yet: cancel it so it lets go, then the page follows
                        val cancel = MotionEvent.obtain(e)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        base.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        host = activity
                        val ok = send(BEGIN, false) { it.writeStrongBinder(callback) } == 1
                        owning = ok
                        showing = ok
                        startX = e.rawX
                        candidate = false
                        return ok
                    }
                    return false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val was = owning
                    if (was) {
                        vt?.addMovement(e)
                        vt?.computeCurrentVelocity(1000)
                        val vx = vt?.xVelocity ?: 0f
                        val cancelled = e.actionMasked == MotionEvent.ACTION_CANCEL
                        send(END, true) { it.writeFloat(vx); it.writeInt(if (cancelled) 1 else 0) }
                    }
                    owning = false
                    candidate = false
                    vt?.recycle()
                    vt = null
                    return was
                }
            }
            return owning
        }

        /** Only on the first, resting home page, with nothing else open, swiping from inside the workspace. */
        private fun eligible(e: MotionEvent): Boolean {
            if (showing) return false
            if (remote == null) {
                ensureBound(activity)
                return false
            }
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
                    if (v.visibility == View.VISIBLE && SmartPage.isFloating.get(v.javaClass)) return false
                }
            }
            return android.provider.Settings.System.getInt(activity.contentResolver, SETTING, 1) != 0
        }
    }
}
