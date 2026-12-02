package com.thunder.glass

import java.util.concurrent.CopyOnWriteArrayList

/** Fed by a hook on StatusBarStateControllerImpl.setDozeAmountInternal via GlassEngine.onDozeAmount(). */
object DozeTracker {

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val amountListeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    var dozeAmount = 0f
        private set

    @Volatile
    var isDozing = false
        private set

    fun onDozeAmount(amount: Float) {
        if (amount != dozeAmount) {
            dozeAmount = amount
            amountListeners.forEach { it() }
        }
        val dozing = amount > 0f
        if (dozing == isDozing) return
        isDozing = dozing
        listeners.forEach { it() }
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun addAmountListener(listener: () -> Unit) {
        amountListeners += listener
    }
}
