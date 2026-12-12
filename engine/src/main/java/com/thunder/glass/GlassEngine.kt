package com.thunder.glass

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.View
import android.view.WindowManager
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.HostApplication
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.IntFunction

/**
 * The one public entry point. Everything is static and uses only Java/Android types so smali can call it:
 *
 *   invoke-static {p0, v0}, Lcom/thunder/glass/GlassEngine;->attach(Landroid/view/View;Ljava/lang/String;)V
 *
 * Surface / tint names are the PrefKeys names ("tiles", "tile_tint", "buttons", ...).
 * Settings live in Settings.System as thunder_glass_<name> (see ModulePrefs).
 */
object GlassEngine {

    private const val TAG = "GlassEngine"

    private class Attached(val original: Drawable?, val wrapper: Drawable)

    private val attached = WeakHashMap<View, Attached>()
    private val refreshListeners = CopyOnWriteArrayList<Runnable>()
    private val blurListeners = CopyOnWriteArrayList<Runnable>()

    @Volatile
    private var started = false

    // ------------------------------------------------------------------ lifecycle

    /** Safe to call many times, from any process. Everything else calls it lazily when it has a Context. */
    @JvmStatic
    fun init(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        Guard.run(TAG, Unit) {
            HostApplication.remember(context)
            ModulePrefs.init(context)
            GlassConfig.reload()
            ModulePrefs.addListener { key ->
                // the unlock tick changes on every unlock: it is a signal, not a setting, so nothing is reloaded for it
                if (key != PrefKeys.UNLOCK_TICK) {
                    GlassConfig.reload()
                    refreshAll()
                }
                UnlockSettle.onPrefsChanged(key)
            }
            CapturePacing.start { refreshAll() }
            GlassLog.i("engine threads: ${EnginePool.describe()}")
            WindowBlurState.start { blurListeners.forEach { Guard.run(TAG, Unit) { it.run() } } }
            GlassLog.i("engine started in ${android.app.Application.getProcessName()}")
        }
    }

    @JvmStatic
    fun init(view: View) = init(view.context)

    @JvmStatic
    fun setDebug(enabled: Boolean) {
        GlassLog.debug = enabled
    }

    /** Extra refresh work from hook-side code (Compose recomposition etc.). Runs on the main thread on every settings change. */
    @JvmStatic
    fun addRefreshListener(listener: Runnable) {
        refreshListeners.addIfAbsent(listener)
    }

    /** Cross-window-blur setting changed. */
    @JvmStatic
    fun addBlurListener(listener: Runnable) {
        blurListeners.addIfAbsent(listener)
    }

    /** Main-thread callback after each new backdrop frame (lets Compose hosts invalidate). */
    @JvmStatic
    fun addFrameListener(listener: Runnable) = ViewGlass.addFrameListener(listener)

    @JvmStatic
    fun isCrossWindowBlurEnabled(): Boolean = WindowBlurState.enabled

    private fun refreshAll() {
        Guard.run(TAG, Unit) {
            ViewGlassUnderlay.refresh()
            CapturePacing.refresh()
            UnlockRipple.refresh()
            LockscreenClockGlass.refresh()
            val views = synchronized(attached) { attached.keys.toList() }
            views.forEach { it.invalidate() }
            ViewGlass.requestFrame()
            refreshListeners.forEach { Guard.run(TAG, Unit) { it.run() } }
        }
    }

    // ------------------------------------------------------------------ config readers

    /** Master switch and capture available. */
    @JvmStatic
    fun isActive(): Boolean = GlassConfig.isActive

    /** Is this surface (PrefKeys name, e.g. "tiles") on right now. */
    @JvmStatic
    fun isEnabled(surface: String): Boolean = GlassConfig.active(surface)

    /** 0..1 tint for a *_tint key. */
    @JvmStatic
    fun tint(key: String): Float = GlassConfig.tint(key)

    // ------------------------------------------------------------------ views

    /** Puts live glass behind [view]'s content; its current background is used as the shape. */
    @JvmStatic
    fun attach(view: View, surface: String) = attach(view, surface, 1f)

    /** [saturation] multiplies the surface's glass saturation for this view only (1 = as configured). */
    @JvmStatic
    fun attach(view: View, surface: String, saturation: Float) {
        Guard.run(TAG, Unit) {
            init(view)
            if (attached.containsKey(view)) return@run
            val original = view.background
            val glass = ViewGlassDrawable(view, original) { paramsFor(view, surface, saturation) }
            val wrapper = LayerDrawable(arrayOf<Drawable>(glass, original ?: ColorDrawable(0)))
            attached[view] = Attached(original, wrapper)
            view.background = wrapper
        }
    }

    @JvmStatic
    fun detach(view: View) {
        Guard.run(TAG, Unit) {
            val entry = attached.remove(view) ?: return@run
            if (view.background === entry.wrapper) view.background = entry.original
        }
    }

    /**
     * For hosts that draw themselves (a Compose draw modifier, a custom View.onDraw).
     * [left]/[top] are relative to [view]; [radii] has 8 values (x,y per corner).
     */
    @JvmStatic
    fun drawRegion(
        view: View,
        canvas: Canvas,
        surface: String,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radii: FloatArray
    ): Boolean = Guard.run(TAG, false) {
        init(view)
        if (!GlassConfig.active(surface)) return@run false
        val s = GlassConfig.surface(surface)
        ViewGlass.drawView(view, canvas, left, top, width, height, radii, s.blurRadiusPx, 0, s.style)
    }

    // ------------------------------------------------------------------ launcher folders

    /**
     * Closed folder icon background (Launcher3 PreviewBackground.drawBackground).
     * [view] is the view whose canvas is being drawn (the CellLayout while drawing is delegated, else the FolderIcon).
     * [style] 1 = rounded square (radius 15% of [previewSize]); anything else is the icon shape, in which case
     * [clip] must be that shape's path (canvas coordinates) and [scaledRadius] its radius.
     * Returns true when glass was drawn, so the caller skips the stock fill.
     */
    @JvmStatic
    fun drawFolderIcon(
        view: View,
        canvas: Canvas,
        style: Int,
        previewSize: Int,
        scale: Float,
        offsetX: Int,
        offsetY: Int,
        scaledRadius: Int,
        clip: Path?
    ): Boolean = drawFolderIcon(view, canvas, style, previewSize, scale, offsetX, offsetY, scaledRadius, clip, 0)

    /** Same as above plus the folder's home mode (0 grid, 1 row, 2 column, 3 big). */
    @JvmStatic
    fun drawFolderIcon(
        view: View,
        canvas: Canvas,
        style: Int,
        previewSize: Int,
        scale: Float,
        offsetX: Int,
        offsetY: Int,
        scaledRadius: Int,
        clip: Path?,
        homeMode: Int
    ): Boolean = drawFolderIcon(view, canvas, style, previewSize, scale, offsetX, offsetY, scaledRadius, clip, homeMode, 0, 0)

