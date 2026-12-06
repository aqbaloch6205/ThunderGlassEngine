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
    private val name: String,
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
        val secondary = if (night) Color.argb(184, 255, 255, 255) else Color.argb(150, 27, 28, 32)
        val accent = try {
            activity.getColor(if (night) android.R.color.system_accent1_200 else android.R.color.system_accent1_600)
        } catch (_: Throwable) {
            Color.rgb(36, 112, 235)
        }
        val navBottom = decor.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.systemBars())?.bottom ?: 0

        val rootView = FrameLayout(activity).apply {
            isClickable = true // eats every touch while open
            setBackgroundColor(Color.argb(0, 0, 0, 0))
            setOnClickListener { dismiss(true) } // tap outside the sheet = cancel
        }

        // bottom sheet like the OEM (ColorOS) uninstall sheet: title, app row, two pill buttons
        val cardView = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true // taps on the sheet itself must not reach the root
            setPadding(dpi(22f), dpi(24f), dpi(22f), dpi(20f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(34f)
                setColor(if (night) Color.argb(158, 28, 30, 36) else Color.argb(184, 250, 250, 253))
            }
        }
        GlassEngine.attach(cardView, PrefKeys.POPUP, 1.3f)

        cardView.addView(
            TextView(activity).apply {
                text = title
                setTextColor(primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val appRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (icon != null) {
            appRow.addView(
                ImageView(activity).apply {
                    setImageDrawable(icon)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                },
                LinearLayout.LayoutParams(dpi(44f), dpi(44f)).apply { marginEnd = dpi(14f) }
            )
        }
        val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(
            TextView(activity).apply {
                text = name
                setTextColor(primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
        )
        if (message.isNotEmpty()) {
            texts.addView(
                TextView(activity).apply {
                    text = message
                    setTextColor(secondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dpi(2f) }
            )
        }
        appRow.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        cardView.addView(
            appRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dpi(22f); marginStart = dpi(4f) }
        )

        val buttons = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(
            pill(cancelLabel, accent, Color.argb(if (night) 52 else 38, Color.red(accent), Color.green(accent), Color.blue(accent))) { dismiss(true) },
            LinearLayout.LayoutParams(0, dpi(48f), 1f)
        )
        buttons.addView(
            pill(confirmLabel, Color.WHITE, Color.rgb(255, 69, 58)) {
                dismiss(true)
                try {
                    onConfirm()
                } catch (t: Throwable) {
                    GlassLog.e("edit confirm action failed", t)
                }
            },
            LinearLayout.LayoutParams(0, dpi(48f), 1f).apply { marginStart = dpi(12f) }
        )
        cardView.addView(
            buttons,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dpi(26f) }
        )

        rootView.addView(
            cardView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
                .apply { marginStart = dpi(12f); marginEnd = dpi(12f); bottomMargin = navBottom + dpi(14f) }
        )
        decor.addView(rootView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        root = rootView
        card = cardView

        try {
            val cb = OnBackInvokedCallback { dismiss(true) }
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
            backCallback = cb
        } catch (_: Throwable) {
        }

        // slide up from the bottom with a tiny overshoot, scrim fades in
        cardView.alpha = 0f
        cardView.translationY = dp(SLIDE_DP)
        cardView.animate().alpha(1f).translationY(0f).setDuration(420).setInterpolator(OvershootInterpolator(0.8f)).start()
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280
            interpolator = DecelerateInterpolator()
            addUpdateListener { rootView.setBackgroundColor(Color.argb((it.animatedFraction * 100f).toInt(), 0, 0, 0)) }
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
        c.animate().alpha(0f).translationY(dp(SLIDE_DP)).setDuration(240).setInterpolator(AccelerateInterpolator(1.3f)).start()
        val from = Color.alpha((r.background as? android.graphics.drawable.ColorDrawable)?.color ?: 0)
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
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

        private const val SLIDE_DP = 420f

        fun show(
            activity: Activity,
            title: String,
            name: String,
            message: String,
            icon: Drawable?,
            confirmLabel: String,
            cancelLabel: String,
            onConfirm: () -> Unit
        ): Boolean {
            current?.dismiss(false)
            val d = EditConfirmDialog(activity, title, name, message, icon, confirmLabel, cancelLabel, onConfirm)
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
