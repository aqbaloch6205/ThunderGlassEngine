package com.thunder.glass

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import com.thunder.glass.internal.findField
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * Notification numbers instead of plain dots (switch `thunder_badge_numbers`, default 1).
 *
 *  - App icons (home screen, dock, open folder = every BubbleTextView): the launcher's stock dot is switched off for the
 *    draw (mForceHideDot) and a red number badge is drawn in the icon's top-right corner at the end of View.draw.
 *  - Closed folder: every app that is shown in the folder preview gets its own badge on its own mini icon
 *    (drawn from FolderIcon.drawDot). Apps that are not on the shown preview page add up to one small badge on the
 *    folder's top-right corner.
 */
internal object AppBadges {

    private const val BUBBLE = "com.android.launcher3.BubbleTextView"
    private val RED = Color.rgb(255, 59, 48)

    private val isBubble = object : ClassValue<Boolean>() {
        override fun computeValue(type: Class<*>): Boolean {
            var c: Class<*>? = type
            while (c != null) {
                if (c.name == BUBBLE) return true
                c = c.superclass
            }
            return false
        }
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RED }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 0, 0, 0)
        style = Paint.Style.STROKE
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val rect = RectF()
    private val tmp = Rect()

    private var enabledAt = 0L
    private var enabled = true

    private fun enabled(view: View): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - enabledAt > 1500L) {
            enabledAt = now
            enabled = try {
                Settings.System.getInt(view.context.contentResolver, "thunder_badge_numbers", 1) != 0
            } catch (_: Throwable) {
                true
            }
        }
        return enabled
    }

    // ------------------------------------------------------------------ every app icon (BubbleTextView dot drawing)

    /**
     * Call as the first line of BubbleTextView's dot drawing (drawDotIfNecessary): home, dock, open folder, app drawer.
     * Returns true = handled (badge drawn, or nothing to draw): the caller returns without the stock dot.
     * Returns false = leave the stock dot alone (switch off, or the launcher's fields are not what we expect).
     */
    fun drawApp(view: View, canvas: Canvas): Boolean {
        if (!enabled(view)) return false
        if (view.javaClass.findField("mDotInfo") == null) return false
        if (view.field("mForceHideDot") == true) return true
        val info = view.field("mDotInfo")
        var scale = (view.field("mDotParams").field("scale") as? Float)
            ?: (view.field("mDotScale") as? Float) ?: 1f
        if (info == null || scale <= 0f) return true
        scale = scale.coerceAtMost(1f)
        val count = countOf(info)

        tmp.setEmpty()
        view.call("getIconBounds", tmp)
        if (tmp.isEmpty) {
            val size = (view.field("mIconSize") as? Int) ?: min(view.width, view.height)
            val left = (view.width - size) / 2
            tmp.set(left, view.paddingTop, left + size, view.paddingTop + size)
        }
        if (tmp.isEmpty) return false
        val size = min(tmp.width(), tmp.height()).toFloat()
        val r = max(size * 0.17f, view.resources.displayMetrics.density * 7f)
        // inside the icon corner, so the view's own bounds never clip it
        draw(canvas, tmp.right - r * 1.05f, tmp.top + r * 1.05f, r, count, scale, 1f)
        return true
    }

    // ------------------------------------------------------------------ closed folder (FolderIcon.drawDot)

    /** Returns true when the badges were drawn (the caller then skips the stock folder dot). */
    fun drawFolder(icon: View, canvas: Canvas): Boolean {
        if (!enabled(icon)) return false
        if (icon.field("mForceHideDot") == true) return true
        val mgr = icon.field("mPreviewItemManager") ?: return false
        val activity = icon.field("mActivity") ?: return false
        val list = mgr.field("mFirstPageParams") as? List<*> ?: return false
        val dim = (mgr.field("mPageDim") as? Float) ?: 0f
        var scale = ((icon.field("mDotScale") as? Float) ?: 1f).coerceIn(0f, 1f)
        val dotInfo = icon.field("mDotInfo")
        val folderHasDot = dotInfo.call("hasDot") == true
        if (!folderHasDot && scale <= 0f) return true
        if (folderHasDot && scale <= 0f) scale = 1f
        // the page is turning: no badges until it has settled
        if (dim > 0.02f) return true

        val shown = HashSet<Any>()
        for (p in list) {
            p ?: continue
            if (p.field("hidden") == true) continue
            val item = p.field("item") ?: continue
            shown.add(item)
            val di = activity.call("getDotInfoForItem", item) ?: continue
            val b = Rect()
            if (mgr.call("getBoundsForParams", p, b) != true) continue
            val size = b.width().toFloat()
            val r = max(size * 0.19f, icon.resources.displayMetrics.density * 7f)
            draw(canvas, b.right - r * 0.55f, b.top + r * 0.55f, r, countOf(di), scale, 1f)
        }

        // apps that are not in the shown preview: one small badge on the folder's top-right corner
        val contents = icon.field("mInfo").call("getContents") as? List<*>
        var rest = 0
        var restDots = false
        if (contents != null) {
            for (item in contents) {
                item ?: continue
                if (shown.contains(item)) continue
                val di = activity.call("getDotInfoForItem", item) ?: continue
                restDots = true
                rest += countOf(di)
            }
        }
        if (restDots) {
            val bg = icon.field("mBackground")
            val size = (bg.field("previewSize") as? Int) ?: icon.width
            val offX = (bg.field("basePreviewOffsetX") as? Int) ?: 0
            val offY = (bg.field("basePreviewOffsetY") as? Int) ?: 0
            val w = size + FolderSpan.extraX(icon)
            val r = icon.resources.displayMetrics.density * 8f
            // never past the folder view's own right edge (a wide tile used to push the badge onto the neighbouring folder)
            val cx = minOf(offX + w - r * 0.2f, icon.width - r * 1.05f)
            draw(canvas, cx, offY + r * 0.2f, r, rest, scale, 1f)
        }
        return true
    }

    // ------------------------------------------------------------------ drawing

    private fun countOf(dotInfo: Any?): Int = (dotInfo.call("getNotificationCount") as? Int) ?: 0

    /** Red circle / pill with the number (count 0 = plain dot). [scale] pops the badge in. */
    private fun draw(canvas: Canvas, cx: Float, cy: Float, r: Float, count: Int, scale: Float, alpha: Float) {
        val a = (255 * alpha).toInt().coerceIn(0, 255)
        fill.alpha = a
        ring.alpha = (70 * alpha).toInt().coerceIn(0, 255)
        ring.strokeWidth = max(1f, r * 0.08f)
        canvas.save()
        canvas.scale(scale, scale, cx, cy)
        if (count <= 0) {
            canvas.drawCircle(cx, cy, r * 0.62f, fill)
            canvas.restore()
            return
        }
        val label = if (count > 99) "99+" else count.toString()
        text.textSize = r * (if (label.length >= 3) 1.0f else 1.15f)
        text.alpha = a
        val tw = text.measureText(label)
        val w = max(r * 2f, tw + r * 0.9f)
        rect.set(cx - w / 2f, cy - r, cx + w / 2f, cy + r)
        canvas.drawRoundRect(rect, r, r, fill)
        canvas.drawRoundRect(rect, r, r, ring)
        val fm = text.fontMetrics
        canvas.drawText(label, cx, cy - (fm.ascent + fm.descent) / 2f, text)
        canvas.restore()
    }
}
