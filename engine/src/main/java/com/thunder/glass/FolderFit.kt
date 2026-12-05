package com.thunder.glass

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import com.thunder.glass.internal.call
import com.thunder.glass.internal.callStatic
import com.thunder.glass.internal.classOrNull
import com.thunder.glass.internal.field
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * Smart cell fitting for multi-cell folders:
 *  - [makeRoom]: no free rectangle for the folder's shape -> pick the rectangle that needs the FEWEST neighbours moved and
 *    pull those plain apps into the folder (never widgets / other folders), so the shape always fits.
 *  - [autoName]: an unnamed folder gets the best matching name for its apps (Social, Games, Google ...).
 */
internal object FolderFit {

    private const val ITEM_TYPE_FOLDER = 2

    private fun canAbsorb(v: View): Boolean {
        val info = v.tag ?: return false
        val type = info.field("itemType") as? Int ?: return false
        if (type == ITEM_TYPE_FOLDER) return false
        return classOrNull("com.android.launcher3.model.data.FolderInfo").callStatic("willAcceptItemType", type) == true
    }

    private fun spanOf(v: View): IntArray? {
        val lp = v.layoutParams ?: return null
        val x = lp.call("getCellX") as? Int ?: return null
        val y = lp.call("getCellY") as? Int ?: return null
        val w = lp.field("cellHSpan") as? Int ?: 1
        val h = lp.field("cellVSpan") as? Int ?: 1
        return intArrayOf(x, y, w, h)
    }

    /** Views overlapping the rectangle, or null if any of them cannot go into a folder (widget, folder ...). */
    private fun blockersIn(holder: ViewGroup, icon: View, x: Int, y: Int, w: Int, h: Int): List<View>? {
        val out = ArrayList<View>()
        for (i in 0 until holder.childCount) {
            val v = holder.getChildAt(i)
            if (v === icon) continue
            val s = spanOf(v) ?: continue
            if (s[0] < x + w && s[0] + s[2] > x && s[1] < y + h && s[1] + s[3] > y) {
                if (!canAbsorb(v)) return null
                out += v
            }
        }
        return out
    }

    /**
     * Returns the top-left cell {x, y} of a rectangle of wx x wy cells that is now free (the apps that were in the way are
     * inside the folder), or null if there is no such rectangle. Candidates all cover the folder's old top-left cell.
     */
    fun makeRoom(
        icon: View, holder: ViewGroup, layout: ViewGroup,
        wx: Int, wy: Int, cx: Int, cy: Int, countX: Int, countY: Int
    ): IntArray? {
        var bestX = 0
        var bestY = 0
        var bestList: List<View>? = null
        var bestDist = Int.MAX_VALUE
        for (dy in 0 until wy) for (dx in 0 until wx) {
            val x = cx - dx
            val y = cy - dy
            if (x < 0 || y < 0 || x + wx > countX || y + wy > countY) continue
            val list = blockersIn(holder, icon, x, y, wx, wy) ?: continue
            if (list.isEmpty()) continue
            val dist = dx + dy
            val cur = bestList
            if (cur == null || list.size < cur.size || (list.size == cur.size && dist < bestDist)) {
                bestX = x
                bestY = y
                bestList = list
                bestDist = dist
            }
        }
        val blockers = bestList ?: return null
        val folder = icon.call("getFolder") ?: return null
        val folderInfo = folder.call("getInfo") ?: icon.tag ?: return null
        // reading order, so the absorbed apps keep the order they had on the home screen
        val ordered = blockers.sortedWith(compareBy({ spanOf(it)?.get(1) ?: 0 }, { spanOf(it)?.get(0) ?: 0 }))
        for (v in ordered) {
            val item = v.tag ?: continue
            layout.call("markCellsAsUnoccupiedForView", v)
            (v.parent as? ViewGroup)?.removeView(v)
            val rank = (folderInfo.call("getContents") as? List<*>)?.size ?: 0
            folder.call("addFolderContent", item, rank, false)
        }
        return intArrayOf(bestX, bestY)
    }

    // ------------------------------------------------------------------ automatic folder name

    private class Category(val name: String, vararg val keys: String)

