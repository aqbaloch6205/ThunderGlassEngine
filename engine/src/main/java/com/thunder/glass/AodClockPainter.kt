package com.thunder.glass

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.util.Locale

/**
 * Always-on display clocks: ids, colours and the drawing of every clock style.
 * ONE source for two places: the Styles app (previews) and the engine (the real AOD overlay).
 * Keep both copies identical (only the package line differs).
 */
internal object AodClock {
    /** 0 = the system's own clock (nothing is replaced); 1.. = a Thunder clock. */
    const val STOCK = 0
    const val COUNT = 13

    /** First animated style: its motion (entry, minute change) is drawn by [AodClockPainter.drawAnimated]. */
    const val FIRST_ANIMATED = 9
    const val DEFAULT = STOCK
    val NAMES = arrayOf("System", "Classic", "Stacked", "Thin", "Outline", "Mono", "Analog", "Thunder", "Words", "Roll", "Bounce", "Ring", "Sketch")
    val TAGS = arrayOf("Stock", "", "", "", "Unique", "", "", "Premium", "Unique", "Animated", "Animated", "Animated", "Animated")
}

internal object AodColors {
    const val COUNT = 7
    const val DEFAULT = 0

    /** The last one is the Thunder gradient (ice blue to violet). */
    const val THUNDER = 6
    val NAMES = arrayOf("White", "Ice", "Violet", "Amber", "Mint", "Rose", "Thunder")
    val RGB = intArrayOf(0xFFFFFF, 0xBFE3FF, 0xC7B8FF, 0xFFD08A, 0xA8F0D0, 0xFFB3C7, 0xBFE3FF)
    const val GRAD_FROM = 0xBFE3FF
    const val GRAD_TO = 0xC7B8FF
}

internal class AodClockPainter {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private var shader: Shader? = null
    private var shaderW = -1f
    private var colorIdx = 0
    private var fade = 1f

    /** Ink for the clock: the chosen colour (or the Thunder gradient), slightly dimmed like a real AOD. */
    private fun ink(alpha: Float = 1f) {
        p.reset()
        p.isAntiAlias = true
        val i = colorIdx.coerceIn(0, AodColors.COUNT - 1)
        p.shader = if (i == AodColors.THUNDER) shader else null
        p.color = AodColors.RGB[i] or 0xFF000000.toInt()
        p.alpha = (255f * 0.92f * alpha * fade).toInt().coerceIn(0, 255)
    }

    private fun fit(s: String, size: Float, maxW: Float): Float {
        p.textSize = size
        val mw = p.measureText(s)
        return if (mw > maxW) size * maxW / mw else size
    }

    /** Hour text for the given hour (12 h or 24 h) and the two minute digits. */
    fun hourText(hour: Int, is24: Boolean): String =
        if (is24) String.format(Locale.US, "%02d", hour) else (if (hour % 12 == 0) 12 else hour % 12).toString()

    fun minuteText(min: Int): String = String.format(Locale.US, "%02d", min)

    private fun prep(w: Float, color: Int, fadeAlpha: Float) {
        if (shaderW != w) {
            shader = LinearGradient(
                0f, 0f, w, 0f,
                AodColors.GRAD_FROM or 0xFF000000.toInt(), AodColors.GRAD_TO or 0xFF000000.toInt(), Shader.TileMode.CLAMP
            )
            shaderW = w
        }
        colorIdx = color
        fade = fadeAlpha
    }

