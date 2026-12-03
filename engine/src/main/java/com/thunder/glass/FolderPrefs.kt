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

    /**
     * Home screen only: NEW 3x3-cell folder (custom glass tile, 3x3 full-size icons). It replaces the stock 1x1 look,
     * which is no longer offered on the home screen. Its id is non-zero on purpose, so the launcher never mistakes it
     * for the stock folder (mode 0).
     */
    const val MODE_TILE = 4

    private const val FILE = "thunder_glass_folders"

    private fun prefs(context: Context? = null) =
        (context ?: HostApplication.get())?.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun read(key: String, context: Context?, max: Int, def: Int): Int =
        prefs(context)?.getInt(key, def)?.coerceIn(MODE_GRID, max) ?: def

    private fun write(context: Context, key: String, mode: Int, def: Int) {
        prefs(context)?.edit()?.apply {
            if (mode == def) remove(key) else putInt(key, mode)
        }?.apply()
    }

    /** Opened folder layout. */
    fun sizeMode(folderId: Long, context: Context? = null): Int = read("size_$folderId", context, MODE_BIG, MODE_GRID)

    fun setSizeMode(context: Context, folderId: Long, mode: Int) = write(context, "size_$folderId", mode, MODE_GRID)

    /** Closed (home screen) folder look. */
    // Default = the new 3x3 tile. A stale stored 0 (old stock 1x1 / old grid) is upgraded to the tile as well.
    fun homeMode(folderId: Long, context: Context? = null): Int {
        val m = read("home_$folderId", context, MODE_TILE, MODE_TILE)
        return if (m == MODE_GRID) MODE_TILE else m
    }

    fun setHomeMode(context: Context, folderId: Long, mode: Int) = write(context, "home_$folderId", mode, MODE_TILE)
}
