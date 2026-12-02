package com.thunder.glass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.SurfaceControl
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.call
import com.thunder.glass.internal.callStatic
import com.thunder.glass.internal.classOrNull
import com.thunder.glass.internal.field
import java.util.concurrent.CopyOnWriteArrayList
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

object ViewGlass : BackdropClient {

    private const val STALE_MS = 400L
    private const val STALE_FRAMES = 3L
    private const val SCALE_BLUR_PX = 10f
    private const val OPEN_EDGE_RATIO = 0.5f
    private const val LAYER_REFRESH_MS = 150L
    private const val MAX_BACKDROP_NODES = 8
    private const val MIN_SCREEN_SCALE = 0.01f
    private const val BACKDROP_NODE_NAME = "ThunderGlassBackdropNode"
    private const val AMBIENT_REFRESH_RATE = 30f
    private const val UNDERLAY_MODE_KEY = "underlay_mode"
    private const val UNDERLAY_MODE_CHECK_MS = 500L

    private val surfaces = WeakHashMap<Any, GlassSurface>()
    private val views = WeakHashMap<View, Long>()
    private val pendingViews = WeakHashMap<View, Boolean>()
    private val viewLocation = IntArray(2)
    private val ghostPlacement = FloatArray(4)
    private val excluded = ArrayList<ExcludedWindow>()
    private val frames = WeakHashMap<View, BackdropFrame>()
    private val previousFrames = WeakHashMap<View, BackdropFrame>()
    private val glassRoots = ArrayList<View>()
    private var topRoot: WeakReference<View>? = null
    private val holders = WeakHashMap<View, Boolean>()
    private val heldRoots = WeakHashMap<View, Boolean>()
    private val releasedRoots = WeakHashMap<View, Long>()

    @Volatile
    private var ambientCapture = false

    @Volatile
    private var pendingRoot: WeakReference<View>? = null

    @Volatile
    private var inFlightRoot: WeakReference<View>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var excludedAt = 0L
    private var registered = false

    @Volatile
    private var frameInterval = 0L

    private val watchLocation = IntArray(2)
    private val movedViews = ArrayList<View>()
    private val watchedObservers = WeakHashMap<ViewTreeObserver, Boolean>()
    private var framePosted = false

    @Volatile
    private var framesUntil = 0L
    private var lastFrameAt = 0L
    private var frame: BackdropFrame? = null
    private val backdropPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val backdrops = WeakHashMap<Any, HashMap<Float, SharedBackdrop>>()
    private var backdropCount = 0
    private var frameCount = 0
    private val frameListeners = CopyOnWriteArrayList<Runnable>()

    /** Called on the main thread whenever a new backdrop frame arrived. Lets non-View hosts (Compose) invalidate. */
    fun addFrameListener(listener: Runnable) {
        frameListeners.addIfAbsent(listener)
    }

    fun removeFrameListener(listener: Runnable) {
        frameListeners.remove(listener)
    }

    private fun dispatchFrame() {
        frameListeners.forEach { Guard.run("ViewGlass.listener", Unit) { it.run() } }
    }

    @Volatile
    private var display = 0

    // thunder_glass_underlay_mode: 0 = off (plain backdrop), 1 = blur inside the glass node, 2 = blur the underlay itself (default)
    private var underlayMode = 2
    private var underlayModeAt = 0L

    private fun underlayMode(): Int {
        val now = SystemClock.uptimeMillis()
        if (now - underlayModeAt > UNDERLAY_MODE_CHECK_MS) {
            underlayModeAt = now
            underlayMode = ModulePrefs.float(UNDERLAY_MODE_KEY, 2f).toInt().coerceIn(0, 2)
        }
        return underlayMode
    }

    @Volatile
    private var scaleHint = 0.5f

    override val preferredScale: Float
        get() = scaleHint

    @Volatile
    private var blurHint = 0f

    override val preferredBlur: Float
        get() = blurHint

    override val wantsFullDisplay: Boolean
        get() = !ambientCapture

    @Volatile
    private var displayRefreshRate = DEFAULT_REFRESH_RATE

