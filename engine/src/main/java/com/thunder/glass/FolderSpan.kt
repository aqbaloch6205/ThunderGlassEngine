package com.thunder.glass

import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import com.thunder.glass.internal.findField

/**
 * Home-screen folder shapes that cover several grid cells:
 *   tile (3x3 icons in 2x2 cells), big 2x2, row 3x1, column 1x2.
 * Works on the launcher's own CellLayout / FolderInfo through reflection (names are not obfuscated in Launcher3),
 * so the engine needs no compile-time dependency on the launcher.
 */
internal object FolderSpan {

    private const val CONTAINER_DESKTOP = -100

    // Big folder shape tuning: extra width = this x one cell width, extra height is multiplied by the trim
    const val BIG_EXTRA_W = 0.10f
    private const val BIG_HEIGHT_TRIM = 1.0f // 1.0 = full height (same as old crDroid tile)
    private const val COLUMN_EXTRA_W = 0.0f
    // Row (3x1) folder: extra width = this x one cell width beyond its 3 cells (same inset as the Big folder, so the
    // left / right edges line up with the Big folders and the grid). GlassEngine uses it to put the icons on the columns.
    const val ROW_EXTRA_W = BIG_EXTRA_W

    fun wantX(mode: Int) = when {
        mode == FolderPrefs.MODE_ROW -> 3
        mode == FolderPrefs.MODE_DUO -> 2
        FolderPrefs.isSquareTile(mode) -> 2
        else -> 1
    }

    fun wantY(mode: Int) = when {
        mode == FolderPrefs.MODE_COLUMN || FolderPrefs.isSquareTile(mode) -> 2
        else -> 1
    }

    private fun modeOf(info: Any?): Int {
        val id = info.field("id") as? Int ?: return FolderPrefs.MODE_BIG
        return FolderPrefs.homeMode(id.toLong())
    }

    /**
     * Extra width (px) of the shape beyond one cell. The shape always follows the folder's home mode (row 3 cells,
     * big 2 cells), clamped to the cells the folder really occupies, so a stale span saved in the database can never
     * draw a giant tile with a different slot grid.
     */
    fun extraX(view: View?): Int {
        val v = view ?: return 0
        val info = v.tag ?: return 0
        val mode = modeOf(info)
        val sx = info.field("spanX") as? Int ?: 1
        if (v.width <= 0) return 0
        // Column (1 cell wide) is still a bit wider than one cell so it matches the old crDroid size
        if (sx <= 1) return if (mode == FolderPrefs.MODE_COLUMN) (v.width * COLUMN_EXTRA_W).toInt() else 0
        val cells = minOf(sx, wantX(mode))
        // Column pitch read from the CellLayout itself (cell width + gap), so it follows any grid size / density / gap.
        // View width = sx * cellW + (sx - 1) * gap  ->  pitch = (width - cellW) / (sx - 1). Fallback: width / sx.
        val cellW = ((v.parent as? ViewGroup)?.parent).call("getCellWidth") as? Int ?: 0
        val step = if (sx > 1 && cellW in 1 until v.width) (v.width - cellW).toFloat() / (sx - 1) else v.width.toFloat() / sx
        val base = step * (cells - 1)
        // Row and Big tiles overhang their cells by the same amount, so their left / right edges line up with each other
        if (mode == FolderPrefs.MODE_ROW || mode == FolderPrefs.MODE_DUO) return (base + step * ROW_EXTRA_W).toInt()
        // Tile (3x3 cells) gets the same side overhang as Big, so the edges line up
        return if (FolderPrefs.isSquareTile(mode)) (base + step * BIG_EXTRA_W).toInt() else base.toInt()
    }

