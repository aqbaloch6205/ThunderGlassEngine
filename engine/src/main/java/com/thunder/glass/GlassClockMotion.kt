package com.thunder.glass

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.appwidget.AppWidgetHostView
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.animation.PathInterpolator
import com.thunder.glass.internal.GlassLog
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/**
 * The liquid glass clock "arrives": it comes into focus out of a soft blur, rises a few dp and settles with a small liquid wobble.
 * Plays when the phone is unlocked, when home comes back (an app closed), and when its home page is swiped into view.
 * Runs on the launcher's own view (scale, translation, alpha, a blur RenderEffect), so the widget itself stays a plain picture.
 */
internal object GlassClockMotion {

    private const val DURATION = 820L
    private val running = WeakHashMap<View, ValueAnimator>()
    private val onPage = WeakHashMap<View, Boolean>()
    private val hooked = WeakHashMap<Activity, Boolean>()
    private var lastAll = 0L
    private val ease = PathInterpolator(0.2f, 0f, 0f, 1f)

    /** Once per launcher activity: unlock + return to home. [clocks] gives the glass clocks on the workspace right now. */
    fun install(a: Activity, clocks: () -> Collection<AppWidgetHostView>) {
        if (hooked.put(a, true) != null) return
        val all = {
            val now = SystemClock.uptimeMillis()
            // unlock and resume come together: play once
            if (now - lastAll > 900L) {
                lastAll = now
                for (hv in clocks()) if (isOnScreen(hv)) play(hv, 60L)
            }
        }
        try {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) { all() }
            }
            val f = IntentFilter(Intent.ACTION_USER_PRESENT)
            if (android.os.Build.VERSION.SDK_INT >= 33) a.registerReceiver(r, f, Context.RECEIVER_EXPORTED) else a.registerReceiver(r, f)
        } catch (t: Throwable) {
            GlassLog.e("GlassClockMotion: unlock hook failed", t)
        }
        a.application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(x: Activity) { if (x === a) x.window.decorView.post { all() } }
            override fun onActivityCreated(x: Activity, b: Bundle?) {}
            override fun onActivityStarted(x: Activity) {}
            override fun onActivityPaused(x: Activity) {}
            override fun onActivityStopped(x: Activity) {}
            override fun onActivitySaveInstanceState(x: Activity, b: Bundle) {}
            override fun onActivityDestroyed(x: Activity) {}
        })
    }

    /** Every frame: a clock whose page just swung into view (past the middle) gets its entrance. */
    fun track(ws: View, clocks: Collection<AppWidgetHostView>) {
        for (hv in clocks) {
            val page = pageOf(ws, hv) ?: continue
            val off = (page.left + page.width / 2f) - (ws.scrollX + ws.width / 2f)
            val now = abs(off) < ws.width * 0.5f && ws.isShown
            val was = onPage.put(hv, now) ?: now
            if (now && !was) play(hv, 0L)
        }
    }

    private fun pageOf(ws: View, hv: View): View? {
        var page: View = hv
        while (page.parent !== ws) page = page.parent as? View ?: return null
        return page
    }

    private fun isOnScreen(hv: View): Boolean {
        if (!hv.isShown || hv.width == 0) return false
        val r = android.graphics.Rect()
        return hv.getGlobalVisibleRect(r) && r.width() > hv.width / 2
    }

    private fun play(hv: View, delay: Long) {
        running.remove(hv)?.cancel()
        val d = hv.resources.displayMetrics.density
        val blurMax = 14f * d
        val rise = 14f * d
        hv.pivotX = hv.width / 2f
        hv.pivotY = hv.height * 0.6f
        val va = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DURATION
            startDelay = delay
            addEngineUpdateListener {
                val t = it.animatedFraction
                val e = ease.getInterpolation(t)
                // damped liquid settle: overshoots a hair, wobbles once, rests
                val wobble = exp(-5.5f * t) * sin(t * 9.5f)
                val s = 0.9f + 0.1f * e + 0.025f * wobble
                hv.scaleX = s
                hv.scaleY = 0.9f + 0.1f * e - 0.02f * wobble // y squashes against x: reads as liquid, not rubber
                hv.translationY = rise * (1f - e)
                hv.alpha = 0.15f + 0.85f * ease.getInterpolation(minOf(1f, t * 1.6f))
                val b = blurMax * (1f - ease.getInterpolation(minOf(1f, t * 1.3f)))
                hv.setRenderEffect(if (b > 0.5f) RenderEffect.createBlurEffect(b, b, Shader.TileMode.DECAL) else null)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(x: android.animation.Animator) = reset(hv)
                override fun onAnimationCancel(x: android.animation.Animator) = reset(hv)
            })
        }
        running[hv] = va
        va.start()
    }

    private fun reset(hv: View) {
        hv.scaleX = 1f; hv.scaleY = 1f; hv.translationY = 0f; hv.alpha = 1f
        hv.setRenderEffect(null)
        running.remove(hv)
    }

}
