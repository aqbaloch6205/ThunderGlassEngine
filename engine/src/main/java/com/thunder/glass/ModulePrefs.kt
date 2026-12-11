package com.thunder.glass

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.HostApplication
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Settings.System backed replacement for the Xposed remote preferences.
 * Every key is stored as "thunder_glass_<key>". Booleans are 0/1, numbers are floats
 * (percent values exactly as in the original app, e.g. tile_tint = 30).
 */
object ModulePrefs {

    const val PREFIX = "thunder_glass_"
    private const val TAG = "ModulePrefs"
    private const val DEBOUNCE_MS = 40L

    private val listeners = CopyOnWriteArrayList<(String?) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var resolver: ContentResolver? = null
    private var pendingKey: String? = null
    private var pending = false

    private val dispatch = Runnable {
        val key = pendingKey
        pending = false
        pendingKey = null
        listeners.forEach { listener -> Guard.run(TAG, Unit) { listener(key) } }
    }

    private val observer = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val name = uri?.lastPathSegment
            if (name != null && !name.startsWith(PREFIX)) return
            val key = name?.removePrefix(PREFIX)
            pendingKey = if (pending && pendingKey != key) null else key
            if (!pending) {
                pending = true
                mainHandler.postDelayed(dispatch, DEBOUNCE_MS)
            }
        }
    }

    fun init(context: Context) {
        if (resolver != null) return
        HostApplication.remember(context)
        val cr = (context.applicationContext ?: context).contentResolver
        resolver = cr
        Guard.run(TAG, Unit) { cr.registerContentObserver(Settings.System.CONTENT_URI, true, observer) }
    }

    fun addListener(listener: (String?) -> Unit) {
        listeners += listener
    }

    fun boolean(key: String, default: Boolean): Boolean = int(key, if (default) 1 else 0) != 0

    fun long(key: String, default: Long): Long {
        val cr = resolver ?: return default
        return try {
            Settings.System.getLong(cr, PREFIX + key, default)
        } catch (_: Throwable) {
            default
        }
    }

    fun float(key: String, default: Float): Float {
        val cr = resolver ?: return default
        return try {
            Settings.System.getFloat(cr, PREFIX + key, default)
        } catch (_: Throwable) {
            default
        }
    }

    /** Writes a Settings.System value; false when the host app is not allowed to (no WRITE_SETTINGS). */
    fun putInt(key: String, value: Int): Boolean {
        val cr = resolver ?: return false
        return try {
            Settings.System.putInt(cr, PREFIX + key, value)
        } catch (_: Throwable) {
            false
        }
    }

    fun int(key: String, default: Int): Int {
        val cr = resolver ?: return default
        return try {
            Settings.System.getInt(cr, PREFIX + key, default)
        } catch (_: Throwable) {
            default
        }
    }
}