    /**
     * Same as above plus [extraX] / [extraY]: how much wider / taller than one cell the folder is (it spans several
     * cells). The preview square sits at the top and is centred horizontally in the view, so the shape grows
     * downwards and to both sides. Only the rounded-square style (1) changes shape.
     */
    @JvmStatic
    fun drawFolderIcon(
        view: View,
        canvas: Canvas,
        style: Int,
        previewSize: Int,
        scale: Float,
        offsetX: Int,
        offsetY: Int,
        scaledRadius: Int,
        clip: Path?,
        homeMode: Int,
        extraX: Int,
        extraY: Int
    ): Boolean = Guard.run(TAG, false) {
        init(view)
        if (!GlassConfig.active(PrefKeys.FOLDER)) return@run false
        var left: Float
        var top: Float
        var width: Float
        var height: Float
        val radius: Float
        var radii: FloatArray? = null
        if (style == 1) {
            val size = previewSize * scale
            val inset = (previewSize - size) / 2f
            left = offsetX + inset
            top = offsetY + inset
            width = size
            height = size
            var r = previewSize * 0.15f
            if (homeMode != FolderPrefs.MODE_GRID || extraX > 0 || extraY > 0) {
                val ex = extraX.coerceAtLeast(0).toFloat()
                val ey = extraY.coerceAtLeast(0).toFloat()
                width = size + ex
                height = size + ey
                left -= ex / 2f
                r = folderRadius(homeMode, size, width, height)
                radii = folderRadii(homeMode, size, width, height)
            }
            radius = r
        } else {
            val size = scaledRadius * 2f
            left = offsetX.toFloat()
            top = offsetY.toFloat()
            width = size
            height = size
            radius = scaledRadius.toFloat()
        }
        drawFolderGlass(view, canvas, left, top, width, height, radius, clip, radii)
    }

    /** Corner radius of the multi-cell folder shape (shared by the folder glass, the drop highlight). */
    internal fun folderRadius(homeMode: Int, size: Float, width: Float, height: Float): Float {
        val r = when (homeMode) {
            FolderPrefs.MODE_BIG, FolderPrefs.MODE_TILE -> TILE_R_BIG * size
            FolderPrefs.MODE_SPOT -> TILE_R_SPOT * size
            FolderPrefs.MODE_ORB -> 0.5f * minOf(width, height) // full circle
            FolderPrefs.MODE_DUO -> TILE_R_DUO * size
            FolderPrefs.MODE_ARCH -> TILE_R_ARCH_BOTTOM * minOf(width, height)
            FolderPrefs.MODE_LEAF -> TILE_R_LEAF_BIG * minOf(width, height)
            FolderPrefs.MODE_COLUMN -> TILE_R_COLUMN * size
            else -> TILE_R_ROW * size // row: rounded square corners like Big / Column, not a full pill
        }
        return minOf(r, minOf(width, height) * 0.5f)
    }

    /**
     * Per-corner radii (8 values, x/y per corner: top-left, top-right, bottom-right, bottom-left) for shapes whose corners
     * differ (Leaf). Null = all four corners use [folderRadius].
     */
    internal fun folderRadii(homeMode: Int, size: Float, width: Float, height: Float): FloatArray? {
        val m = minOf(width, height)
        if (homeMode == FolderPrefs.MODE_ARCH) {
            val top = TILE_R_ARCH_TOP * m
            val bottom = TILE_R_ARCH_BOTTOM * m
            return floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
        }
        if (homeMode != FolderPrefs.MODE_LEAF) return null
        val big = TILE_R_LEAF_BIG * m
        val small = TILE_R_LEAF_SMALL * m
        return floatArrayOf(big, big, small, small, big, big, small, small)
    }

    /** CellLayout.visualizeDropLocation (start): the dragged item, so the highlight can take a folder's shape. */
    @JvmStatic
    fun onDropVisualize(dragInfo: Any?) {
        Guard.run(TAG, Unit) { DropOutline.onVisualize(dragInfo) }
    }

    /** CellLayout.visualizeGrid, instead of the stock rounded box. True = the folder-shaped highlight was drawn. */
    @JvmStatic
    fun drawDropOutline(layout: android.view.ViewGroup, canvas: Canvas, paint: android.graphics.Paint, lp: Any?): Boolean =
        Guard.run(TAG, false) { DropOutline.draw(layout, canvas, paint, lp) }

    /** FolderIcon.getWorkspaceVisualDragBounds (after getPreviewBounds): widens the drag picture to the whole shape. */
    @JvmStatic
    fun expandFolderDragBounds(view: View, bounds: android.graphics.Rect) {
        Guard.run(TAG, Unit) { DropOutline.expandDragBounds(view, bounds) }
    }

    /** Extra width / height (px) of a multi-cell folder, read from the folder view and its FolderInfo. */
    @JvmStatic
    fun folderExtraX(view: View?): Int = Guard.run(TAG, 0) { FolderSpan.ensureShape(view); FolderSpan.extraX(view) }

    @JvmStatic
    fun folderExtraY(view: View?): Int = Guard.run(TAG, 0) { FolderSpan.extraY(view) }

    /** Keeps the folder name under a multi-cell shape (call at the start of FolderIcon.dispatchDraw). */
    @JvmStatic
    fun positionFolderLabel(view: View) {
        Guard.run(TAG, Unit) { FolderSpan.ensureShape(view); FolderSpan.placeLabel(view) }
    }

    // ------------------------------------------------------------------ closed folder: swipe to flip pages

    /** FolderIcon.onTouchEvent: swipe left / right on a closed folder flips its preview page. True = event consumed. */
    @JvmStatic
    fun folderSwipe(view: View, event: MotionEvent): Boolean = Guard.run(TAG, false) { FolderPreviewPager.onTouch(view, event) }

    /** PreviewItemManager.draw: fade + zoom while the page changes (dim 0 = nothing to do). */
    @JvmStatic
    fun folderPreviewBegin(view: View, canvas: Canvas, dim: Float) {
        Guard.run(TAG, Unit) { FolderPreviewPager.begin(view, canvas, dim) }
    }

    /** PreviewItemManager.draw, after the canvas is restored: glass shine sweep and page dots. */
    @JvmStatic
    fun folderPreviewEnd(view: View, canvas: Canvas) {
        Guard.run(TAG, Unit) { FolderPreviewPager.end(view, canvas) }
    }

    /** Folder.animateOpen: turns on the 3D page flip of the open folder's pages. */
    @JvmStatic
    fun folderAttach(folder: View) {
        Guard.run(TAG, Unit) { FolderPageFx.attach(folder) }
    }

    /** Folder.animateOpen: the open-folder page that holds the first app of the preview page now shown. */
    @JvmStatic
    fun folderOpenPage(view: View): Int = Guard.run(TAG, 0) { FolderPreviewPager.openPage(view) }

    /** PreviewItemManager.onFolderClose: show the page the folder was closed on (argument = open-folder page). */
    @JvmStatic
    fun folderPreviewGoto(view: View, page: Int) {
        Guard.run(TAG, Unit) { FolderPreviewPager.onFolderClosed(view, page) }
    }

    /** Keeps the shown page inside 0 until page count (apps may have been removed). */
    @JvmStatic
    fun folderClampPage(view: View, page: Int): Int = Guard.run(TAG, 0) { FolderPreviewPager.clampPage(view, page) }

    /** Index of the first app on preview page [page] (FolderIcon.getPreviewItemsOnPage). Page 0 = 0. */
    @JvmStatic
    fun folderPreviewPageStart(view: View, page: Int): Int = Guard.run(TAG, 0) { FolderPreviewPager.startOf(view, page) }

