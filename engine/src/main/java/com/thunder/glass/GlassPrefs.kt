package com.thunder.glass

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.thunder.glass.internal.Guard
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * All settings live in Settings.System so every process reads the same source and
 * changes apply live (ContentObserver), no SystemUI restart needed.
 *
 * Global keys:   thunder_glass_enabled (0/1), thunder_glass_max_fps (0 = display rate),
 *                thunder_glass_blur_dp, _refraction, _reflection, _rim, _shadow  (float)
 * Per surface:   thunder_glass_<surface>_enabled (0/1), _tint (ARGB int),
 *                and optional overrides: _blur_dp, _refraction, _reflection, _rim, _shadow
 */
internal object GlassPrefs {

    const val PREFIX = "thunder_glass_"
    private const val TAG = "GlassPrefs"

    class SurfaceStyle(val enabled: Boolean, val blurDp: Float, val tint: Int, val style: LiquidGlassStyle)

    private val listeners = CopyOnWriteArrayList<Runnable>()
    private val cache = ConcurrentHashMap<String, SurfaceStyle>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var resolver: ContentResolver? = null

    @Volatile
    private var masterEnabled = true

    fun init(context: Context) {
        if (resolver != null) return
        val app = context.applicationContext ?: context
        val cr = app.contentResolver
        resolver = cr
        cr.registerContentObserver(Settings.System.CONTENT_URI, true, object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                Guard.run(TAG, Unit) { reload() }
            }
        })
        reload()
    }

    fun addListener(listener: Runnable) {
        listeners.addIfAbsent(listener)
    }

    fun reload() {
        cache.clear()
        masterEnabled = int("enabled", 1) != 0
        BackdropCapture.maxFps = int("max_fps", 0).coerceAtLeast(0)
        listeners.forEach { Guard.run(TAG, Unit) { it.run() } }
    }

    fun surface(name: String): SurfaceStyle = cache.getOrPut(name) {
        fun f(param: String, default: Float): Float = float("${name}_$param", float(param, default))
        SurfaceStyle(
            enabled = masterEnabled && int("${name}_enabled", 1) != 0,
            blurDp = f("blur_dp", 12f),
            tint = int("${name}_tint", Color.TRANSPARENT),
            style = LiquidGlassStyle(
                refraction = f("refraction", 1f),
                reflection = f("reflection", 1f),
                rim = f("rim", 1f),
                shadow = f("shadow", 1f)
            )
        )
    }

    private fun int(key: String, default: Int): Int {
        val cr = resolver ?: return default
        return try {
            Settings.System.getInt(cr, PREFIX + key, default)
        } catch (_: Throwable) {
            default
        }
    }

    private fun float(key: String, default: Float): Float {
        val cr = resolver ?: return default
        return try {
            Settings.System.getFloat(cr, PREFIX + key, default)
        } catch (_: Throwable) {
            default
        }
    }
}
