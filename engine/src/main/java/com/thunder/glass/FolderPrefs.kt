package com.thunder.glass

import android.content.Context
import com.thunder.glass.internal.HostApplication

/**
 * Per-folder layout modes, kept in the launcher's own SharedPreferences (no DB column needed).
 *
 * A folder has TWO independent modes (both use GRID / BIG / ROW / COLUMN):
 *  - size mode ("open")  : how the icons are arranged inside the opened folder panel (Big = 2x2)
 *  - home mode ("home")  : how the closed folder looks on the home screen (3x3 square, 2x2 big, 1x3 wide pill, 3x1 tall pill)
 */
internal object FolderPrefs {

    const val MODE_GRID = 0
    const val MODE_ROW = 1
    const val MODE_COLUMN = 2

    /** Home screen only: big 2x2-cell folder (3 apps + 4 small icons). */
    const val MODE_BIG = 3

    private const val FILE = "thunder_glass_folders"

    private fun prefs(context: Context? = null) =
        (context ?: HostApplication.get())?.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun read(key: String, context: Context?, max: Int): Int =
        prefs(context)?.getInt(key, MODE_GRID)?.coerceIn(MODE_GRID, max) ?: MODE_GRID

    private fun write(context: Context, key: String, mode: Int) {
        prefs(context)?.edit()?.apply {
            if (mode == MODE_GRID) remove(key) else putInt(key, mode)
        }?.apply()
    }

    /** Opened folder layout. */
    fun sizeMode(folderId: Long, context: Context? = null): Int = read("size_$folderId", context, MODE_BIG)

    fun setSizeMode(context: Context, folderId: Long, mode: Int) = write(context, "size_$folderId", mode)

    /** Closed (home screen) folder look. */
    fun homeMode(folderId: Long, context: Context? = null): Int = read("home_$folderId", context, MODE_BIG)

    fun setHomeMode(context: Context, folderId: Long, mode: Int) = write(context, "home_$folderId", mode)
}
