package com.thunder.glass

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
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
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * "Edit folder" bottom sheet: name field, live preview and TWO scrollable rows of look choices, each with a title under its icon:
 * one for the folder icon on the home screen (Auto, 3x3, Big, Duo, Row, Column, Orb, Leaf, Arch, Spotlight), one for the opened
 * folder (Auto, Grid, Big, Row, Column, Wide, Round). Auto is the default: it picks the best look by itself.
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
    private var homeMode = FolderPrefs.rawHomeMode(folderId, activity)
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
        card.addView(buildSizeRow(true, homeMode, homeButtons, HOME_MODES, HOME_NAMES) { m ->
            homeMode = m
            preview.setHome(m, true)
        }, lp(top = 6f))
        card.addView(label("Open folder"), lp(top = 12f))
        card.addView(buildSizeRow(false, openMode, openButtons, OPEN_MODES, OPEN_NAMES) { m ->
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
        // home screen: auto, tile 3x3, big 2x2, duo 2x1, row 3x1, column 1x2, orb (round 2x2), leaf, arch, spotlight (2x2) cells.
        val HOME_MODES = intArrayOf(
            FolderPrefs.MODE_AUTO, FolderPrefs.MODE_TILE, FolderPrefs.MODE_BIG, FolderPrefs.MODE_DUO, FolderPrefs.MODE_ROW,
            FolderPrefs.MODE_COLUMN, FolderPrefs.MODE_ORB, FolderPrefs.MODE_LEAF, FolderPrefs.MODE_ARCH, FolderPrefs.MODE_SPOT
        )
        val HOME_NAMES = arrayOf("Auto", "3x3", "Big", "Duo", "Row", "Column", "Orb", "Leaf", "Arch", "Spotlight")
        // open folder: auto, grid, big, row, column, wide 4x2, round (soft panel)
        val OPEN_MODES = intArrayOf(
            FolderPrefs.OPEN_AUTO, FolderPrefs.MODE_GRID, FolderPrefs.MODE_BIG, FolderPrefs.MODE_ROW,
            FolderPrefs.MODE_COLUMN, FolderPrefs.OPEN_WIDE, FolderPrefs.OPEN_ROUND
        )
        val OPEN_NAMES = arrayOf("Auto", "Grid", "Big", "Row", "Column", "Wide", "Round")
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

    /** One scrollable row of look buttons (they no longer fit side by side). The selected one is scrolled into view. */
    private fun buildSizeRow(
        isHome: Boolean, current: Int, buttons: ArrayList<SizeButton>, modes: IntArray, names: Array<String>, onPick: (Int) -> Unit
    ): View {
        val strip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dpi(8f), dpi(8f), dpi(8f), dpi(8f))
        }
        val btnW = dpi(78f)
        modes.forEachIndexed { i, m ->
            val b = SizeButton(activity, m, isHome, names[i], night, accent, textColor, subColor).also {
                it.contentDescription = names[i]
                it.selectedMode = (m == current)
                it.setOnClickListener {
                    buttons.forEach { other -> other.selectedMode = (other.mode == m) }
                    onPick(m)
                }
            }
            buttons += b
            strip.addView(b, LinearLayout.LayoutParams(btnW, dpi(84f)).apply {
                if (i > 0) marginStart = dpi(8f)
            })
        }
        val scroller = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            background = GradientDrawable().apply {
                cornerRadius = dp(20f)
                setColor(if (night) Color.argb(70, 0, 0, 0) else Color.argb(60, 255, 255, 255))
            }
            addView(strip, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val sel = modes.indexOf(current).coerceAtLeast(0)
        scroller.post { scroller.scrollTo(maxOf(0, sel * (btnW + dpi(8f)) - dpi(24f)), 0) }
        return scroller
    }

    private fun apply() {
        val name = nameField.text?.toString()?.trim().orEmpty()
        FolderPrefs.setSizeMode(activity, folderId, openMode)
        FolderPrefs.setHomeMode(activity, folderId, homeMode)
        // Auto: remember which real look it gives for the apps right now (FolderSpan.apply keeps it up to date and
        // may pick a slimmer one when there is no room next to the folder)
        if (homeMode == FolderPrefs.MODE_AUTO) FolderPrefs.setAutoHome(folderId, FolderPrefs.autoHome(itemCount), activity)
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
     * Each one follows its own chosen look; Auto shows the look it would pick for this folder's apps.
     */
    private class PreviewView(context: Context, private val count: Int, private val night: Boolean) : View(context) {

        private class Mini(val isHome: Boolean) {
            var cols = 3f
            var rows = 3f
            var target = FolderPrefs.MODE_BIG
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
        private val path = Path()
        private val home = Mini(true)
        private val open = Mini(false)

        private val palette = intArrayOf(
            Color.rgb(224, 64, 72), Color.rgb(46, 98, 190), Color.rgb(250, 250, 250),
            Color.rgb(226, 160, 40), Color.rgb(64, 196, 160), Color.rgb(244, 100, 50),
            Color.rgb(240, 130, 60), Color.rgb(170, 40, 70), Color.rgb(120, 90, 200)
        )

        /** (columns, rows) of icons of a miniature. Open folders use the same fit rule as the real panel. */
        private fun dims(mode: Int, isHome: Boolean): IntArray {
            if (isHome) return when (mode) {
                FolderPrefs.MODE_COLUMN -> intArrayOf(1, 3)
                // Same rule as GlassEngine.folderSlot: the Row folder draws 4 icons side by side from 4 apps
                FolderPrefs.MODE_ROW -> intArrayOf(if (count >= 4) 4 else 3, 1)
                FolderPrefs.MODE_TILE -> intArrayOf(3, 3)
                FolderPrefs.MODE_DUO -> intArrayOf(2, 1)
                else -> intArrayOf(2, 2) // Big, Orb, Leaf, Arch, Spotlight
            }
            val n = count.coerceAtLeast(1)
            fun fit(mx: Int, my: Int): IntArray {
                val f = GlassEngine.fitFolderGrid(n, mx, my)
                return intArrayOf(f shr 8, f and 0xff)
            }
            return when (mode) {
                FolderPrefs.MODE_ROW -> intArrayOf(minOf(n, 4), 1)
                FolderPrefs.MODE_COLUMN -> intArrayOf(1, minOf(n, 4))
                FolderPrefs.MODE_BIG -> fit(2, 2)
                FolderPrefs.OPEN_AUTO -> fit(4, 4)
                FolderPrefs.OPEN_WIDE -> fit(4, 2)
                else -> fit(3, 3) // Grid, Round
            }
        }

        fun setHome(mode: Int, animate: Boolean) = set(home, FolderPrefs.resolveHome(mode, count), animate)

        fun setOpen(mode: Int, animate: Boolean) = set(open, mode, animate)

        private fun set(m: Mini, mode: Int, animate: Boolean) {
            m.target = mode
            val d = dims(mode, m.isHome)
            val toCols = d[0].toFloat()
            val toRows = d[1].toFloat()
            m.animator?.cancel()
            if (!animate) {
                m.cols = toCols; m.rows = toRows; invalidate(); return
            }
            val fromC = m.cols
            val fromR = m.rows
            m.animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 260
                addEngineUpdateListener {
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

        /** Panel of a miniature in the look of [mode]: Orb a circle, Leaf with leaf corners, Spotlight / Round with their radius. */
        private fun drawPanel(canvas: Canvas, m: Mini, left: Float, top: Float, pw: Float, ph: Float, cell: Float) {
            panel.color = Color.argb(if (night) 110 else 150, 255, 255, 255)
            rect.set(left, top, left + pw, top + ph)
            val side = minOf(pw, ph)
            if (m.isHome && m.target == FolderPrefs.MODE_LEAF) {
                val big = side * 0.42f
                val small = side * 0.13f
                path.rewind()
                path.addRoundRect(rect, floatArrayOf(big, big, small, small, big, big, small, small), Path.Direction.CW)
                canvas.drawPath(path, panel)
                return
            }
            if (m.isHome && m.target == FolderPrefs.MODE_ARCH) {
                val top = side * 0.40f
                val bottom = side * 0.14f
                path.rewind()
                path.addRoundRect(rect, floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom), Path.Direction.CW)
                canvas.drawPath(path, panel)
                return
            }
            val r = when {
                m.isHome && m.target == FolderPrefs.MODE_ORB -> side / 2f
                m.isHome && m.target == FolderPrefs.MODE_SPOT -> side * 0.30f
                m.isHome && m.target == FolderPrefs.MODE_DUO -> side * 0.45f
                !m.isHome && m.target == FolderPrefs.OPEN_ROUND -> minOf(side * 0.28f, cell * 1.1f)
                else -> cell * 0.55f
            }
            canvas.drawRoundRect(rect, r, r, panel)
        }

        private fun drawMini(canvas: Canvas, m: Mini, cx: Float, cy: Float, areaH: Float) {
            val cell = areaH * 0.2f
            val gap = cell * 0.18f
            // Orb / Leaf keep icons away from the round corners, so their panel padding is bigger
            val pad = when {
                m.isHome && m.target == FolderPrefs.MODE_ORB -> cell * 0.55f
                m.isHome && m.target == FolderPrefs.MODE_LEAF -> cell * 0.48f
                m.isHome && m.target == FolderPrefs.MODE_ARCH -> cell * 0.48f
                !m.isHome && m.target == FolderPrefs.OPEN_ROUND -> cell * 0.45f
                else -> cell * 0.32f
            }
            val pw = m.cols * cell + (m.cols - 1f) * gap + pad * 2
            val ph = m.rows * cell + (m.rows - 1f) * gap + pad * 2
            val left = cx - pw / 2f
            val top = cy - ph / 2f
            drawPanel(canvas, m, left, top, pw, ph, cell)

            if (m.isHome && m.target != FolderPrefs.MODE_DUO && GlassEngine.isShaped(m.target)) {
                drawShaped(canvas, left, top, minOf(pw, ph), m.target)
                return
            }
            val d = dims(m.target, m.isHome)
            val tc = d[0]
            val tr = d[1]
            val slots = tc * tr
            val line = m.isHome && m.target != FolderPrefs.MODE_TILE
            if (m.isHome && line && count > slots) {
                // more apps than slots: (slots - 1) normal icons + 4 small icons in the last slot (Row: 3 + 4), rest in the folder
                for (slot in 0 until slots - 1) drawTile(canvas, left, top, pad, cell, gap, tc, slot, slot)
                drawMinis(canvas, left + pad + ((slots - 1) % tc) * (cell + gap), top + pad + ((slots - 1) / tc) * (cell + gap), cell, slots)
                return
            }
            val shown = slots.coerceAtMost(maxOf(count, 1))
            for (i in 0 until shown) drawTile(canvas, left, top, pad, cell, gap, tc, i, i)
        }

        private fun drawMinis(canvas: Canvas, sx: Float, sy: Float, cell: Float, seed: Int) {
            val mini = cell * 0.46f
            val mg = cell * 0.08f
            for (k in 0 until 4) {
                val x = sx + (k % 2) * (mini + mg)
                val y = sy + (k / 2) * (mini + mg)
                tile.color = palette[(k + seed) % palette.size]
                rect.set(x, y, x + mini, y + mini)
                canvas.drawRoundRect(rect, mini * 0.28f, mini * 0.28f, tile)
            }
        }

        /** Orb / Leaf / Arch / Spotlight: icons at the same fractions the real folder uses (GlassEngine.shapedFrac). */
        private fun drawShaped(canvas: Canvas, left: Float, top: Float, side: Float, mode: Int) {
            val n = count.coerceAtLeast(1)
            val slots = GlassEngine.shapedSlots(mode)
            val f = FloatArray(3)
            for (slot in 0 until minOf(n, slots)) {
                GlassEngine.shapedFrac(mode, slot, n, f)
                val c = f[2] * side
                val x = left + f[0] * side - c / 2f
                val y = top + f[1] * side - c / 2f
                if (n > slots && slot == slots - 1) {
                    drawMinis(canvas, x, y, c, slot)
                } else {
                    tile.color = palette[slot % palette.size]
                    rect.set(x, y, x + c, y + c)
                    canvas.drawRoundRect(rect, c * 0.28f, c * 0.28f, tile)
                }
            }
        }

        private fun drawTile(canvas: Canvas, left: Float, top: Float, pad: Float, cell: Float, gap: Float, perRow: Int, i: Int, colorIndex: Int) {
            val x = left + pad + (i % perRow) * (cell + gap)
            val y = top + pad + (i / perRow) * (cell + gap)
            tile.color = palette[colorIndex % palette.size]
            rect.set(x, y, x + cell, y + cell)
            canvas.drawRoundRect(rect, cell * 0.28f, cell * 0.28f, tile)
        }
    }

    /**
     * One look choice (one set per row): a small glyph of the look with its title below it. The ids of the home and the
     * open row overlap (both start at 0), so the glyph depends on [isHome].
     */
    private class SizeButton(
        context: Context, val mode: Int, private val isHome: Boolean, private val title: String, private val night: Boolean,
        private val accent: Int, private val titleColor: Int, private val titleDim: Int
    ) : View(context) {

        var selectedMode = false
            set(value) { field = value; invalidate() }

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 12f * resources.displayMetrics.scaledDensity
        }
        private val rect = RectF()
        private val path = Path()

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
            val ink = if (night) Color.WHITE else Color.rgb(40, 40, 48)
            dot.color = ink
            outline.color = Color.argb(if (night) 150 else 130, Color.red(ink), Color.green(ink), Color.blue(ink))
            outline.strokeWidth = 1.5f * d
            // glyph sits in the upper part, the title under it
            val titleH = 22f * d
            val gx = w / 2f
            val gy = (h - titleH) / 2f + 2f * d
            drawGlyph(canvas, gx, gy, d)
            titlePaint.color = if (selectedMode) titleColor else titleDim
            titlePaint.isFakeBoldText = selectedMode
            canvas.drawText(title, w / 2f, h - 10f * d, titlePaint)
        }

        private fun dotAt(canvas: Canvas, x: Float, y: Float, s: Float) {
            rect.set(x - s / 2f, y - s / 2f, x + s / 2f, y + s / 2f)
            canvas.drawRoundRect(rect, s * 0.28f, s * 0.28f, dot)
        }

        /** A grid of dots centred on (gx, gy). */
        private fun grid(canvas: Canvas, gx: Float, gy: Float, cols: Int, rows: Int, s: Float, g: Float) {
            val gw = cols * s + (cols - 1) * g
            val gh = rows * s + (rows - 1) * g
            for (r in 0 until rows) for (c in 0 until cols) {
                dotAt(canvas, gx - gw / 2f + s / 2f + c * (s + g), gy - gh / 2f + s / 2f + r * (s + g), s)
            }
        }

        private fun drawGlyph(canvas: Canvas, gx: Float, gy: Float, d: Float) {
            val s = 9f * d
            val g = 4f * d
            val box = 34f * d
            val auto = if (isHome) mode == FolderPrefs.MODE_AUTO else mode == FolderPrefs.OPEN_AUTO
            if (auto) {
                star(canvas, gx - 3f * d, gy + 1.5f * d, 13f * d)
                star(canvas, gx + 12f * d, gy - 11f * d, 5.5f * d)
                return
            }
            if (isHome) when (mode) {
                FolderPrefs.MODE_ORB -> {
                    canvas.drawCircle(gx, gy, box / 2f, outline)
                    grid(canvas, gx, gy, 2, 2, 6.5f * d, 3f * d)
                }
                FolderPrefs.MODE_LEAF -> {
                    rect.set(gx - box / 2f, gy - box / 2f, gx + box / 2f, gy + box / 2f)
                    val big = box * 0.42f
                    val small = box * 0.13f
                    path.rewind()
                    path.addRoundRect(rect, floatArrayOf(big, big, small, small, big, big, small, small), Path.Direction.CW)
                    canvas.drawPath(path, outline)
                    grid(canvas, gx, gy, 2, 2, 6.5f * d, 3f * d)
                }
                FolderPrefs.MODE_DUO -> {
                    rect.set(gx - box / 2f - 3f * d, gy - box * 0.27f, gx + box / 2f + 3f * d, gy + box * 0.27f)
                    canvas.drawRoundRect(rect, box * 0.27f, box * 0.27f, outline)
                    grid(canvas, gx, gy, 2, 1, 9f * d, 4f * d)
                }
                FolderPrefs.MODE_ARCH -> {
                    rect.set(gx - box / 2f, gy - box / 2f, gx + box / 2f, gy + box / 2f)
                    val top = box * 0.40f
                    val bottom = box * 0.14f
                    path.rewind()
                    path.addRoundRect(rect, floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom), Path.Direction.CW)
                    canvas.drawPath(path, outline)
                    grid(canvas, gx, gy, 2, 2, 6.5f * d, 3f * d)
                }
                FolderPrefs.MODE_SPOT -> {
                    rect.set(gx - box / 2f, gy - box / 2f, gx + box / 2f, gy + box / 2f)
                    canvas.drawRoundRect(rect, box * 0.3f, box * 0.3f, outline)
                    dotAt(canvas, gx - 0.18f * box, gy, 0.46f * box * 0.8f)
                    dotAt(canvas, gx + 0.26f * box, gy - 0.175f * box, 0.30f * box * 0.8f)
                    dotAt(canvas, gx + 0.26f * box, gy + 0.175f * box, 0.30f * box * 0.8f)
                }
                FolderPrefs.MODE_TILE -> grid(canvas, gx, gy, 3, 3, s, g)
                FolderPrefs.MODE_BIG -> grid(canvas, gx, gy, 2, 2, s, g)
                FolderPrefs.MODE_ROW -> grid(canvas, gx, gy, 3, 1, s, g)
                else -> grid(canvas, gx, gy, 1, 3, s, g) // column
            } else when (mode) {
                FolderPrefs.OPEN_WIDE -> grid(canvas, gx, gy, 4, 2, 7f * d, 3.5f * d)
                FolderPrefs.OPEN_ROUND -> {
                    rect.set(gx - box / 2f, gy - box / 2f, gx + box / 2f, gy + box / 2f)
                    canvas.drawRoundRect(rect, box * 0.32f, box * 0.32f, outline)
                    grid(canvas, gx, gy, 3, 3, 5.5f * d, 2.5f * d)
                }
                FolderPrefs.MODE_BIG -> grid(canvas, gx, gy, 2, 2, s, g)
                FolderPrefs.MODE_ROW -> grid(canvas, gx, gy, 3, 1, s, g)
                FolderPrefs.MODE_COLUMN -> grid(canvas, gx, gy, 1, 3, s, g)
                else -> grid(canvas, gx, gy, 3, 3, s, g) // grid
            }
        }

        /** Four-point sparkle, the sign of Auto. */
        private fun star(canvas: Canvas, cx: Float, cy: Float, r: Float) {
            path.rewind()
            path.moveTo(cx, cy - r)
            path.quadTo(cx, cy, cx + r, cy)
            path.quadTo(cx, cy, cx, cy + r)
            path.quadTo(cx, cy, cx - r, cy)
            path.quadTo(cx, cy, cx, cy - r)
            path.close()
            canvas.drawPath(path, dot)
        }
    }
}
