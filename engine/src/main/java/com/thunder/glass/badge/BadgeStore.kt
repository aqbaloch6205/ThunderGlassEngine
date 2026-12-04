package com.thunder.glass.badge

import android.content.Context
import android.os.Handler
import android.os.Looper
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

    private val counts = ConcurrentHashMap<String, Int>()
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
                for ((k, v) in p.all) if (v is Int) counts[k] = v
            } catch (_: Throwable) {
            }
            loaded = true
        }
    }

    /** The count the app reported, or null when it never reported one. */
    fun get(context: Context, pkg: String, user: Int): Int? {
        load(context)
        return counts[key(pkg, user)]
    }

    fun set(context: Context, pkg: String, user: Int, count: Int) {
        load(context)
        val k = key(pkg, user)
        val c = count.coerceAtLeast(0)
        if (counts.put(k, c) == c) return
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(k, c).apply()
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
