package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

private val snowSeeds = AtomicInteger(1)

fun nextSnowSeed(): Int = snowSeeds.incrementAndGet()

// ------------------------------------------------------------------- texts

fun pixelText(
    ctx: Context,
    text: String,
    sizeSp: Float = 14f,
    color: Int = PixelTheme.TEXT,
    bold: Boolean = false,
    shadow: Boolean = true,
): TextView = TextView(ctx).apply {
    this.text = text
    textSize = PixelTheme.scaledSp(sizeSp)
    setTextColor(color)
    typeface = PixelTheme.font(ctx, bold)
    includeFontPadding = false
    if (shadow) PixelTheme.hardShadow(this)
}

/** Readable sentence-case body text (system sans-serif) for descriptions and logs. */
fun pixelBody(
    ctx: Context,
    text: String,
    sizeSp: Float = 13f,
    color: Int = PixelTheme.TEXT_MUTED,
): TextView = TextView(ctx).apply {
    this.text = text
    textSize = PixelTheme.scaledSp(sizeSp)
    setTextColor(color)
    typeface = PixelTheme.bodyFont(ctx)
    includeFontPadding = false
    setLineSpacing(0f, 0.95f)
}

fun pixelLabel(ctx: Context, text: String): TextView =
    pixelBody(ctx, text).apply {
        setPadding(0, PixelTheme.dp(ctx, 3), 0, PixelTheme.dp(ctx, 2))
    }

fun sectionHeader(ctx: Context, title: String): LinearLayout {
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = PixelTheme.dp(ctx, 16) }
    }
    val text = pixelText(ctx, title.uppercase(), 15f, PixelTheme.GOLD, bold = true)
    row.addView(text)
    val line = View(ctx).apply {
        setBackgroundColor(PixelTheme.EDGE_MID)
        layoutParams = LinearLayout.LayoutParams(0, PixelTheme.dp(ctx, 2), 1f).apply {
            leftMargin = PixelTheme.dp(ctx, 10)
        }
    }
    row.addView(line)
    return row
}

fun pixelCard(ctx: Context, snow: Boolean = false, fill: Int = PixelTheme.PANEL): LinearLayout =
    LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = PixelBevelDrawable(fill, snow = snow, snowSeed = nextSnowSeed())
        val p = PixelTheme.dp(ctx, 12)
        setPadding(p, p, p, p)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = PixelTheme.dp(ctx, 8) }
    }

fun recessedWell(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
    orientation = LinearLayout.VERTICAL
    background = PixelBevelDrawable(PixelTheme.SLOT, recessed = true)
    val p = PixelTheme.dp(ctx, 10)
    setPadding(p, p, p, p)
}

// ------------------------------------------------------------------- button

open class PixelButton(ctx: Context) : Button(ctx) {

    var fillColor: Int = PixelTheme.STONE_BTN
        private set

    private var snowStyle = true

    init {
        typeface = PixelTheme.font(ctx, bold = true)
        textSize = PixelTheme.scaledSp(14f)
        isAllCaps = false
        includeFontPadding = false
        gravity = Gravity.CENTER
        minHeight = PixelTheme.dp(ctx, 48)
        minimumWidth = 0
        PixelTheme.hardShadow(this)
        applyPadding()
        setStyle(PixelTheme.STONE_BTN, snow = false)
    }

    private fun applyPadding() {
        val p = PixelTheme.dp(context, 12)
        // Snow caps sit along the top of the button face; keep text clear even when it wraps.
        setPadding(p, PixelTheme.dp(context, if (snowStyle) 14 else 8), p, PixelTheme.dp(context, 8))
    }

    fun setStyle(fill: Int, snow: Boolean = false) {
        fillColor = fill
        snowStyle = snow
        applyPadding()
        background = pixelBevelStateList(fill, snow = snow, snowSeed = nextSnowSeed())
        setTextColor(if (isEnabled) PixelTheme.TEXT else PixelTheme.TEXT_DIM)
    }

    fun setSlim() {
        minHeight = PixelTheme.dp(context, 42)
        textSize = PixelTheme.scaledSp(12f)
    }
}

fun pixelButton(
    ctx: Context,
    text: String,
    fill: Int = PixelTheme.STONE_BTN,
    snow: Boolean = false,
    slim: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
): PixelButton = PixelButton(ctx).apply {
    this.text = text
    contentDescription = text
    setStyle(if (danger) PixelTheme.RED_DARK_FILL else fill, snow = snow)
    if (slim) setSlim()
    setOnClickListener { onClick() }
}

