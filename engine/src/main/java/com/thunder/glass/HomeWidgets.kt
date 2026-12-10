package com.thunder.glass

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.os.UserHandle
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import kotlin.math.abs

/**
 * Puts an Android widget picked in the smart page's picker onto the HOME screen, through the launcher's own add flow
 * (Launcher.addPendingItem): the launcher allocates the id in its own widget host, binds it, opens the widget's setup screen if
 * it has one and saves it, exactly like a widget dropped from the stock sheet.
 *
 * Where: the page the person is on, else the nearest page with a free block of the widget's size, else a brand new page.
 */
internal object HomeWidgets {

    private const val DESKTOP = -100 // LauncherSettings.Favorites.CONTAINER_DESKTOP

    fun add(a: Activity, provider: ComponentName, user: UserHandle?, spanX: Int = 0, spanY: Int = 0) {
        try {
            if (!place(a, provider, user, spanX, spanY)) toast(a, "Couldn't add this widget to the home screen")
        } catch (t: Throwable) {
            GlassLog.e("home widgets: adding $provider failed", t)
            toast(a, "Couldn't add this widget to the home screen")
        }
    }

    private fun place(a: Activity, provider: ComponentName, user: UserHandle?, forcedX: Int, forcedY: Int): Boolean {
        val ws = a.call("getWorkspace") as? ViewGroup ?: return false
        val cellType = a.classLoader.loadClass("com.android.launcher3.CellLayout")
        val pages = (0 until ws.childCount).map { ws.getChildAt(it) }.filter { cellType.isInstance(it) }
        if (pages.isEmpty()) return false

        val info = providerInfo(a, provider, user)
        if (info == null) {
            GlassLog.i("home widgets: provider $provider not found")
            return false
        }
        val launcherInfo = launcherInfo(a, info) ?: return false
        val span = spansOf(a, launcherInfo, info, pages[0]) ?: return false
        // a Thunder widget brings its own size: the provider's own minimum size is the same for all of them
        val cx = (pages[0].call("getCountX") as? Int) ?: span.first
        val cy = (pages[0].call("getCountY") as? Int) ?: span.second
        val sx = if (forcedX > 0) forcedX.coerceIn(1, cx) else span.first
        val sy = if (forcedY > 0) forcedY.coerceIn(1, cy) else span.second

        // current page first, then the nearest ones (the page to the right wins a tie)
        val current = (ws.call("getNextPage") as? Int) ?: (ws.call("getCurrentPage") as? Int) ?: 0
        val order = pages.indices.sortedWith(compareBy<Int>({ abs(it - current) }, { -it }))
        var screenId = -1
        var cell: IntArray? = null
        for (i in order) {
            val sid = (ws.call("getScreenIdForPageIndex", i) as? Int) ?: continue
            if (sid < 0) continue // the extra empty screen of edit mode has a negative id
            val c = freeBlock(pages[i], sx, sy) ?: continue
            screenId = sid
            cell = c
            break
        }
        if (cell == null) {
            // every page is full: a new page at the end, like the stock launcher when a widget is dropped on the empty page
            val ids = ArrayList<Int>()
            val screens = ws.call("getScreenOrder")
            val n = (screens.call("size") as? Int) ?: 0
            for (k in 0 until n) (screens.call("get", k) as? Int)?.let { if (it >= 0) ids += it }
            val newId = (ids.maxOrNull() ?: -1) + 1
            ws.call("insertNewWorkspaceScreen", newId)
            screenId = newId
            cell = intArrayOf(0, 0)
            GlassLog.i("home widgets: every page is full, new page $newId")
        }

        val target = (ws.call("getPageIndexForScreenId", screenId) as? Int) ?: -1
        if (target >= 0 && target != current) ws.call("snapToPage", target)

        val pending = pendingInfo(a, launcherInfo) ?: return false
        val add = a.javaClass.methods.firstOrNull { it.name == "addPendingItem" && it.parameterTypes.size == 6 } ?: return false
        add.invoke(a, pending, DESKTOP, screenId, cell, sx, sy)
        GlassLog.i("home widgets: $provider -> page $screenId cell ${cell[0]},${cell[1]} span ${sx}x$sy")
        return true
    }