    /**
     * Draws the clock [style] centred on [w] from [top] down, with [fadeAlpha] (0..1) on everything.
     * Returns the y of the lowest edge. Style 0 (System) draws like Classic, it is only used in previews.
     */
    fun draw(c: Canvas, w: Float, top: Float, style: Int, color: Int, hour: Int, min: Int, is24: Boolean, fadeAlpha: Float): Float {
        if (style >= AodClock.FIRST_ANIMATED) return drawAnimated(c, w, top, style, color, hour, min, hour, min, 1f, 1f, is24, fadeAlpha)
        prep(w, color, fadeAlpha)
        val hh = hourText(hour, is24)
        val mm = minuteText(min)
        val cx = w / 2f
        val maxW = w * 0.86f
        when (style) {
            2, 4 -> {
                // Stacked / Outline: hours over minutes
                val outline = style == 4
                val face = if (outline) "sans-serif-black" else "sans-serif-medium"
                ink()
                p.typeface = Typeface.create(face, Typeface.NORMAL)
                val size = fit("00", w * 0.40f, maxW)
                val b1 = top + size * 0.80f
                val b2 = b1 + size * 0.86f
                for (k in 0..1) {
                    ink(if (k == 0) 1f else 0.62f)
                    p.typeface = Typeface.create(face, Typeface.NORMAL)
                    p.textAlign = Paint.Align.CENTER
                    p.textSize = size
                    if (outline) {
                        p.style = Paint.Style.STROKE
                        p.strokeWidth = maxOf(1.4f, w * 0.007f)
                    }
                    c.drawText(if (k == 0) hh else mm, cx, if (k == 0) b1 else b2, p)
                }
                return b2 + size * 0.10f
            }
            3 -> {
                ink()
                p.typeface = Typeface.create("sans-serif-thin", Typeface.NORMAL)
                p.textAlign = Paint.Align.CENTER
                p.letterSpacing = 0.06f
                val size = fit("$hh:$mm", w * 0.30f, maxW)
                p.textSize = size
                val b = top + size * 0.80f
                c.drawText("$hh:$mm", cx, b, p)
                return b + size * 0.12f
            }
            5 -> {
                ink()
                p.typeface = Typeface.MONOSPACE
                p.isFakeBoldText = true
                p.textAlign = Paint.Align.CENTER
                val s = "$hh:$mm"
                val size = fit(s, w * 0.24f, maxW * 0.92f)
                p.textSize = size
                val tw = p.measureText(s)
                val b = top + size * 1.10f
                c.drawText(s, cx, b, p)
                // two hairlines frame the numbers
                ink(0.55f)
                p.style = Paint.Style.STROKE
                p.strokeWidth = maxOf(1f, w * 0.005f)
                val half = tw / 2f + w * 0.03f
                c.drawLine(cx - half, top, cx + half, top, p)
                val ly = b + size * 0.30f
                c.drawLine(cx - half, ly, cx + half, ly, p)
                return ly
            }
            6 -> {
                // Analog: thin ring, twelve ticks, two hands
                val r = w * 0.24f
                val cy = top + r
                ink(0.5f)
                p.style = Paint.Style.STROKE
                p.strokeWidth = maxOf(1f, w * 0.005f)
                c.drawCircle(cx, cy, r, p)
                for (k in 0 until 12) {
                    val a = Math.toRadians(k * 30.0 - 90.0)
                    val len = if (k % 3 == 0) r * 0.16f else r * 0.07f
                    ink(if (k % 3 == 0) 0.9f else 0.5f)
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = maxOf(1f, w * (if (k % 3 == 0) 0.008f else 0.005f))
                    p.strokeCap = Paint.Cap.ROUND
                    val x1 = cx + Math.cos(a).toFloat() * (r - len)
                    val y1 = cy + Math.sin(a).toFloat() * (r - len)
                    val x2 = cx + Math.cos(a).toFloat() * (r - r * 0.04f)
                    val y2 = cy + Math.sin(a).toFloat() * (r - r * 0.04f)
                    c.drawLine(x1, y1, x2, y2, p)
                }
                val ha = Math.toRadians((((hour % 12) + min / 60.0) * 30.0) - 90.0)
                val ma = Math.toRadians(min * 6.0 - 90.0)
                ink()
                p.style = Paint.Style.STROKE
                p.strokeCap = Paint.Cap.ROUND
                p.strokeWidth = maxOf(2f, w * 0.018f)
                c.drawLine(cx, cy, cx + Math.cos(ha).toFloat() * r * 0.50f, cy + Math.sin(ha).toFloat() * r * 0.50f, p)
                p.strokeWidth = maxOf(1.6f, w * 0.012f)
                c.drawLine(cx, cy, cx + Math.cos(ma).toFloat() * r * 0.78f, cy + Math.sin(ma).toFloat() * r * 0.78f, p)
                p.style = Paint.Style.FILL
                c.drawCircle(cx, cy, w * 0.014f, p)
                return cy + r
            }
            7 -> {
                // Thunder: hours, a lightning bolt where the colon is, minutes
                ink()
                p.typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
                var size = w * 0.30f
                p.textSize = size
                var hw = p.measureText(hh)
                var mw = p.measureText(mm)
                var gap = size * 0.60f
                val total = hw + gap + mw
                if (total > maxW) {
                    size *= maxW / total
                    p.textSize = size
                    hw = p.measureText(hh)
                    mw = p.measureText(mm)
                    gap = size * 0.60f
                }
                val x0 = cx - (hw + gap + mw) / 2f
                val b = top + size * 0.82f
                p.textAlign = Paint.Align.LEFT
                c.drawText(hh, x0, b, p)
                c.drawText(mm, x0 + hw + gap, b, p)
                val bh = size * 0.88f
                val bw = size * 0.38f
                val bx = x0 + hw + gap / 2f - bw / 2f
                val by = b - size * 0.80f
                path.reset()
                path.moveTo(bx + bw * 0.64f, by)
                path.lineTo(bx + bw * 0.08f, by + bh * 0.56f)
                path.lineTo(bx + bw * 0.46f, by + bh * 0.56f)
                path.lineTo(bx + bw * 0.32f, by + bh)
                path.lineTo(bx + bw * 0.94f, by + bh * 0.38f)
                path.lineTo(bx + bw * 0.54f, by + bh * 0.38f)
                path.close()
                p.style = Paint.Style.FILL
                c.drawPath(path, p)
                return b + size * 0.12f
            }
            8 -> {
                // Words: "Ten past / ten"
                val (l1, l2) = words(hour, min)
                ink()
                p.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                p.textAlign = Paint.Align.CENTER
                var size = w * 0.15f
                size = minOf(fit(l1, size, maxW), fit(l2, size, maxW))
                p.textSize = size
                val b1 = top + size * 0.85f
                val b2 = b1 + size * 1.08f
                c.drawText(l1, cx, b1, p)
                ink(0.62f)
                p.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                p.textAlign = Paint.Align.CENTER
                p.textSize = size
                c.drawText(l2, cx, b2, p)
                return b2 + size * 0.2f
            }
            else -> {
                // Classic (and System, in previews): one line, light weight
                ink()
                p.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                p.textAlign = Paint.Align.CENTER
                val s = "$hh:$mm"
                val size = fit(s, w * 0.28f, maxW)
                p.textSize = size
                val b = top + size * 0.80f
                c.drawText(s, cx, b, p)
                return b + size * 0.12f
            }
        }
    }

