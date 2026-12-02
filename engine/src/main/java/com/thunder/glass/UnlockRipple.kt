package com.thunder.glass

import android.content.Context
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.HostApplication
import com.thunder.glass.internal.field

object UnlockRipple {

    private const val GONE = "GONE"
    private const val STARTED = "STARTED"
    private const val RECENT_MS = 3000L
    private const val STOCK_MUTE_MS = 2500L
    private const val DEDUPE_MS = 800L
    private const val DURATION_SCALE = 1f
    private val LOCKED = setOf("LOCKSCREEN", "AOD", "DOZING", "PRIMARY_BOUNCER", "ALTERNATE_BOUNCER")

    private val mainHandler = Handler(Looper.getMainLooper())
    private var fingerprintAt = 0L
    private var touchAt = 0L
    private val touch = PointF()
    private var startedAt = 0L

    /** KeyguardTransitionRepositoryImpl.emitTransition: pass step.from / step.to / step.transitionState as strings. */
    fun onKeyguardTransition(from: String, to: String, state: String) {
        when {
            to == GONE && from in LOCKED && state == STARTED -> mainHandler.post { Guard.run(TAG_START, Unit) { start() } }
            to in LOCKED && state == STARTED -> mainHandler.post { Guard.run(TAG_CANCEL, Unit) { RippleOverlay.cancel() } }
        }
    }

    /** KeyguardStateControllerImpl.notifyKeyguardGoingAway(boolean) */
    fun onKeyguardGoingAway(goingAway: Boolean) {
        if (goingAway) mainHandler.post { Guard.run(TAG_START, Unit) { start() } }
    }

    /** KeyguardUpdateMonitor.onFingerprintAuthenticated */
    fun onFingerprintAuthenticated() {
        fingerprintAt = SystemClock.uptimeMillis()
    }

    /** NotificationShadeWindowView.dispatchTouchEvent (before) */
    fun onShadeTouch(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP) {
            touch.set(event.rawX, event.rawY)
            touchAt = SystemClock.uptimeMillis()
        }
    }

    fun refresh() {
        if (!GlassConfig.unlockRippleActive) mainHandler.post { Guard.run(TAG_CANCEL, Unit) { RippleOverlay.cancel() } }
    }

    /** AuthRippleView.onDraw / LightRevealScrim.onDraw: skip the stock draw when this returns true. */
    fun mutesStock(): Boolean =
        GlassConfig.unlockRippleActive && (RippleOverlay.isShowing || SystemClock.uptimeMillis() - fingerprintAt < STOCK_MUTE_MS)

    private fun start() {
        if (!GlassConfig.unlockRippleActive) return
        val now = SystemClock.uptimeMillis()
        if (now - startedAt < DEDUPE_MS) return
        startedAt = now
        val context = HostApplication.get() ?: return
        RippleOverlay.play(context, origin(context), DURATION_SCALE)
    }

    private fun origin(context: Context): PointF {
        val now = SystemClock.uptimeMillis()
        if (now - fingerprintAt < RECENT_MS) {
            Guard.run(TAG_SENSOR, null) { FingerprintSensorPoint.read(context) }?.let { return it }
        }
        if (now - touchAt < RECENT_MS) return PointF(touch.x, touch.y)
        return RippleOverlay.screenCenter(context)
    }
}

private const val TAG_START = "UnlockRipple.start"
private const val TAG_CANCEL = "UnlockRipple.cancel"
private const val TAG_SENSOR = "UnlockRipple.sensor"
