package com.thunder.glass

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Color
import android.provider.Settings
import android.view.View

/**
 * Glass-bubble look for the icon that grows into the app window (ClipIconView).
 *
 * Hook (smali, ClipIconView.draw): called after the icon is drawn and while the canvas is still clipped to the icon shape, so
 * everything here is automatically cut to the bubble outline. It paints a soft diagonal glass sheen over the icon. The sheen is
 * strong while the icon is small and fades out as the view fills the screen (progress is derived from the view width, so no state is
 * kept). One shared Paint and one unit-size gradient, scaled by the canvas: nothing is allocated per frame.
 *
 * Switch: Settings.System `thunder_glass_bubble` (default 1, 0 = off). Strength: [MAX_ALPHA].
 */
internal object BubbleOverlay {

    private const val SETTING = "thunder_glass_bubble"
    private const val MAX_ALPHA = 0.55f // 0..1 peak strength of the sheen on the small icon

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, 1f, 1f,
            intArrayOf(Color.argb(150, 255, 255, 255), Color.argb(40, 255, 255, 255), Color.argb(0, 255, 255, 255)),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private var lastCheck = 0L
    private var enabled = true

    private fun isOn(context: Context): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastCheck > 1000L) {
            lastCheck = now
            enabled = Settings.System.getInt(context.contentResolver, SETTING, 1) != 0
        }
        return enabled
    }

    fun draw(canvas: Canvas, view: View) {
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0 || !isOn(view.context)) return
        val screenW = view.resources.displayMetrics.widthPixels.toFloat()
        // 1 when tiny, 0 when as wide as the screen
        val small = (1f - w / screenW).coerceIn(0f, 1f)
        val a = small * small * MAX_ALPHA
        if (a < 0.02f) return
        paint.alpha = (a * 255f).toInt()
        val save = canvas.save()
        canvas.scale(w.toFloat(), h.toFloat())
        canvas.drawRect(0f, 0f, 1f, 1f, paint)
        canvas.restoreToCount(save)
    }
}
