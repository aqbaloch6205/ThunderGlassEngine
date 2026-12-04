package com.thunder.glass.badge

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.call
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Predicate

/**
 * Unread counts that apps report themselves (OEM badge API: content://com.android.badge, BADGE_COUNT_UPDATE, ...).
 * Persisted, so they survive a launcher restart. A change refreshes the launcher's dots live.
 */
object BadgeStore {

    private const val PREFS = "thunder_app_badges"

    private val counts = ConcurrentHashMap<String, Int>()   // reported by the apps themselves (OEM badge API)
    private val tracked = ConcurrentHashMap<String, Int>()  // kept from notifications (NotifTracker), only used when the app never reports
    @Volatile private var loaded = false
    @Volatile private var popup: WeakReference<Any>? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var pending = false

    private fun key(pkg: String, user: Int) = "$pkg|$user"

    private fun load(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            try {
                val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                for ((k, v) in p.all) if (v is Int) { if (k.startsWith("t:")) tracked[k.substring(2)] = v else counts[k] = v }
            } catch (_: Throwable) {
            }
            loaded = true
        }
    }

    /** What the dot shows: the app's own count if it ever reported one (0 included), else the notification-tracked count, else null. */
    fun get(context: Context, pkg: String, user: Int): Int? {
        load(context)
        return counts[key(pkg, user)] ?: tracked[key(pkg, user)]
    }

    fun getTracked(context: Context, pkg: String, user: Int): Int? {
        load(context)
        return tracked[key(pkg, user)]
    }

    /** Count reported by the app itself (provider / broadcast). From then on this wins over the tracked count. */
    fun set(context: Context, pkg: String, user: Int, count: Int) {
        load(context)
        val k = key(pkg, user)
        val c = count.coerceAtLeast(0)
        GlassLog.i("badge reported by app: $pkg = $c")
        if (counts.put(k, c) == c) return
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(k, c).apply()
        } catch (_: Throwable) {
        }
        scheduleRefresh()
    }

    fun setTracked(context: Context, pkg: String, user: Int, count: Int) {
        load(context)
        val k = key(pkg, user)
        val c = count.coerceAtLeast(0)
        if (tracked.put(k, c) == c) return
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("t:$k", c).apply()
        } catch (_: Throwable) {
        }
        scheduleRefresh()
    }

    /** The launcher's PopupDataProvider (seen on its first dot lookup): used to refresh the dots. */
    fun attach(provider: Any) {
        if (popup?.get() !== provider) popup = WeakReference(provider)
    }

    private fun scheduleRefresh() {
        if (pending) return
        pending = true
        main.postDelayed({
            pending = false
            try {
                popup?.get()?.call("updateNotificationDots", Predicate<Any> { true })
            } catch (_: Throwable) {
            }
        }, 150L)
    }
}
