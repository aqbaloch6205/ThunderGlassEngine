package com.thunder.glass

import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.view.Display
import android.view.SurfaceControl
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.classOrNull
import com.thunder.glass.internal.call
import com.thunder.glass.internal.callStatic
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.function.ObjIntConsumer

object ScreenCaptureBridge {

    private const val TAG = "ScreenCaptureBridge"
    private const val RESULT_TAG = "ScreenCaptureBridge.result"
    private const val ROOT_TAG = "ScreenCaptureBridge.root"
    private const val RELEASED_LAYER = Int.MIN_VALUE
    private const val DISPLAY_MANAGER_GLOBAL = "android.hardware.display.DisplayManagerGlobal"

    private val captureClassPrefixes = listOf(
        "android.window.ScreenCaptureInternal",
        "android.window.ScreenCapture"
    )

    private val builderClass: Class<*>? by lazy { firstClass("\$CaptureArgs\$Builder") }

    private val listenerConstructor: Constructor<*>? by lazy {
        firstClass("\$ScreenCaptureListener")
            ?.declaredConstructors
            ?.firstOrNull { it.parameterTypes.singleOrNull() == ObjIntConsumer::class.java }
            ?.apply { isAccessible = true }
    }

    private val layerBuilderConstructor: Constructor<*>? by lazy {
        runCatching {
            firstClass("\$LayerCaptureArgs\$Builder")
                ?.getDeclaredConstructor(SurfaceControl::class.java)
                ?.apply { isAccessible = true }
        }.getOrNull()
    }

    private val captureLayers: Method? by lazy {
        val listenerClass = firstClass("\$ScreenCaptureListener") ?: return@lazy null
        firstClass("")
            ?.declaredMethods
            ?.firstOrNull { it.name == "captureLayers" && it.parameterTypes.size == 2 && it.parameterTypes[1] == listenerClass }
            ?.apply { isAccessible = true }
    }

    var rootLayer: ((Int) -> SurfaceControl?)? = null

    @Volatile
    private var layerPathFailed = false

    @Volatile
    private var inFlightConsumer: ObjIntConsumer<Any?>? = null

    private val windowManager: Any? by lazy {
        runCatching {
            Class.forName("android.view.WindowManagerGlobal").callStatic("getWindowManagerService")
        }.getOrNull()
    }

    private val captureDisplay: Method? by lazy {
        windowManager?.javaClass?.methods?.firstOrNull {
            it.name == "captureDisplay" && it.parameterTypes.size == 3
        }
    }

    val isAvailable: Boolean
        get() {
            val ok = builderClass != null && listenerConstructor != null && captureDisplay != null
            if (!ok) {
                diagnose(
                    "capture API missing: builder=${builderClass != null} listener=${listenerConstructor != null} " +
                            "captureDisplay=${captureDisplay != null} (hidden API / wrong Android version)"
                )
            }
            return ok
        }

    fun capture(
        displayId: Int,
        crop: Rect,
        scale: Float,
        exclude: Array<SurfaceControl>,
        wholeDisplay: Boolean,
        onResult: (Bitmap?) -> Unit
    ): Boolean {
        val builderClass = builderClass ?: return false
        val listenerConstructor = listenerConstructor ?: return false

        return try {
            val consumer = ObjIntConsumer<Any?> { buffer, status ->
                if (buffer == null) diagnose("capture returned no buffer (status $status)")
                val bitmap = Guard.run(RESULT_TAG, null) { buffer?.toBitmap() }
                Guard.run(RESULT_TAG, Unit) { onResult(bitmap) }
            }
            val listener = listenerConstructor.newInstance(consumer)
            inFlightConsumer = consumer
            val layers = exclude.filter { it.isValid }.toTypedArray()
            when (if (wholeDisplay) false else captureRoot(displayId, crop, scale, layers, listener)) {
                true -> return true
                null -> return false
                false -> Unit
            }

            val captureDisplay = captureDisplay ?: return false
            val builder = builderClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            builder.configure(crop, scale, layers)
            captureDisplay.invoke(windowManager, displayId, builder.call("build"), listener)
            true
        } catch (throwable: Throwable) {
            val cause = (throwable as? InvocationTargetException)?.cause ?: throwable
            if (cause is SecurityException) {
                diagnose("permission denied: this app needs android.permission.READ_FRAME_BUFFER (privapp-permissions xml)")
            } else {
                diagnose("capture call failed: ${cause.javaClass.simpleName}: ${cause.message}")
            }
            GlassLog.e(TAG, throwable)
            false
        }
    }

    // Tells you why capture failed in this process so a new app can be allowed
    // from the logs instead of by guessing. Logged once per distinct reason.
    private val diagnosed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun diagnose(reason: String) {
        if (diagnosed.add(reason)) GlassLog.e("$TAG [${android.app.Application.getProcessName()}]: $reason")
    }

    private fun captureRoot(displayId: Int, crop: Rect, scale: Float, exclude: Array<SurfaceControl>, listener: Any): Boolean? {
        if (layerPathFailed) return false
        val root = rootLayer?.invoke(displayId)?.takeIf { it.isValid } ?: return false
        val constructor = layerBuilderConstructor ?: return false
        val captureLayers = captureLayers ?: return false
        val bounds = if (crop.isEmpty) displayBounds(displayId) ?: return false else crop
        val status = Guard.run(ROOT_TAG, null) {
            val builder = constructor.newInstance(root)
            builder.configure(bounds, scale, exclude)
            try {
                captureLayers.invoke(null, builder.call("build"), listener) as? Int ?: 0
            } catch (error: InvocationTargetException) {
                if (error.cause !is NullPointerException) throw error
                RELEASED_LAYER
            }
        } ?: return false
        if (status == RELEASED_LAYER) return null
        if (status == 0) return true
        layerPathFailed = true
        GlassLog.i("$TAG: captureLayers status $status, using display capture")
        return false
    }

    private fun Any.configure(crop: Rect, scale: Float, exclude: Array<SurfaceControl>) {
        call("setSourceCrop", crop)
        call("setFrameScale", scale)
        if (exclude.isNotEmpty()) {
            if (javaClass.methods.none { it.name == "setExcludeLayers" }) {
                diagnose("capture builder has no setExcludeLayers: own window cannot be excluded (glass may feed back)")
            }
            call("setExcludeLayers", exclude)
        }
    }

    private fun displayBounds(displayId: Int): Rect? {
        val display = classOrNull(DISPLAY_MANAGER_GLOBAL)
            .callStatic("getInstance")
            ?.call("getRealDisplay", displayId) as? Display ?: return null
        val size = Point()
        @Suppress("DEPRECATION")
        display.getRealSize(size)
        return Rect(0, 0, size.x, size.y)
    }

    fun reset() {
        inFlightConsumer = null
    }

    private fun Any.toBitmap(): Bitmap? {
        val bitmap = call("asBitmap") as? Bitmap
        (call("getHardwareBuffer") as? HardwareBuffer)?.close()
        return bitmap
    }

    private fun firstClass(suffix: String): Class<*>? = captureClassPrefixes.firstNotNullOfOrNull { prefix ->
        runCatching { Class.forName(prefix + suffix) }.getOrNull()
    }
}
