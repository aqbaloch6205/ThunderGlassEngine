package com.thunder.glass

import android.R as AndroidR
import android.content.res.ColorStateList
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.CompoundButton
import android.widget.ImageButton
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.roundToInt

object ViewGlassUnderlay {

    private val targets = WeakHashMap<View, UnderlayTarget>()
    private val presses = WeakHashMap<View, ViewPress>()

    @Volatile
    var discoverer: ((View) -> Unit)? = null
    private val pressRect = RectF()
    private val pressPath = Path()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val clipPath = Path()

    private fun discover(view: View) {
        val discover = discoverer ?: return
        Guard.run("ViewGlassUnderlay.discover", Unit) { discover(view) }
    }

    /** State carried from beginDraw to endDraw for one View.draw(Canvas) call. */
    class DrawToken internal constructor() {
        internal var target: UnderlayTarget? = null
        internal var targetCount = -1
        internal var press: ViewPress? = null
        internal var pressCount = -1
        internal var pressValue = 0f
        internal var pressWidth = 0f
        internal var pressHeight = 0f
        internal var pressPath: Path? = null
    }

    /**
     * Call at the start of View.draw(Canvas). Returns a token (or null when the view has no glass target)
     * that must be passed to [endDraw] after the stock draw finished.
     */
    fun beginDraw(view: View, canvas: Canvas): Any? {
        val target = if (targets.isEmpty()) null else targets[view]
        val press = if (presses.isEmpty()) null else presses[view]
        if ((view is Button || view is ImageButton) && view !is CompoundButton) discover(view)
        if (target == null && press == null) return null
        val token = DrawToken()
        try {
            if (press != null) beginPress(view, canvas, press, token)
            if (target != null) beginTarget(view, canvas, target, token)
        } catch (throwable: Throwable) {
            Guard.fail(DRAW_TAG, throwable)
            release(canvas, token)
            return null
        }
        return token
    }

    /** Call at the end of View.draw(Canvas) (also on exceptions, in a finally). */
    fun endDraw(view: View, canvas: Canvas, token: Any?) {
        val state = token as? DrawToken ?: return
        try {
            val target = state.target
            if (target != null && target.rimOnTop && target.tinted != null && target.stockAlpha > 0) {
                val strength = if (GlassConfig.glassAvailable) target.appliedAlpha.coerceAtLeast(0) / target.stockAlpha.toFloat() else 1f
                target.glass?.drawRim(canvas, strength, target.sheenOnTop, target.rimExtend?.invoke(view) ?: 0)
            }
        } catch (throwable: Throwable) {
            Guard.fail(DRAW_TAG, throwable)
        } finally {
            if (state.targetCount >= 0) canvas.restoreToCount(state.targetCount)
            state.targetCount = -1
        }
        val path = state.pressPath
        if (state.pressCount >= 0) {
            try {
                if (path != null) {
                    canvas.translate(view.scrollX.toFloat(), view.scrollY.toFloat())
                    PressHighlight.draw(canvas, path, state.pressWidth, state.pressHeight, state.press?.x ?: 0f, state.press?.y ?: 0f, state.pressValue)
                }
            } catch (throwable: Throwable) {
                Guard.fail(DRAW_TAG, throwable)
            } finally {
                canvas.restoreToCount(state.pressCount)
                state.pressCount = -1
            }
        }
    }

    /** Call from View.drawableHotspotChanged(x, y) (before). */
    fun onHotspot(view: View, x: Float, y: Float) {
        if (presses.isEmpty()) return
        val press = presses[view] ?: return
        press.x = x
        press.y = y
    }

    private fun release(canvas: Canvas, token: DrawToken) {
        if (token.targetCount >= 0) canvas.restoreToCount(token.targetCount)
        if (token.pressCount >= 0) canvas.restoreToCount(token.pressCount)
        token.targetCount = -1
        token.pressCount = -1
    }