    private val categories = listOf(
        Category("Social", "whatsapp", "telegram", "instagram", "facebook", "twitter", "tiktok", "snapchat", "discord",
            "messenger", "signal", "reddit", "linkedin", "threads", "pinterest", "viber", "wechat", "line.android", "musically", "zhiliaoapp"),
        Category("Games", "game", "pubg", "tencent", "supercell", "minecraft", "mojang", "roblox", "garena", "freefire",
            "ludo", "king.com", "activision", "hoyoverse", "mihoyo", "niantic", "ea.game", "gameloft", "nes", "emulator", "ppsspp", "retroarch"),
        Category("Media", "youtube", "netflix", "spotify", "music", "video", "player", "vlc", "mxtech", "radio", "podcast",
            "prime", "hotstar", "twitch", "soundcloud", "deezer", "shazam", "jiosaavn", "gaana", "capcut", "inshot", "kinemaster"),
        Category("Photos", "gallery", "photos", "camera", "photo", "snapseed", "lightroom", "picsart"),
        Category("Browsers", "chrome", "firefox", "browser", "opera", "brave", "duckduckgo", "vivaldi", "edge"),
        Category("Finance", "pay", "bank", "wallet", "paytm", "phonepe", "gpay", "upi", "finance", "invest", "stock", "bhim", "cred", "zerodha", "groww"),
        Category("Shopping", "amazon", "flipkart", "shop", "myntra", "meesho", "ebay", "aliexpress", "swiggy", "zomato", "blinkit", "daraz", "olx"),
        Category("Travel", "maps", "uber", "ola", "booking", "airbnb", "irctc", "makemytrip", "goibibo", "rapido", "navigation", "waze", "transit"),
        Category("Work", "docs", "office", "word", "excel", "powerpoint", "drive", "notes", "keep", "calendar", "slack", "zoom",
            "teams", "meet", "notion", "onenote", "pdf", "scanner", "mail", "gmail", "outlook", "sheets", "slides"),
        Category("Tools", "calculator", "clock", "files", "manager", "settings", "authenticator", "keyboard", "gboard", "cleaner",
            "battery", "guru", "tools", "translate", "weather", "compass", "recorder", "vpn", "flashlight", "torch", "backup", "mt.manager", "bin.mt")
    )

    private fun tokens(info: Any): String {
        val title = (info.field("title") as? CharSequence)?.toString()?.lowercase(Locale.ROOT) ?: ""
        val pkg = (info.call("getTargetPackage") as? String)?.lowercase(Locale.ROOT) ?: ""
        return "$title $pkg"
    }

    /** Picks the single best name for these apps; "Apps" when nothing clearly fits. */
    fun bestName(apps: List<Any>): String {
        if (apps.isEmpty()) return "Apps"
        val text = apps.map { tokens(it) }
        var google = 0
        for (t in text) if (t.contains("com.google.") || t.contains("google")) google++
        var best: Category? = null
        var bestCount = 0
        for (c in categories) {
            val n = text.count { t -> c.keys.any { t.contains(it) } }
            if (n > bestCount) {
                best = c
                bestCount = n
            }
        }
        // mostly Google apps (Chrome, Gmail, Gboard ...) -> "Google", whatever their category
        if (google * 2 > apps.size && google >= bestCount) return "Google"
        val need = if (apps.size <= 2) 1 else (apps.size * 2 + 4) / 5 // at least 40 %
        return if (best != null && bestCount >= need) best.name else "Apps"
    }

    private fun writerOf(context: Context?): Any? {
        var c: Context? = context
        var guard = 0
        while (c != null && guard++ < 8) {
            c.call("getModelWriter")?.let { return it }
            c = (c as? ContextWrapper)?.baseContext
        }
        return null
    }

    /** Names an unnamed folder after its apps. A name the user typed is never replaced. */
    fun autoName(icon: View, info: Any) {
        val current = info.field("title") as? CharSequence
        if (!current.isNullOrBlank()) return
        val contents = info.call("getContents") as? List<*> ?: return
        val apps = contents.filterNotNull()
        if (apps.isEmpty()) return
        info.call("setTitle", bestName(apps), writerOf(icon.context))
    }
}

/**
 * Drop highlight (and drag-preview size) that follow the real folder shape: the big / row / column rounded square, not a
 * plain box over the covered cells.
 */
internal object DropOutline {

    private const val ITEM_TYPE_FOLDER = 2

