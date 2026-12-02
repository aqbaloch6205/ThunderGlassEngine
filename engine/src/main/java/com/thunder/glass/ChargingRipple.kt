package com.thunder.glass

import android.graphics.PointF
import android.view.View
import com.thunder.glass.internal.Guard
import com.thunder.glass.internal.GlassLog
import com.thunder.glass.internal.HostApplication
import com.thunder.glass.internal.field
import java.util.Collections
import java.util.WeakHashMap

object ChargingRipple {

    private const val PORT_X = "normalizedPortPosX"
    private const val PORT_Y = "normalizedPortPosY"
    private const val WIRELESS_RIPPLE = "mRippleView"
    private const val DURATION_SCALE = 1.5f

    private val wirelessLayouts = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /** WiredChargingRippleController.startRipple: skip the stock call when this returns true. */
    fun onWiredRipple(controller: Any?): Boolean {
        if (!GlassConfig.chargingRippleActive) return false
        return Guard.run(TAG_WIRED, false) { playWired(controller) }
    }

    /** WirelessChargingLayout.onLayout (after) */
    fun onWirelessLayout(layout: View) {
        if (!GlassConfig.chargingRippleActive || !wirelessLayouts.add(layout)) return
        Guard.run(TAG_WIRELESS, Unit) { playWireless(layout) }
    }

    private fun playWired(controller: Any?): Boolean {
        val context = HostApplication.get() ?: return false
        val x = controller.field(PORT_X) as? Float ?: return false
        val y = controller.field(PORT_Y) as? Float ?: return false
        val center = RippleOverlay.screenCenter(context)
        RippleOverlay.play(context, PointF(x * center.x * 2f, y * center.y * 2f), DURATION_SCALE)
        return true
    }

    private fun playWireless(layout: View) {
        val context = HostApplication.get() ?: return
        (layout.field(WIRELESS_RIPPLE) as? View)?.alpha = 0f
        val location = IntArray(2)
        layout.getLocationOnScreen(location)
        val origin = if (layout.width > 0) {
            PointF(location[0] + layout.width / 2f, location[1] + layout.height / 2f)
        } else {
            RippleOverlay.screenCenter(context)
        }
        RippleOverlay.play(context, origin, DURATION_SCALE)
    }
}

private const val TAG_WIRED = "ChargingRipple.wired"
private const val TAG_WIRELESS = "ChargingRipple.wireless"