    /** Index of the first app on the page the closed folder shows (0 for page 1). */
    @JvmStatic
    fun folderPageStart(view: View): Int = Guard.run(TAG, 0) { FolderPreviewPager.pageStart(view) }

    /**
     * Gives the folder its cells for the chosen home look (tile 3x3 icons in 2x2 cells, big 2x2, row 3x1, column 1x2) and re-places it in
     * the CellLayout. Returns true if span / position changed: then save [info] with IModelWriter.updateItemInDatabase.
     */
    @JvmStatic
    fun applyFolderSpan(icon: View, info: Any): Boolean = Guard.run(TAG, false) { FolderSpan.apply(icon, info) }

    /** How many apps the closed folder draws: slots, or (slots - 1) normal icons + 4 small ones when there are more apps. */
    @JvmStatic
    fun folderMaxPreview(mode: Int, count: Int): Int {
        val slots = previewSlots(mode, count)
        return if (count > slots) slots - 1 + 4 else slots
    }

    /** Icon slots of a closed folder (Tile 3x3 = 9, Big 2x2 = 4, Row 3 or 4, Column 3). */
    @JvmStatic
    fun previewSlots(mode: Int, count: Int): Int = when (mode) {
        FolderPrefs.MODE_COLUMN -> 3
        FolderPrefs.MODE_ROW -> if (count >= 4) 4 else 3
        FolderPrefs.MODE_BIG, FolderPrefs.MODE_ORB, FolderPrefs.MODE_LEAF, FolderPrefs.MODE_ARCH -> 4
        FolderPrefs.MODE_SPOT -> 3
        FolderPrefs.MODE_DUO -> 2
        else -> 9
    }

    /**
     * Open folder footer: the stock arrows and page dots are hidden and the closed-folder pill dots are drawn instead
     * (see FolderOpenDots). Call with mLeftArrow, mRightArrow, mPageIndicator (any may be null); safe to call repeatedly.
     */
    @JvmStatic
    fun styleFolderIndicators(left: View?, right: View?, dots: View?) {
        Guard.run(TAG, Unit) { FolderOpenDots.apply(left, right, dots) }
    }

    /** Number of preview icons of a closed folder that open their app directly; the rest (small icons) open the folder. */
    @JvmStatic
    fun folderDirectCount(mode: Int, count: Int): Int {
        val slots = previewSlots(mode, count)
        return if (count > slots) slots - 1 else count
    }

    /**
     * Which preview app was tapped in a closed multi-cell folder (call from FolderIcon.onTouchEvent / onClick with the touch point in
     * the preview square's coordinates). Returns the app index to open directly, or -1 = open (expand) the folder.
     * Folder with more apps than slots: the first (slots - 1) icons open their app, the last slot (the 4 small icons) and empty space expand.
     * Folder with all apps visible: every icon opens its app.
     */
    @JvmStatic
    fun folderHitTest(
        mode: Int, numItems: Int, shown: Int,
        avail: Float, extraX: Float, extraY: Float, icon: Float,
        x: Float, y: Float
    ): Int = Guard.run(TAG, -1) {
        val slots = previewSlots(mode, numItems)
        val direct = if (numItems > slots) slots - 1 else minOf(numItems, slots)
        val out = FloatArray(3)
        for (i in 0 until minOf(direct, shown)) {
            folderSlot(mode, i, numItems, avail, extraX, extraY, icon, out)
            val size = icon * out[2] * BIG_RENDER_FACTOR.coerceAtMost(1f)
            val cx = out[0] + icon * out[2] / 2f
            val cy = out[1] + icon * out[2] / 2f
            if (Math.abs(x - cx) <= size / 2f && Math.abs(y - cy) <= size / 2f) return@run i
        }
        -1
    }

    /**
     * Position and scale of preview item [index] for the multi-cell look (old "folder tile" design).
     * [avail] = preview square, [extraX]/[extraY] = extra cells, [icon] = intrinsic icon size.
     * Writes x, y (top-left, relative to the preview square) and scale to [out].
     *
     * Same maths as the old FolderIcon.layoutBig: inner padding 7% of the smaller tile side, one slot per cell,
     * icon = 86% of the smaller slot side (wide short slots, e.g. 3x1, may use 96% of the slot height).
     * With more apps than slots the last slot holds a 2x2 block of small icons (46% size).
     */
    @JvmStatic
    fun folderSlot(
        mode: Int, index: Int, numItems: Int,
        avail: Float, extraX: Float, extraY: Float, icon: Float, out: FloatArray
    ) {
        if (isShaped(mode)) {
            shapedSlot(mode, index, numItems, avail, extraX, extraY, icon, out)
            return
        }
        val cols = when (mode) { FolderPrefs.MODE_ROW -> if (numItems >= 4) 4 else 3; FolderPrefs.MODE_BIG -> 2; FolderPrefs.MODE_TILE -> 3; else -> 1 }
        val rows = when (mode) { FolderPrefs.MODE_COLUMN, FolderPrefs.MODE_TILE -> 3; FolderPrefs.MODE_BIG -> 2; else -> 1 }
        val slots = cols * rows
        val tileW = avail + extraX
        val tileH = avail + extraY
        val pad = (if (mode == FolderPrefs.MODE_COLUMN) TILE_PAD_COLUMN else TILE_PAD) * minOf(tileW, tileH)
        val slotW = (tileW - 2f * pad) / cols
        val slotH = (tileH - 2f * pad) / rows
        // Big folder that is not full: bigger icons that fill the slots, so there is less empty space around them
        val fewBig = mode == FolderPrefs.MODE_BIG && numItems <= slots
        val iconK = when {
            fewBig -> TILE_ICON_BIG_FEW
            mode == FolderPrefs.MODE_BIG -> TILE_ICON_BIG
            mode == FolderPrefs.MODE_COLUMN -> TILE_ICON_COLUMN
            else -> TILE_ICON
        }
        var c = iconK * minOf(slotW, slotH)
        if (slotH * 1.25f < slotW || mode == FolderPrefs.MODE_ROW) c = maxOf(c, TILE_ICON_WIDE * slotH)
        var slot = index
        var mini = -1
        if (numItems > slots && index >= slots - 1) {
            slot = slots - 1
            mini = (index - (slots - 1)).coerceIn(0, 3)
        }
        // icons sit close together (cap on the slot pitch) and the block is centred in the tile
        val gap = when (mode) { FolderPrefs.MODE_BIG, FolderPrefs.MODE_TILE -> TILE_GAP_BIG; FolderPrefs.MODE_COLUMN -> TILE_GAP_COLUMN; else -> TILE_GAP_ROW }
        // a Big folder that is not full (4 apps or fewer) looks loose: tighter pitch so the icons sit together
        val loose = fewBig
        val pitchGap = if (loose) TILE_GAP_BIG_FEW else gap
        // Row: with 3 or fewer apps the icons sit exactly on the grid columns (pitch = one cell width). From 4 apps the
        // 4 icons are spread evenly with the same margin at the left / right as at the top / bottom.
        // (3 apps: extraX = 2 cells + ROW_EXTRA_W cells, so one cell = extraX / (2 + ROW_EXTRA_W).)
        var pitchX = if (mode == FolderPrefs.MODE_ROW && extraX > 0f) {
            if (cols >= 4) {
                val vis = ROW_VISIBLE * c
                val m = ((tileH - vis) / 2f).coerceAtLeast(0f)
                (tileW - 2f * m - vis) / (cols - 1)
            } else extraX / (2f + FolderSpan.ROW_EXTRA_W)
        } else minOf(slotW, c * pitchGap)
        var pitchY = minOf(slotH, c * pitchGap)
        if (mode == FolderPrefs.MODE_BIG) {
            // 2x2 tile: icon = BIG_ICON_RATIO of the tile, fixed gap between icons. The Y pitch is derived so the margin
            // is the SAME on all four sides (the tile is a bit taller than wide, so the rows spread a little more).
            val ref = minOf(tileW, tileH)
            c = BIG_ICON_RATIO * ref
            pitchX = c + BIG_GAP_RATIO * ref
            val marginX = (tileW - pitchX - c) / 2f
            pitchY = maxOf(pitchX, tileH - 2f * marginX - c)
        }
        if (mode == FolderPrefs.MODE_TILE) {
            // 3x3 tile: compact 2x2-cell folder holding 3x3 small icons (same small icon size as the Row / Column folders).
            // icon = GRID_ICON_RATIO of the tile, fixed gap, same margin on all four sides
            val ref = minOf(tileW, tileH)
            c = GRID_ICON_RATIO * ref
            pitchX = c + GRID_GAP_RATIO * ref
            val marginX = (tileW - 2f * pitchX - c) / 2f
            pitchY = maxOf(pitchX, (tileH - 2f * marginX - c) / 2f)
        }
        val centreX = -extraX / 2f + tileW / 2f
        val centreY = tileH / 2f
        val cx = centreX + ((slot % cols) - (cols - 1) / 2f) * pitchX
        val cy = centreY + ((slot / cols) - (rows - 1) / 2f) * pitchY
        var x = cx - c / 2f
        var y = cy - c / 2f
        var size = c
        if (mini >= 0) {
            x += (mini % 2) * 0.54f * c
            y += (mini / 2) * 0.54f * c
            size = 0.46f * c
        }
        // measured on device: Big folder icons are drawn about 11% smaller than the scale asked for, so ask for more
        val k = if (mode == FolderPrefs.MODE_BIG || mode == FolderPrefs.MODE_TILE) 1f / BIG_RENDER_FACTOR else 1f
        // the bigger asked box is anchored at its top-left, so the visible icon sat (k-1)/2 right and down of where it
        // should be (that was the extra padding on top / left). Move the box back so the visible icon is centred.
        x -= size * (k - 1f) / 2f
        y -= size * (k - 1f) / 2f
        out[0] = x
        out[1] = y
        out[2] = if (icon > 0f) size / icon * k else 1f
    }

