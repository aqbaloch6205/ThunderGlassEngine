package com.thunder.glass.badge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/**
 * OEM style badge API (ColorOS / OxygenOS): apps call
 *   contentResolver.call("content://com.android.badge/badge", "setAppBadgeCount", null, bundle{app_badge_count})
 * Declare it in the launcher's AndroidManifest (authority com.android.badge, exported).
 */
class BadgeProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        com.thunder.glass.internal.GlassLog.i("badge provider call: method=$method arg=$arg from=$callingPackage extras=${extras?.keySet()}")
        try {
            if (method == "setAppBadgeCount" || method == "setBadgeCount") {
                val count = extras?.getInt("app_badge_count", -1)?.takeIf { it >= 0 }
                    ?: arg?.toIntOrNull()
                    ?: extras?.getInt("badge_count", -1)?.takeIf { it >= 0 }
                    ?: return null
                val pkg = callingPackage
                    ?: extras?.getString("package_name")
                    ?: extras?.getString("package")
                    ?: return null
                BadgeStore.set(ctx, pkg, Binder.getCallingUserHandle().hashCode(), count)
                return Bundle().apply { putBoolean("success", true) }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0
}
