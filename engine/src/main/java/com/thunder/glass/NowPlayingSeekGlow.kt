package com.thunder.glass

import android.appwidget.AppWidgetHostView
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import com.thunder.glass.internal.GlassLog
import java.util.WeakHashMap

/**
 * The line of the Now playing widget, live. The widget (page app) can't animate or run a shader in the launcher, so it leaves its line
 * view empty and writes the player's clock into that view's description ("tnp|position|at|speed|duration|playing|accent"). Here a
 * [SeekGlowView] (AGSL, moved every frame) is put over that view in the widget host's overlay, so the line glides and glows.
 * `at` is SystemClock.elapsedRealtime(), the same clock in both processes.
 */
internal object NowPlayingSeekGlow {

    private const val PREFIX = "tnp|"
    private val main = Handler(Looper.getMainLooper())
    private val live = WeakHashMap<AppWidgetHostView, Glue>()

    fun attach(hv: AppWidgetHostView) {
        if (live.containsKey(hv)) return
        val g = Glue(hv)
        live[hv] = g
        g.start()
    }

    fun detach(hv: AppWidgetHostView) {
        live.remove(hv)?.stop()
    }

    private class Glue(val hv: AppWidgetHostView) {
        private val view = SeekGlowView(hv.context)
        private var seek: View? = null
        private var lastDesc: String? = null
        private var running = false

        private val poll = object : Runnable {
            override fun run() {
                if (!running) return
                try { sync() } catch (t: Throwable) { GlassLog.e("NowPlayingSeekGlow: sync failed", t) }
                main.postDelayed(this, 300L)
            }
        }

        fun start() {
            running = true
            hv.overlay.add(view)
            view.visibility = View.INVISIBLE
            main.post(poll)
        }

        fun stop() {
            running = false
            main.removeCallbacks(poll)
            try { hv.overlay.remove(view) } catch (_: Throwable) { }
        }

        private fun find(v: View): ImageView? {
            if (v is ImageView && v.contentDescription?.startsWith(PREFIX) == true) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }

        private fun sync() {
            if (!hv.isAttachedToWindow) return
            var s = seek
            if (s == null || !s.isAttachedToWindow) { s = find(hv); seek = s }
            if (s == null || s.width <= 0) { view.visibility = View.INVISIBLE; return }
            // where the line view sits inside the widget host
            var x = 0; var y = 0
            var cur: View = s
            while (cur !== hv) { x += cur.left; y += cur.top; cur = cur.parent as? View ?: return }
            if (view.left != x || view.top != y || view.width != s.width || view.height != s.height) view.layout(x, y, x + s.width, y + s.height)
            val d = s.contentDescription?.toString() ?: return
            if (d != lastDesc) {
                lastDesc = d
                val p = d.split('|')
                if (p.size >= 7) {
                    val rgb = p[6].toIntOrNull() ?: 0xFFECD6
                    view.setState(p[1].toLongOrNull() ?: 0L, p[2].toLongOrNull() ?: 0L, p[3].toFloatOrNull() ?: 1f,
                        p[4].toLongOrNull() ?: 0L, p[5] == "1", 0xFF000000.toInt() or rgb)
                }
            }
            view.visibility = View.VISIBLE
        }
    }
}

/**
 * The now playing line, drawn by an AGSL shader and moved every frame from the player's own clock (position + elapsed time x speed),
 * so it glides instead of stepping. Light physics: a capsule track, a played part that is faint at the start and white-hot at the head,
 * a crisp flare cone streaming BACK from the head in the cover's colour (a point far behind, full height at the head), and the played
 * bar ends in a square cut at the head, like ColorOS.
 */
internal class SeekGlowView(ctx: android.content.Context) : android.view.View(ctx) {

    private val shader = android.graphics.RuntimeShader(AGSL)
    private val paint = android.graphics.Paint().apply { shader = this@SeekGlowView.shader }
    private val density = resources.displayMetrics.density

    private var pos = 0L
    private var at = 0L
    private var speed = 1f
    private var dur = 0L
    private var playing = false
    private var acc = floatArrayOf(1f, 0.92f, 0.84f)

    private var shown = 0f      // the progress on screen
    private var alive = 0.5f    // flare strength on screen (dimmer while paused)
    private var lastNs = 0L
    private var snap = true

    /** Position [position] ms was true at [at] (SystemClock.elapsedRealtime()). */
    fun setState(position: Long, at: Long, speed: Float, duration: Long, playing: Boolean, accent: Int) {
        if (duration != dur) snap = true
        pos = position; this.at = at; this.speed = if (speed > 0f) speed else 1f; dur = duration; this.playing = playing
        acc = floatArrayOf(android.graphics.Color.red(accent) / 255f, android.graphics.Color.green(accent) / 255f, android.graphics.Color.blue(accent) / 255f)
        postInvalidateOnAnimation()
    }