/** Full-width button with top margin (the common case inside a column). */
fun stackedButton(
    parent: LinearLayout,
    ctx: Context,
    text: String,
    fill: Int = PixelTheme.STONE_BTN,
    snow: Boolean = false,
    danger: Boolean = false,
    weight: Float = 0f,
    onClick: () -> Unit,
): PixelButton {
    val view = pixelButton(ctx, text, fill = fill, snow = snow, danger = danger, onClick = onClick)
    view.layoutParams = LinearLayout.LayoutParams(
        if (weight > 0f) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT, weight,
    ).apply {
        topMargin = PixelTheme.dp(ctx, 8)
        if (weight > 0f) {
            leftMargin = PixelTheme.dp(ctx, 3); rightMargin = PixelTheme.dp(ctx, 3)
        }
    }
    parent.addView(view)
    return view
}

fun pixelIconButton(ctx: Context, icon: String, desc: String, onClick: () -> Unit): FrameLayout {
    val size = PixelTheme.dp(ctx, 48)
    return FrameLayout(ctx).apply {
        background = pixelBevelStateList(PixelTheme.STONE_BTN, snow = false, snowSeed = nextSnowSeed())
        layoutParams = ViewGroup.LayoutParams(size, size)
        contentDescription = desc
        isClickable = true
        isFocusable = true
        val iconView = PixelIconView(ctx).apply {
            this.icon = icon
            layoutParams = FrameLayout.LayoutParams(
                PixelTheme.dp(ctx, 20), PixelTheme.dp(ctx, 20), Gravity.CENTER
            )
        }
        addView(iconView)
        setOnClickListener { onClick() }
    }
}

/** Small toggle chip (filters, weekdays, fit modes). Selection = green fill + white frame. */
class PixelChip(ctx: Context, label: String, val onClick: () -> Unit) : PixelButton(ctx) {

    init {
        text = label
        contentDescription = label
        setSlim()
        setStyle(PixelTheme.PANEL_DARK, snow = false)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = PixelTheme.dp(ctx, 3); rightMargin = PixelTheme.dp(ctx, 3)
            topMargin = PixelTheme.dp(ctx, 4)
        }
    }

    fun setChipSelected(selected: Boolean) {
        isSelected = selected
        setStyle(if (selected) PixelTheme.GREEN_DARK else PixelTheme.PANEL_DARK, snow = false)
        setTextColor(if (selected) PixelTheme.TEXT else PixelTheme.TEXT_MUTED)
    }
}

// ------------------------------------------------------------------- slider

/** XP-bar style slider: recessed segmented track, green fill, chunky square knob. */
class PixelSliderView(ctx: Context) : View(ctx) {

    var minValue: Int = 0
    var maxValue: Int = 100

    var value: Int = 0
        private set

    var onChanged: ((Int) -> Unit)? = null
    var onStop: ((Int) -> Unit)? = null

    private var knobDrawable: PixelBevelDrawable =
        PixelBevelDrawable(PixelTheme.EDGE_MID, snow = true, snowSeed = nextSnowSeed())
    private val paint = android.graphics.Paint().apply { isAntiAlias = false }
    private var scrubbing = false

    init {
        isFocusable = true
        contentDescription = "slider"
    }

    fun setValue(v: Int, notify: Boolean = false) {
        val clamped = v.coerceIn(minValue, maxValue)
        val changed = clamped != value
        value = clamped
        invalidate()
        if (notify && changed) onChanged?.invoke(clamped)
    }

