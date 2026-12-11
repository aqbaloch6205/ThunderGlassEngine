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
    private var settleSignaledAt = 0L
    private val settleWriter by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

    /** KeyguardTransitionRepositoryImpl.emitTransition: pass step.from / step.to / step.transitionState as strings. */
    fun onKeyguardTransition(from: String, to: String, state: String) {
        when {
            to == GONE && from in LOCKED && state == STARTED -> mainHandler.post { Guard.run(TAG_START, Unit) { signalSettle(); start() } }
            to in LOCKED && state == STARTED -> mainHandler.post { Guard.run(TAG_CANCEL, Unit) { RippleOverlay.cancel() } }
        }
    }

    /** KeyguardStateControllerImpl.notifyKeyguardGoingAway(boolean) */
    fun onKeyguardGoingAway(goingAway: Boolean) {
        if (goingAway) mainHandler.post { Guard.run(TAG_START, Unit) { signalSettle(); start() } }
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
        // SystemUI can get its first unlock before any glass view started the engine: then GlassConfig still holds the
        // built-in defaults (style 0 = Water) and the settings listener is not registered. Start it here, so the picked
        // unlock style is read and later changes are followed.
        val context = HostApplication.get() ?: return
        GlassEngine.init(context)
        if (!GlassConfig.unlockRippleActive) return
        val now = SystemClock.uptimeMillis()
        if (now - startedAt < DEDUPE_MS) return
        startedAt = now
        RippleOverlay.play(context, origin(context), DURATION_SCALE)
    }

    /**
     * Tells the launcher process that the phone was unlocked (see [UnlockSettle]): a changing number in
     * `thunder_glass_unlock_tick`. SystemUI may write Settings.System; the write is a binder call, so it runs off the main thread.
     */
    private fun signalSettle() {
        val now = SystemClock.uptimeMillis()
        if (now - settleSignaledAt < DEDUPE_MS) return
        settleSignaledAt = now
        val context = HostApplication.get() ?: return
        ModulePrefs.init(context)
        if (ModulePrefs.int(PrefKeys.UNLOCK_SETTLE, UnlockSettle.DEFAULT) == UnlockSettle.OFF) return
        val tick = (System.currentTimeMillis() and 0x7fffffffL).toInt()
        settleWriter.execute { Guard.run(TAG_SETTLE, Unit) { ModulePrefs.putInt(PrefKeys.UNLOCK_TICK, tick) } }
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
private const val TAG_SETTLE = "UnlockRipple.settle"