    override val refreshRate: Float
        get() = if (ambientCapture) minOf(AMBIENT_REFRESH_RATE, displayRefreshRate) else displayRefreshRate

    val isAvailable: Boolean
        get() = BackdropCapture.isAvailable

    private val light = FloatArray(2)

    override val displayId: Int
        get() = display

    override val captureToken: Any?
        get() = inFlightRoot

    fun drawView(
        view: View,
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radii: FloatArray,
        blurRadius: Float,
        tint: Int,
        style: LiquidGlassStyle,
        alpha: Float = 1f,
        key: Int = 0,
        openSmallEdges: Boolean = false,
        join: GlassJoin? = null
    ): Boolean {
        if (width <= 0f || height <= 0f || !view.isAttachedToWindow) return false

        val ghostRoot = GhostPlacement.resolve(view, view.width.toFloat(), view.height.toFloat(), ghostPlacement)
        val scaleX: Float
        val scaleY: Float
        val screenLeft: Float
        val screenTop: Float
        if (ghostRoot != null) {
            scaleX = ghostPlacement[2]
            scaleY = ghostPlacement[3]
            screenLeft = ghostPlacement[0] + left * scaleX
            screenTop = ghostPlacement[1] + top * scaleY
        } else {
            view.getLocationOnScreen(viewLocation)
            scaleX = 1f
            scaleY = 1f
            screenLeft = viewLocation[0] + left
            screenTop = viewLocation[1] + top
        }
        val root = ghostRoot ?: view.rootView
        val now = SystemClock.uptimeMillis()

        val surface = synchronized(surfaces) {
            surfaces.getOrPut(view) { GlassSurface() }.also {
                it.rect.set(
                    floor(screenLeft).toInt(),
                    floor(screenTop).toInt(),
                    ceil(screenLeft + width * scaleX).toInt(),
                    ceil(screenTop + height * scaleY).toInt()
                )
                it.lastDrawn = now
                it.originX = if (ghostRoot != null) floor(ghostPlacement[0]).toInt() else viewLocation[0]
                it.originY = if (ghostRoot != null) floor(ghostPlacement[1]).toInt() else viewLocation[1]
                if (it.root?.get() !== root) {
                    it.root = WeakReference(root)
                    excludedAt = 0L
                }
            }
        }
        views[view] = now

        refreshExcludedLayers()
        if (!registered) {
            registered = true
            BackdropCapture.register(this)
        }
        watch(view)

        val current = frameFor(surface) ?: run {
            pendingViews[view] = true
            return false
        }
        val path = surface.path(key)
        path.addRoundRect(0f, 0f, width, height, radii, Path.Direction.CW)
        val corners = surface.corners
        corners[0] = radii[0]
        corners[1] = radii[2]
        corners[2] = radii[4]
        corners[3] = radii[6]
        var topExtend = 0f
        var bottomExtend = 0f
        if (openSmallEdges) {
            val largest = radii.maxOrNull() ?: 0f
            val threshold = largest * OPEN_EDGE_RATIO
            if (largest > 0f && maxOf(radii[0], radii[2]) < threshold) topExtend = height
            if (largest > 0f && maxOf(radii[4], radii[6]) < threshold) bottomExtend = height
        }

        val renderer = surface.renderer(key)
        GlassLight.forView(view, light)
        renderer.setLight(light[0], light[1])
        canvas.save()
        canvas.translate(left, top)
        val drawn = paint(
            renderer,
            canvas,
            path,
            current,
            surface.root?.get() ?: this,
            screenLeft,
            screenTop,
            width,
            height,
            corners,
            blurRadius,
            tint,
            style,
            alpha,
            topExtend,
            bottomExtend,
            scaleX,
            scaleY,
            join,
            view
        )
        canvas.restore()
        return drawn
    }