    /** Looks whose icon positions come from [shapedSlot] (everything added after Big / Tile / Row / Column). */
    internal fun isShaped(mode: Int) =
        mode == FolderPrefs.MODE_ORB || mode == FolderPrefs.MODE_LEAF || mode == FolderPrefs.MODE_SPOT ||
            mode == FolderPrefs.MODE_DUO || mode == FolderPrefs.MODE_ARCH

    /**
     * Icon slots of a shaped look: Spotlight 3, Duo 2, the 2x2 looks 4. With more apps than slots the last slot is a 2x2
     * block of small icons.
     */
    internal fun shapedSlots(mode: Int) = when (mode) {
        FolderPrefs.MODE_SPOT -> 3
        FolderPrefs.MODE_DUO -> 2
        else -> 4
    }

    /**
     * Where [slot] sits in a SQUARE shaped look (Orb, Leaf, Arch, Spotlight) holding [n] apps: out = centre u, centre v and
     * icon size c, all as fractions of the tile side. The icons are always centred in the shape:
     *  - Orb / Leaf / Arch: 4+ apps a 2x2 block; 3 apps two on top and one centred below; 2 apps side by side in the
     *    middle; 1 app big in the middle. (Fewer apps = bigger icons, so a sparse folder never looks empty.)
     *  - Spotlight: one big icon left, two smaller right; two apps are centred in height, a lone app is centred.
     */
    internal fun shapedFrac(mode: Int, slot: Int, n: Int, out: FloatArray) {
        if (mode == FolderPrefs.MODE_SPOT) {
            when (slot) {
                0 -> {
                    out[0] = if (n <= 1) 0.5f else 0.32f
                    out[1] = 0.5f
                    out[2] = if (n <= 1) SPOT_BIG_ALONE else SPOT_BIG
                }
                else -> {
                    out[0] = 0.76f
                    out[1] = if (n <= 2) 0.5f else if (slot == 1) 0.325f else 0.675f
                    out[2] = SPOT_SMALL
                }
            }
            return
        }
        val icon: Float
        val gap: Float
        when (mode) {
            FolderPrefs.MODE_ORB -> { icon = ORB_ICON; gap = ORB_GAP }
            FolderPrefs.MODE_ARCH -> { icon = ARCH_ICON; gap = ARCH_GAP }
            else -> { icon = LEAF_ICON; gap = LEAF_GAP }
        }
        val off = (icon + gap) / 2f
        when {
            n >= 4 -> {
                out[0] = 0.5f + (if (slot % 2 == 0) -off else off)
                out[1] = 0.5f + (if (slot / 2 == 0) -off else off)
                out[2] = icon
            }
            n == 3 -> {
                // two on top, one centred below; the group is centred vertically
                out[0] = if (slot == 2) 0.5f else 0.5f + (if (slot == 0) -off else off)
                out[1] = 0.5f + (if (slot < 2) -off else off) * 0.95f
                out[2] = icon
            }
            n == 2 -> {
                val big = icon * 1.12f
                out[0] = 0.5f + (if (slot == 0) -1f else 1f) * (big + gap) / 2f
                out[1] = 0.5f
                out[2] = big
            }
            else -> {
                out[0] = 0.5f
                out[1] = 0.5f
                out[2] = icon * 1.55f
            }
        }
    }

    /**
     * Slots of the shaped looks (see [shapedFrac] for the square ones). Duo is a slim pill: two icons side by side, as big
     * as the pill is high, centred (one app: bigger, in the middle). With more apps than slots the last slot holds a 2x2
     * block of small icons, like the other shapes.
     */
    private fun shapedSlot(
        mode: Int, index: Int, numItems: Int,
        avail: Float, extraX: Float, extraY: Float, icon: Float, out: FloatArray
    ) {
        val tileW = avail + extraX
        val tileH = avail + extraY
        val ref = minOf(tileW, tileH)
        val slots = shapedSlots(mode)
        var slot = index
        var mini = -1
        if (numItems > slots && index >= slots - 1) {
            slot = slots - 1
            mini = (index - (slots - 1)).coerceIn(0, 3)
        }
        val cx: Float
        val cy: Float
        val c: Float
        if (mode == FolderPrefs.MODE_DUO) {
            c = (if (numItems <= 1) DUO_ALONE else DUO_ICON) * tileH
            val colW = (tileW - c * 2f) / 3f // equal space left, between and right
            val tileLeft = -extraX / 2f
            cx = if (numItems <= 1) tileLeft + tileW / 2f else tileLeft + colW + c / 2f + slot * (colW + c)
            cy = tileH / 2f
        } else {
            val f = FloatArray(3)
            shapedFrac(mode, slot, numItems, f)
            c = f[2] * ref
            cx = -extraX / 2f + tileW / 2f + (f[0] - 0.5f) * ref
            cy = tileH / 2f + (f[1] - 0.5f) * ref
        }
        var x = cx - c / 2f
        var y = cy - c / 2f
        var size = c
        if (mini >= 0) {
            x += (mini % 2) * 0.54f * c
            y += (mini / 2) * 0.54f * c
            size = 0.46f * c
        }
        // same render-size correction as the Big folder (see folderSlot)
        val k = 1f / BIG_RENDER_FACTOR
        x -= size * (k - 1f) / 2f
        y -= size * (k - 1f) / 2f
        out[0] = x
        out[1] = y
        out[2] = if (icon > 0f) size / icon * k else 1f
    }