    /** Extra height (px) of the shape beyond one cell (same rule as [extraX]). */
    fun extraY(view: View?): Int {
        val v = view ?: return 0
        val info = v.tag ?: return 0
        val mode = modeOf(info)
        val sy = info.field("spanY") as? Int ?: 1
        if (sy <= 1 || v.height <= 0) return 0
        val cells = minOf(sy, wantY(mode))
        // the tile fills every occupied row, like the old folder tile: Big / Column / neighbours all end on the same line.
        // View height = sy * cellH + (sy - 1) * gap, so one extra row = (height - cellH) / (sy - 1). Dividing height by sy
        // lost half of the row gap, which made a column folder shorter than two stacked apps.
        val cellH = ((v.parent as? ViewGroup)?.parent).call("getCellHeight") as? Int ?: 0
        val base = if (cellH in 1 until v.height) (v.height - cellH) * (cells - 1) / (sy - 1)
        else v.height / sy * (cells - 1)
        // Big (2x2) tile is square like the HyperOS one: never taller than it is wide (the preview square is the same
        // size on both axes, so equal extra = equal side). The folder name then sits right under the shape.
        // The 3x3 Tile is NOT clamped: it takes the full two rows, so its bottom edge lines up with the Column folders
        // (and the apps) next to it instead of ending ~25px higher. Its slot maths spreads the 3 rows over the taller shape.
        // Orb / Leaf / Spotlight are square tiles too (the Orb must be a true circle)
        return if (mode == FolderPrefs.MODE_BIG || mode == FolderPrefs.MODE_ORB || mode == FolderPrefs.MODE_LEAF ||
            mode == FolderPrefs.MODE_SPOT || mode == FolderPrefs.MODE_ARCH) minOf(base, extraX(v)) else base
    }

    // folder id + app count that already got its Auto shape in this process (a folder that is drawn again does nothing)
    private val seeded = HashSet<String>()