    private fun paint(
        renderer: LiquidGlassRenderer,
        canvas: Canvas,
        path: Path,
        frame: BackdropFrame,
        owner: Any,
        screenLeft: Float,
        screenTop: Float,
        width: Float,
        height: Float,
        radii: FloatArray,
        blurRadius: Float,
        tint: Int,
        style: LiquidGlassStyle,
        alpha: Float,
        topExtend: Float = 0f,
        bottomExtend: Float = 0f,
        screenScaleX: Float = 1f,
        screenScaleY: Float = 1f,
        join: GlassJoin? = null,
        glassView: View? = null
    ): Boolean {
        blurHint = blurRadius
        scaleHint = (SCALE_BLUR_PX / blurRadius.coerceAtLeast(1f)).coerceIn(0.25f, 0.75f)

        // App windows (launcher...) are cut out of the capture, so what lies behind the glass inside
        // the same window (icons, pages) is composed back in from the views drawn before the glass.
        val mode = underlayMode()
        val preBlur = mode == 2
        val underlay = if (mode == 0) null else glassView?.let { underlayFor(it, frame, blurRadius, preBlur) }
        logBlur(glassView, mode, blurRadius, frame, underlay != null)
        if (underlay != null) {
            return renderer.drawShared(
                canvas,
                path,
                frame,
                underlay,
                screenLeft,
                screenTop,
                width,
                height,
                radii,
                tint,
                style,
                alpha,
                topExtend,
                bottomExtend,
                screenScaleX,
                screenScaleY,
                join,
                if (preBlur) 0f else blurRadius
            )
        }

        val blurred = frame.blurred
        if (blurred != null && frame.blurRadius == blurRadius) {
            return renderer.drawDirect(
                canvas,
                path,
                frame,
                blurred,
                screenLeft,
                screenTop,
                width,
                height,
                radii,
                tint,
                style,
                alpha,
                topExtend,
                bottomExtend,
                screenScaleX,
                screenScaleY,
                join
            )
        }

        return renderer.drawShared(
            canvas,
            path,
            frame,
            backdropFor(owner, frame, blurRadius),
            screenLeft,
            screenTop,
            width,
            height,
            radii,
            tint,
            style,
            alpha,
            topExtend,
            bottomExtend,
            screenScaleX,
            screenScaleY,
            join
        )
    }

    private var lastBlurLogAt = 0L

    // DEBUG: one line per second per process. logcat -s ThunderGlassBlur
    private fun logBlur(view: View?, mode: Int, blurRadius: Float, frame: BackdropFrame, underlay: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (now - lastBlurLogAt < 1000L) return
        lastBlurLogAt = now
        val branch = when {
            underlay -> if (mode == 2) "underlay-preblur" else "underlay-inglass"
            frame.blurred != null && frame.blurRadius == blurRadius -> "direct(frame.blurred)"
            else -> "shared(backdropFor)"
        }
        android.util.Log.i(
            "ThunderGlassBlur",
            "view=${view?.javaClass?.simpleName} mode=$mode blurPx=$blurRadius scaleHint=$scaleHint " +
                "frame.scale=${frame.scale} frame.blurPx=${frame.blurRadius} " +
                "effectivePx=${blurRadius * frame.scale} branch=$branch"
        )
    }

    private class Underlay(val node: RenderNode) {
        var radius = Float.NaN
    }

    private class UnderlayPart(val node: RenderNode, val x: Float, val y: Float)

    private val underlays = WeakHashMap<View, Underlay>()
    private val underlayLocation = IntArray(2)