    // new looks: icon size / gap as fractions of the tile side (Duo: of the pill height)
    private const val ORB_ICON = 0.34f
    private const val ORB_GAP = 0.035f
    private const val LEAF_ICON = 0.33f
    private const val LEAF_GAP = 0.05f
    private const val ARCH_ICON = 0.32f
    private const val ARCH_GAP = 0.05f
    private const val SPOT_BIG = 0.46f
    private const val SPOT_BIG_ALONE = 0.50f
    private const val SPOT_SMALL = 0.30f
    private const val DUO_ICON = 0.74f
    private const val DUO_ALONE = 0.80f

    // tile look constants (taken from the old folder_tile_fix FolderIcon)
    private const val TILE_PAD = 0.07f
    // visible icon size / asked icon size in the Row folder (measured: 130px drawn for 145px asked)
    private const val ROW_VISIBLE = 0.9f
    // Column (1x3) folder: smaller inner padding and bigger icons, so left/right space is not much more than top/bottom
    private const val TILE_PAD_COLUMN = 0.05f
    private const val TILE_ICON_COLUMN = 0.92f
    private const val TILE_ICON = 0.86f
    private const val TILE_ICON_WIDE = 0.96f
    // icon size in a Big folder with more than 4 apps (3 icons + 4 small); bigger = less empty space around the icons
    private const val TILE_ICON_BIG = 0.94f
    // Big folder (2x2) look, as fractions of the tile: icon size, slot pitch; Y stretch for tiles taller than wide
    private const val BIG_ICON_RATIO = 0.36f
    // 3x3 tile (2x2 cells) look: icon size and gap as fractions of the tile (3 icons + 2 gaps + margins = 1)
    private const val GRID_ICON_RATIO = 0.29f
    private const val GRID_GAP_RATIO = 0.03f
    private const val BIG_GAP_RATIO = 0.075f // gap between the big-folder icons, x tile size
    // drawn icon size / asked icon size on the device (0.89 measured); raise it if icons come out too big
    private const val BIG_RENDER_FACTOR = 0.89f
    private const val BIG_PITCH_RATIO = 0.456f
    private const val BIG_PITCH_Y_STRETCH = 1.10f
    // icon size in a Big folder with 4 apps or fewer (x smaller slot side); try 0.80 .. 0.92
    private const val TILE_ICON_BIG_FEW = 0.88f
    // slot pitch = icon size x this (smaller = icons closer together); corner radius = this x one-cell size
    private const val TILE_GAP_BIG = 1.25f
    // Big folder with 4 apps or fewer: smaller pitch = icons closer together (1.30 = icons fill the slots)
    private const val TILE_GAP_BIG_FEW = 1.30f
    private const val TILE_GAP_COLUMN = 1.25f
    private const val TILE_GAP_ROW = 1.40f
    private const val TILE_R_BIG = 0.35f
    // Spotlight: a bit squarer than Big so the big icon on the left sits well inside the corners
    private const val TILE_R_SPOT = 0.30f
    // Leaf: two opposite corners are big (top-left, bottom-right), the other two small; x the smaller tile side
    private const val TILE_R_LEAF_BIG = 0.42f
    private const val TILE_R_LEAF_SMALL = 0.13f
    // Duo: slim pill (2x1 cells), nearly a full pill
    private const val TILE_R_DUO = 0.45f
    // Arch: round top corners, nearly square bottom corners; x the smaller tile side
    private const val TILE_R_ARCH_TOP = 0.40f
    private const val TILE_R_ARCH_BOTTOM = 0.14f
    private const val TILE_R_COLUMN = 0.38f
    // Row (3x1) folder corner radius; 0.38 = same as Column. Bigger = rounder, 0.5+ becomes a full pill again
    private const val TILE_R_ROW = 0.38f

    /**
     * Open folder panel (Launcher3 Folder.dispatchDraw). Uses the view's own background corner radius.
     * Returns true when glass was drawn, so the caller skips BlurBackgroundHelper and the stock background.
     */
    @JvmStatic
    fun drawFolderPanel(view: View, canvas: Canvas): Boolean = Guard.run(TAG, false) {
        init(view)
        if (!GlassConfig.active(PrefKeys.FOLDER)) return@run false
        var radius = (view.background as? GradientDrawable)?.cornerRadius
            ?: (28f * view.resources.displayMetrics.density)
        // Round open look: a much rounder panel, scaled with the panel but never a full circle (the corner icons must fit)
        val id = view.field("mInfo").field("id") as? Int
        if (id != null && FolderPrefs.sizeMode(id.toLong()) == FolderPrefs.OPEN_ROUND) {
            val density = view.resources.displayMetrics.density
            val side = minOf(view.width, view.height).toFloat()
            radius = maxOf(radius, (side * OPEN_ROUND_R).coerceIn(40f * density, 72f * density))
        }
        drawFolderGlass(view, canvas, 0f, 0f, view.width.toFloat(), view.height.toFloat(), radius, null)
    }

    // Round open folder: corner radius as a fraction of the panel's smaller side
    private const val OPEN_ROUND_R = 0.20f

    private val flatFill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val flatRim = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val flatBox = android.graphics.RectF()

    private val flatPath = android.graphics.Path()

    private fun drawFlatShape(
        view: View, canvas: Canvas, left: Float, top: Float, width: Float, height: Float,
        radius: Float, night: Boolean, veil: Int, radii: FloatArray? = null
    ) {
        val density = view.resources.displayMetrics.density
        flatBox.set(left, top, left + width, top + height)
        flatFill.style = android.graphics.Paint.Style.FILL
        flatFill.color = if (night) Color.argb(maxOf(veil, 110), 40, 42, 52) else Color.argb(maxOf(veil, 96), 255, 255, 255)
        drawShape(canvas, flatBox, radius, radii, flatFill)
        val half = density * 0.75f
        flatBox.inset(half, half)
        flatRim.style = android.graphics.Paint.Style.STROKE
        flatRim.strokeWidth = half * 2f
        flatRim.color = Color.argb(if (night) 70 else 150, 255, 255, 255)
        val r = (radius - half).coerceAtLeast(0f)
        val ri = radii?.let { src -> FloatArray(8) { (src[it] - half).coerceAtLeast(0f) } }
        drawShape(canvas, flatBox, r, ri, flatRim)
    }

