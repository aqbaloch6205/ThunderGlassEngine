package com.thunder.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ValueAnimator
import android.graphics.Rect
import android.provider.Settings
import android.view.View
import android.view.animation.LinearInterpolator
import com.thunder.glass.internal.Guard
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Thunder folder motion layer: replaces the stock FolderAnimationManager open/close animation.
 *
 * The open folder grows straight out of the folder icon's real (styled) bounds - no 1x1 intermediate - and
 * closes straight back into them. Everything is driven by analytic damped springs, so the motion is physical
 * (overshoot on open, critically damped on close) and an interrupted animation never snaps.
 *
 *  open : folder box spring z=0.66 w=22 (about 5% overshoot), content fades in after the box is half grown,
 *         app icons pop in with a 22ms stagger (spring z=0.58 w=26)
 *  close: content fades out first (110ms), box spring z=1.0 w=30 back into the icon, icon fades in at the end
 *
 * Settings.System "thunder_folder_motion" = 0 turns the layer off (stock animation is used).
 */
object FolderMotion {
    private const val TAG = "FolderMotion"
    private const val KEY = "thunder_folder_motion"

    private const val OPEN_MS = 560L
    private const val CLOSE_MS = 340L
    private const val OPEN_Z = 0.66f
    private const val OPEN_W = 22f
    private const val CLOSE_Z = 1.0f
    private const val CLOSE_W = 34f
    private const val ITEM_Z = 0.58f
    private const val ITEM_W = 26f
    private const val ITEM_STAGGER_S = 0.022f
    private const val ITEM_MAX_STAGGER = 12
    private const val ITEM_START_SCALE = 0.45f

    /** Position of a damped spring that moves 0 -> 1 after [t] seconds (may overshoot 1 when z < 1). */
    @JvmStatic
    fun spring(t: Float, z: Float, w: Float): Float {
        if (t <= 0f) return 0f
        val e = exp(-z * w * t)
        return if (z < 1f) {
            val wd = w * sqrt(1f - z * z)
            1f - e * (cos(wd * t) + (z * w / wd) * sin(wd * t))
        } else {
            1f - e * (1f + w * t)
        }
    }

    /**
     * @param folder   the Folder view (already added to the drag layer and positioned by centerAboutIcon)
     * @param icon     the FolderIcon the folder belongs to (may be null)
     * @param bounds   FolderIcon.getPreviewBounds() - the styled folder background rect in the icon's coordinates
     * @param items    Folder.getIconsInReadingOrder() - app icons inside the open folder
     * @param content  the folder pager (fades with the content)
     * @param footer   folder name + page dots row
     * @return the animator set, or null when the layer is switched off (caller falls back to the stock animation)
     */
    @JvmStatic
    fun createAnimatorSet(
        folder: View, icon: View?, bounds: Rect?, items: List<View>?,
        content: View?, footer: View?, open: Boolean
    ): AnimatorSet? = Guard.run(TAG, null as AnimatorSet?) {
        if (Settings.System.getInt(folder.context.contentResolver, KEY, 1) == 0) return@run null
        val density = folder.resources.displayMetrics.density
        val list = items ?: emptyList()
        val total = if (open) OPEN_MS else CLOSE_MS

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = total
            interpolator = LinearInterpolator()
        }

        var ready = false
        var sx0 = 1f; var sy0 = 1f; var tx0 = 0f; var ty0 = 0f

        fun resetAll() {
            folder.scaleX = 1f; folder.scaleY = 1f
            folder.translationX = 0f; folder.translationY = 0f
            folder.alpha = 1f
            folder.resetPivot()
            content?.alpha = 1f
            footer?.alpha = 1f
            for (v in list) {
                v.scaleX = 1f; v.scaleY = 1f; v.alpha = 1f; v.translationY = 0f
            }
            // open: the folder now covers its icon, which stays hidden (Folder.closeComplete restores it);
            // close: the icon is back
            if (!open) icon?.alpha = 1f
        }