    // ---- animated styles (9 Roll, 10 Bounce, 11 Ring, 12 Sketch) ---------------------------------------------------------

    private val arc = RectF()
    private val meter = PathMeasure()
    private val seg = Path()
    private val glyph = Path()

    private fun ease(t: Float): Float {
        val x = 1f - t.coerceIn(0f, 1f)
        return 1f - x * x * x
    }

    /** Back-out curve: 0 -> 1 with a small overshoot. */
    private fun overshoot(t: Float): Float {
        val x = t.coerceIn(0f, 1f) - 1f
        return x * x * (3f * x + 2f) + 1f
    }

    /** Entry progress of item [i] of [n]: the items start one after another. */
    private fun stagger(enter: Float, i: Int, n: Int): Float {
        val step = 0.10f
        val span = (1f - step * (n - 1)).coerceAtLeast(0.3f)
        return ((enter - i * step) / span).coerceIn(0f, 1f)
    }

    private fun face(name: String, size: Float) {
        p.typeface = Typeface.create(name, Typeface.NORMAL)
        p.textSize = size
        p.textAlign = Paint.Align.CENTER
    }

    /**
     * Animated clocks. [enter] 0..1 is the entry (the first second on the always-on display), [swap] 0..1 is the change of a minute
     * ([prevHour] / [prevMin] are the old time). With enter = 1 and swap = 1 this is the still picture (previews, height measuring).
     */
    fun drawAnimated(
        c: Canvas, w: Float, top: Float, style: Int, color: Int,
        hour: Int, min: Int, prevHour: Int, prevMin: Int,
        swap: Float, enter: Float, is24: Boolean, fadeAlpha: Float
    ): Float {
        prep(w, color, fadeAlpha)
        val hh = hourText(hour, is24)
        val mm = minuteText(min)
        val phh = hourText(if (prevHour < 0) hour else prevHour, is24)
        val pmm = minuteText(if (prevMin < 0) min else prevMin)
        return when (style) {
            9 -> rollClock(c, w, top, hh, mm, phh, pmm, swap, enter)
            10 -> bounceClock(c, w, top, hh, mm, phh, pmm, swap, enter)
            11 -> ringClock(c, w, top, hh, mm, min, if (prevMin < 0) min else prevMin, swap, enter)
            else -> sketchClock(c, w, top, hh, mm, phh, pmm, swap, enter)
        }
    }