    private var dragId = -1
    private var source: WeakReference<View>? = null
    private val cell = Rect()
    private val box = RectF()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    /** CellLayout.visualizeDropLocation: remember which folder (if any) is being dragged. */
    fun onVisualize(dragInfo: Any?) {
        val type = dragInfo.field("itemType") as? Int
        val id = dragInfo.field("id") as? Int
        if (dragInfo == null || type != ITEM_TYPE_FOLDER || id == null) {
            dragId = -1
            source = null
            return
        }
        if (id != dragId) {
            dragId = id
            source = null
        }
    }

    private fun scan(holder: ViewGroup?): View? {
        if (holder == null) return null
        for (i in 0 until holder.childCount) {
            val v = holder.getChildAt(i)
            val t = v.tag ?: continue
            if ((t.field("itemType") as? Int) == ITEM_TYPE_FOLDER && (t.field("id") as? Int) == dragId) return v
        }
        return null
    }

    /** The (hidden) folder icon being dragged: it knows the exact geometry of the folder shape. */
    private fun findSource(layout: ViewGroup): View? {
        source?.get()?.let { if (it.isAttachedToWindow) return it }
        var found = scan(layout.call("getShortcutsAndWidgets") as? ViewGroup)
        if (found == null) {
            val parent = layout.parent as? ViewGroup
            if (parent != null) for (i in 0 until parent.childCount) {
                found = scan(parent.getChildAt(i).call("getShortcutsAndWidgets") as? ViewGroup)
                if (found != null) break
            }
        }
        if (found != null) source = WeakReference(found)
        return found
    }

    /** Draws the highlight as the folder's own shape. False = not a folder drag, caller draws the stock box. */
    fun draw(layout: ViewGroup, canvas: Canvas, paint: Paint, lp: Any?): Boolean {
        if (dragId < 0 || lp == null) return false
        if (!GlassConfig.active(PrefKeys.FOLDER)) return false
        val v = findSource(layout) ?: return false
        val bg = v.field("mBackground") ?: return false
        if ((bg.field("mFolderStyle") as? Int) != 1) return false
        val preview = bg.field("previewSize") as? Int ?: return false
        val offY = bg.field("basePreviewOffsetY") as? Int ?: return false
        if (preview <= 0) return false
        val cx = lp.call("getCellX") as? Int ?: return false
        val cy = lp.call("getCellY") as? Int ?: return false
        val hs = lp.field("cellHSpan") as? Int ?: 1
        val vs = lp.field("cellVSpan") as? Int ?: 1
        layout.call("cellToRect", cx, cy, hs, vs, cell)
        if (cell.isEmpty) return false

        val w = preview + FolderSpan.extraX(v).coerceAtLeast(0).toFloat()
        val h = preview + FolderSpan.extraY(v).coerceAtLeast(0).toFloat()
        val left = cell.exactCenterX() - w / 2f
        val top = cell.top + offY.toFloat()
        box.set(left, top, left + w, top + h)
        val mode = FolderPrefs.homeMode(dragId.toLong())
        val radius = GlassEngine.folderRadius(mode, preview.toFloat(), w, h)
        val radii = GlassEngine.folderRadii(mode, preview.toFloat(), w, h)

        // soft fill + border, same colour as the stock outline (Orb is a circle, Leaf has its leaf corners)
        fill.style = Paint.Style.FILL
        fill.color = paint.color
        fill.alpha = (paint.alpha * 0.16f).toInt()
        GlassEngine.drawShape(canvas, box, radius, radii, fill)
        val half = paint.strokeWidth / 2f
        box.inset(half, half)
        val r = (radius - half).coerceAtLeast(0f)
        val ri = radii?.let { src -> FloatArray(8) { (src[it] - half).coerceAtLeast(0f) } }
        GlassEngine.drawShape(canvas, box, r, ri, paint)
        return true
    }

    /** FolderIcon.getWorkspaceVisualDragBounds: the drag picture covers the whole shape, not only the one-cell square. */
    fun expandDragBounds(view: View, bounds: Rect) {
        if (!GlassConfig.active(PrefKeys.FOLDER)) return
        val bg = view.field("mBackground")
        if ((bg.field("mFolderStyle") as? Int) != 1) return
        val ex = FolderSpan.extraX(view)
        val ey = FolderSpan.extraY(view)
        if (ex <= 0 && ey <= 0) return
        bounds.left -= ex / 2
        bounds.right += ex - ex / 2
        bounds.bottom += ey
    }
}