    private fun target(): Float {
        if (dur <= 0L) return 0f
        val p = if (playing) pos + ((android.os.SystemClock.elapsedRealtime() - at) * speed).toLong() else pos
        return (p.toFloat() / dur).coerceIn(0f, 1f)
    }

    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); lastNs = 0L }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val now = System.nanoTime()
        val dt = if (lastNs == 0L) 0f else ((now - lastNs) / 1e9f).coerceIn(0f, 0.1f)
        lastNs = now
        val t = target()
        // ease toward the true position: hides the small corrections when the player reports, and a seek / song change just snaps
        if (snap || kotlin.math.abs(t - shown) * dur > 2500f) { shown = t; snap = false }
        else shown += (t - shown) * (1f - kotlin.math.exp(-dt * 9f))
        val wantAlive = if (playing) 1f else 0.45f
        alive += (wantAlive - alive) * (1f - kotlin.math.exp(-dt * 6f))

        shader.setFloatUniform("res", w.toFloat(), h.toFloat())
        shader.setFloatUniform("prog", shown)
        shader.setFloatUniform("acc", acc[0], acc[1], acc[2])
        shader.setFloatUniform("d", density)
        shader.setFloatUniform("time", (now / 1_000_000L % 100_000L) / 1000f)
        shader.setFloatUniform("alive", alive)
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)

        if (playing || kotlin.math.abs(t - shown) > 0.0004f || kotlin.math.abs(wantAlive - alive) > 0.01f) postInvalidateOnAnimation()
        else lastNs = 0L
    }

    private companion object {
        const val AGSL = """
uniform float2 res;
uniform float prog;
uniform float3 acc;
uniform float d;
uniform float time;
uniform float alive;

half4 over(half4 s, half4 b) { return s + b * (1.0 - s.a); }

half4 main(float2 p) {
    float cy = res.y * 0.5;
    float th = 1.3 * d;
    float x0 = th;
    float x1 = res.x - th;
    float hx = x0 + (x1 - x0) * prog;

    // track: a faint thin capsule
    float dtr = length(p - float2(clamp(p.x, x0, x1), cy)) - th;
    float ta = clamp(0.5 - dtr, 0.0, 1.0) * 0.24;
    half4 o = half4(ta, ta, ta, ta);
    if (prog <= 0.0) return o;

    float dx = hx - p.x;
    float dy = p.y - cy;
    float3 lc = mix(acc, float3(1.0), 0.4);

    // LIGHT, not a shape: five soft lobes of different length and spread added together, each a gaussian across the bar whose
    // spread flares (curved, concave) toward the head, so the light bends up and down away from the bar and thins into a long tail.
    // Nothing has an edge: every lobe fades to nothing in both directions.
    float I = 0.0;
    for (int i = 0; i < 5; i++) {
        float f = float(i) / 4.0;
        float L = (28.0 + 56.0 * f) * d;
        float s0 = (6.0 - 2.5 * f) * d;
        float u = clamp(dx / L, 0.0, 1.0);
        float sig = 0.9 * d + (s0 - 0.9 * d) * pow(1.0 - u, 2.2);
        float along = (dx >= 0.0) ? pow(1.0 - u, 1.25) * (1.0 - step(L, dx)) : exp(-(dx * dx) / (2.0 * 2.2 * d * 2.2 * d));
        I += 0.27 * along * exp(-(dy * dy) / (2.0 * sig * sig));
    }
    // a wide dim bloom of the same light, above and below
    float u2 = clamp(dx / (96.0 * d), 0.0, 1.0);
    float sigH = (3.0 + 5.0 * pow(1.0 - u2, 2.0)) * d;
    float alongH = (dx >= 0.0) ? pow(1.0 - u2, 1.6) : exp(-(dx * dx) / (2.0 * 4.0 * d * 4.0 * d));
    I += 0.30 * alongH * exp(-(dy * dy) / (2.0 * sigH * sigH));
    // the light must be gone before the edge of this view, or the view's rectangle shows: fade it out well inside all four sides
    float halfH = res.y * 0.5;
    float env = 1.0 - smoothstep(3.0 * d, halfH - 1.0, abs(dy));
    float envx = smoothstep(0.0, 8.0 * d, p.x) * (1.0 - smoothstep(res.x - 8.0 * d, res.x, p.x));
    I = clamp(I * alive * env * env * envx, 0.0, 1.0);
    // a whisper of grain so the gradient never bands
    float n = fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453);
    I = clamp(I * (1.0 + (n - 0.5) * 0.04), 0.0, 1.0);
    o = over(half4(half3(lc * I), I * 0.9), o);

    // played part: a thin line, faint at the start, white at the head, a square cut at the head; it sits inside the light
    float dpl = length(p - float2(clamp(p.x, x0, hx), cy)) - th;
    float pa = clamp(0.5 - dpl, 0.0, 1.0) * clamp(dx + 0.5, 0.0, 1.0);
    float t = clamp((p.x - x0) / max(hx - x0, 1.0), 0.0, 1.0);
    float a = pa * mix(0.10, 1.0, smoothstep(0.0, 0.85, t));
    float3 pc = mix(lc, float3(1.0), smoothstep(0.3, 1.0, t));
    o = over(half4(half3(pc * a), a), o);

    o = clamp(o, 0.0, 1.0);
    return half4(min(o.rgb, half3(o.a)), o.a);
}
"""
    }
}