    /** Roll: every digit rolls up on its own; only the digits that changed move. */
    private fun rollClock(c: Canvas, w: Float, top: Float, hh: String, mm: String, phh: String, pmm: String, swap: Float, enter: Float): Float {
        val cur = hh + mm
        val old = phh + pmm
        val n = cur.length
        ink()
        face("sans-serif-light", 10f)
        val size = fit("00:00", w * 0.30f, w * 0.86f)
        face("sans-serif-light", size)
        val dw = p.measureText("0")
        val colonW = p.measureText(":") + size * 0.10f
        var x = (w - (n * dw + colonW)) / 2f
        val base = top + size * 0.80f
        val rise = size * 0.55f
        val sameLen = cur.length == old.length
        for (i in 0 until n) {
            if (i == hh.length) {
                ink(ease(enter))
                face("sans-serif-light", size)
                c.drawText(":", x + colonW / 2f, base - size * 0.04f, p)
                x += colonW
            }
            val changed = !sameLen || old[i] != cur[i]
            val e = stagger(enter, i, n)
            val cx = x + dw / 2f
            if (enter >= 1f && changed && swap < 1f) {
                val k = ease(swap)
                ink(1f - k)
                face("sans-serif-light", size)
                c.drawText((if (i < old.length) old[i] else ' ').toString(), cx, base - rise * k, p)
                ink(k)
                face("sans-serif-light", size)
                c.drawText(cur[i].toString(), cx, base + rise * (1f - k), p)
            } else {
                val k = ease(e)
                ink(k)
                face("sans-serif-light", size)
                c.drawText(cur[i].toString(), cx, base + rise * (1f - k), p)
            }
            x += dw
        }
        return base + size * 0.12f
    }

    /** Bounce: hours over minutes in a heavy face; digits pop in with an overshoot, a changed digit gives one pulse. */
    private fun bounceClock(c: Canvas, w: Float, top: Float, hh: String, mm: String, phh: String, pmm: String, swap: Float, enter: Float): Float {
        ink()
        face("sans-serif-black", 10f)
        val size = fit("00", w * 0.40f, w * 0.86f)
        val b1 = top + size * 0.80f
        val b2 = b1 + size * 0.86f
        for (row in 0..1) {
            val s = if (row == 0) hh else mm
            val ps = if (row == 0) phh else pmm
            ink()
            face("sans-serif-black", size)
            val widths = FloatArray(s.length) { p.measureText(s[it].toString()) }
            var x = (w - widths.sum()) / 2f
            val base = if (row == 0) b1 else b2
            for (i in s.indices) {
                val changed = ps.length != s.length || ps[i] != s[i]
                val e = stagger(enter, i + row * 2, 4)
                var sc = overshoot(e)
                var a = ease(minOf(1f, e * 1.6f))
                if (enter >= 1f && changed && swap < 1f) {
                    sc = 1f + 0.22f * Math.sin(Math.PI * swap).toFloat()
                    a = 1f
                }
                ink(a * (if (row == 0) 1f else 0.62f))
                face("sans-serif-black", size)
                val cx = x + widths[i] / 2f
                c.save()
                c.scale(sc, sc, cx, base - size * 0.30f)
                c.drawText(s[i].toString(), cx, base, p)
                c.restore()
                x += widths[i]
            }
        }
        return b2 + size * 0.10f
    }

    /** Ring: the time inside a ring that fills with the minute; it sweeps in at the start and moves on at every minute. */
    private fun ringClock(c: Canvas, w: Float, top: Float, hh: String, mm: String, min: Int, prevMin: Int, swap: Float, enter: Float): Float {
        val cx = w / 2f
        val r = w * 0.25f
        val cy = top + r
        val sw = maxOf(3f, w * 0.018f)
        ink(0.22f)
        p.style = Paint.Style.STROKE
        p.strokeWidth = sw
        c.drawCircle(cx, cy, r, p)
        val to = min / 60f
        val from = prevMin / 60f
        val frac = if (enter < 1f) to * ease(enter) else from + (to - from) * ease(swap)
        arc.set(cx - r, cy - r, cx + r, cy + r)
        ink()
        p.style = Paint.Style.STROKE
        p.strokeWidth = sw
        p.strokeCap = Paint.Cap.ROUND
        if (frac > 0.002f) c.drawArc(arc, -90f, 360f * frac, false, p)
        val ang = Math.toRadians(-90.0 + 360.0 * frac)
        p.style = Paint.Style.FILL
        c.drawCircle(cx + (Math.cos(ang) * r).toFloat(), cy + (Math.sin(ang) * r).toFloat(), sw * 0.95f, p)
        val s = "$hh:$mm"
        ink(ease(enter))
        face("sans-serif-light", r * 0.62f)
        val size = fit(s, r * 0.62f, r * 1.46f)
        face("sans-serif-light", size)
        c.drawText(s, cx, cy + size * 0.36f, p)
        return cy + r + sw
    }