    private fun beginTarget(view: View, canvas: Canvas, target: UnderlayTarget, token: DrawToken) {
        resolveJoin(view, target)
        target.scrim?.let { color ->
            if (target.active()) {
                ViewGlass.ensureExcluded(view.rootView)
                canvas.drawColor(color())
            }
        }
        token.target = target
        val isolate = drawUnder(view, canvas, target)
        var count = -1
        if (target.joinActive && target.clipJoin) count = clipJoin(canvas, target, 0f)
        if (isolate) {
            val layer = canvas.saveLayer(
                view.scrollX.toFloat(),
                view.scrollY.toFloat(),
                (view.scrollX + view.width).toFloat(),
                (view.scrollY + view.height).toFloat(),
                null
            )
            if (count < 0) count = layer
        }
        token.targetCount = count
    }

    private fun beginPress(view: View, canvas: Canvas, press: ViewPress, token: DrawToken) {
        val active = press.active() && view.isEnabled
        updateRipple(view, press, active)
        press.spring.update(active && view.isPressed, SystemClock.uptimeMillis())
        if (press.spring.animating) view.postInvalidateOnAnimation()
        val value = press.spring.value
        if (!active || value == 0f || view.width <= 0 || view.height <= 0) return
        val width = view.width.toFloat()
        val height = view.height.toFloat()
        val shapeHeight = pressShape(view, pressRect)
        val scale = if (GlassConfig.buttonPress) 1f + PRESS_GROW_DP * view.resources.displayMetrics.density / shapeHeight * value.coerceIn(0f, 1f) else 1f
        token.press = press
        token.pressValue = value
        token.pressWidth = width
        token.pressHeight = height
        token.pressPath = Path(pressPath)
        token.pressCount = canvas.save()
        canvas.scale(scale, scale, view.scrollX + width / 2f, view.scrollY + height / 2f)
    }

    private fun pressShape(view: View, out: RectF): Float {
        val background = view.background
        val shape = SolidShapes.of(background)
        val inner = shape?.bounds?.takeUnless { it.isEmpty } ?: innermost(background)?.bounds?.takeUnless { it.isEmpty }
        if (inner != null) out.set(inner) else out.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
        val half = minOf(out.width(), out.height()) / 2f
        val resolved = if (shape == null) innermost(background)?.call(RESOLVED_CORNER) as? Float else null
        val radius = when {
            resolved != null -> resolved.coerceAtMost(half)
            shape == null || shape.shape == GradientDrawable.OVAL -> half
            else -> (shape.cornerRadii?.firstOrNull() ?: shape.cornerRadius).coerceAtMost(minOf(out.width(), out.height()) / 2f)
        }
        pressPath.rewind()
        pressPath.addRoundRect(out, radius, radius, Path.Direction.CW)
        return out.height().coerceAtLeast(1f)
    }

    private fun innermost(drawable: Drawable?): Drawable? = when (drawable) {
        null -> null
        is DrawableWrapper -> drawable.drawable?.let { innermost(it) } ?: drawable
        is DrawableContainer -> drawable.current?.let { innermost(it) } ?: drawable
        is LayerDrawable -> (0 until drawable.numberOfLayers)
            .firstOrNull { drawable.getId(it) != AndroidR.id.mask }
            ?.let { innermost(drawable.getDrawable(it)) }
            ?: drawable
        else -> drawable
    }

    private fun updateRipple(view: View, press: ViewPress, active: Boolean) {
        val ripple = view.background as? RippleDrawable ?: return
        if (active && press.stockRipple == null) {
            (ripple.field(RIPPLE_STATE)?.field(RIPPLE_COLOR) as? ColorStateList)?.let {
                press.stockRipple = it
                ripple.setColor(CLEAR_RIPPLE)
            }
        } else if (!active) {
            press.stockRipple?.let {
                ripple.setColor(it)
                press.stockRipple = null
            }
        }
    }

    fun attachPress(view: View, active: () -> Boolean) {
        if (!presses.containsKey(view)) presses[view] = ViewPress(active)
        view.invalidate()
    }