    private fun fraction(): Float {
        if (maxValue <= minValue) return 0f
        return (value - minValue).toFloat() / (maxValue - minValue).toFloat()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = PixelTheme.dp(context, 40)
        setMeasuredDimension(
            resolveSize(MeasureSpec.getSize(widthMeasureSpec), widthMeasureSpec),
            resolveSize(desired, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val unit = PixelTheme.dp(context, 2).coerceAtLeast(2)
        val knob = PixelTheme.dp(context, 26)
        val trackH = PixelTheme.dp(context, 12)
        val trackTop = (height - trackH) / 2
        val trackLeft = knob / 2
        val trackRight = width - knob / 2
        if (trackRight <= trackLeft) return

        // recessed track
        paint.color = PixelTheme.OUTLINE
        canvas.drawRect(trackLeft.toFloat(), trackTop.toFloat(), trackRight.toFloat(), (trackTop + trackH).toFloat(), paint)
        paint.color = PixelTheme.SLOT
        canvas.drawRect(
            (trackLeft + unit).toFloat(), (trackTop + unit).toFloat(),
            (trackRight - unit).toFloat(), (trackTop + trackH - unit).toFloat(), paint,
        )

        // green XP fill, segmented
        val fillW = ((trackRight - trackLeft) * fraction()).toInt()
        if (fillW > unit * 2) {
            paint.color = PixelTheme.GREEN_XP
            canvas.drawRect(
                (trackLeft + unit).toFloat(), (trackTop + unit).toFloat(),
                (trackLeft + unit + fillW - unit * 2).toFloat(), (trackTop + trackH - unit).toFloat(), paint,
            )
            paint.color = PixelTheme.darken(PixelTheme.GREEN_XP, 0.55f)
            var x = trackLeft + unit + PixelTheme.dp(context, 10)
            while (x < trackLeft + unit + fillW - unit * 2) {
                canvas.drawRect(x.toFloat(), (trackTop + unit).toFloat(), (x + unit).toFloat(), (trackTop + trackH - unit).toFloat(), paint)
                x += PixelTheme.dp(context, 12)
            }
        }

        // knob
        val knobX = trackLeft + ((trackRight - trackLeft) * fraction()).toInt() - knob / 2
        val knobY = (height - knob) / 2
        knobDrawable.bounds = Rect(knobX.toFloat().toInt(), knobY, knobX + knob, knobY + knob)
        knobDrawable.draw(canvas)
    }

    private fun valueAt(x: Float): Int {
        val knob = PixelTheme.dp(context, 26)
        val trackLeft = knob / 2f
        val trackRight = width - knob / 2f
        if (trackRight <= trackLeft) return value
        val f = ((x - trackLeft) / (trackRight - trackLeft)).coerceIn(0f, 1f)
        return minValue + (f * (maxValue - minValue)).roundToInt()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                scrubbing = true
                val v = valueAt(event.x)
                if (v != value) {
                    value = v
                    invalidate()
                    onChanged?.invoke(v)
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (scrubbing) {
                    scrubbing = false
                    onStop?.invoke(value)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    fun isScrubbing(): Boolean = scrubbing
}

/** Label + value header over a [PixelSliderView], inside its own small panel. */
class PixelSliderRow(
    ctx: Context,
    label: String,
    min: Int,
    max: Int,
    initial: Int,
    private val percent: Boolean = false,
    private val suffix: String = "",
    onChanged: ((Int) -> Unit)? = null,
    onStop: ((Int) -> Unit)? = null,
) : LinearLayout(ctx) {

    val slider: PixelSliderView = PixelSliderView(ctx)
    private val valueView: TextView

    var value: Int
        get() = slider.value
        set(v) = setValue(v, notify = false)

    init {
        orientation = VERTICAL
        background = PixelBevelDrawable(PixelTheme.PANEL_DARK)
        val p = PixelTheme.dp(ctx, 10)
        setPadding(p, PixelTheme.dp(ctx, 6), p, PixelTheme.dp(ctx, 4))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = PixelTheme.dp(ctx, 6) }

        val header = LinearLayout(ctx).apply { orientation = HORIZONTAL }
        val nameView = pixelText(ctx, label, 13f, PixelTheme.TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        valueView = pixelText(ctx, format(initial), 13f, PixelTheme.AQUA, bold = true).apply {
            gravity = Gravity.END
        }
        header.addView(nameView)
        header.addView(valueView)
        addView(header)

        slider.minValue = min
        slider.maxValue = max
        slider.setValue(initial.coerceIn(min, max))
        slider.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        slider.onChanged = { v ->
            valueView.text = format(v)
            onChanged?.invoke(v)
        }
        slider.onStop = { v -> onStop?.invoke(v) }
        addView(slider)
    }

    private fun format(v: Int): String = when {
        percent -> "$v%"
        suffix.isNotEmpty() -> "$v$suffix"
        else -> "$v"
    }

    fun setValue(v: Int, notify: Boolean = false) {
        slider.setValue(v, notify)
        valueView.text = format(slider.value)
    }
}

// ------------------------------------------------------------------- switch

/** Chunky on/off switch: recessed track with ON/OFF caption, sliding square knob (green when on). */
class PixelSwitchView(ctx: Context) : View(ctx) {

    var checked: Boolean = false
        private set

    var onToggled: ((Boolean) -> Unit)? = null

    private val paint = Paint().apply { isAntiAlias = false }
    private val labelPaint = Paint().apply {
        isAntiAlias = false
        textAlign = Paint.Align.CENTER
        typeface = PixelTheme.font(ctx, bold = true)
        textSize = PixelTheme.dp(ctx, 8).toFloat()
    }
    private var knobDrawable = PixelBevelDrawable(PixelTheme.EDGE_MID, snowSeed = nextSnowSeed())

    init {
        isFocusable = true
        isClickable = true
        contentDescription = "Off"
    }

    fun setChecked(v: Boolean, notify: Boolean = false) {
        if (checked == v) return
        checked = v
        knobDrawable = PixelBevelDrawable(if (v) PixelTheme.GREEN else PixelTheme.EDGE_MID, snowSeed = nextSnowSeed())
        contentDescription = if (v) "On" else "Off"
        invalidate()
        if (notify) onToggled?.invoke(v)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(PixelTheme.dp(context, 64), widthMeasureSpec),
            resolveSize(PixelTheme.dp(context, 34), heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val unit = PixelTheme.dp(context, 2).coerceAtLeast(2)
        // track: black outline + recessed inner well
        paint.color = PixelTheme.OUTLINE
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        paint.color = if (checked) PixelTheme.GREEN_DARK else PixelTheme.SLOT
        canvas.drawRect(unit.toFloat(), unit.toFloat(), (width - unit).toFloat(), (height - unit).toFloat(), paint)
        paint.color = if (checked) PixelTheme.darken(PixelTheme.GREEN_DARK, 0.8f) else PixelTheme.OUTLINE
        canvas.drawRect(
            (unit * 2).toFloat(), (height - unit * 2).toFloat(),
            (width - unit * 2).toFloat(), (height - unit).toFloat(), paint,
        )

        // ON/OFF caption in the free half of the track
        val knobSize = height - unit * 4
        val knobX = if (checked) width - unit * 2 - knobSize else unit * 2
        val knobY = unit * 2
        val text = if (checked) "ON" else "OFF"
        labelPaint.color = if (checked) PixelTheme.SNOW else PixelTheme.TEXT_DIM
        val areaLeft = if (checked) unit * 2f else (knobX + knobSize).toFloat()
        val areaRight = if (checked) knobX.toFloat() else (width - unit * 2).toFloat()
        val fm = labelPaint.fontMetrics
        val baseline = height / 2f - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, (areaLeft + areaRight) / 2f, baseline, labelPaint)

        // knob
        knobDrawable.bounds = Rect(knobX, knobY, knobX + knobSize, knobY + knobSize)
        knobDrawable.draw(canvas)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            setChecked(!checked, notify = true)
            performClick()
            return true
        }
        return event.action == MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/** Label on the left, [PixelSwitchView] on the right. The whole row is a 48dp tap target. */
class PixelToggleRow(
    ctx: Context,
    label: String,
    initial: Boolean,
    onChanged: (Boolean) -> Unit,
) : LinearLayout(ctx) {

    val switch: PixelSwitchView = PixelSwitchView(ctx)
    private var adjusting = false

    var checked: Boolean
        get() = switch.checked
        set(v) {
            if (adjusting) return
            adjusting = true
            switch.setChecked(v, notify = false)
            adjusting = false
        }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = PixelTheme.dp(ctx, 48)
        val nameView = pixelText(ctx, label, 14f, PixelTheme.TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(nameView)
        switch.setChecked(initial, notify = false)
        switch.onToggled = { v -> if (!adjusting) onChanged(v) }
        addView(switch)
        layoutParams = LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = PixelTheme.dp(ctx, 4) }
        setPadding(PixelTheme.dp(ctx, 4), PixelTheme.dp(ctx, 2), PixelTheme.dp(ctx, 4), PixelTheme.dp(ctx, 2))
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), PixelBevelDrawable(PixelTheme.SLOT, recessed = true))
            addState(intArrayOf(), android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        }
        setOnClickListener { checked = !checked; onChanged(checked) }
    }
}

// ------------------------------------------------------------------- selector & fields

/** Recessed field showing the current choice; tap opens a picker dialog. */
class PixelSelectorField(
    ctx: Context,
    label: String,
    initialValue: String,
    onClick: () -> Unit,
) : LinearLayout(ctx) {

    private val valueView: TextView = pixelText(ctx, initialValue, 14f, PixelTheme.TEXT)

    init {
        orientation = VERTICAL
        background = PixelBevelDrawable(PixelTheme.SLOT, recessed = true)
        val p = PixelTheme.dp(ctx, 10)
        setPadding(p, PixelTheme.dp(ctx, 7), p, PixelTheme.dp(ctx, 9))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = PixelTheme.dp(ctx, 6) }
        isClickable = true
        isFocusable = true

        addView(pixelText(ctx, label.uppercase(), 10f, PixelTheme.TEXT_DIM, bold = true))
        val row = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        valueView.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            topMargin = PixelTheme.dp(ctx, 2)
        }
        row.addView(valueView)
        val chevron = PixelIconView(ctx).apply {
            icon = "chevron_down"
            layoutParams = LinearLayout.LayoutParams(PixelTheme.dp(ctx, 14), PixelTheme.dp(ctx, 14))
        }
        row.addView(chevron)
        addView(row)
        setOnClickListener { onClick() }
    }

    fun setValue(v: String) {
        valueView.text = v
    }
}

fun pixelTextField(
    ctx: Context,
    hint: String,
    multiline: Boolean = false,
    onImeDone: (() -> Unit)? = null,
): EditText =
    EditText(ctx).apply {
        this.hint = hint
        textSize = PixelTheme.scaledSp(15f)
        typeface = PixelTheme.font(ctx)
        setTextColor(PixelTheme.TEXT)
        setHintTextColor(PixelTheme.TEXT_DIM)
        background = PixelBevelDrawable(PixelTheme.SLOT, recessed = true)
        val p = PixelTheme.dp(ctx, 10)
        setPadding(p, p, p, p)
        isSingleLine = !multiline
        if (multiline) {
            // Keep wrapping without TYPE_TEXT_FLAG_MULTI_LINE so the IME shows Done
            // (which sends the text) instead of a newline key.
            setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
            setHorizontallyScrolling(false)
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
            maxLines = 8
        }
        if (onImeDone != null) {
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, actionId, event ->
                val clicked = actionId == EditorInfo.IME_ACTION_DONE ||
                    actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_GO
                val enterDown = event != null &&
                    event.keyCode == android.view.KeyEvent.KEYCODE_ENTER &&
                    event.action == android.view.KeyEvent.ACTION_DOWN &&
                    actionId == EditorInfo.IME_NULL
                if (clicked || enterDown) {
                    (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.hideSoftInputFromWindow(windowToken, 0)
                    onImeDone()
                    true
                } else false
            }
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = PixelTheme.dp(ctx, 6) }
    }

// ------------------------------------------------------------------- progress

/** Segmented XP-style progress bar; fraction < 0 means indeterminate. */
class PixelProgressView(ctx: Context) : View(ctx) {