    /**
     * A folder the launcher loaded from the database (first start from default_workspace.xml, restore, ...) is a plain 1x1
     * until somebody presses the tick of the folder editor. This gives an Auto folder its shape the first time it is drawn,
     * exactly what that tick does, and saves the new cells. Called from the draw hooks; the work runs after the draw.
     */
    fun ensureShape(view: View?) {
        val v = view ?: return
        val info = v.tag ?: return
        val id = (info.field("id") as? Int) ?: return
        if ((info.field("container") as? Int) != CONTAINER_DESKTOP) return
        if (v.parent == null || v.width <= 0) return
        if (FolderPrefs.rawHomeMode(id.toLong()) != FolderPrefs.MODE_AUTO) return
        val count = (info.call("getContents") as? List<*>)?.size ?: return
        if (count == 0) return
        if (!seeded.add("$id:$count")) return
        v.post {
            try {
                if (v.parent != null && apply(v, info)) {
                    val writer = writerOf(v.context)
                    if (writer != null) writer.call("updateItemInDatabase", info)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun writerOf(context: android.content.Context?): Any? {
        var c: android.content.Context? = context
        var guard = 0
        while (c != null && guard++ < 8) {
            c.call("getModelWriter")?.let { return it }
            c = (c as? android.content.ContextWrapper)?.baseContext
        }
        return null
    }

    /** The folder name sits under the shape, not in the middle of it. */
    fun placeLabel(view: View) {
        val label = view.field("mFolderName") as? View ?: return
        val ty = extraY(view).toFloat()
        if (label.translationY != ty) label.translationY = ty
    }

    /**
     * Resizes the folder's cell span to match its home mode and re-places it if needed.
     * Returns true when the span / position changed (the caller then saves [info] to the database).
     * Auto folders first pick their real shape (see [pickAuto]), then follow the same path as a fixed shape.
     */
    fun apply(icon: View, info: Any): Boolean {
        val id = info.field("id") as? Int
        if (id != null && FolderPrefs.rawHomeMode(id.toLong()) == FolderPrefs.MODE_AUTO) {
            val count = (info.call("getContents") as? List<*>)?.size ?: 0
            val picked = pickAuto(icon, info, count)
            FolderPrefs.setAutoHome(id.toLong(), picked)
            val changed = applyShape(icon, info, picked, quiet = true)
            // Big <-> Tile keep the same cells but not the same look: redraw
            icon.invalidate()
            return changed
        }
        return applyShape(icon, info, modeOf(info), quiet = modeOf(info) == FolderPrefs.MODE_BIG)
    }

    /**
     * Auto: the best look for [count] apps ([FolderPrefs.autoHome]) if its cells are free. If not, a slimmer shape that
     * IS free is preferred over moving anything (see [FolderPrefs.autoFallbacks]).
     * Nothing free at all -> the best look, and the neighbours that are in the way go into the folder (FolderFit).
     */
    private fun pickAuto(icon: View, info: Any, count: Int): Int {
        val best = FolderPrefs.autoHome(count)
        if (fitsFree(icon, info, best)) return best
        for (m in FolderPrefs.autoFallbacks(best)) if (fitsFree(icon, info, m)) return m
        return best
    }

    /** True if the folder already has the cells of [mode], or a free rectangle of that size covers its old top-left cell. */
    private fun fitsFree(icon: View, info: Any, mode: Int): Boolean {
        val wx = wantX(mode)
        val wy = wantY(mode)
        val curX = info.field("spanX") as? Int ?: 1
        val curY = info.field("spanY") as? Int ?: 1
        if (curX == wx && curY == wy) return true
        if ((info.field("container") as? Int) != CONTAINER_DESKTOP) return true
        val holder = icon.parent as? ViewGroup ?: return true
        val layout = holder.parent as? ViewGroup ?: return true
        val lp = icon.layoutParams ?: return true
        val cx = lp.call("getCellX") as? Int ?: return true
        val cy = lp.call("getCellY") as? Int ?: return true
        val countX = layout.call("getCountX") as? Int ?: return true
        val countY = layout.call("getCountY") as? Int ?: return true
        layout.call("markCellsAsUnoccupiedForView", icon)
        val spot = try {
            findFreeSpot(layout, wx, wy, cx, cy, countX, countY)
        } finally {
            layout.call("markCellsAsOccupiedForView", icon)
        }
        return spot != null
    }

    /** Free rectangle of wx x wy cells that covers (cx, cy), nearest to it. The folder's own cells must be marked free. */
    private fun findFreeSpot(layout: ViewGroup, wx: Int, wy: Int, cx: Int, cy: Int, countX: Int, countY: Int): IntArray? {
        val candidates = ArrayList<IntArray>()
        for (dy in 0 until wy) for (dx in 0 until wx) candidates += intArrayOf(cx - dx, cy - dy)
        candidates.sortBy { Math.abs(it[0] - cx) + Math.abs(it[1] - cy) }
        for (c in candidates) {
            val x = c[0]
            val y = c[1]
            if (x < 0 || y < 0 || x + wx > countX || y + wy > countY) continue
            if (layout.call("isRegionVacant", x, y, wx, wy) == true) return c
        }
        return null
    }

    private fun applyShape(icon: View, info: Any, mode: Int, quiet: Boolean): Boolean {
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

        // free the old cells, then look for a free rectangle of the new size that still covers the old top-left cell
        layout.call("markCellsAsUnoccupiedForView", icon)
        var chosen: IntArray? = findFreeSpot(layout, wx, wy, cx, cy, countX, countY)
        // No free rectangle: take the plain apps that are in the way into the folder (fewest neighbours first)
        var absorbed = false
        if (chosen == null) {
            val room = FolderFit.makeRoom(icon, holder, layout, wx, wy, cx, cy, countX, countY)
            if (room != null && layout.call("isRegionVacant", room[0], room[1], wx, wy) == true) {
                chosen = room
                absorbed = true
            }
        }
        if (chosen == null) {
            layout.call("markCellsAsOccupiedForView", icon)
            if (!quiet) try {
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
        if (absorbed) FolderFit.autoName(icon, info)
        icon.requestLayout()
        holder.requestLayout()
        layout.requestLayout()
        layout.invalidate()
        return true
    }
}
