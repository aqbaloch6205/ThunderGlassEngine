package com.thunder.glass

import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import com.thunder.glass.internal.findField

/**
 * Makes a home-screen folder take 2 grid cells when its home look is a pill:
 * column = 1 wide x 2 tall, row = 2 wide x 1 tall, grid = 1x1.
 * Works on the launcher's own CellLayout / FolderInfo through reflection (names are not obfuscated in Launcher3),
 * so the engine needs no compile-time dependency on the launcher.
 */
internal object FolderSpan {

    private const val CONTAINER_DESKTOP = -100

    /** Desired span for a home mode. */
    private fun wantX(mode: Int) = if (mode == FolderPrefs.MODE_ROW) 2 else 1
    private fun wantY(mode: Int) = if (mode == FolderPrefs.MODE_COLUMN) 2 else 1

    /** Extra length (px) of the pill beyond one cell, measured from the view itself. 0 when the folder is 1x1. */
    fun extraPx(view: View?): Int {
        val v = view ?: return 0
        val info = v.tag ?: return 0
        val id = info.field("id") as? Int ?: return 0
        val mode = FolderPrefs.homeMode(id.toLong())
        val sx = info.field("spanX") as? Int ?: 1
        val sy = info.field("spanY") as? Int ?: 1
        return when {
            mode == FolderPrefs.MODE_COLUMN && sy > 1 && v.height > 0 -> v.height * (sy - 1) / sy
            mode == FolderPrefs.MODE_ROW && sx > 1 && v.width > 0 -> v.width * (sx - 1) / sx
            else -> 0
        }
    }

    /**
     * Resizes the folder's cell span to match its home mode and re-places it if needed.
     * Returns true when the span / position changed (the caller then saves [info] to the database).
     */
    fun apply(icon: View, info: Any): Boolean {
        val id = info.field("id") as? Int ?: return false
        val mode = FolderPrefs.homeMode(id.toLong())
        val wx = wantX(mode)
        val wy = wantY(mode)
        val curX = info.field("spanX") as? Int ?: 1
        val curY = info.field("spanY") as? Int ?: 1
        if (curX == wx && curY == wy) return false
        if ((info.field("container") as? Int) != CONTAINER_DESKTOP) return false

        val holder = icon.parent as? ViewGroup ?: return false
        val layout = holder.parent as? ViewGroup ?: return false
        val lp = icon.layoutParams ?: return false
        val cx = lp.call("getCellX") as? Int ?: return false
        val cy = lp.call("getCellY") as? Int ?: return false
        val countX = layout.call("getCountX") as? Int ?: return false
        val countY = layout.call("getCountY") as? Int ?: return false

        // free the old cells, then look for a free rectangle of the new size
        layout.call("markCellsAsUnoccupiedForView", icon)
        val candidates = ArrayList<IntArray>()
        candidates += intArrayOf(cx, cy)
        if (wy > 1) candidates += intArrayOf(cx, cy - 1)
        if (wx > 1) candidates += intArrayOf(cx - 1, cy)
        var chosen: IntArray? = null
        for (c in candidates) {
            val x = c[0]
            val y = c[1]
            if (x < 0 || y < 0 || x + wx > countX || y + wy > countY) continue
            if (layout.call("isRegionVacant", x, y, wx, wy) == true) {
                chosen = c
                break
            }
        }
        if (chosen == null) {
            layout.call("markCellsAsOccupiedForView", icon)
            try {
                Toast.makeText(icon.context, "Not enough free space next to this folder", Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
            return false
        }

        lp.call("setCellX", chosen[0])
        lp.call("setCellY", chosen[1])
        lp.javaClass.findField("cellHSpan")?.setInt(lp, wx)
        lp.javaClass.findField("cellVSpan")?.setInt(lp, wy)
        info.javaClass.findField("cellX")?.setInt(info, chosen[0])
        info.javaClass.findField("cellY")?.setInt(info, chosen[1])
        info.javaClass.findField("spanX")?.setInt(info, wx)
        info.javaClass.findField("spanY")?.setInt(info, wy)

        layout.call("markCellsAsOccupiedForView", icon)
        icon.requestLayout()
        holder.requestLayout()
        layout.requestLayout()
        layout.invalidate()
        return true
    }
}
