package com.thunder.glass

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.thunder.glass.internal.GlassLog

/**
 * Small OEM-style confirm dialog used by the home edit bar (uninstall app / remove icon / delete folder):
 * a rounded glass card that springs in over a soft dim, two pill buttons, tap outside or Back = cancel.
 * Plain Views on the decor view, no launcher classes.
 */
internal class EditConfirmDialog private constructor(
    private val activity: Activity,
    private val title: String,
    private val message: String,
    private val icon: Drawable?,
    private val confirmLabel: String,
    private val cancelLabel: String,
    private val onConfirm: () -> Unit
) {

    private val res = activity.resources
    private val density = res.displayMetrics.density
    private val night = (res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private var root: FrameLayout? = null
    private var card: View? = null
    private var backCallback: OnBackInvokedCallback? = null
    private var closing = false

    private fun dp(v: Float) = v * density
    private fun dpi(v: Float) = (v * density + 0.5f).toInt()

    private fun build(): Boolean {
        val decor = activity.window?.decorView as? ViewGroup ?: return false
        if (decor.width <= 0) return false
        GlassEngine.init(activity)

        val primary = if (night) Color.WHITE else Color.rgb(27, 28, 32)
        val secondary = if (night) Color.argb(184, 255, 255, 255) else Color.argb(160, 27, 28, 32)

        val rootView = FrameLayout(activity).apply {
            isClickable = true // eats every touch while open
            setBackgroundColor(Color.argb(0, 0, 0, 0))
            setOnClickListener { dismiss(true) } // tap outside the card = cancel
        }

        val cardView = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true // taps on the card itself must not reach the root
            setPadding(dpi(22f), dpi(24f), dpi(22f), dpi(18f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(30f)
                setColor(if (night) Color.argb(150, 26, 28, 34) else Color.argb(176, 250, 250, 253))
            }
        }
        GlassEngine.attach(cardView, PrefKeys.POPUP, 1.3f)

        if (icon != null) {
            val img = ImageView(activity).apply {
                setImageDrawable(icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            cardView.addView(img, LinearLayout.LayoutParams(dpi(56f), dpi(56f)).apply { bottomMargin = dpi(12f) })
        }
        cardView.addView(
            TextView(activity).apply {
                text = title
                setTextColor(primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        if (message.isNotEmpty()) {
            cardView.addView(
                TextView(activity).apply {
                    text = message
                    setTextColor(secondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    gravity = Gravity.CENTER
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dpi(8f) }
            )
        }

        val buttons = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(
            pill(cancelLabel, primary, if (night) Color.argb(46, 255, 255, 255) else Color.argb(24, 0, 0, 0)) { dismiss(true) },
            LinearLayout.LayoutParams(0, dpi(46f), 1f)
        )
        buttons.addView(
            pill(confirmLabel, Color.WHITE, Color.rgb(229, 72, 77)) {
                dismiss(true)
                try {
                    onConfirm()
                } catch (t: Throwable) {
                    GlassLog.e("edit confirm action failed", t)
                }
            },
            LinearLayout.LayoutParams(0, dpi(46f), 1f).apply { marginStart = dpi(10f) }
        )
        cardView.addView(
            buttons,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dpi(20f) }
        )

        val width = minOf(dpi(320f), decor.width - dpi(56f))
        rootView.addView(cardView, FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        decor.addView(rootView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        root = rootView
        card = cardView

        try {
            val cb = OnBackInvokedCallback { dismiss(true) }
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
            backCallback = cb
        } catch (_: Throwable) {
        }

        // spring in
        cardView.alpha = 0f
        cardView.scaleX = 0.86f
        cardView.scaleY = 0.86f
        rootView.animate().cancel()
        val spring = OvershootInterpolator(1.4f)
        cardView.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(340).setInterpolator(spring).start()
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            interpolator = DecelerateInterpolator()
            addUpdateListener { rootView.setBackgroundColor(Color.argb((it.animatedFraction * 96f).toInt(), 0, 0, 0)) }
            start()
        }
        return true
    }

    private fun pill(text: String, textColor: Int, fill: Int, onClick: () -> Unit): View = TextView(activity).apply {
        this.text = text
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        gravity = Gravity.CENTER
        isClickable = true
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(23f)
            setColor(fill)
        }
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(OvershootInterpolator(2f)).start()
            }
            false
        }
        setOnClickListener { onClick() }
    }

    fun dismiss(animated: Boolean) {
        if (closing) return
        closing = true
        if (current === this) current = null
        backCallback?.let {
            try {
                activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            } catch (_: Throwable) {
            }
        }
        backCallback = null
        val r = root ?: return
        val c = card
        fun remove() {
            (r.parent as? ViewGroup)?.removeView(r)
            root = null
            card = null
        }
        if (!animated || c == null) {
            remove()
            return
        }
        r.isClickable = false
        c.animate().alpha(0f).scaleX(0.94f).scaleY(0.94f).setDuration(160).setInterpolator(AccelerateInterpolator()).start()
        val from = Color.alpha((r.background as? android.graphics.drawable.ColorDrawable)?.color ?: 0)
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180
            addUpdateListener { r.setBackgroundColor(Color.argb((from * (1f - it.animatedFraction)).toInt(), 0, 0, 0)) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) = remove()
                override fun onAnimationCancel(a: android.animation.Animator) = remove()
            })
            start()
        }
    }

    companion object {
        @Volatile
        var current: EditConfirmDialog? = null
            private set

        fun isShowing(): Boolean = current != null

        fun show(
            activity: Activity,
            title: String,
            message: String,
            icon: Drawable?,
            confirmLabel: String,
            cancelLabel: String,
            onConfirm: () -> Unit
        ): Boolean {
            current?.dismiss(false)
            val d = EditConfirmDialog(activity, title, message, icon, confirmLabel, cancelLabel, onConfirm)
            val ok = try {
                d.build()
            } catch (t: Throwable) {
                GlassLog.e("edit confirm dialog failed", t)
                false
            }
            if (ok) current = d
            return ok
        }

        fun dismissCurrent(animated: Boolean) {
            current?.dismiss(animated)
        }
    }

    @Suppress("unused")
    private val handler = Handler(Looper.getMainLooper())
}