    var fraction: Float = -1f
        set(value) {
            field = value
            if (value < 0f && isAttachedToWindow) startTicker() else stopTicker()
            invalidate()
        }

    private val paint = android.graphics.Paint().apply { isAntiAlias = false }

    private val ticker = object : Runnable {
        override fun run() {
            if (isAttachedToWindow && fraction < 0f) {
                invalidate()
                postDelayed(this, 120)
            }
        }
    }

    private fun startTicker() {
        removeCallbacks(ticker)
        postDelayed(ticker, 120)
    }

    private fun stopTicker() {
        removeCallbacks(ticker)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (fraction < 0f) startTicker()
    }

    override fun onDetachedFromWindow() {
        stopTicker()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(MeasureSpec.getSize(widthMeasureSpec), widthMeasureSpec),
            resolveSize(PixelTheme.dp(context, 16), heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val unit = PixelTheme.dp(context, 2).coerceAtLeast(2)
        paint.color = PixelTheme.OUTLINE
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        paint.color = PixelTheme.SLOT
        canvas.drawRect(unit.toFloat(), unit.toFloat(), (width - unit).toFloat(), (height - unit).toFloat(), paint)

        val innerW = (width - unit * 2).toFloat()
        val fillW = when {
            fraction >= 0f -> innerW * fraction.coerceIn(0f, 1f)
            else -> {
                val cycle = (System.currentTimeMillis() % 1200) / 1200f
                val segW = innerW * 0.35f
                val start = -segW + (innerW + segW) * cycle
                paint.color = PixelTheme.GREEN_XP
                canvas.drawRect(
                    (unit + start.coerceAtLeast(0f)), unit.toFloat(),
                    (unit + (start + segW).coerceAtMost(innerW)), (height - unit).toFloat(), paint,
                )
                return
            }
        }
        if (fillW <= 0f) return
        paint.color = PixelTheme.GREEN_XP
        canvas.drawRect(unit.toFloat(), unit.toFloat(), unit + fillW, (height - unit).toFloat(), paint)
        paint.color = PixelTheme.darken(PixelTheme.GREEN_XP, 0.55f)
        var x = unit + PixelTheme.dp(context, 10)
        while (x < unit + fillW) {
            canvas.drawRect(x.toFloat(), unit.toFloat(), (x + unit).toFloat(), (height - unit).toFloat(), paint)
            x += PixelTheme.dp(context, 12)
        }
    }
}

// ------------------------------------------------------------------- rows / panels

/** Inventory-style row: icon slot + title/subtitle + optional chevron. */
fun pixelEntryRow(
    ctx: Context,
    icon: String?,
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit,
): LinearLayout {
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = PixelBevelDrawable(PixelTheme.PANEL_DARK)
        val p = PixelTheme.dp(ctx, 8)
        setPadding(p, p, p, p)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = PixelTheme.dp(ctx, 6) }
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }
    if (icon != null) {
        val slot = FrameLayout(ctx).apply {
            background = PixelBevelDrawable(PixelTheme.SLOT, recessed = true)
            layoutParams = LinearLayout.LayoutParams(PixelTheme.dp(ctx, 44), PixelTheme.dp(ctx, 44))
        }
        val iconView = PixelIconView(ctx).apply {
            this.icon = icon
            layoutParams = FrameLayout.LayoutParams(PixelTheme.dp(ctx, 26), PixelTheme.dp(ctx, 26), Gravity.CENTER)
        }
        slot.addView(iconView)
        row.addView(slot)
    }
    val texts = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = PixelTheme.dp(ctx, 10)
        }
    }
    texts.addView(pixelText(ctx, title, 14f, PixelTheme.TEXT, bold = true))
    if (!subtitle.isNullOrBlank()) {
        texts.addView(pixelText(ctx, subtitle, 11f, PixelTheme.TEXT_MUTED).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
    }
    row.addView(texts)
    val chevron = PixelIconView(ctx).apply {
        this.icon = "chevron_right"
        layoutParams = LinearLayout.LayoutParams(PixelTheme.dp(ctx, 20), PixelTheme.dp(ctx, 20))
    }
    row.addView(chevron)
    return row
}