    /**
     * Backdrop for a glass view that lives in an app window: the captured frame (wallpaper, other
     * windows) plus every view drawn before the glass inside the same window. Null for system windows
     * or when nothing sits behind the glass.
     */
    private fun underlayFor(view: View, frame: BackdropFrame, blurRadius: Float, preBlur: Boolean): RenderNode? {
        val params = view.rootView.layoutParams as? WindowManager.LayoutParams ?: return null
        if (params.type >= WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW) return null
        if (frame.bitmap.isRecycled) return null

        val levels = ArrayList<List<UnderlayPart>>()
        var child: View = view
        var parent = child.parent
        while (parent is android.view.ViewGroup) {
            val index = parent.indexOfChild(child)
            if (index > 0) {
                parent.getLocationOnScreen(underlayLocation)
                val level = ArrayList<UnderlayPart>()
                for (i in 0 until index) {
                    val sibling = parent.getChildAt(i)
                    if (sibling.visibility != View.VISIBLE || sibling.alpha <= 0f) continue
                    val node = sibling.call("updateDisplayListIfDirty") as? RenderNode ?: continue
                    if (!node.hasDisplayList()) continue
                    level.add(UnderlayPart(node, underlayLocation[0].toFloat(), underlayLocation[1].toFloat()))
                }
                if (level.isNotEmpty()) levels.add(level)
            }
            child = parent
            parent = child.parent
        }
        if (levels.isEmpty()) return null

        val underlay = underlays.getOrPut(view) { Underlay(RenderNode("ThunderGlassUnderlay")) }
        val node = underlay.node
        val bitmap = frame.bitmap
        node.setPosition(0, 0, bitmap.width, bitmap.height)
        val recording = node.beginRecording(bitmap.width, bitmap.height)
        recording.drawBitmap(bitmap, 0f, 0f, backdropPaint)
        recording.save()
        recording.scale(frame.scale, frame.scale)
        recording.translate(-frame.screenRect.left.toFloat(), -frame.screenRect.top.toFloat())
        // outermost siblings first: they are drawn first inside their window
        for (levelIndex in levels.indices.reversed()) {
            for (part in levels[levelIndex]) {
                recording.save()
                recording.translate(part.x, part.y)
                recording.drawRenderNode(part.node)
                recording.restore()
            }
        }
        recording.restore()
        node.endRecording()

        if (preBlur) {
            // same as backdropFor (the original, working path): blur the whole backdrop once at capture
            // resolution, the glass node then only runs the shader. Radius is in capture pixels.
            val radius = blurRadius * frame.scale
            if (underlay.radius != radius) {
                node.setRenderEffect(
                    if (radius > 0f) RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP) else null
                )
                underlay.radius = radius
            }
        } else if (!underlay.radius.isNaN()) {
            // mode 1: the renderer chains blur + glass in its own node
            node.setRenderEffect(null)
            underlay.radius = Float.NaN
        }
        return node
    }

    private fun backdropFor(owner: Any, frame: BackdropFrame, blurRadius: Float): RenderNode {
        if (backdrops[owner]?.containsKey(blurRadius) != true && backdropCount >= MAX_BACKDROP_NODES) releaseBackdrops()
        val backdrop = backdrops.getOrPut(owner) { HashMap() }.getOrPut(blurRadius) {
            backdropCount++
            SharedBackdrop(RenderNode(BACKDROP_NODE_NAME))
        }
        val node = backdrop.node
        if (backdrop.frame === frame) return node

        val bitmap = frame.bitmap
        node.setPosition(0, 0, bitmap.width, bitmap.height)
        val recording = node.beginRecording(bitmap.width, bitmap.height)
        recording.drawBitmap(bitmap, 0f, 0f, backdropPaint)
        node.endRecording()

        if (backdrop.scale != frame.scale) {
            val radius = blurRadius * frame.scale
            node.setRenderEffect(
                if (radius > 0f) {
                    RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
                } else {
                    null
                }
            )
            backdrop.scale = frame.scale
        }
        backdrop.frame = frame
        return node
    }

    private fun releaseBackdrops() {
        backdrops.values.forEach { cache -> cache.values.forEach { it.node.discardDisplayList() } }
        backdrops.clear()
        backdropCount = 0
    }

    override fun captureRect(out: Rect): Boolean {
        val now = SystemClock.uptimeMillis()
        out.setEmpty()
        synchronized(surfaces) {
            glassRoots.clear()
            surfaces.values.forEach { surface ->
                if (now - surface.lastDrawn > staleMs() || surface.rect.isEmpty) return@forEach
                val root = surface.root?.get() ?: return@forEach
                if (glassRoots.none { it === root }) glassRoots.add(root)
            }
            val chosen = glassRoots.maxByOrNull { root -> windowIndex(root) }
            pendingRoot = chosen?.let { WeakReference(it) }
            ambientCapture = chosen != null && isAmbient(chosen)
            surfaces.values.forEach { surface ->
                if (now - surface.lastDrawn > staleMs() || surface.rect.isEmpty) return@forEach
                if (chosen != null && glassRoots.size > 1 && surface.root?.get() !== chosen) return@forEach
                if (out.isEmpty) out.set(surface.rect) else out.union(surface.rect)
            }
        }
        if (out.isEmpty) mainHandler.post { Guard.run("ViewGlass.idle", Unit) { stopIfIdle() } }
        return !out.isEmpty
    }

    override fun excludeLayers(out: MutableCollection<SurfaceControl>) {
        val chosen = pendingRoot?.get()
        inFlightRoot = pendingRoot
        val roots = synchronized(surfaces) { glassRoots.toList() }
        synchronized(excluded) {
            val chosenIndex = excluded.indexOfFirst { it.root.get() === chosen }
            excluded.forEachIndexed { index, window ->
                val root = window.root.get()
                val glassBelow = chosenIndex >= 0 && index < chosenIndex && root != null && roots.any { it === root }
                if (!window.surface.isValid) excludedAt = 0L
                if (!glassBelow && window.surface.isValid) out.add(window.surface)
            }
        }
    }

    override fun onBackdrop(frame: BackdropFrame) {
        this.frame = frame
        val root = (frame.token as? WeakReference<*>)?.get() as? View
        val previous = topRoot?.get()
        if (previous != null && root != null && previous !== root && !heldRoots.containsKey(previous) &&
            windowIndex(root) > windowIndex(previous)
        ) {
            (previousFrames[previous] ?: frames[previous])?.let { frames[previous] = frozen(it) }
        }
        topRoot = root?.let { WeakReference(it) }
        root?.takeUnless { heldRoots.containsKey(it) || settling(it, frame) }?.let { key ->
            frames[key]?.let { previousFrames[key] = it }
            frames[key] = frame
        }
        frameCount++
        dispatchFrame()

        val now = SystemClock.uptimeMillis()
        if (lastFrameAt > 0L) frameInterval = now - lastFrameAt
        lastFrameAt = now
        val stale = staleMs()
        views.entries.toList().forEach { (view, lastDrawn) ->
            if (now - lastDrawn <= stale || pendingViews.containsKey(view)) view.invalidate() else views.remove(view)
        }
        pendingViews.clear()
    }

    private fun watch(view: View) {
        val root = view.rootView
        val observer = root.viewTreeObserver
        if (!observer.isAlive || watchedObservers.containsKey(observer)) return
        observer.addOnPreDrawListener(
            ViewTreeObserver.OnPreDrawListener {
                Guard.run("ViewGlass.watch", Unit) { checkMoved(root) }
                true
            }
        )
        watchedObservers[observer] = true
    }

    private fun checkMoved(root: View) {
        synchronized(surfaces) {
            surfaces.forEach { (key, surface) ->
                if (key !is View) return@forEach
                if (key.rootView !== root || !key.isAttachedToWindow) return@forEach
                key.getLocationOnScreen(watchLocation)
                if (watchLocation[0] != surface.originX || watchLocation[1] != surface.originY) movedViews.add(key)
            }
        }
        if (movedViews.isNotEmpty()) {
            movedViews.forEach { it.invalidate() }
            movedViews.clear()
        }
    }

    fun rootHasGlass(root: View?, ignore: (Any) -> Boolean): Boolean {
        root ?: return false
        val now = SystemClock.uptimeMillis()
        val stale = staleMs()
        return synchronized(surfaces) {
            surfaces.any { (key, surface) -> surface.root?.get() === root && now - surface.lastDrawn <= stale && !ignore(key) }
        }
    }

    fun keepFrames(durationMs: Long) {
        framesUntil = maxOf(framesUntil, SystemClock.uptimeMillis() + durationMs)
        requestFrame()
    }

    fun requestFrame() {
        if (framePosted) return
        framePosted = true
        Choreographer.getInstance().postFrameCallback {
            framePosted = false
            dispatchFrame()
            if (SystemClock.uptimeMillis() < framesUntil) requestFrame()
        }
    }

    fun ensureExcluded(root: View) {
        val known = synchronized(excluded) { excluded.any { it.root.get() === root } }
        if (known) return
        excludedAt = 0L
        refreshExcludedLayers()
    }

    private fun windowIndex(root: View): Int = synchronized(excluded) {
        excluded.indexOfFirst { it.root.get() === root }
    }

    private fun isAmbient(root: View): Boolean = synchronized(excluded) {
        excluded.firstOrNull { it.root.get() === root }?.ambient == true
    }

    fun hold(window: View) {
        if (holders.put(window, true) != null) return
        frames.keys.toList().forEach { root ->
            if (root === window || heldRoots.containsKey(root)) return@forEach
            frames[root]?.let { frames[root] = frozen(it) }
            heldRoots[root] = true
        }
    }

    fun release(window: View) {
        if (holders.remove(window) == null) return
        if (holders.isNotEmpty()) return
        val now = SystemClock.uptimeMillis()
        heldRoots.keys.forEach { releasedRoots[it] = now }
        heldRoots.clear()
    }

    private fun settling(root: View, frame: BackdropFrame): Boolean {
        val releasedAt = releasedRoots[root] ?: return false
        if (frame.capturedAt < releasedAt) return true
        releasedRoots.remove(root)
        return false
    }

    private fun frozen(frame: BackdropFrame): BackdropFrame = try {
        frame.copy(blurred = frame.blurred?.takeUnless { it.isRecycled }?.copy(Bitmap.Config.HARDWARE, false))
    } catch (_: Throwable) {
        frame.copy(blurred = null)
    }

    private fun frameFor(surface: GlassSurface): BackdropFrame? {
        val root = surface.root?.get() ?: return frame
        return frames[root]
    }

    private fun staleMs(): Long = maxOf(STALE_MS, frameInterval * STALE_FRAMES)

    private fun stopIfIdle() {
        if (!registered) return
        val now = SystemClock.uptimeMillis()
        val idle = synchronized(surfaces) {
            surfaces.values.none { now - it.lastDrawn <= staleMs() }
        }
        if (!idle) return
        registered = false
        frame = null
        frames.clear()
        previousFrames.clear()
        lastFrameAt = 0L
        frameInterval = 0L
        releaseBackdrops()
        BackdropCapture.unregister(this)
    }

    private fun refreshExcludedLayers() {
        val now = SystemClock.uptimeMillis()
        if (now - excludedAt < LAYER_REFRESH_MS) return
        excludedAt = now

        val roots = try {
            val global = classOrNull("android.view.WindowManagerGlobal")
                .callStatic("getInstance")
            (global.field("mRoots") as? List<*>)?.toList()
        } catch (_: Throwable) {
            null
        } ?: return

        val layers = ArrayList<ExcludedWindow>()
        roots.forEach { root ->
            val view = root.call("getView") as? View ?: return@forEach
            if (!view.isAttachedToWindow) return@forEach
            val type = (root.field("mWindowAttributes") as? WindowManager.LayoutParams)?.type ?: return@forEach
            // An app window (launcher, settings...) that draws glass must also be left out of its own
            // capture, otherwise the glass samples itself and feeds back into saturated noise.
            val hostsGlass = synchronized(surfaces) { glassRoots.any { it === view } }
            if (type < WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW && !hostsGlass) return@forEach
            val surface = root.call("getSurfaceControl") as? SurfaceControl
            if (surface != null && surface.isValid) {
                layers.add(ExcludedWindow(view, surface, type == WindowManager.LayoutParams.TYPE_STATUS_BAR, WindowLayers.of(type)))
            }
            if (view.visibility == View.VISIBLE) {
                view.display?.let {
                    display = it.displayId
                    displayRefreshRate = it.refreshRate
                }
            }
        }

        layers.sortBy { it.layer }
        synchronized(excluded) {
            excluded.clear()
            excluded.addAll(layers)
        }
    }
}