        fun prepare(): Boolean {
            val w = folder.width
            val h = folder.height
            if (w <= 0 || h <= 0 || !folder.isLaidOut) return false
            val parent = folder.parent as? View
            val pl = IntArray(2)
            parent?.getLocationOnScreen(pl)
            val il = IntArray(2)
            val ix: Float
            val iy: Float
            val iw: Float
            val ih: Float
            if (icon != null && bounds != null && !bounds.isEmpty) {
                icon.getLocationOnScreen(il)
                // getPreviewBounds is the single-cell square; the glass shape of a Row / Column / Big / Tile folder
                // is wider / taller (same rule as GlassEngine.drawFolderIcon): grows to both sides and downwards
                val ex = GlassEngine.folderExtraX(icon).coerceAtLeast(0)
                val ey = GlassEngine.folderExtraY(icon).coerceAtLeast(0)
                ix = il[0] - pl[0] + (bounds.left - ex / 2f) * icon.scaleX
                iy = il[1] - pl[1] + bounds.top * icon.scaleY
                iw = (bounds.width() + ex) * icon.scaleX
                ih = (bounds.height() + ey) * icon.scaleY
            } else {
                iw = w * 0.3f; ih = h * 0.3f
                ix = folder.left + (w - iw) / 2f
                iy = folder.top + (h - ih) / 2f
            }
            folder.pivotX = 0f
            folder.pivotY = 0f
            sx0 = (iw / w).coerceIn(0.05f, 1f)
            sy0 = (ih / h).coerceIn(0.05f, 1f)
            tx0 = ix - folder.left
            ty0 = iy - folder.top
            return true
        }

        fun apply(timeS: Float) {
            // box progress: p = 1 fully open, 0 = sitting in the icon (may exceed 1 on open = overshoot)
            val p = if (open) spring(timeS, OPEN_Z, OPEN_W) else 1f - spring(timeS, CLOSE_Z, CLOSE_W)
            folder.scaleX = sx0 + (1f - sx0) * p
            folder.scaleY = sy0 + (1f - sy0) * p
            folder.translationX = tx0 * (1f - p)
            folder.translationY = ty0 * (1f - p)

            val pc = p.coerceIn(0f, 1f)
            if (open) {
                // folder and icon cross-fade over the first 90ms, so there is never an empty gap
                val x = min(1f, timeS / 0.09f)
                folder.alpha = x
                icon?.alpha = 1f - x
                val c = ((pc - 0.35f) / 0.5f).coerceIn(0f, 1f)
                content?.alpha = c
                footer?.alpha = ((pc - 0.5f) / 0.5f).coerceIn(0f, 1f)
            } else {
                // the glass shrinks into the icon and cross-fades with it (smoothstep), instead of the icon popping in
                val x = ((0.62f - pc) / 0.5f).coerceIn(0f, 1f)
                val sm = x * x * (3f - 2f * x)
                folder.alpha = 1f - sm
                icon?.alpha = sm
                val c = (1f - timeS / 0.09f).coerceIn(0f, 1f)
                content?.alpha = c
                footer?.alpha = c
            }

            val n = list.size
            for (i in 0 until n) {
                val v = list[i]
                if (open) {
                    val ti = timeS - min(i, ITEM_MAX_STAGGER) * ITEM_STAGGER_S - 0.06f
                    val q = spring(ti, ITEM_Z, ITEM_W)
                    val s = ITEM_START_SCALE + (1f - ITEM_START_SCALE) * q
                    v.scaleX = s; v.scaleY = s
                    v.alpha = (q * 1.4f).coerceIn(0f, 1f)
                    v.translationY = (1f - q) * 14f * density
                } else {
                    val q = (timeS / 0.14f).coerceIn(0f, 1f)
                    val s = 1f - 0.35f * q
                    v.scaleX = s; v.scaleY = s
                    v.alpha = 1f - q
                    v.translationY = 0f
                }
            }
        }

        if (!open) {
            // close starts from a fully laid out folder
            ready = prepare()
        } else {
            folder.alpha = 0f
            content?.alpha = 0f
            footer?.alpha = 0f
            for (v in list) { v.alpha = 0f; v.scaleX = ITEM_START_SCALE; v.scaleY = ITEM_START_SCALE }
        }

        var startNs = 0L
        anim.addUpdateListener {
            if (!ready) {
                ready = prepare()
                if (!ready) return@addUpdateListener
                startNs = System.nanoTime()
            }
            if (startNs == 0L) startNs = System.nanoTime()
            val t = (System.nanoTime() - startNs) / 1_000_000_000f
            apply(max(0f, t))
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                resetAll()
            }

            override fun onAnimationCancel(animation: Animator) {
                resetAll()
            }
        })

        AnimatorSet().apply { play(anim) }
    }
}
