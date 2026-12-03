package com.thunder.glass

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * "Edit folder" bottom sheet: name field, live preview and TWO rows of size choices (grid / big / row / column), each with a title under its icon:
 * one for the folder icon on the home screen, one for the opened folder.
 * Plain Views only, so it can live in the engine and be called from any launcher.
 */
internal class FolderEditSheet(
    private val activity: Activity,
    private val folderId: Long,
    initialName: String,
    private val itemCount: Int,
    private val onApply: (name: String, mode: Int) -> Unit
) {

    private val night = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES
    private val textColor = if (night) Color.WHITE else Color.rgb(24, 24, 28)
    private val subColor = if (night) Color.argb(170, 255, 255, 255) else Color.argb(170, 24, 24, 28)
    private val accent = Color.rgb(76, 141, 255)
    private val fieldFill = if (night) Color.argb(60, 255, 255, 255) else Color.argb(90, 255, 255, 255)

    private var openMode = FolderPrefs.sizeMode(folderId, activity)
    private var homeMode = FolderPrefs.homeMode(folderId, activity)
    private lateinit var root: FrameLayout
    private lateinit var card: LinearLayout
    private lateinit var nameField: EditText
    private lateinit var preview: PreviewView
    private val openButtons = ArrayList<SizeButton>()
    private val homeButtons = ArrayList<SizeButton>()
    private var closed = false

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics)
    private fun dpi(v: Float) = dp(v).toInt()

    fun show() {
        val decor = activity.window.decorView as? ViewGroup ?: return
        GlassEngine.init(activity)

        root = FrameLayout(activity).apply {
            setBackgroundColor(Color.argb(110, 0, 0, 0))
            isClickable = true
            setOnClickListener { close() }
            alpha = 0f
        }

        card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            val pad = dpi(18f)
            setPadding(pad, dpi(10f), pad, pad + dpi(8f))
            background = GradientDrawable().apply {
                val r = dp(30f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(if (night) Color.argb(120, 18, 18, 22) else Color.argb(150, 255, 255, 255))
            }
        }
        root.addView(
            card,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )

        // grabber
        card.addView(View(activity).apply {
            background = GradientDrawable().apply { cornerRadius = dp(2f); setColor(subColor) }
        }, LinearLayout.LayoutParams(dpi(36f), dpi(4f)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dpi(10f)
        })

        card.addView(buildHeader())
        card.addView(
            buildNameField(initialName = nameInitial),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpi(56f)).apply { topMargin = dpi(14f) }
        )
        preview = PreviewView(activity, itemCount, night).also {
            it.setHome(homeMode, false)
            it.setOpen(openMode, false)
        }
        card.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpi(170f)).apply { topMargin = dpi(14f) })
        card.addView(label("Home screen folder"), lp(top = 14f))
        card.addView(buildSizeRow(homeMode, homeButtons, HOME_MODES, HOME_NAMES) { m ->
            homeMode = m
            preview.setHome(m, true)
        }, lp(top = 6f))
        card.addView(label("Open folder"), lp(top = 12f))
        card.addView(buildSizeRow(openMode, openButtons, OPEN_MODES, OPEN_NAMES) { m ->
            openMode = m
            preview.setOpen(m, true)
        }, lp(top = 6f))

        decor.addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        GlassEngine.attach(card, PrefKeys.FOLDER)

        card.translationY = dp(60f)
        card.animate().translationY(0f).setDuration(220).start()
        root.animate().alpha(1f).setDuration(180).start()
    }

    private var nameInitial = initialName

    private companion object {
        // home screen: tile 3x3, big 2x2, row 3x1, column 1x2 cells.  open folder: grid / big / row / column.
        val HOME_MODES = intArrayOf(FolderPrefs.MODE_TILE, FolderPrefs.MODE_BIG, FolderPrefs.MODE_ROW, FolderPrefs.MODE_COLUMN)
        val HOME_NAMES = arrayOf("3x3", "Big", "Row", "Column")
        val OPEN_MODES = intArrayOf(FolderPrefs.MODE_GRID, FolderPrefs.MODE_BIG, FolderPrefs.MODE_ROW, FolderPrefs.MODE_COLUMN)
        val OPEN_NAMES = arrayOf("Grid", "Big", "Row", "Column")
    }

    private fun lp(top: Float) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dpi(top) }

    private fun label(text: String) = TextView(activity).apply {
        this.text = text
        setTextColor(subColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(dpi(4f), 0, 0, 0)
    }

    private fun buildHeader(): View {
        val row = FrameLayout(activity)
        val close = TextView(activity).apply {
            text = "✕"
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            setOnClickListener { close() }
        }
        val title = TextView(activity).apply {
            text = "Edit folder"
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
        }
        val done = TextView(activity).apply {
            text = "✓"
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            gravity = Gravity.CENTER
            setOnClickListener { apply() }
        }
        row.addView(close, FrameLayout.LayoutParams(dpi(44f), dpi(44f), Gravity.START or Gravity.CENTER_VERTICAL))
        row.addView(title, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dpi(44f), Gravity.CENTER))
        row.addView(done, FrameLayout.LayoutParams(dpi(44f), dpi(44f), Gravity.END or Gravity.CENTER_VERTICAL))
        return row
    }

    private fun buildNameField(initialName: String): View {
        nameField = EditText(activity).apply {
            setText(initialName)
            setSelection(text.length)
            hint = "Folder"
            setTextColor(textColor)
            setHintTextColor(subColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            minHeight = dpi(56f)
            setIncludeFontPadding(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            setPadding(dpi(18f), dpi(8f), dpi(18f), dpi(8f))
            background = GradientDrawable().apply {
                cornerRadius = dp(18f)
                setColor(fieldFill)
                setStroke(dpi(1.5f), accent)
            }
            setOnEditorActionListener { v, _, _ ->
                (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(v.windowToken, 0)
                true
            }
        }
        return nameField
    }

    private fun buildSizeRow(
        current: Int, buttons: ArrayList<SizeButton>, modes: IntArray, names: Array<String>, onPick: (Int) -> Unit
    ): View {
        val holder = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dpi(8f), dpi(8f), dpi(8f), dpi(8f))
            background = GradientDrawable().apply {
                cornerRadius = dp(20f)
                setColor(if (night) Color.argb(70, 0, 0, 0) else Color.argb(60, 255, 255, 255))
            }
        }
        modes.forEachIndexed { i, m ->
            val b = SizeButton(activity, m, names[i], night, accent, textColor, subColor).also {
                it.contentDescription = names[i]
                it.selectedMode = (m == current)
                it.setOnClickListener {
                    buttons.forEach { other -> other.selectedMode = (other.mode == m) }
                    onPick(m)
                }
            }
            buttons += b
            holder.addView(b, LinearLayout.LayoutParams(0, dpi(84f), 1f).apply {
                if (i > 0) marginStart = dpi(8f)
            })
        }
        return holder
    }

    private fun apply() {
        val name = nameField.text?.toString()?.trim().orEmpty()
        FolderPrefs.setSizeMode(activity, folderId, openMode)
        FolderPrefs.setHomeMode(activity, folderId, homeMode)
        close()
        onApply(name, openMode)
    }

    private fun close() {
        if (closed) return
        closed = true
        (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(nameField.windowToken, 0)
        GlassEngine.detach(card)
        card.animate().translationY(dp(60f)).setDuration(160).start()
        root.animate().alpha(0f).setDuration(160).withEndAction {
            (root.parent as? ViewGroup)?.removeView(root)
        }.start()
    }

    // ------------------------------------------------------------------ views

    /**
     * Gradient card with two miniature folders: the home screen icon (left) and the opened folder (right).
     * Each one follows its own chosen size.
     */
    private class PreviewView(context: Context, private val count: Int, private val night: Boolean) : View(context) {

        private class Mini(val isHome: Boolean) {
            var cols = 3f
            var rows = 3f
            var target = FolderPrefs.MODE_TILE
            var animator: ValueAnimator? = null
        }

        private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val panel = Paint(Paint.ANTI_ALIAS_FLAG)
        private val tile = Paint(Paint.ANTI_ALIAS_FLAG)
        private val caption = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 255, 255, 255)
            textAlign = Paint.Align.CENTER
            textSize = 12f * resources.displayMetrics.scaledDensity
        }
        private val rect = RectF()
        private val home = Mini(true)
        private val open = Mini(false)

        private val palette = intArrayOf(
            Color.rgb(224, 64, 72), Color.rgb(46, 98, 190), Color.rgb(250, 250, 250),
            Color.rgb(226, 160, 40), Color.rgb(64, 196, 160), Color.rgb(244, 100, 50),
            Color.rgb(240, 130, 60), Color.rgb(170, 40, 70), Color.rgb(120, 90, 200)
        )

        /**
         * Columns of a miniature. Same rule as GlassEngine.folderSlot: the home screen Row folder draws 4 icons side by
         * side from 4 apps (3 icons + a 2x2 block of small ones from 5 apps), with fewer apps it keeps 3 slots.
         */
        private fun colsFor(mode: Int, isHome: Boolean) = when (mode) {
            FolderPrefs.MODE_COLUMN -> 1
            FolderPrefs.MODE_BIG -> 2
            FolderPrefs.MODE_ROW -> if (isHome && count >= 4) 4 else 3
            else -> 3
        }

        fun setHome(mode: Int, animate: Boolean) = set(home, mode, animate)

        fun setOpen(mode: Int, animate: Boolean) = set(open, mode, animate)

        private fun set(m: Mini, mode: Int, animate: Boolean) {
            m.target = mode
            val toCols = colsFor(mode, m.isHome).toFloat()
            val toRows = when (mode) { FolderPrefs.MODE_ROW -> 1f; FolderPrefs.MODE_BIG -> 2f; else -> 3f }
            m.animator?.cancel()
            if (!animate) {
                m.cols = toCols; m.rows = toRows; invalidate(); return
            }
            val fromC = m.cols
            val fromR = m.rows
            m.animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 260
                addUpdateListener {
                    val t = it.animatedValue as Float
                    m.cols = fromC + (toCols - fromC) * t
                    m.rows = fromR + (toRows - fromR) * t
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val d = resources.displayMetrics.density
            val radius = 22f * d
            bg.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(Color.rgb(176, 112, 255), Color.rgb(70, 90, 220), Color.rgb(30, 60, 170)),
                null, Shader.TileMode.CLAMP
            )
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, radius, radius, bg)

            val captionH = 26f * d
            val areaH = h - captionH
            drawMini(canvas, home, w * 0.25f, areaH / 2f, areaH)
            drawMini(canvas, open, w * 0.75f, areaH / 2f, areaH)
            canvas.drawText("Home screen", w * 0.25f, h - 9f * d, caption)
            canvas.drawText("Open", w * 0.75f, h - 9f * d, caption)
        }

        private fun drawMini(canvas: Canvas, m: Mini, cx: Float, cy: Float, areaH: Float) {
            val cell = areaH * 0.2f
            val gap = cell * 0.18f
            val pad = cell * 0.32f
            val pw = m.cols * cell + (m.cols - 1f) * gap + pad * 2
            val ph = m.rows * cell + (m.rows - 1f) * gap + pad * 2
            val left = cx - pw / 2f
            val top = cy - ph / 2f
            panel.color = Color.argb(if (night) 110 else 150, 255, 255, 255)
            rect.set(left, top, left + pw, top + ph)
            canvas.drawRoundRect(rect, cell * 0.55f, cell * 0.55f, panel)

            val tc = colsFor(m.target, m.isHome)
            val tr = when (m.target) { FolderPrefs.MODE_ROW -> 1; FolderPrefs.MODE_BIG -> 2; else -> 3 }
            val slots = tc * tr
            val line = m.target != FolderPrefs.MODE_GRID && m.target != FolderPrefs.MODE_TILE
            if (m.isHome && line && count > slots) {
                // more apps than slots: (slots - 1) normal icons + 4 small icons in the last slot (Row: 3 + 4), rest in the folder
                for (slot in 0 until slots - 1) drawTile(canvas, left, top, pad, cell, gap, tc, slot, slot)
                val last = slots - 1
                val sx = left + pad + (last % tc) * (cell + gap)
                val sy = top + pad + (last / tc) * (cell + gap)
                val mini = cell * 0.46f
                val mg = cell * 0.08f
                for (k in 0 until 4) {
                    val x = sx + (k % 2) * (mini + mg)
                    val y = sy + (k / 2) * (mini + mg)
                    tile.color = palette[(k + slots) % palette.size]
                    rect.set(x, y, x + mini, y + mini)
                    canvas.drawRoundRect(rect, mini * 0.28f, mini * 0.28f, tile)
                }
                return
            }
            val shown = (if (line) slots else 9).coerceAtMost(maxOf(count, 1))
            for (i in 0 until shown) drawTile(canvas, left, top, pad, cell, gap, tc, i, i)
        }

        private fun drawTile(canvas: Canvas, left: Float, top: Float, pad: Float, cell: Float, gap: Float, perRow: Int, i: Int, colorIndex: Int) {
            val x = left + pad + (i % perRow) * (cell + gap)
            val y = top + pad + (i / perRow) * (cell + gap)
            tile.color = palette[colorIndex % palette.size]
            rect.set(x, y, x + cell, y + cell)
            canvas.drawRoundRect(rect, cell * 0.28f, cell * 0.28f, tile)
        }
    }

    /** One of the four size choices (one set per row): a dot glyph with its title (Grid / Big / Row / Column) below. */
    private class SizeButton(
        context: Context, val mode: Int, private val title: String, private val night: Boolean,
        private val accent: Int, private val titleColor: Int, private val titleDim: Int
    ) : View(context) {

        var selectedMode = false
            set(value) { field = value; invalidate() }

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 12f * resources.displayMetrics.scaledDensity
        }
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val w = width.toFloat()
            val h = height.toFloat()
            fill.color = if (selectedMode) {
                if (night) Color.argb(110, 255, 255, 255) else Color.argb(170, 255, 255, 255)
            } else {
                if (night) Color.argb(45, 255, 255, 255) else Color.argb(70, 255, 255, 255)
            }
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, 16f * d, 16f * d, fill)
            if (selectedMode) {
                stroke.color = accent
                stroke.strokeWidth = 2f * d
                rect.set(1f * d, 1f * d, w - 1f * d, h - 1f * d)
                canvas.drawRoundRect(rect, 16f * d, 16f * d, stroke)
            }
            dot.color = if (night) Color.WHITE else Color.rgb(40, 40, 48)
            val s = 9f * d
            val g = 4f * d
            val cols = when (mode) { FolderPrefs.MODE_COLUMN -> 1; FolderPrefs.MODE_BIG -> 2; else -> 3 }
            val rows = when (mode) { FolderPrefs.MODE_ROW -> 1; FolderPrefs.MODE_BIG -> 2; else -> 3 }
            val gw = cols * s + (cols - 1) * g
            val gh = rows * s + (rows - 1) * g
            // glyph sits in the upper part, the title under it
            val titleH = 22f * d
            val x0 = (w - gw) / 2f
            val y0 = (h - titleH - gh) / 2f + 2f * d
            for (r in 0 until rows) for (c in 0 until cols) {
                val x = x0 + c * (s + g)
                val y = y0 + r * (s + g)
                rect.set(x, y, x + s, y + s)
                canvas.drawRoundRect(rect, 2.5f * d, 2.5f * d, dot)
            }
            titlePaint.color = if (selectedMode) titleColor else titleDim
            titlePaint.isFakeBoldText = selectedMode
            canvas.drawText(title, w / 2f, h - 10f * d, titlePaint)
        }
    }
}