    fun attach(
        view: View,
        surfaceKey: String,
        active: () -> Boolean,
        tint: () -> Float,
        glass: Boolean = true,
        openEdges: Boolean = false,
        joinWith: ((View, GlassJoin) -> Boolean)? = null,
        clipJoin: Boolean = false,
        tintInGlass: Boolean = false,
        source: ((View) -> Drawable?)? = null,
        behind: ((View) -> Int)? = null,
        imageContent: Boolean = false,
        rimOnTop: Boolean = false,
        segmented: Boolean = false,
        sheenOnTop: Boolean = false,
        backdrop: ((View) -> Drawable?)? = null,
        rimExtend: ((View) -> Int)? = null,
        glassFade: (() -> Float)? = null
    ) {
        val existing = targets[view]
        if (existing == null) {
            targets[view] = UnderlayTarget(surfaceKey, active, tint, glass, openEdges, joinWith, clipJoin, tintInGlass, source, behind)
                .also {
                    it.imageContent = imageContent
                    it.rimOnTop = rimOnTop
                    it.segmented = segmented
                    it.sheenOnTop = sheenOnTop
                    it.backdrop = backdrop
                    it.rimExtend = rimExtend
                    it.glassFade = glassFade
                }
        } else {
            existing.tintInGlass = tintInGlass
            existing.source = source
            existing.behind = behind
            existing.glassEnabled = glass
            existing.openEdges = openEdges
            existing.joinWith = joinWith
            existing.clipJoin = clipJoin
            existing.baseResolved = false
            existing.backdrop = backdrop
            existing.rimExtend = rimExtend
            existing.glassFade = glassFade
        }
        view.invalidate()
    }

    /**
     * Smali/Java friendly attach. [surfaceKey] and [tintKey] are PrefKeys names (e.g. "buttons", "button_tint").
     * Active state and tint come from the live settings.
     */
    fun attachSimple(
        view: View,
        surfaceKey: String,
        tintKey: String,
        glass: Boolean,
        openEdges: Boolean,
        tintInGlass: Boolean,
        rimOnTop: Boolean,
        segmented: Boolean,
        sheenOnTop: Boolean,
        imageContent: Boolean
    ) {
        attach(
            view,
            surfaceKey,
            active = { GlassConfig.active(surfaceKey) },
            tint = { GlassConfig.tint(tintKey) },
            glass = glass,
            openEdges = openEdges,
            tintInGlass = tintInGlass,
            imageContent = imageContent,
            rimOnTop = rimOnTop,
            segmented = segmented,
            sheenOnTop = sheenOnTop
        )
    }

    fun attachPressSimple(view: View, surfaceKey: String) = attachPress(view) { GlassConfig.active(surfaceKey) }

    fun isAttached(view: View): Boolean = targets.containsKey(view)

    fun attachScrim(view: View, active: () -> Boolean, color: () -> Int) {
        val target = targets[view] ?: UnderlayTarget("", active, { 1f }, false, false, null, false, false, null, null)
            .also { targets[view] = it }
        target.scrim = color
        view.setWillNotDraw(false)
        view.invalidate()
    }

    fun detach(view: View) {
        if (targets.remove(view) != null) view.invalidate()
    }

    fun refresh() {
        mainHandler.post { targets.keys.toList().forEach { it.invalidate() } }
    }

    private fun resolveJoin(view: View, target: UnderlayTarget) {
        val joinWith = target.joinWith
        target.joinActive = joinWith != null && target.active() && joinWith(view, target.join)
    }

    private fun clipJoin(canvas: Canvas, target: UnderlayTarget, inset: Float): Int {
        clipPath.rewind()
        target.join.addTo(clipPath, inset)
        val count = canvas.save()
        canvas.clipOutPath(clipPath)
        return count
    }

