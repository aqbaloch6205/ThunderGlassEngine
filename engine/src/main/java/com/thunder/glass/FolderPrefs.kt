package com.thunder.glass

import android.content.Context
import com.thunder.glass.internal.HostApplication

/**
 * Per-folder layout modes, kept in the launcher's own SharedPreferences (no DB column needed).
 *
 * A folder has TWO independent modes:
 *  - size mode ("open")  : how the icons are arranged inside the opened folder panel
 *      GRID 3x3 (fits the apps) / ROW / COLUMN / BIG 2x2 / AUTO (fits the apps, up to the launcher's biggest grid) /
 *      WIDE 4x2 landscape panel / ROUND 3x3 with a soft, extra round panel
 *  - home mode ("home")  : how the closed folder looks on the home screen
 *      TILE 3x3 icons / BIG 2x2 / ROW 3x1 / COLUMN 1x2 / ORB round 2x2 / LEAF 2x2 with leaf corners /
 *      SPOT one big icon + small ones / AUTO (the best of these for the apps and the free space, see [autoHome])
 *
 * AUTO is the default of every new folder. The home screen never sees AUTO: [homeMode] returns the shape that AUTO
 * resolved to (stored by FolderSpan.apply), so all drawing code only deals with real shapes.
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

    // ---- home screen only (new looks)
    /** Round folder (a circle) with 2x2 icons, 2x2 cells. */
    const val MODE_ORB = 5

    /** 2x2-cell folder with leaf corners (two big, two small) and 2x2 icons. */
    const val MODE_LEAF = 6

    /** 2x2-cell folder: one big icon on the left, two smaller ones on the right. */
    const val MODE_SPOT = 7

    /** Pick the best look for the apps and the free space. Default of new folders. */
    const val MODE_AUTO = 8

    // ---- opened folder only (new looks). Ids 0..3 are shared with the home modes and read by FolderGridOrganizer.smali
    /** Opened folder: as many columns / rows as the apps need, up to the launcher's biggest folder grid. Default. */
    const val OPEN_AUTO = 5

    /** Opened folder: landscape panel, up to 4 x 2. */
    const val OPEN_WIDE = 6

    /** Opened folder: 3x3 grid in a soft, very round panel. */
    const val OPEN_ROUND = 7

    private const val HOME_MAX = MODE_AUTO
    private const val OPEN_MAX = OPEN_ROUND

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

    /** Opened folder layout. AUTO is the default (key absent). A stale 0 key is the old Grid and stays Grid. */
    fun sizeMode(folderId: Long, context: Context? = null): Int = read("size_$folderId", context, OPEN_MAX, OPEN_AUTO)

    fun setSizeMode(context: Context, folderId: Long, mode: Int) = write(context, "size_$folderId", mode, OPEN_AUTO)

    /** What the user picked for the closed folder: a real shape or [MODE_AUTO]. Use this in the edit sheet only. */
    fun rawHomeMode(folderId: Long, context: Context? = null): Int {
        val m = read("home_$folderId", context, HOME_MAX, MODE_AUTO)
        return if (m == MODE_GRID) MODE_BIG else m
    }

    /** Closed (home screen) folder look: always a real shape. AUTO gives the shape it resolved to. */
    fun homeMode(folderId: Long, context: Context? = null): Int {
        val m = rawHomeMode(folderId, context)
        if (m != MODE_AUTO) return m
        return prefs(context)?.getInt("auto_$folderId", MODE_BIG)?.coerceIn(MODE_ROW, MODE_SPOT) ?: MODE_BIG
    }

    fun setHomeMode(context: Context, folderId: Long, mode: Int) = write(context, "home_$folderId", mode, MODE_AUTO)

    /** Remembers which real shape AUTO chose for this folder (see FolderSpan.apply). */
    fun setAutoHome(folderId: Long, mode: Int, context: Context? = null) {
        val p = prefs(context) ?: return
        if (p.getInt("auto_$folderId", -1) != mode) p.edit().putInt("auto_$folderId", mode).apply()
    }

    /**
     * The best shape for [count] apps when there is room: up to 4 apps the Big 2x2 folder shows them all and nothing is
     * wasted; with more apps the 3x3 tile shows nine of them, so the folder looks full and still fits the same 2x2 cells.
     */
    fun autoHome(count: Int): Int = if (count >= 5) MODE_TILE else MODE_BIG

    /** Real shape behind [mode] for [count] apps (AUTO -> [autoHome]); used by the edit sheet preview. */
    fun resolveHome(mode: Int, count: Int): Int = if (mode == MODE_AUTO) autoHome(count) else mode

    /** Home shapes that use 2x2 cells and a square tile. */
    fun isSquareTile(mode: Int) =
        mode == MODE_BIG || mode == MODE_TILE || mode == MODE_ORB || mode == MODE_LEAF || mode == MODE_SPOT
}