    private fun providerInfo(a: Activity, provider: ComponentName, user: UserHandle?): AppWidgetProviderInfo? {
        val mgr = AppWidgetManager.getInstance(a)
        val list = (if (user != null) try { mgr.getInstalledProvidersForProfile(user) } catch (_: Throwable) { null } else null)
            ?: mgr.installedProviders
        return list.firstOrNull { it.provider == provider }
    }

    /** The launcher's own wrapper of the provider info (LauncherAppWidgetProviderInfo), with its cell spans worked out. */
    private fun launcherInfo(a: Activity, info: AppWidgetProviderInfo): Any? {
        val type = a.classLoader.loadClass("com.android.launcher3.widget.LauncherAppWidgetProviderInfo")
        val factory = type.methods.firstOrNull {
            java.lang.reflect.Modifier.isStatic(it.modifiers) && it.name == "fromProviderInfo" &&
                it.parameterTypes.size == 2 && it.parameterTypes[0].isAssignableFrom(Context::class.java) &&
                it.parameterTypes[1].isAssignableFrom(AppWidgetProviderInfo::class.java)
        }
        if (factory == null) {
            GlassLog.i("home widgets: LauncherAppWidgetProviderInfo.fromProviderInfo not found")
            return null
        }
        val li = factory.invoke(null, a, info)
        try {
            val idp = a.call("getDeviceProfile").field("inv")
            val init = type.methods.firstOrNull { it.name == "initSpans" && it.parameterTypes.size == 2 }
            if (init != null && idp != null) init.invoke(li, a, idp)
        } catch (t: Throwable) {
            GlassLog.i("home widgets: initSpans failed: ${t.cause ?: t}")
        }
        return li
    }

    private fun spansOf(a: Activity, li: Any, info: AppWidgetProviderInfo, page: View): Pair<Int, Int>? {
        val cx = (page.call("getCountX") as? Int) ?: return null
        val cy = (page.call("getCountY") as? Int) ?: return null
        var sx = (li.field("spanX") as? Int) ?: 0
        var sy = (li.field("spanY") as? Int) ?: 0
        if (sx <= 0 || sy <= 0) {
            // spans unknown: from the widget's minimum size and this page's cell size
            val cw = ((page.call("getCellWidth") as? Int) ?: 0).takeIf { it > 0 } ?: (page.width / cx.coerceAtLeast(1)).coerceAtLeast(1)
            val ch = ((page.call("getCellHeight") as? Int) ?: 0).takeIf { it > 0 } ?: (page.height / cy.coerceAtLeast(1)).coerceAtLeast(1)
            sx = Math.ceil(info.minWidth.toDouble() / cw).toInt()
            sy = Math.ceil(info.minHeight.toDouble() / ch).toInt()
        }
        return sx.coerceIn(1, cx) to sy.coerceIn(1, cy)
    }

    /** First free [sx]x[sy] block of the page, reading order. Anything but a clear "false" from isOccupied counts as taken. */
    private fun freeBlock(page: View, sx: Int, sy: Int): IntArray? {
        val cx = (page.call("getCountX") as? Int) ?: return null
        val cy = (page.call("getCountY") as? Int) ?: return null
        if (sx > cx || sy > cy) return null
        for (y in 0..(cy - sy)) for (x in 0..(cx - sx)) {
            var free = true
            loop@ for (dy in 0 until sy) for (dx in 0 until sx) {
                if (page.call("isOccupied", x + dx, y + dy) != false) { free = false; break@loop }
            }
            if (free) return intArrayOf(x, y)
        }
        return null
    }

    private fun pendingInfo(a: Activity, li: Any): Any? {
        val type = a.classLoader.loadClass("com.android.launcher3.widget.PendingAddWidgetInfo")
        val ctor = type.constructors.firstOrNull { c ->
            val p = c.parameterTypes
            p.isNotEmpty() && p[0].isInstance(li) && p.drop(1).all { it == Int::class.javaPrimitiveType }
        }
        if (ctor == null) {
            GlassLog.i("home widgets: PendingAddWidgetInfo constructor not found")
            return null
        }
        val args = arrayOfNulls<Any>(ctor.parameterTypes.size)
        args[0] = li
        for (i in 1 until args.size) args[i] = 0
        return ctor.newInstance(*args)
    }

    private fun toast(a: Activity, text: String) {
        try { Toast.makeText(a, text, Toast.LENGTH_SHORT).show() } catch (_: Throwable) { }
    }
}
