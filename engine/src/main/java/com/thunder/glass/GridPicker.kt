package com.thunder.glass

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/** "Grid layout" sheet, same look as the page transition sheet: one preview tile per grid, side by side. */
internal object GridPicker {

    class Option(val name: String, val label: String, val current: Boolean, val art: (Canvas, Paint, Float, Float) -> Unit)

    private var root: View? = null

    fun isShowing() = root != null

    fun dismiss() {
        root?.let { (it.parent as? ViewGroup)?.removeView(it) }
        root = null
    }

    fun show(activity: Activity, title: String, previewDp: Float, options: List<Option>, onPick: (String) -> Unit): Boolean {
        val decor = activity.window?.decorView as? ViewGroup ?: return false
        dismiss()
        GlassEngine.init(activity)
        val res = activity.resources
        val density = res.displayMetrics.density
        fun dp(v: Float) = (v * density + 0.5f).toInt()
        val night = (res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val primary = if (night) Color.WHITE else Color.rgb(27, 28, 32)
        val navBottom = decor.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())?.bottom ?: 0

        fun text(value: String, size: Float, color: Int) = TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
        }

        val shade = FrameLayout(activity).apply {
            setBackgroundColor(Color.argb(70, 0, 0, 0))
            setOnClickListener { dismiss() }
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(0, dp(20f), 0, dp(18f))
            background = GradientDrawable().apply {
                cornerRadius = 34f * density
                setColor(if (night) Color.argb(168, 28, 30, 36) else Color.argb(190, 250, 250, 253))
            }
        }
        GlassEngine.attach(card, PrefKeys.POPUP, 1.3f)
        card.addView(text(title, 19f, primary))

        val row = LinearLayout(activity).apply { setPadding(dp(18f), 0, dp(6f), 0) }
        var selected: View? = null
        for (o in options) {
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setOnClickListener {
                    dismiss()
                    if (!o.current) onPick(o.name)
                }
            }
            val preview = Preview(activity, o.art, primary).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 16f * density
                    setColor(if (night) Color.argb(40, 255, 255, 255) else Color.argb(36, 30, 40, 60))
                    if (o.current) setStroke(dp(2.4f), Color.rgb(66, 133, 244))
                }
            }
            box.addView(preview, LinearLayout.LayoutParams(dp(92f), dp(previewDp)))
            box.addView(
                text(o.label, 13f, if (o.current) Color.rgb(66, 133, 244) else primary),
                LinearLayout.LayoutParams(dp(92f), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) }
            )
            row.addView(box, LinearLayout.LayoutParams(dp(92f), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12f) })
            if (o.current) selected = box
        }
        val strip = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
        card.addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16f) })

        shade.addView(
            card,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
                .apply { marginStart = dp(10f); marginEnd = dp(10f); bottomMargin = navBottom + dp(12f) }
        )
        decor.addView(shade, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        root = shade
        strip.post { selected?.let { strip.scrollTo(it.left + it.width / 2 - strip.width / 2, 0) } }
        card.alpha = 0f
        card.translationY = 120f * density
        card.animate().alpha(1f).translationY(0f).setDuration(460).setInterpolator(OvershootInterpolator(0.8f)).start()
        return true
    }

    private class Preview(activity: Activity, private val art: (Canvas, Paint, Float, Float) -> Unit, color: Int) : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; alpha = 170 }

        override fun onDraw(canvas: Canvas) = art(canvas, paint, width.toFloat(), height.toFloat())
    }
}