/** Minecraft-tooltip style dialog panel (dark purple, blue border). */
fun tooltipPanel(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
    orientation = LinearLayout.VERTICAL
    background = PixelBevelDrawable(0, tooltip = true)
    val p = PixelTheme.dp(ctx, 14)
    setPadding(p, p, p, p)
    layoutParams = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )
}

/** Full-width left-aligned entry inside a tooltip panel. */
fun dialogEntry(
    ctx: Context,
    label: String,
    selected: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
): PixelButton = PixelButton(ctx).apply {
    text = label
    contentDescription = label
    gravity = Gravity.START or Gravity.CENTER_VERTICAL
    setSlim()
    minHeight = PixelTheme.dp(ctx, 46)
    isSelected = selected
    setStyle(if (danger) PixelTheme.RED_DARK_FILL else PixelTheme.PANEL_DARK, snow = false)
    setTextColor(if (danger) PixelTheme.RED else if (selected) PixelTheme.GOLD else PixelTheme.TEXT)
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = PixelTheme.dp(ctx, 6) }
    setOnClickListener { onClick() }
}

fun horizontalRow(ctx: Context, topMarginDp: Int = 8): LinearLayout = LinearLayout(ctx).apply {
    orientation = LinearLayout.HORIZONTAL
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = PixelTheme.dp(ctx, topMarginDp) }
}
