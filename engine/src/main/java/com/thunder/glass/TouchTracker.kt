package com.thunder.glass

import android.view.MotionEvent

/** Fed from a hook on the Compose host view's dispatchTouchEvent via GlassEngine.onTouch(). */
object TouchTracker {

    var down = false
        private set
    var downX = 0f
        private set
    var downY = 0f
        private set
    var x = 0f
        private set
    var y = 0f
        private set

    @Volatile
    var listening = false

    fun pressing(left: Float, top: Float, width: Float, height: Float): Boolean =
        down && downX >= left && downX <= left + width && downY >= top && downY <= top + height

    fun track(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                down = true
                downX = event.rawX
                downY = event.rawY
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> down = false
        }
        x = event.rawX
        y = event.rawY
        if (listening) ViewGlass.requestFrame()
    }
}
