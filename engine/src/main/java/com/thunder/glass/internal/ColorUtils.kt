package com.thunder.glass.internal

import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Small stand-in for androidx.core.graphics.ColorUtils (androidx is not in the framework). */
internal object ColorUtils {

    fun setAlphaComponent(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    fun blendARGB(color1: Int, color2: Int, ratio: Float): Int {
        val inverse = 1f - ratio
        return Color.argb(
            (Color.alpha(color1) * inverse + Color.alpha(color2) * ratio).toInt(),
            (Color.red(color1) * inverse + Color.red(color2) * ratio).toInt(),
            (Color.green(color1) * inverse + Color.green(color2) * ratio).toInt(),
            (Color.blue(color1) * inverse + Color.blue(color2) * ratio).toInt()
        )
    }

    fun calculateLuminance(color: Int): Double {
        fun channel(value: Int): Double {
            val c = value / 255.0
            return if (c < 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(Color.red(color)) + 0.7152 * channel(Color.green(color)) + 0.0722 * channel(Color.blue(color))
    }

    fun calculateContrast(foreground: Int, background: Int): Double {
        require(Color.alpha(background) == 255) { "background can not be translucent" }
        val fg = if (Color.alpha(foreground) < 255) compositeColors(foreground, background) else foreground
        val l1 = calculateLuminance(fg) + 0.05
        val l2 = calculateLuminance(background) + 0.05
        return max(l1, l2) / min(l1, l2)
    }

    fun compositeColors(foreground: Int, background: Int): Int {
        val bgAlpha = Color.alpha(background)
        val fgAlpha = Color.alpha(foreground)
        val a = 255 - (255 - bgAlpha) * (255 - fgAlpha) / 255
        fun c(fg: Int, bg: Int): Int = if (a == 0) 0 else (fg * 255 * fgAlpha + bg * bgAlpha * (255 - fgAlpha)) / (a * 255)
        return Color.argb(
            a,
            c(Color.red(foreground), Color.red(background)),
            c(Color.green(foreground), Color.green(background)),
            c(Color.blue(foreground), Color.blue(background))
        )
    }

    fun colorToHSL(color: Int, hsl: FloatArray) {
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f
        val max = max(r, max(g, b))
        val min = min(r, min(g, b))
        val delta = max - min
        var h: Float
        val s: Float
        val l = (max + min) / 2f
        if (max == min) {
            h = 0f
            s = 0f
        } else {
            h = when (max) {
                r -> ((g - b) / delta) % 6f
                g -> (b - r) / delta + 2f
                else -> (r - g) / delta + 4f
            }
            s = delta / (1f - abs(2f * l - 1f))
        }
        h = (h * 60f) % 360f
        if (h < 0) h += 360f
        hsl[0] = h.coerceIn(0f, 360f)
        hsl[1] = s.coerceIn(0f, 1f)
        hsl[2] = l.coerceIn(0f, 1f)
    }

    fun HSLToColor(hsl: FloatArray): Int {
        val h = hsl[0]
        val s = hsl[1]
        val l = hsl[2]
        val c = (1f - abs(2f * l - 1f)) * s
        val m = l - 0.5f * c
        val x = c * (1f - abs((h / 60f) % 2f - 1f))
        val (r, g, b) = when ((h / 60f).toInt()) {
            0 -> Triple(c, x, 0f)
            1 -> Triple(x, c, 0f)
            2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c)
            4 -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        fun ch(v: Float) = ((v + m) * 255f).roundToInt().coerceIn(0, 255)
        return Color.rgb(ch(r), ch(g), ch(b))
    }
}
