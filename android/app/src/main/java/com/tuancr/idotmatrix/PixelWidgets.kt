package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Rect
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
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
    setLineSpacing(0f, 1.08f)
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
    setLineSpacing(0f, 1.16f)
}

fun pixelLabel(ctx: Context, text: String): TextView =
    pixelBody(ctx, text, 12f).apply {
        setPadding(0, PixelTheme.dp(ctx, 2), 0, PixelTheme.dp(ctx, 1))
    }

fun sectionHeader(ctx: Context, title: String): LinearLayout {
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = PixelTheme.dp(ctx, 12) }
    }
    row.addView(pixelText(ctx, title, 13f, PixelTheme.ACCENT, bold = true))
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

// ------------------------------------------------------------------- button

open class PixelButton(ctx: Context) : Button(ctx) {

    var fillColor: Int = PixelTheme.STONE_BTN
        private set

    init {
        typeface = PixelTheme.font(ctx, bold = true)
        textSize = PixelTheme.scaledSp(14f)
        isAllCaps = false
        includeFontPadding = false
        gravity = Gravity.CENTER
        minHeight = PixelTheme.dp(ctx, 36)
        minimumWidth = 0
        // The Material button style floors every Button at 48dp via
        // android:minimumHeight; setMinHeight alone cannot go below it.
        minimumHeight = 0
        // Material's default button elevation animator draws shadows under our
        // translucent glass fills, which shows as a pale patch behind the label.
        stateListAnimator = null
        val p = PixelTheme.dp(ctx, 10)
        setPadding(p, PixelTheme.dp(ctx, 4), p, PixelTheme.dp(ctx, 4))
        setStyle(PixelTheme.STONE_BTN, snow = false)
    }

    fun setStyle(fill: Int, snow: Boolean = false) {
        fillColor = fill
        background = pixelBevelStateList(fill, snow = snow, snowSeed = nextSnowSeed(), button = true)
        setTextColor(if (isEnabled) PixelTheme.textOnFill(fill) else PixelTheme.TEXT_DIM)
    }

    fun setSlim() {
        minHeight = PixelTheme.dp(context, 30)
        textSize = PixelTheme.scaledSp(11f)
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
        topMargin = PixelTheme.dp(ctx, 6)
        if (weight > 0f) {
            leftMargin = PixelTheme.dp(ctx, 2); rightMargin = PixelTheme.dp(ctx, 2)
        }
    }
    parent.addView(view)
    return view
}

fun pixelIconButton(ctx: Context, icon: String, desc: String, sizeDp: Int = 40, onClick: () -> Unit): FrameLayout {
    val size = PixelTheme.dp(ctx, sizeDp)
    return FrameLayout(ctx).apply {
        background = pixelBevelStateList(PixelTheme.STONE_BTN, snow = false, snowSeed = nextSnowSeed())
        layoutParams = ViewGroup.LayoutParams(size, size)
        contentDescription = desc
        isClickable = true
        isFocusable = true
        val iconView = PixelIconView(ctx).apply {
            this.icon = icon
            layoutParams = FrameLayout.LayoutParams(
                PixelTheme.dp(ctx, sizeDp / 2), PixelTheme.dp(ctx, sizeDp / 2), Gravity.CENTER
            )
        }
        addView(iconView)
        setOnClickListener { onClick() }
    }
}

/** Small pill toggle chip (filters, weekdays, fit modes). Selected = blue fill. */
class PixelChip(ctx: Context, label: String, val onClick: () -> Unit) : PixelButton(ctx) {

    init {
        text = label
        contentDescription = label
        textSize = PixelTheme.scaledSp(11f)
        minHeight = PixelTheme.dp(ctx, 34)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        val hp = PixelTheme.dp(ctx, 4)
        setPadding(hp, hp, hp, hp)
        setStyle(PixelTheme.PANEL_DARK, snow = false)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = PixelTheme.dp(ctx, 2); rightMargin = PixelTheme.dp(ctx, 2)
            topMargin = PixelTheme.dp(ctx, 2)
        }
    }

    fun setChipSelected(selected: Boolean) {
        isSelected = selected
        setStyle(if (selected) PixelTheme.GREEN_DARK else PixelTheme.PANEL_DARK, snow = false)
        setTextColor(if (selected) Color.WHITE else PixelTheme.ACCENT)
    }
}

