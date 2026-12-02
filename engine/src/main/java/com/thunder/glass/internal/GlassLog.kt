package com.thunder.glass.internal

import android.util.Log

internal object GlassLog {

    const val TAG = "ThunderGlass"

    @Volatile
    var debug = false

    fun i(message: String) {
        Log.i(TAG, message)
    }

    fun d(message: String) {
        if (debug || Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, message)
    }

    fun e(message: String, throwable: Throwable? = null) {
        if (throwable == null) Log.e(TAG, message) else Log.e(TAG, message, throwable)
    }
}
