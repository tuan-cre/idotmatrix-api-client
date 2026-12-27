package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface

/**
 * Clean light blue/white glass theme: soft sky gradient backdrop, translucent
 * rounded white cards, blue accents and system sans-serif type.
 */
object PixelTheme {

    // --- palette ---
    val BG = Color.rgb(207, 228, 251)
    val PANEL = Color.argb(200, 255, 255, 255)
    val PANEL_DARK = Color.argb(175, 226, 238, 253)
    val SLOT = Color.argb(235, 238, 245, 255)
    val EDGE_HI = Color.argb(235, 255, 255, 255)
    val EDGE_MID = Color.argb(55, 100, 135, 190)
    val EDGE_LO = Color.argb(35, 100, 135, 190)
    val OUTLINE = Color.argb(48, 90, 125, 180)
    val SNOW = Color.WHITE
    val ICE = Color.rgb(201, 222, 247)
    val TEXT = Color.rgb(28, 42, 68)
    val TEXT_MUTED = Color.rgb(82, 101, 130)
    val TEXT_DIM = Color.rgb(130, 148, 174)
    val SHADOW = Color.rgb(30, 50, 80)
    val ACCENT = Color.rgb(45, 109, 211)
    val ACCENT_SOFT = Color.argb(190, 208, 227, 255)
    val SUCCESS = Color.rgb(36, 140, 116)
    // Legacy names map onto the blue accent so existing call sites turn blue.
    val GREEN = ACCENT
    val GREEN_XP = Color.rgb(60, 128, 232)
    val GREEN_DARK = Color.rgb(43, 103, 204)
    val AQUA = Color.rgb(39, 125, 199)
    val AQUA_DARK = Color.rgb(35, 92, 175)
    val GOLD = ACCENT
    val AMBER = Color.rgb(190, 132, 48)
    val RED = Color.rgb(207, 68, 68)
    val RED_DARK_FILL = Color.rgb(207, 68, 68)
    val STONE_BTN = Color.argb(190, 255, 255, 255)
    /** Secondary/neutral actions — a soft light-blue fill, a step darker than
     *  the glass cards, paired with the blue hairline every button draws, so
     *  buttons read as buttons without turning the UI into color slop. */
    val BTN_SECONDARY = Color.argb(242, 199, 220, 248)
    val TOOLTIP_FILL = Color.argb(248, 255, 255, 255)
    val TOOLTIP_BORDER = Color.argb(60, 80, 120, 180)

    private var fontRegular: Typeface? = null
    private var fontBold: Typeface? = null
    private var fontBody: Typeface? = null

    fun font(ctx: Context, bold: Boolean = false): Typeface {
        val cached = if (bold) fontBold else fontRegular
        if (cached != null) return cached
        val created = try {
            Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        } catch (_: Exception) {
            if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        if (bold) fontBold = created else fontRegular = created
        return created
    }

    fun bodyFont(ctx: Context): Typeface {
        fontBody?.let { return it }
        val created = try {
            Typeface.create("sans-serif", Typeface.NORMAL)
        } catch (_: Exception) {
            Typeface.DEFAULT
        }
        fontBody = created
        return created
    }

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    /** Clean modern UI: no drop shadow on text. */
    fun hardShadow(view: android.widget.TextView) {
        view.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
    }

    /** Sizes are authored directly in sp for the sans-serif theme. */
    fun scaledSp(sizeSp: Float): Float =
        (kotlin.math.round(sizeSp * 2f) / 2f).coerceAtLeast(10f)

    /** True for light glass/white fills (ignores alpha). */
    fun isLightFill(color: Int): Boolean {
        val lum = (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)) / 255f
        return lum > 0.62f
    }

    /** Text colour that contrasts with a button/panel fill (blue on light glass, white on accent). */
    fun textOnFill(fill: Int): Int = if (isLightFill(fill)) ACCENT else Color.WHITE

    fun darken(color: Int, factor: Float = 0.72f): Int {
        return Color.rgb(
            (Color.red(color) * factor).toInt().coerceIn(0, 255),
            (Color.green(color) * factor).toInt().coerceIn(0, 255),
            (Color.blue(color) * factor).toInt().coerceIn(0, 255),
        )
    }

    fun lighten(color: Int, factor: Float = 1.28f): Int {
        return Color.rgb(
            (Color.red(color) * factor).toInt().coerceIn(0, 255),
            (Color.green(color) * factor).toInt().coerceIn(0, 255),
            (Color.blue(color) * factor).toInt().coerceIn(0, 255),
        )
    }
}