// ------------------------------------------------------------------- slider

/** Clean rounded slider: light track, blue fill, white circular knob. */
class PixelSliderView(ctx: Context) : View(ctx) {

    var minValue: Int = 0
    var maxValue: Int = 100

    var value: Int = 0
        private set

    var onChanged: ((Int) -> Unit)? = null
    var onStop: ((Int) -> Unit)? = null

    private val paint = Paint().apply { isAntiAlias = true }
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
        val desired = PixelTheme.dp(context, 36)
        setMeasuredDimension(
            resolveSize(MeasureSpec.getSize(widthMeasureSpec), widthMeasureSpec),
            resolveSize(desired, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val knobR = PixelTheme.dp(context, 9).toFloat()
        val trackH = PixelTheme.dp(context, 6).toFloat()
        val trackTop = (height - trackH) / 2f
        val trackLeft = knobR + PixelTheme.dp(context, 2)
        val trackRight = width - knobR - PixelTheme.dp(context, 2)
        if (trackRight <= trackLeft) return

        paint.color = PixelTheme.TRACK
        canvas.drawRoundRect(trackLeft, trackTop, trackRight, trackTop + trackH, trackH / 2f, trackH / 2f, paint)

        val cx = trackLeft + (trackRight - trackLeft) * fraction()
        if (cx > trackLeft) {
            paint.color = PixelTheme.GREEN_XP
            canvas.drawRoundRect(trackLeft, trackTop, cx, trackTop + trackH, trackH / 2f, trackH / 2f, paint)
        }

        // knob with a soft halo
        paint.color = Color.argb(35, 30, 60, 110)
        canvas.drawCircle(cx, height / 2f + PixelTheme.dp(context, 1), knobR + PixelTheme.dp(context, 1), paint)
        paint.color = Color.WHITE
        canvas.drawCircle(cx, height / 2f, knobR, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = PixelTheme.dp(context, 1).coerceAtLeast(1).toFloat()
        paint.color = Color.argb(60, 80, 115, 170)
        canvas.drawCircle(cx, height / 2f, knobR, paint)
        paint.style = Paint.Style.FILL
    }

    private fun valueAt(x: Float): Int {
        val knobR = PixelTheme.dp(context, 9).toFloat()
        val trackLeft = knobR + PixelTheme.dp(context, 2)
        val trackRight = width - knobR - PixelTheme.dp(context, 2)
        if (trackRight <= trackLeft) return value
        val f = ((x - trackLeft) / (trackRight - trackLeft)).coerceIn(0f, 1f)
        return minValue + (f * (maxValue - minValue)).roundToInt()
    }

    private val touchSlop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
    private var downX = 0f

    /**
     * Sliders sit in scrolling pages: a finger that lands on one to scroll must not change it.
     * The value only follows after a horizontal drag, or on a plain tap.
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> downX = event.x
            MotionEvent.ACTION_MOVE -> {
                if (!scrubbing && kotlin.math.abs(event.x - downX) > touchSlop) {
                    scrubbing = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (scrubbing) setValue(valueAt(event.x), notify = true)
            }
            MotionEvent.ACTION_UP -> {
                setValue(valueAt(event.x), notify = true)
                scrubbing = false
                performClick()
                onStop?.invoke(value)
            }
            MotionEvent.ACTION_CANCEL -> {
                // the page scrolls; only a drag that already moved the value is finished
                if (scrubbing) onStop?.invoke(value)
                scrubbing = false
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    // --- TalkBack and keyboard ---

    private fun step(direction: Int) {
        val size = ((maxValue - minValue) / 20).coerceAtLeast(1)
        setValue(value + direction * size, notify = true)
        onStop?.invoke(value)
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean = when (keyCode) {
        android.view.KeyEvent.KEYCODE_DPAD_LEFT -> { step(-1); true }
        android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> { step(1); true }
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.SeekBar::class.java.name
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, minValue.toFloat(), maxValue.toFloat(), value.toFloat(),
        )
        if (value < maxValue) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (value > minValue) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean = when (action) {
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { step(1); true }
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { step(-1); true }
        else -> super.performAccessibilityAction(action, arguments)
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
        setPadding(0, PixelTheme.dp(ctx, 2), 0, 0)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = PixelTheme.dp(ctx, 8) }

        val header = LinearLayout(ctx).apply { orientation = HORIZONTAL }
        val nameView = pixelText(ctx, label, 12.5f, PixelTheme.TEXT_MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        valueView = pixelText(ctx, format(initial), 12.5f, PixelTheme.ACCENT, bold = true).apply {
            gravity = Gravity.END
        }
        header.addView(nameView)
        header.addView(valueView)
        addView(header)

        slider.contentDescription = label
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

/** Clean pill switch: blue track when on, white knob with a soft shadow. */
class PixelSwitchView(ctx: Context) : View(ctx) {

    var checked: Boolean = false
        private set

    var onToggled: ((Boolean) -> Unit)? = null

    private val paint = Paint().apply { isAntiAlias = true }

    init {
        isFocusable = true
        isClickable = true
        contentDescription = "Off"
    }

    fun setChecked(v: Boolean, notify: Boolean = false) {
        if (checked == v) return
        checked = v
        contentDescription = if (v) "On" else "Off"
        invalidate()
        if (notify) onToggled?.invoke(v)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(PixelTheme.dp(context, 46), widthMeasureSpec),
            resolveSize(PixelTheme.dp(context, 28), heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f
        paint.color = if (checked) PixelTheme.GREEN_XP else PixelTheme.TRACK
        canvas.drawRoundRect(0f, 0f, w, h, r, r, paint)

        val margin = h * 0.14f
        val knobR = r - margin
        val cx = if (checked) w - margin - knobR else margin + knobR
        val cy = h / 2f
        paint.color = Color.argb(36, 20, 50, 100)
        canvas.drawCircle(cx, cy + h * 0.05f, knobR + h * 0.035f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, knobR, paint)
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
        minimumHeight = PixelTheme.dp(ctx, 44)
        val nameView = pixelText(ctx, label, 13f, PixelTheme.TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(nameView)
        switch.setChecked(initial, notify = false)
        switch.onToggled = { v -> if (!adjusting) onChanged(v) }
        // for TalkBack the row is the switch, not a label next to an unnamed one
        switch.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        switch.isFocusable = false
        nameView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        contentDescription = label
        addView(switch)
        layoutParams = LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = PixelTheme.dp(ctx, 2) }
        setPadding(0, PixelTheme.dp(ctx, 2), 0, PixelTheme.dp(ctx, 2))
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), PixelBevelDrawable(PixelTheme.PANEL_DARK, pressed = true))
            addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
        setOnClickListener { checked = !checked; onChanged(checked) }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Switch::class.java.name
        info.isCheckable = true
        @Suppress("DEPRECATION")
        info.isChecked = checked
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

    private val valueView: TextView = pixelText(ctx, initialValue, 13f, PixelTheme.TEXT, bold = true).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        orientation = VERTICAL
        background = pixelBevelStateList(PixelTheme.SLOT, recessed = true)
        val p = PixelTheme.dp(ctx, 11)
        setPadding(p, PixelTheme.dp(ctx, 8), p, PixelTheme.dp(ctx, 10))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = PixelTheme.dp(ctx, 6) }
        isClickable = true
        isFocusable = true

        addView(pixelText(ctx, label, 10.5f, PixelTheme.TEXT_MUTED, bold = true))
        val row = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        valueView.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            topMargin = PixelTheme.dp(ctx, 1)
        }
        row.addView(valueView)
        val chevron = PixelIconView(ctx).apply {
            icon = "chevron_down"
            tint = PixelTheme.TEXT_MUTED
            layoutParams = LinearLayout.LayoutParams(PixelTheme.dp(ctx, 16), PixelTheme.dp(ctx, 16))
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
        textSize = PixelTheme.scaledSp(14f)
        typeface = PixelTheme.font(ctx)
        setTextColor(PixelTheme.TEXT)
        setHintTextColor(PixelTheme.TEXT_DIM)
        background = PixelBevelDrawable(PixelTheme.SLOT, recessed = true)
        val p = PixelTheme.dp(ctx, 12)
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
        ).apply { topMargin = PixelTheme.dp(ctx, 4) }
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

    private val paint = android.graphics.Paint().apply { isAntiAlias = true }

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
            resolveSize(PixelTheme.dp(context, 14), heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val h = PixelTheme.dp(context, 6).toFloat()
        val top = (height - h) / 2f
        val w = width.toFloat()
        paint.color = PixelTheme.TRACK
        canvas.drawRoundRect(0f, top, w, top + h, h / 2f, h / 2f, paint)
        val fillW = when {
            fraction >= 0f -> w * fraction.coerceIn(0f, 1f)
            else -> {
                val cycle = (System.currentTimeMillis() % 1200) / 1200f
                val segW = w * 0.35f
                val start = -segW + (w + segW) * cycle
                val left = start.coerceAtLeast(0f)
                val right = (start + segW).coerceAtMost(w)
                paint.color = PixelTheme.GREEN_XP
                if (right > left) canvas.drawRoundRect(left, top, right, top + h, h / 2f, h / 2f, paint)
                return
            }
        }
        if (fillW <= 0f) return
        paint.color = PixelTheme.GREEN_XP
        canvas.drawRoundRect(0f, top, fillW, top + h, h / 2f, h / 2f, paint)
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
        background = pixelBevelStateList(PixelTheme.PANEL_DARK)
        val p = PixelTheme.dp(ctx, 10)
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
            layoutParams = LinearLayout.LayoutParams(PixelTheme.dp(ctx, 38), PixelTheme.dp(ctx, 38))
        }
        val iconView = PixelIconView(ctx).apply {
            this.icon = icon
            layoutParams = FrameLayout.LayoutParams(PixelTheme.dp(ctx, 20), PixelTheme.dp(ctx, 20), Gravity.CENTER)
        }
        slot.addView(iconView)
        row.addView(slot)
    }
    val texts = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = PixelTheme.dp(ctx, 9)
        }
    }
    texts.addView(pixelText(ctx, title, 13f, PixelTheme.TEXT, bold = true))
    if (!subtitle.isNullOrBlank()) {
        texts.addView(pixelText(ctx, subtitle, 11f, PixelTheme.TEXT_MUTED).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
    }
    row.addView(texts)
    val chevron = PixelIconView(ctx).apply {
        this.icon = "chevron_right"
        tint = PixelTheme.TEXT_DIM
        layoutParams = LinearLayout.LayoutParams(PixelTheme.dp(ctx, 16), PixelTheme.dp(ctx, 16))
    }
    row.addView(chevron)
    return row
}

/** Frosted glass dialog panel. */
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
    textSize = PixelTheme.scaledSp(12.5f)
    minHeight = PixelTheme.dp(ctx, 36)
    isSelected = selected
    val fill = when {
        danger -> PixelTheme.RED_DARK_FILL
        selected -> PixelTheme.GREEN_DARK
        else -> PixelTheme.PANEL_DARK
    }
    setStyle(fill, snow = false)
    setTextColor(PixelTheme.textOnFill(fill))
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = PixelTheme.dp(ctx, 4) }
    setOnClickListener { onClick() }
}

fun horizontalRow(ctx: Context, topMarginDp: Int = 6): LinearLayout = LinearLayout(ctx).apply {
    orientation = LinearLayout.HORIZONTAL
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = PixelTheme.dp(ctx, topMarginDp) }
}

/** A tile as high as it is wide, for grids. */
class SquareFrame(ctx: Context) : FrameLayout(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY))
}
