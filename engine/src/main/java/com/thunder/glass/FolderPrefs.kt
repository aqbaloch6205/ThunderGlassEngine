package com.thunder.glass

import android.content.Context
import com.thunder.glass.internal.HostApplication

/** Per-folder size mode, kept in the launcher's own SharedPreferences (no DB column needed). */
internal object FolderPrefs {

    const val MODE_GRID = 0
    const val MODE_ROW = 1
    const val MODE_COLUMN = 2

    private const val FILE = "thunder_glass_folders"

    private fun prefs(context: Context? = null) =
        (context ?: HostApplication.get())?.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun sizeMode(folderId: Long, context: Context? = null): Int =
        prefs(context)?.getInt("size_$folderId", MODE_GRID)?.coerceIn(MODE_GRID, MODE_COLUMN) ?: MODE_GRID

    fun setSizeMode(context: Context, folderId: Long, mode: Int) {
        prefs(context)?.edit()?.apply {
            if (mode == MODE_GRID) remove("size_$folderId") else putInt("size_$folderId", mode)
        }?.apply()
    }
}