    /** A rounded box: one radius, or [radii] (8 values) when the corners differ. */
    internal fun drawShape(canvas: Canvas, box: android.graphics.RectF, radius: Float, radii: FloatArray?, paint: android.graphics.Paint) {
        if (radii == null) {
            canvas.drawRoundRect(box, radius, radius, paint)
            return
        }
        flatPath.rewind()
        flatPath.addRoundRect(box, radii, android.graphics.Path.Direction.CW)
        canvas.drawPath(flatPath, paint)
    }

    /**
     * Opened folder grid that follows the folder: [maxX] x [maxY] is the biggest grid of the folder's size mode
     * (Grid 3x3, Row Nx1, Column 1xN, Big 2x2); the grid actually used is the smallest balanced one that holds [count]
     * items, so the opened panel is never bigger than its content. Returns (columns shl 8) or rows.
     */
    @JvmStatic
    fun fitFolderGrid(count: Int, maxX: Int, maxY: Int): Int {
        val mx = maxX.coerceAtLeast(1)
        val my = maxY.coerceAtLeast(1)
        val n = count.coerceAtLeast(1)
        var cols: Int
        var rows: Int
        if (my == 1) {
            cols = minOf(mx, n)
            rows = 1
        } else if (mx == 1) {
            cols = 1
            rows = minOf(my, n)
        } else {
            cols = minOf(mx, Math.ceil(Math.sqrt(n.toDouble())).toInt())
            rows = minOf(my, (n + cols - 1) / cols)
            // a clamped row count means more columns are needed to hold everything on the page
            if (cols * rows < n) cols = minOf(mx, (n + rows - 1) / rows)
        }
        return (cols shl 8) or rows
    }

