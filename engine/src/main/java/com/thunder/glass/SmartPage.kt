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
import android.os.UserHandle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.call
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
    private const val OPEN_PICKER = 10
    private const val CLOSE_PICKER = 11
    private const val ATTACH_CARD = 12
    private const val RESIZE_CARD = 13
    private const val RELEASE_CARD = 14
    private const val TAP_CARD = 15
    private const val CB_PROGRESS = 1
    private const val CB_OPENED = 2
    private const val CB_CLOSED = 3
    private const val CB_SEARCH = 4
    private const val CB_PICKER = 5
    private const val CB_PICKER_ADD = 6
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
    private var searchPill: HomeSearchPill.PillView? = null

    // home edit bar "Widgets" -> the page app's widget picker over the home screen
    @Volatile private var pickerOpen = false

    fun isShowing(): Boolean = showing

    fun isConnected(): Boolean = remote != null

    /** Thunder widget on home: the page app draws its card into the surface of [token]. Blocks until it is built: not on the UI thread. */
    internal fun attachCard(widgetId: Int, token: IBinder, displayId: Int, w: Int, h: Int): android.view.SurfaceControlViewHost.SurfacePackage? {
        val r = remote ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESC)
            data.writeInt(widgetId)
            data.writeStrongBinder(token)
            data.writeInt(displayId)
            data.writeInt(w)
            data.writeInt(h)
            r.transact(ATTACH_CARD, data, reply, 0)
            reply.readException()
            if (reply.readInt() == 0) null
            else reply.readParcelable<android.view.SurfaceControlViewHost.SurfacePackage>(android.view.SurfaceControlViewHost.SurfacePackage::class.java.classLoader)
        } catch (t: Throwable) {
            GlassLog.d("smart page: attach card failed: $t")
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    internal fun resizeCard(widgetId: Int, w: Int, h: Int) {
        send(RESIZE_CARD, true) { it.writeInt(widgetId); it.writeInt(w); it.writeInt(h) }
    }

    internal fun tapCard(widgetId: Int, x: Float, y: Float) {
        send(TAP_CARD, true) { it.writeInt(widgetId); it.writeFloat(x); it.writeFloat(y) }
    }

    internal fun releaseCard(widgetId: Int) {
        send(RELEASE_CARD, true) { it.writeInt(widgetId) }
    }

    fun dismissCurrent(animated: Boolean) {
        if (showing) send(CLOSE, true) { it.writeInt(if (animated) 1 else 0) }
        if (searchOpen) send(CLOSE_SEARCH, true) { it.writeInt(if (animated) 1 else 0) }
        if (pickerOpen) send(CLOSE_PICKER, true) { it.writeInt(if (animated) 1 else 0) }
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
            main.post { Guard.run(TAG, Unit) { attach() }; send(PREPARE, true); Guard.run(TAG, Unit) { ThunderHomeCards.reset() } }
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
            if (code < CB_PROGRESS || code > CB_PICKER_ADD) return super.onTransact(code, data, reply, flags)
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
                CB_PICKER -> { val st = data.readInt(); main.post { if (st == 2) pickerOpen = false } }
                CB_PICKER_ADD -> {
                    // an Android widget chosen in the picker: it goes onto the home screen through the launcher's own add flow
                    val provider = ComponentName.unflattenFromString(data.readString() ?: "")
                    @Suppress("DEPRECATION")
                    val user = if (data.readInt() != 0) data.readParcelable<UserHandle>(null) else null
                    // Thunder widgets come with their own size in cells (0 = work it out from the provider, like any Android widget)
                    val sx = if (data.dataAvail() > 0) data.readInt() else 0
                    val sy = if (data.dataAvail() > 0) data.readInt() else 0
                    if (provider != null) main.post { host?.let { a -> Guard.run(TAG, Unit) { HomeWidgets.add(a, provider, user, sx, sy) } } }
                }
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
        Guard.run(TAG, Unit) { HomeSearchPill.install(activity) }
        Guard.run(TAG, Unit) { ThunderHomeCards.install(activity) }
        ensureBound(activity)
        if (remote != null) main.post { Guard.run(TAG, Unit) { attach() } }
        activity.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, s: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {
                if (a !== activity) return
                ensureBound(activity)
                        Guard.run(TAG, Unit) { attach() }
                send(PREPARE, true)
            }
            override fun onActivityPaused(a: Activity) { if (a === activity) { closeNow(); closeSearchNow(); closePickerNow() } }
            override fun onActivityStopped(a: Activity) { if (a === activity) { closeNow(); closeSearchNow(); closePickerNow() } }
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                if (a !== activity) return
                closeNow()
                closeSearchNow()
                closePickerNow()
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
                if (HomeEditBar.isShown() || TransitionPicker.isShowing() || AppAnimPicker.isShowing() || UnlockStylePicker.isShowing()) return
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

    /** The pill is only offered while the page app is connected: it is never a dead button. */
    fun isReady(): Boolean = remote != null && !showing

    /** [pill] (HomeSearchPill) was tapped: the page app opens its search over the home screen, growing out of the pill's rectangle. */
    internal fun openSearchFromHome(a: Activity, pill: HomeSearchPill.PillView) {
        if (showing || searchOpen) return
        if (remote == null) { ensureBound(a); return }
        val loc = IntArray(2)
        pill.getLocationOnScreen(loc)
        val w = pill.width
        val h = pill.height
        val ok = send(OPEN_SEARCH, true) {
            it.writeStrongBinder(callback)
            it.writeInt(loc[0] + w / 2)
            it.writeInt(loc[1])
            it.writeInt(w)
            it.writeInt(h)
        }
        if (ok < 0) return
        searchOpen = true
        searchPill = pill
        pill.hideForSearch(true, 60L, 120L) // melts away under the window that grows out of it
        GlassLog.d("smart page: search opened from the home pill")
    }

    /** 0 = the search field is shrinking back into the pill (pill returns), 2 = its window is gone. */
    private fun onSearchState(state: Int) {
        val p = searchPill
        if (state == 0) {
            p?.hideForSearch(false, 120L, 160L)
        } else if (state == 2) {
            searchOpen = false
            searchPill = null
            p?.showNow()
        }
    }

    /** Launcher paused / stopped / destroyed: the search goes at once and the pill is back. */
    private fun closeSearchNow() {
        if (!searchOpen) return
        send(CLOSE_SEARCH, true) { it.writeInt(0) }
        onSearchState(2)
    }

    // ------------------------------------------------------------------ home edit bar Widgets -> smart page picker

    /**
     * The edit bar's Widgets button: the page app opens its "Add widget" sheet over the home screen. False = not available
     * (app not installed / not connected yet / page open), so the caller falls back to the stock launcher sheet.
     */
    internal fun openPickerFromHome(a: Activity): Boolean {
        if (showing || searchOpen || pickerOpen) return false
        if (remote == null) { ensureBound(a); return false }
        val ok = send(OPEN_PICKER, true) { it.writeStrongBinder(callback) }
        if (ok < 0) return false
        pickerOpen = true
        GlassLog.d("smart page: widget picker opened from the home edit bar")
        return true
    }

    /** Launcher paused / stopped / destroyed: the picker goes at once. */
    private fun closePickerNow() {
        if (!pickerOpen) return
        send(CLOSE_PICKER, true) { it.writeInt(0) }
        pickerOpen = false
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
