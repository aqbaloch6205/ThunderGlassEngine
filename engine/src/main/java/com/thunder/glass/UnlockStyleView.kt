package com.thunder.glass

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RuntimeShader
import android.view.Choreographer
import android.view.View
import com.thunder.glass.internal.Guard
import kotlin.math.max

/** Procedural overlay for the non-water unlock styles. No backdrop capture, so it is cheap. */
@SuppressLint("ViewConstructor")
internal class UnlockStyleView(
    context: Context,
    private val origin: PointF,
    private val style: Int,
    private val onFinished: (UnlockStyleView) -> Unit
) : View(context), UnlockEffect, Choreographer.FrameCallback {

    private val shader = RuntimeShader(UnlockStyleShader.SOURCE)
    private val paint = Paint().apply { shader = this@UnlockStyleView.shader }
    private val screen = IntArray(2)
    private var startNanos = 0L
    private var progress = 0f
    private var finished = false
    private val gate = FrameGate()

    init {
        setWillNotDraw(false)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDetachedFromWindow() {
        Choreographer.getInstance().removeFrameCallback(this)
        super.onDetachedFromWindow()
    }

    override fun doFrame(frameTimeNanos: Long) {
        Guard.run("UnlockStyle.frame", Unit) {
            if (finished) return@run
            if (startNanos == 0L) startNanos = frameTimeNanos
            val duration = max(GlassConfig.unlockRippleDurationMs / max(GlassConfig.unlockRippleSpeed, 0.25f), 1f)
            progress = ((frameTimeNanos - startNanos) / 1_000_000f) / duration
            if (progress >= 1f || !GlassConfig.unlockRippleActive) {
                finish()
                return@run
            }
            if (gate.pass(frameTimeNanos)) invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun finish() {
        if (finished) return
        finished = true
        Choreographer.getInstance().removeFrameCallback(this)
        onFinished(this)
    }

    override fun onDraw(canvas: Canvas) {
        Guard.run("UnlockStyle.draw", Unit) {
            if (width <= 0 || height <= 0) return@run
            getLocationOnScreen(screen)
            shader.setFloatUniform(UnlockStyleShader.RESOLUTION, width.toFloat(), height.toFloat())
            shader.setFloatUniform(UnlockStyleShader.ORIGIN, origin.x - screen[0], origin.y - screen[1])
            shader.setFloatUniform(UnlockStyleShader.PROGRESS, progress.coerceIn(0f, 1f))
            shader.setFloatUniform(UnlockStyleShader.STRENGTH, GlassConfig.unlockRippleStrength.coerceIn(0f, 2f))
            shader.setFloatUniform(UnlockStyleShader.STYLE, style.toFloat())
            shader.setFloatUniform(UnlockStyleShader.DENSITY, resources.displayMetrics.density)
            canvas.drawPaint(paint)
        }
    }
}

internal interface UnlockEffect {
    fun finish()
}
