package com.thunder.glass

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Matrix
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.call
import com.thunder.glass.internal.callStatic
import com.thunder.glass.internal.classOrNull
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.lang.reflect.Proxy

/**
 * "Smart page" = the -1 page, now a separate system app (com.thunder.smartpage, repo ThunderSmartPage).
 * This file is only the launcher side: it plugs into the launcher's own -1 overlay hook (Workspace.setLauncherOverlay, the one the
 * Google feed uses) and forwards the overscroll over a tiny Binder protocol;
 * the page itself (full-screen frosted window, all views, search, tiles) lives and draws in the other process.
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
    private const val PREPARE = 7
    private const val OPEN_SEARCH = 8
    private const val CLOSE_SEARCH = 9
    private const val SEARCH_SETTING = "thunder_glass_smart_search" // default 1, 0 = the home Search pill keeps its stock action
    private const val CB_PROGRESS = 1
    private const val CB_OPENED = 2
    private const val CB_CLOSED = 3
    private const val CB_SEARCH = 4
    private const val PROXY_CLS = "com.android.systemui.plugins.shared.LauncherOverlayManager\$LauncherOverlayTouchProxy"
    private const val CALLBACKS_CLS = "com.android.systemui.plugins.shared.LauncherOverlayManager\$LauncherOverlayCallbacks"
    private const val PENDING_FILE = "thunder_glass_smart"
    private const val PENDING_KEY = "pending_recent"

    private val installed = WeakHashMap<Activity, Boolean>()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var remote: IBinder? = null
    private var binding = false
    @Volatile private var showing = false
    private var host: Activity? = null
    private var attached = false
    private var overlayCallbacks: Any? = null
    private var dragging = false
    private var distance = 0f
    private var lastDistance = 0f
    private var lastTime = 0L
    private var velocity = 0f // fraction of the width per millisecond

    // home Search pill -> the smart page's search, opened over the home screen
    @Volatile private var searchOpen = false
    private var qsbView: View? = null
    private var qsbAlpha = 1f
    private var tapCand = false
    private var tapX = 0f
    private var tapY = 0f
    private var tapT = 0L

    fun isShowing(): Boolean = showing

    fun dismissCurrent(animated: Boolean) {
        if (showing) send(CLOSE, true) { it.writeInt(if (animated) 1 else 0) }
        if (searchOpen) send(CLOSE_SEARCH, true) { it.writeInt(if (animated) 1 else 0) }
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
            main.post { Guard.run(TAG, Unit) { attach() }; send(PREPARE, true) }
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

    /** the page tells us how far it is open (the home screen follows) and when it is gone */
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code < CB_PROGRESS || code > CB_SEARCH) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(CB_DESC)
            when (code) {
                CB_PROGRESS -> {
                    val p = data.readFloat()
                    // while the finger is down the launcher is the source of truth; an echo would be a frame old
                    main.post { if (showing && !dragging) move(p) }
                }
                CB_OPENED -> {}
                CB_CLOSED -> main.post { resetHome() }
                CB_SEARCH -> { val st = data.readInt(); main.post { onSearchState(st) } }
            }
            return true
        }
    }

    /** Slides the home screen like a page. Drawing only (animation matrix): touch coordinates stay put, so the drag can't feed back. */
    private fun move(p: Float) {
        val a = host ?: return
        val ws = a.call("getWorkspace") as? View ?: return
        val matrix = if (p <= 0f) null else Matrix().apply { setTranslate(p * a.window.decorView.width, 0f) }
        ws.animationMatrix = matrix
        (a.call("getHotseat") as? View)?.animationMatrix = matrix
        (ws.call("getPageIndicator") as? View)?.animationMatrix = matrix
        notifyLauncher(p)
    }

    /** Workspace.onOverlayScrollChanged: the launcher's own overlay state (no page flings while the page is open). */
    private fun notifyLauncher(p: Float) {
        val cb = overlayCallbacks ?: return
        Guard.run(TAG, Unit) {
            cb.javaClass.classLoader!!.loadClass(CALLBACKS_CLS)
                .getMethod("onOverlayScrollChanged", Float::class.javaPrimitiveType!!)
                .invoke(cb, p)
        }
    }

    private fun resetHome() {
        showing = false
        dragging = false
        move(0f)
        if (searchOpen && remote == null) onSearchState(2) // the page app died: never leave the pill hidden
    }

    // ------------------------------------------------------------------ install

    /** Once per launcher activity (safe to call many times). */
    fun install(workspace: View) {
        var ctx: Context? = workspace.context
        while (ctx is android.content.ContextWrapper && ctx !is Activity) ctx = ctx.baseContext
        val activity = ctx as? Activity ?: return
        if (installed.put(activity, true) != null) return
        host = activity
        attached = false
        hookTouches(activity)
        ensureBound(activity)
        if (remote != null) main.post { Guard.run(TAG, Unit) { attach() } }
        activity.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, s: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {
                if (a !== activity) return
                ensureBound(activity)
                hookTouches(activity)
                Guard.run(TAG, Unit) { attach() }
                send(PREPARE, true)
            }
            override fun onActivityPaused(a: Activity) { if (a === activity) { closeNow(); closeSearchNow() } }
            override fun onActivityStopped(a: Activity) { if (a === activity) { closeNow(); closeSearchNow() } }
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                if (a !== activity) return
                closeNow()
                closeSearchNow()
                if (host === activity) { host = null; overlayCallbacks = null; attached = false }
            }
        })
    }

    private fun closeNow() {
        if (!showing) return
        send(CLOSE, true) { it.writeInt(0) }
        resetHome()
    }

    private fun enabled(a: Activity) =
        a.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_LTR &&
            android.provider.Settings.System.getInt(a.contentResolver, SETTING, 1) != 0

    /** Gives the workspace our overlay proxy (or takes it back when the setting is off, so the stock edge effect returns). */
    private fun attach() {
        val a = host ?: return
        val ws = a.call("getWorkspace") as? View ?: return
        val want = remote != null && enabled(a)
        if (want == attached) return
        val loader = ws.javaClass.classLoader ?: return
        val type = loader.loadClass(PROXY_CLS)
        val proxy = if (!want) null else Proxy.newProxyInstance(loader, arrayOf(type)) { self, method, args ->
            when (method.name) {
                "onOverlayMotionEvent" -> {
                    Guard.run(TAG, Unit) { onOverlayMotion((args!![0] as MotionEvent).action, args[1] as Float) }
                    null
                }
                "setOverlayCallbacks" -> { overlayCallbacks = args?.get(0); null }
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.get(0)
                "toString" -> "ThunderSmartPageOverlay"
                else -> null // onFlingVelocity: we measure the speed ourselves
            }
        }
        ws.javaClass.getMethod("setLauncherOverlay", type).invoke(ws, proxy)
        attached = want
        GlassLog.d("smart page: overlay hook ${if (want) "attached" else "removed"}")
    }

    /** From OverlayEdgeEffect: [pulled] = how far the first page is over-scrolled, in page widths. */
    private fun onOverlayMotion(action: Int, pulled: Float) {
        val a = host ?: return
        val now = SystemClock.uptimeMillis()
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                dragging = false
                if (showing || !enabled(a)) return
                if (HomeEditBar.isShown() || TransitionPicker.isShowing() || AppAnimPicker.isShowing()) return
                if (send(BEGIN, false) { it.writeStrongBinder(callback) } != 1) return
                showing = true
                dragging = true
                distance = 0f
                lastDistance = 0f
                lastTime = now
                velocity = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return
                distance = pulled.coerceIn(0f, 1f)
                val dt = now - lastTime
                if (dt >= 8L) {
                    velocity = (distance - lastDistance) / dt
                    lastDistance = distance
                    lastTime = now
                }
                move(distance)
                send(SCROLL, true) { it.writeFloat(distance) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return
                dragging = false
                // a finger that rested before lifting is not a fling
                val vx = if (now - lastTime > 100L) 0f else velocity * 1000f * a.window.decorView.width
                send(END, true) { it.writeFloat(vx); it.writeInt(0) }
            }
        }
    }

    // ------------------------------------------------------------------ home Search pill -> smart search over the home screen

    private fun searchEnabled(a: Activity) =
        a.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_LTR &&
            android.provider.Settings.System.getInt(a.contentResolver, SEARCH_SETTING, 1) != 0

    /** The launcher's own touch stream goes through here first (Window.Callback). Everything is passed on unchanged. */
    private class TouchProxy(val orig: Window.Callback, val activity: Activity) : InvocationHandler {
        override fun invoke(proxy: Any, m: Method, args: Array<out Any?>?): Any? {
            if (m.name == "dispatchTouchEvent" && args != null && args.size == 1 && args[0] is MotionEvent) {
                val ev = args[0] as MotionEvent
                if (Guard.run(TAG, false) { SmartPage.homeTouch(activity, ev) }) {
                    // a quick tap on the Search pill: the pill gets a CANCEL (no stock search), the smart search opens instead
                    val c = MotionEvent.obtain(ev)
                    c.action = MotionEvent.ACTION_CANCEL
                    try { orig.dispatchTouchEvent(c) } finally { c.recycle() }
                    Guard.run(TAG, Unit) { SmartPage.openSearchFromHome(activity) }
                    return true
                }
            }
            try {
                return if (args == null) m.invoke(orig) else m.invoke(orig, *args)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }

    private fun hookTouches(a: Activity) {
        val w = a.window ?: return
        val cb = w.callback ?: return
        if (Proxy.isProxyClass(cb.javaClass) && Proxy.getInvocationHandler(cb) is TouchProxy) return
        w.callback = Proxy.newProxyInstance(cb.javaClass.classLoader, arrayOf(Window.Callback::class.java), TouchProxy(cb, a)) as Window.Callback
    }

    /** The visible Search pill of the home screen (Hotseat.getQsb), only while the home screen is idle and in front. */
    private fun findQsb(a: Activity): View? {
        val hs = a.call("getHotseat") as? View ?: return null
        var q = hs.call("getQsb") as? View
        if (q == null) {
            val id = a.resources.getIdentifier("search_container_hotseat", "id", a.packageName)
            if (id != 0) q = a.findViewById(id)
        }
        q ?: return null
        if (!q.isShown || q.width <= 0 || q.height <= 0 || q.alpha < 0.9f || hs.alpha < 0.9f) return null
        if (!a.hasWindowFocus()) return null
        if (classOrNull("com.android.launcher3.folder.Folder").callStatic("getOpen", a) != null) return null // a folder is open
        return q
    }

    /** True = this gesture was a quick tap on the Search pill and it is ours (the pill itself is told CANCEL). */
    internal fun homeTouch(a: Activity, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tapCand = false
                if (a !== host || showing || searchOpen || remote == null || !searchEnabled(a)) return false
                if (HomeEditBar.isShown() || TransitionPicker.isShowing() || AppAnimPicker.isShowing()) return false
                val q = findQsb(a) ?: return false
                val loc = IntArray(2)
                q.getLocationOnScreen(loc)
                if (ev.rawX < loc[0] || ev.rawX > loc[0] + q.width || ev.rawY < loc[1] || ev.rawY > loc[1] + q.height) return false
                tapCand = true
                tapX = ev.rawX
                tapY = ev.rawY
                tapT = ev.eventTime
            }
            MotionEvent.ACTION_MOVE -> if (tapCand) {
                val slop = ViewConfiguration.get(a).scaledTouchSlop
                if (Math.abs(ev.rawX - tapX) > slop || Math.abs(ev.rawY - tapY) > slop) tapCand = false
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tapCand = false
            MotionEvent.ACTION_UP -> if (tapCand) {
                tapCand = false
                return ev.eventTime - tapT <= ViewConfiguration.getLongPressTimeout()
            }
        }
        return false
    }

    internal fun openSearchFromHome(a: Activity) {
        val q = findQsb(a) ?: return
        val loc = IntArray(2)
        q.getLocationOnScreen(loc)
        val ok = send(OPEN_SEARCH, true) {
            it.writeStrongBinder(callback)
            it.writeInt(loc[0] + q.width / 2)
            it.writeInt(loc[1])
            it.writeInt(q.width)
            it.writeInt(q.height)
        }
        if (ok < 0) return
        searchOpen = true
        qsbView = q
        qsbAlpha = q.alpha
        // the real pill melts away under the window that grows out of it
        q.animate().cancel()
        q.animate().alpha(0f).setStartDelay(60).setDuration(120).start()
        GlassLog.d("smart page: search opened from the home pill")
    }

    /** 0 = the search field is shrinking back into the pill (pill returns), 2 = its window is gone. */
    private fun onSearchState(state: Int) {
        val q = qsbView
        if (state == 0) {
            q?.animate()?.alpha(qsbAlpha)?.setStartDelay(120)?.setDuration(160)?.start()
        } else if (state == 2) {
            searchOpen = false
            qsbView = null
            q?.animate()?.cancel()
            q?.alpha = qsbAlpha
        }
    }

    /** Launcher paused / stopped / destroyed: the search goes at once and the pill is back. */
    private fun closeSearchNow() {
        if (!searchOpen) return
        send(CLOSE_SEARCH, true) { it.writeInt(0) }
        onSearchState(2)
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
}