    private fun drawUnder(view: View, canvas: Canvas, target: UnderlayTarget): Boolean {
        val background = target.source?.invoke(view) ?: view.background
        if (!target.active() || background == null) {
            restore(target)
            return false
        }
        target.backdrop?.invoke(view)?.draw(canvas)
        if (target.tinted !== background) {
            restore(target)
            if (background is ColorDrawable) background.mutate()
            target.tinted = background
            target.appliedAlpha = -1
            target.isolate = replacesBelow(background)
        }
        val current = background.alpha
        if (current != target.appliedAlpha) target.stockAlpha = current
        val tint = target.tint()
        val alpha = if (target.tintInGlass) 0 else (target.stockAlpha * tint).roundToInt().coerceIn(0, UnderlayTarget.OPAQUE)
        if (current != alpha) background.alpha = alpha
        target.appliedAlpha = alpha
        if (target.stockAlpha <= 0 || !target.glassEnabled) return false
        val fade = target.glassFade?.invoke()?.coerceIn(0f, 1f) ?: 1f
        if (fade <= 0f) return false
        target.dim = if (target.tintInGlass) tinted(background, tint) else Color.TRANSPARENT
        target.glassDim = ColorBlend.over(target.dim, baseDim(view, target))

        val glass = target.glass?.takeIf { target.glassSource === background } ?: ViewGlassDrawable(view, background) {
            val surface = GlassConfig.surface(target.surfaceKey)
            ViewGlassParams(
                surface.blurRadiusPx,
                surface.style,
                target.openEdges,
                target.join.takeIf { target.joinActive },
                target.glassDim,
                !GlassConfig.glassAvailable,
                target.imageContent,
                target.rimOnTop,
                target.segmented
            )
        }.also {
            target.glass = it
            target.glassSource = background
        }
        glass.setBounds(view.scrollX, view.scrollY, view.scrollX + view.width, view.scrollY + view.height)
        val glassAlpha = (target.stockAlpha * fade).roundToInt()
        if (glass.alpha != glassAlpha) glass.alpha = glassAlpha
        val count = if (target.joinActive && target.clipJoin) clipJoin(canvas, target, SEAM_OVERLAP) else -1
        try {
            glass.draw(canvas)
        } finally {
            if (count >= 0) canvas.restoreToCount(count)
        }
        return target.isolate
    }

    private fun tinted(background: Drawable?, fraction: Float): Int {
        val color = SolidShapes.of(background)?.color?.defaultColor ?: return Color.TRANSPARENT
        val alpha = (Color.alpha(color) * fraction).roundToInt().coerceIn(0, UnderlayTarget.OPAQUE)
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun baseDim(view: View, target: UnderlayTarget): Int {
        if (!target.baseResolved) {
            target.baseResolved = true
            target.base = findBase(view)?.let { WeakReference(it) }
        }
        val baseView = target.base?.get() ?: return target.behind?.invoke(view) ?: Color.TRANSPARENT
        return effectiveTint(baseView)
    }

    fun glassBehind(view: View): Int {
        var current: Any? = view
        while (current is View) {
            if (targets[current]?.glassEnabled == true) return effectiveTint(current)
            current = current.parent
        }
        return Color.TRANSPARENT
    }

    private fun effectiveTint(baseView: View): Int {
        val base = targets[baseView] ?: return Color.TRANSPARENT
        if (!base.active() || !base.glassEnabled) return Color.TRANSPARENT
        if (base.tintInGlass) return base.dim
        val stock = if (base.stockAlpha > 0) base.stockAlpha / UnderlayTarget.OPAQUE.toFloat() else 1f
        return tinted(baseView.background, stock * base.tint())
    }

    private fun findBase(view: View): View? {
        var parent = view.parent
        while (parent is View) {
            if (targets[parent]?.glassEnabled == true) return parent
            parent = parent.parent
        }
        return null
    }

    private fun replacesBelow(drawable: Drawable): Boolean = when (drawable) {
        is GradientDrawable -> (drawable.field(FILL_PAINT) as? Paint)?.blendMode.let { it != null && it != BlendMode.SRC_OVER }
        is DrawableWrapper -> drawable.drawable?.let { replacesBelow(it) } == true
        is LayerDrawable -> (0 until drawable.numberOfLayers).any { index -> drawable.getDrawable(index)?.let { replacesBelow(it) } == true }
        else -> false
    }

    private fun restore(target: UnderlayTarget) {
        target.tinted?.let { if (it.alpha != target.stockAlpha) it.alpha = target.stockAlpha }
        target.tinted = null
        target.appliedAlpha = -1
    }

    private const val FILL_PAINT = "mFillPaint"
    private const val RIPPLE_STATE = "mState"
    private const val RESOLVED_CORNER = "getTopLeftCornerResolvedSize"
    private const val RIPPLE_COLOR = "mColor"
    private const val PRESS_GROW_DP = 2f
    private val CLEAR_RIPPLE = ColorStateList.valueOf(Color.TRANSPARENT)
    private const val SEAM_OVERLAP = 1f
    private const val DRAW_TAG = "ViewGlassUnderlay.draw"
}