    private fun drawFolderGlass(
        view: View,
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radius: Float,
        clip: Path?,
        cornerRadii: FloatArray? = null
    ): Boolean {
        val s = GlassConfig.surface(PrefKeys.FOLDER)
        val night = (view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val veil = (GlassConfig.tint(PrefKeys.FOLDER_TINT) * 255f).toInt().coerceIn(0, 255)
        val tint = if (night) Color.argb(veil, 18, 18, 22) else Color.argb(veil, 255, 255, 255)
        val radii = cornerRadii ?: FloatArray(8) { radius }
        val saved = if (clip != null) canvas.save() else -1
        if (clip != null) canvas.clipPath(clip)
        try {
            val drawn = try {
                ViewGlass.drawView(view, canvas, left, top, width, height, radii, s.blurRadiusPx, tint, s.style)
            } catch (_: Throwable) {
                false
            }
            if (drawn) return true
            // Glass cannot draw here (the drag picture is a plain bitmap): paint the SAME full shape flat, so the stock
            // small square never shows through.
            drawFlatShape(view, canvas, left, top, width, height, radius, night, veil, cornerRadii)
            return true
        } finally {
            if (saved >= 0) canvas.restoreToCount(saved)
        }
    }

    /**
     * Glass "Edit folder" sheet (name, live preview, size grid/row/column).
     * [onDone] runs after the user taps the tick; read [folderEditedName] inside it. The chosen sizes are already saved
     * ([folderSizeMode], [folderHomeMode]) by then, so the host only has to re-arrange the folder content.
     */
    @JvmStatic
    fun showFolderEditor(activity: Activity, folderId: Long, name: String?, itemCount: Int, onDone: Runnable): Boolean =
        Guard.run(TAG, false) {
            FolderEditSheet(activity, folderId, name ?: "", itemCount) { edited, _ ->
                lastEditedName = edited
                onDone.run()
            }.show()
            true
        }

    // ------------------------------------------------------------------ home edit bar

    /**
     * OEM-style home edit bar: round glass buttons (wallpaper & style, widgets, home settings) in place of the dock, the dock
     * slides away and comes back on close. [hotseat] is the launcher's Hotseat view (may be null). Returns false when it is
     * switched off (`thunder_glass_home_edit_bar` = 0) or failed, so the host shows its stock long-press popup instead.
     */
    @JvmStatic
    fun showHomeEditBar(activity: Activity, hotseat: View?): Boolean = Guard.run(TAG, false) {
        HomeEditBar.show(activity, hotseat)
    }

    /** Closes the edit bar with its exit animation (call it from Launcher.onNewIntent: Home pressed). */
    @JvmStatic
    fun dismissHomeEditBar() = Guard.run(TAG, Unit) { HomeEditBar.dismissCurrent(true) }

    /** Launcher.onNewIntent (start): closes the edit bar and, when Home was pressed on the home screen, goes to the default page. */
    @JvmStatic
    fun onHomeIntent(activity: Activity, intent: android.content.Intent?) = Guard.run(TAG, Unit) {
        HomeEditBar.dismissCurrent(true)
        SmartPage.dismissCurrent(true)
        HomeEditBar.moveToDefaultPage(activity, intent)
    }

    @JvmStatic
    fun isHomeEditBarShown(): Boolean = Guard.run(TAG, false) { HomeEditBar.isShown() }

    /** QuickstepTransitionManager.<init> (smali): the loaded `emphasized_interpolator` goes through here (app open feel, see [LaunchSpring]). */
    @JvmStatic
    fun appOpenInterpolator(context: Context, stock: android.view.animation.Interpolator): android.view.animation.Interpolator =
        Guard.run(TAG, stock) { LaunchSpring.main(context, stock) }

    /** QuickstepTransitionManager.getClosingWindowAnimators (smali): the spring config of the close animation (see [LaunchSpring.tuneClose]). */
    @JvmStatic
    fun tuneCloseSpring(config: Any?) = Guard.run(TAG, Unit) { LaunchSpring.tuneClose(config) }

    /** ClipIconView.draw (smali): glass sheen over the icon while it grows into the app window (see [BubbleOverlay]). */
    @JvmStatic
    fun bubbleOverlay(canvas: android.graphics.Canvas, view: android.view.View) =
        Guard.run(TAG, Unit) { BubbleOverlay.draw(canvas, view) }

    /** QuickstepTransitionManager.<init> (smali): the loaded `app_open_x` interpolator goes through here. */
    @JvmStatic
    fun appOpenXInterpolator(context: Context, stock: android.view.animation.Interpolator): android.view.animation.Interpolator =
        Guard.run(TAG, stock) { LaunchSpring.x(context, stock) }

    /** Workspace.onScrollChanged (end, smali): page transition style (see [WorkspaceFx]). */
    @JvmStatic
    fun onWorkspaceScrolled(workspace: android.view.View) = Guard.run(TAG, Unit) {
        JankMonitor.maybeAttach(workspace)
        UnlockSettle.install(workspace)
        WorkspaceFx.onScroll(workspace)
    }

    /** Workspace.moveToDefaultScreen (smali): index of the page chosen with "Default page" (0 when none / gone). */
    @JvmStatic
    fun defaultPageIndex(workspace: android.view.View): Int = Guard.run(TAG, 0) { HomeEditBar.defaultPageIndexOf(workspace) }

    /** Workspace.restoreInstanceStateForRemainingPages (smali, end of the first bind): open on the default page. */
    @JvmStatic
    fun onWorkspaceBound(workspace: android.view.View) = Guard.run(TAG, Unit) {
        HomeEditBar.openOnDefaultPage(workspace)
        HomeEditBar.installReturnToDefault(workspace)
        SmartPage.install(workspace)
        UnlockSettle.install(workspace)
    }

    /** Workspace.canRemoveEmptyScreen (smali): false = keep this empty page (only the page being removed is stripped). */
    @JvmStatic
    fun canStripScreen(screenId: Int): Boolean = Guard.run(TAG, true) { HomeEditBar.canStrip(screenId) }

    @Volatile
    private var lastEditedName: String? = null

    /** Name typed in the editor, valid inside the onDone callback. */
    @JvmStatic
    fun folderEditedName(): String? = lastEditedName

    /** OPEN folder: 0 grid 3x3, 1 row, 2 column, 3 big 2x2, 5 auto (up to the launcher max), 6 wide 4x2, 7 round (3x3, soft panel). Read by FolderGridOrganizer.smali. */
    @JvmStatic
    fun folderSizeMode(folderId: Long): Int = Guard.run(TAG, 0) { FolderPrefs.sizeMode(folderId) }

    /** HOME SCREEN folder icon (always a real shape; Auto gives the one it picked): 4 = 3x3 tile, 1 = row, 2 = column, 3 = big, 5 = orb, 6 = leaf, 7 = spotlight. */
    @JvmStatic
    fun folderHomeMode(folderId: Long): Int = Guard.run(TAG, FolderPrefs.MODE_BIG) { FolderPrefs.homeMode(folderId) }

    /**
     * Style used for folders whose own style is 0 (the stock circle): 1 = rounded square with the 3x3 grid preview.
     * Turn off with `settings put system thunder_glass_folder_square 0`.
     */
    @JvmStatic
    fun defaultFolderStyle(): Int = if (ModulePrefs.boolean("folder_square", true)) 1 else 0

    // ------------------------------------------------------------------ launcher dots: app-reported counts + message counts

    private val dotCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Any>>()

    /**
     * PopupDataProvider.getDotInfoForItem (wrapper around the stock lookup): [stock] is the stock DotInfo or null.
     * When the app reported its own unread count (OEM badge API) that count wins; otherwise the stock dot is kept.
     * Returns a DotInfo (or null = no dot).
     */
    @JvmStatic
    fun badgeDot(provider: Any, item: Any, stock: Any?): Any? = Guard.run(TAG, stock) {
        com.thunder.glass.badge.BadgeStore.attach(provider)
        if (item.field("itemType") != 0) return@run stock
        val pkg = (item.call("getTargetComponent") as? android.content.ComponentName)?.packageName ?: return@run stock
        val user = (item.field("user") as? android.os.UserHandle)?.hashCode() ?: return@run stock
        val ctx = provider.field("mContext") as? Context ?: return@run stock
        com.thunder.glass.badge.BadgeReceiver.register(ctx)
        val loader = item.javaClass.classLoader
        // count kept by the badge store: the app's own count, or the sticky count from NotifTracker
        val count = com.thunder.glass.badge.BadgeStore.get(ctx, pkg, user) ?: 0
        if (count <= 0) return@run stock
        val key = "$pkg|$user"
        val cached = dotCache[key]
        if (cached != null && cached.first == count) return@run cached.second
        val dot = Class.forName("com.android.launcher3.dot.DotInfo", true, loader).getDeclaredConstructor().newInstance()
        val keyCls = Class.forName("com.android.launcher3.notification.NotificationKeyData", true, loader)
        val data = keyCls.getDeclaredConstructor(String::class.java, String::class.java, Int::class.javaPrimitiveType, Array<String>::class.java)
            .newInstance("thunder_badge:$pkg", null, count, arrayOf<String>())
        dot.javaClass.getDeclaredMethod("addOrUpdateNotificationKey", keyCls).invoke(dot, data)
        dotCache[key] = count to dot
        dot
    }

    /** NotificationListener.onNotificationPosted (first line). */
    @JvmStatic
    fun onNotifPosted(ctx: Context, sbn: android.service.notification.StatusBarNotification) =
        Guard.run(TAG, Unit) { com.thunder.glass.badge.NotifTracker.onPosted(ctx, sbn) }

    /** NotificationListener.onNotificationRemoved(sbn, rankingMap, reason). */
    @JvmStatic
    fun onNotifRemoved(ctx: Context, sbn: android.service.notification.StatusBarNotification, reason: Int) =
        Guard.run(TAG, Unit) { com.thunder.glass.badge.NotifTracker.onRemoved(ctx, sbn, reason) }

    /** NotificationListener.onListenerConnected (last line). */
    @JvmStatic
    fun onNotifConnected(service: android.service.notification.NotificationListenerService) =
        Guard.run(TAG, Unit) {
            com.thunder.glass.badge.BadgeReceiver.register(service)
            com.thunder.glass.badge.NotifTracker.onConnected(service)
        }

    /** BubbleTextView.performClick (first line): opening the app clears its sticky badge. */
    @JvmStatic
    fun onIconClick(view: View) = Guard.run(TAG, Unit) {
        com.thunder.glass.badge.NotifTracker.onIconClick(view)
        SmartPage.onIconClick(view)
    }

    /**
     * NotificationKeyData.fromNotification: how many items one notification counts for.
     * Notification.number if the app set it, else the number of messages in a messaging notification, else 1.
     */
    @JvmStatic
    fun notificationCount(n: android.app.Notification): Int = Guard.run(TAG, n.number) {
        if (n.number > 0) return@run n.number
        val msgs = n.extras?.getParcelableArray("android.messages")
        if (msgs != null && msgs.size > 1) msgs.size else 1
    }

    // ------------------------------------------------------------------ View.draw underlay (patch View.draw)

    /** First line of View.draw(Canvas). Returns a token (may be null) for [endViewDraw]. */
    @JvmStatic
    fun beginViewDraw(view: View, canvas: Canvas): Any? = ViewGlassUnderlay.beginDraw(view, canvas)

    /** Last line of View.draw(Canvas), in a finally. */
    @JvmStatic
    fun endViewDraw(view: View, canvas: Canvas, token: Any?) {
        ViewGlassUnderlay.endDraw(view, canvas, token)
    }

    /**
     * BubbleTextView.drawDotIfNecessary (first line): number badge on every app icon (home, dock, open folder, app drawer).
     * Returns true = handled: return without the stock dot.
     */
    @JvmStatic
    fun drawAppBadge(view: View, canvas: Canvas): Boolean = Guard.run(TAG, false) { AppBadges.drawApp(view, canvas) }

    /**
     * FolderIcon.drawDot (first line): number badges per app on the closed folder's mini icons.
     * Returns true when drawn: then return without the stock folder dot.
     */
    @JvmStatic
    fun drawFolderBadges(icon: View, canvas: Canvas): Boolean = Guard.run(TAG, false) { AppBadges.drawFolder(icon, canvas) }

    /** View.drawableHotspotChanged(x, y) */
    @JvmStatic
    fun onHotspotChanged(view: View, x: Float, y: Float) = ViewGlassUnderlay.onHotspot(view, x, y)

    @JvmStatic
    fun attachUnderlay(
        view: View,
        surface: String,
        tintKey: String,
        glass: Boolean,
        openEdges: Boolean,
        tintInGlass: Boolean,
        rimOnTop: Boolean,
        segmented: Boolean,
        sheenOnTop: Boolean,
        imageContent: Boolean
    ) {
        init(view)
        ViewGlassUnderlay.attachSimple(view, surface, tintKey, glass, openEdges, tintInGlass, rimOnTop, segmented, sheenOnTop, imageContent)
    }

    @JvmStatic
    fun attachPress(view: View, surface: String) {
        init(view)
        ViewGlassUnderlay.attachPressSimple(view, surface)
    }

    @JvmStatic
    fun detachUnderlay(view: View) = ViewGlassUnderlay.detach(view)

    // ------------------------------------------------------------------ trackers

    /** StatusBarStateControllerImpl.setDozeAmountInternal(float) (after) */
    @JvmStatic
    fun onDozeAmount(amount: Float) {
        DozeTracker.onDozeAmount(amount)
        AodOverlay.onDozeAmount(amount) // Thunder always-on clock (does nothing unless a Thunder clock is picked in Styles)
    }

    @JvmStatic
    fun isDozing(): Boolean = DozeTracker.isDozing

    /** AndroidComposeView.dispatchTouchEvent (before) */
    @JvmStatic
    fun onTouch(event: MotionEvent) = TouchTracker.track(event)

    /** ViewRootImpl.setView(View, LayoutParams, ...) (before) */
    @JvmStatic
    fun onWindowAdded(root: View, params: WindowManager.LayoutParams) = WindowDimTracker.onWindowAdded(root, params)

    /** RootDisplayAreaOrganizer.onDisplayAreaAppeared (after), pass `this`. */
    @JvmStatic
    fun onDisplayAreaAppeared(organizer: Any) = DisplayRootTracker.onAppeared(organizer)

    @JvmStatic
    fun setRootLayerProvider(provider: IntFunction<SurfaceControl?>?) {
        ScreenCaptureBridge.rootLayer = provider?.let { p -> { id: Int -> p.apply(id) } }
    }

    // ------------------------------------------------------------------ app close animation (keep it out of the glass)

    /** Remote animation start (after): pass the `RemoteAnimationTarget[]` of the apps. All of them get excluded. */
    @JvmStatic
    fun onAppAnimationTargets(apps: Array<*>?) = Guard.run(TAG, Unit) { AppAnimationExclusion.onRemoteTargets(apps) }

    /** One `RemoteAnimationTarget` (e.g. end of its Parcel constructor / RemoteAnimationTargets constructor). */
    @JvmStatic
    fun onAppAnimationTarget(target: Any?) = Guard.run(TAG, Unit) { AppAnimationExclusion.onRemoteTarget(target) }

    /** Shell transition start (after): pass `TransitionInfo.getChanges()`. All changes get excluded. */
    @JvmStatic
    fun onTransitionChanges(changes: Collection<*>?) = Guard.run(TAG, Unit) { AppAnimationExclusion.onTransitionChanges(changes) }

    /** The same animation finished or was cancelled (finishCallback / onAnimationCancelled). */
    @JvmStatic
    fun onAppAnimationFinished() = AppAnimationExclusion.clear()

    // ------------------------------------------------------------------ ripples

    /** KeyguardTransitionRepositoryImpl.emitTransition: step.from / step.to / step.transitionState as strings. */
    @JvmStatic
    fun onKeyguardTransition(from: String, to: String, state: String) = UnlockRipple.onKeyguardTransition(from, to, state)

    /** KeyguardStateControllerImpl.notifyKeyguardGoingAway(boolean) (after) */
    @JvmStatic
    fun onKeyguardGoingAway(goingAway: Boolean) = UnlockRipple.onKeyguardGoingAway(goingAway)

    /** KeyguardUpdateMonitor.onFingerprintAuthenticated (after) */
    @JvmStatic
    fun onFingerprintAuthenticated() = UnlockRipple.onFingerprintAuthenticated()

    /** NotificationShadeWindowView.dispatchTouchEvent (before) */
    @JvmStatic
    fun onShadeTouch(event: MotionEvent) = UnlockRipple.onShadeTouch(event)

    /** AuthRippleView.onDraw and LightRevealScrim.onDraw: return early when this is true. */
    @JvmStatic
    fun mutesStockRipple(): Boolean = UnlockRipple.mutesStock()

    /** WiredChargingRippleController.startRipple(this): skip stock when true. */
    @JvmStatic
    fun onWiredChargingRipple(controller: Any?): Boolean = ChargingRipple.onWiredRipple(controller)

    /** WirelessChargingLayout.onLayout (after), pass `this`. */
    @JvmStatic
    fun onWirelessChargingLayout(layout: View) = ChargingRipple.onWirelessLayout(layout)

    /** Manual trigger (test): play the water ripple at screen position. */
    @JvmStatic
    fun playRipple(context: Context, x: Float, y: Float, durationScale: Float) {
        init(context)
        RippleOverlay.play(context, android.graphics.PointF(x, y), durationScale)
    }

    @JvmStatic
    fun cancelRipple() = RippleOverlay.cancel()

    // ------------------------------------------------------------------ lock screen clock

    /** KeyguardClockViewBinder.addClockViews(clock) / ClockEventController.setClock(clock): first arg. */
    @JvmStatic
    fun onClock(clock: Any) {
        LockscreenClockGlass.onClock(clock)
        AodOverlay.onClock(clock) // remembers the stock clock faces so the AOD clock can take their place
    }

    /** Custom clock style root (ClockStyle.currentClockView) after addViews / updateClockView. */
    @JvmStatic
    fun onCustomClockView(root: View) = LockscreenClockGlass.onCustomClockView(root)

    /** ImageWallpaper$CanvasEngine.drawFrameOnCanvas (after): pass `this` and the bitmap. */
    @JvmStatic
    fun onLockWallpaperFrame(engine: Any, bitmap: Bitmap) = LockWallpaperTracker.onFrame(engine, bitmap)

    /** WallpaperService$Engine.setZoom (after): pass `this`. */
    @JvmStatic
    fun onLockWallpaperZoom(engine: Any) = LockWallpaperTracker.onZoom(engine)

    // ------------------------------------------------------------------ internal

    private fun paramsFor(view: View, surface: String, saturation: Float = 1f): ViewGlassParams {
        val s = GlassConfig.surface(surface)
        return if (GlassConfig.active(surface)) {
            // frost: a white veil over the blurred backdrop, "<surface>_tint" percent (dock only for now)
            val veil = if (surface == PrefKeys.DOCK || surface == PrefKeys.POPUP || surface == PrefKeys.MUSIC_WIDGET) {
                (GlassConfig.tint(surface + "_tint") * 255f).toInt().coerceIn(0, 255)
            } else {
                0
            }
            // light mode: white frost, night mode: dark frost
            val night = (view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val veilColor = if (night) Color.argb(veil, 18, 18, 22) else Color.argb(veil, 255, 255, 255)
            val style = if (saturation == 1f) s.style else s.style.copy(saturation = s.style.saturation * saturation)
            ViewGlassParams(s.blurRadiusPx, style, dim = veilColor)
        } else {
            ViewGlassParams(0f, LiquidGlassStyle(rim = 0f, reflection = 0f), rimOnly = true)
        }
    }
}
