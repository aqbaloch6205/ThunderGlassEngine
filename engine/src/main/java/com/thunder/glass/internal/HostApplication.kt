package com.thunder.glass.internal

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context

internal object HostApplication {

    @Volatile
    private var cached: Context? = null

    /** Remembered from the first view/context that reaches the engine. */
    fun remember(context: Context) {
        if (cached == null) cached = context.applicationContext ?: context
    }

    @SuppressLint("PrivateApi")
    fun get(): Context? {
        cached?.let { return it }
        val app = try {
            Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? Application
        } catch (_: Throwable) {
            null
        }
        if (app != null) cached = app
        return app
    }
}
