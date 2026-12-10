package com.thunder.glass

import android.content.Context
import com.thunder.glass.internal.GlassLog

/** First run only: grid 4 x 6 and the iOS square icon shape. Later choices of the user are never overwritten. */
internal object LauncherDefaults {

    fun apply(context: Context) {
        val app = context.applicationContext
        val done = app.getSharedPreferences("thunder_glass_defaults", Context.MODE_PRIVATE)
        if (done.getBoolean("applied", false)) return
        try {
            val type = Class.forName("com.android.launcher3.InvariantDeviceProfile", true, app.classLoader)
            val holder = type.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)!!
            val idp = holder.javaClass.methods.first { it.name == "get" && it.parameterTypes.size == 1 }.invoke(holder, app)!!
            val prefs = type.getMethod("getLauncherPrefs").invoke(idp)!!
            val item = Class.forName("com.android.launcher3.graphics.ThemeManager", true, app.classLoader)
                .getDeclaredField("PREF_ICON_SHAPE").apply { isAccessible = true }.get(null)!!
            fun method(name: String, count: Int) = prefs.javaClass.methods.first {
                it.name == name && it.parameterTypes.size == count && it.parameterTypes[0].isInstance(item)
            }
            // set first: changing the grid binds the workspace again, which calls us again
            done.edit().putBoolean("applied", true).apply()
            if ((method("get", 1).invoke(prefs, item) as? String).isNullOrEmpty()) method("put", 2).invoke(prefs, item, "ios_style")
            type.getMethod("setCurrentGrid", String::class.java).invoke(idp, "4_by_6")
        } catch (t: Throwable) {
            GlassLog.i("launcher defaults failed ($t)")
        }
    }
}