    /** Sketch: heavy digits drawn as an outline that is traced stroke by stroke; a changed digit is traced again. */
    private fun sketchClock(c: Canvas, w: Float, top: Float, hh: String, mm: String, phh: String, pmm: String, swap: Float, enter: Float): Float {
        val cur = hh + mm
        val old = phh + pmm
        val n = cur.length
        ink()
        face("sans-serif-black", 10f)
        val size = fit("00:00", w * 0.30f, w * 0.86f)
        face("sans-serif-black", size)
        val dw = p.measureText("0")
        val colonW = p.measureText(":") + size * 0.10f
        var x = (w - (n * dw + colonW)) / 2f
        val base = top + size * 0.80f
        val sameLen = cur.length == old.length
        val line = maxOf(1.5f, w * 0.006f)
        for (i in 0 until n) {
            if (i == hh.length) {
                trace(c, ":", x + colonW / 2f, base, size, line, ease(enter), 0f)
                x += colonW
            }
            val changed = !sameLen || old[i] != cur[i]
            val cx = x + dw / 2f
            if (enter >= 1f && changed && swap < 1f) {
                val k = ease(swap)
                if (i < old.length) trace(c, old[i].toString(), cx, base, size, line, 1f, 1f - k)
                trace(c, cur[i].toString(), cx, base, size, line, k, 0f)
            } else {
                trace(c, cur[i].toString(), cx, base, size, line, ease(stagger(enter, i, n)), 0f)
            }
            x += dw
        }
        return base + size * 0.12f
    }

    /** One glyph as an outline drawn [prog] of the way along its contour (fill fades in at the end). [ghost] > 0 draws it faded instead. */
    private fun trace(c: Canvas, ch: String, cx: Float, base: Float, size: Float, line: Float, prog: Float, ghost: Float) {
        ink()
        face("sans-serif-black", size)
        val gw = p.measureText(ch)
        glyph.reset()
        p.getTextPath(ch, 0, ch.length, cx - gw / 2f, base, glyph)
        val a = if (ghost > 0f) ghost else 1f
        if (prog > 0.001f) {
            ink(a)
            p.style = Paint.Style.STROKE
            p.strokeWidth = line
            p.strokeJoin = Paint.Join.ROUND
            p.strokeCap = Paint.Cap.ROUND
            meter.setPath(glyph, false)
            do {
                seg.reset()
                if (meter.getSegment(0f, meter.length * prog, seg, true)) c.drawPath(seg, p)
            } while (meter.nextContour())
        }
        val fa = ((prog - 0.7f) / 0.3f).coerceIn(0f, 1f) * 0.22f * a
        if (fa > 0f) {
            ink(fa)
            p.style = Paint.Style.FILL
            c.drawPath(glyph, p)
        }
    }

    private fun words(hour: Int, min: Int): Pair<String, String> {
        val names = arrayOf("twelve", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven")
        var r = ((min + 2) / 5) * 5
        var hr = hour
        if (r == 60) { r = 0; hr += 1 }
        fun hw(x: Int) = names[((x % 12) + 12) % 12]
        fun cap(s: String) = s.replaceFirstChar { it.uppercase() }
        return when {
            r == 0 -> Pair(cap(hw(hr)), "o'clock")
            r <= 30 -> {
                val phrase = when (r) {
                    5 -> "five past"
                    10 -> "ten past"
                    15 -> "quarter past"
                    20 -> "twenty past"
                    25 -> "twenty-five past"
                    else -> "half past"
                }
                Pair(cap(phrase), hw(hr))
            }
            else -> {
                val phrase = when (60 - r) {
                    25 -> "twenty-five to"
                    20 -> "twenty to"
                    15 -> "quarter to"
                    10 -> "ten to"
                    else -> "five to"
                }
                Pair(cap(phrase), hw(hr + 1))
            }
        }
    }
}
